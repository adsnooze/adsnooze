package tv.adsnooze.app;

import android.view.KeyEvent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.SocketException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Loopback smoke tests. Run after build.sh with the SDK android.jar on the classpath. */
public final class PlatformTest implements LanRemoteServer.Backend {
    private final AtomicInteger calls = new AtomicInteger();
    private final FlagHistory history = new FlagHistory();
    private final LinkedBlockingQueue<String> forwarded = new LinkedBlockingQueue<>();
    private final RelayRemoteClient offline = new RelayRemoteClient(this);
    private final LanRemoteServer server = new LanRemoteServer(0, this, report -> {
        offline.sendLanFlag(report);
        forwarded.add(report);
    });
    private volatile boolean dimmed;
    private volatile String event;

    private String respond(String body) {
        calls.incrementAndGet();
        return body;
    }

    public String statusJson(String url) { return respond("status"); }
    public String diagJson() { return respond("diagnostics"); }
    public String diagText() { return respond("text"); }
    public String listInstalledApps() { return respond("apps"); }
    public String setAutoArmApps(String json) { return respond(json); }
    public String updateSettings(Map<String, String> params) { return respond(params.get("dim_pct")); }
    public String compatJson(boolean restart) { return respond(restart ? "check started" : "check progress"); }
    public String toggleDetect(String url) { return respond("detect"); }
    public String toggleDim() { return respond("dim"); }
    public String checkUpdate() { return respond("check"); }
    public String installUpdate() { return respond("install"); }
    public String testDim() { return respond("preview"); }
    public String flagMoment(String kind, String note) {
        return respond(history.flagMoment(kind, note, dimmed, 0.91234f, -22.36f,
                "SHIELD Android TV", "2.0.0-rc6", "com.fox.one", line -> event = line));
    }
    public void log(String message) { check(!message.contains(server.sessionToken()), "token in log"); }

    public static void main(String[] args) throws Exception {
        for (String host : new String[]{RelayRemoteClient.DEFAULT_HOST, "tv-1.example.org", "phone.home.arpa"}) {
            check(RelayRemoteClient.validHost(host), host);
        }
        for (String host : new String[]{"off", "", "localhost", "example.com/path", "user@example.com",
                "example.com:443", "https://example.com", "-example.com", "a..com", "a.b\r\nHost: bad"}) {
            check(!RelayRemoteClient.validHost(host), host);
        }
        try (InputStream arm64 = new FileInputStream("native/lib/arm64-v8a/libaeff.so");
             InputStream arm32 = new FileInputStream("native/lib/armeabi-v7a/libaeff.so")) {
            check(DiagnosticsReporter.inspectElf(arm64, "apk").startsWith("16 KB aligned (0x4000, 64-bit"), "ELF64");
            check(DiagnosticsReporter.inspectElf(arm32, "apk").startsWith("16 KB aligned (0x4000, 32-bit"), "ELF32");
        }
        check(DiagnosticsReporter.inspectElf(new ByteArrayInputStream(new byte[40]), "apk").startsWith("Unknown"),
                "truncated ELF");
        for (int wake : new int[]{KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN}) {
            check(SnoozeService.isWakeKey(wake), "wake key " + wake);
        }
        for (int keep : new int[]{KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP}) {
            check(!SnoozeService.isWakeKey(keep), "non-wake key " + keep);
        }
        PlatformTest test = new PlatformTest();
        test.relayPairing();
        test.run();
        System.out.println("PASS native ELF headers, relay domains, room credentials, QR expiry and refresh, "
                + "offline LAN pairing, authenticated reads and writes, 60-second flag history, auto-kind, report JSON, shutdown");
    }

    private RelayRemoteClient relay(String token, String secret) {
        return new RelayRemoteClient(RelayRemoteClient.DEFAULT_HOST, 443, "/ws/tv", token, secret, null, this);
    }

    private void relayPairing() {
        String token = "Aa0_-BCdefghijklmnopQw";
        String secret = "0123456789abcdef0123456789abcdef";
        RelayRemoteClient client = relay(token, secret);
        check(client.helloJson().equals("{\"type\":\"hello\",\"token\":\"" + token
                + "\",\"secret\":\"" + secret + "\"}"), "opaque case-sensitive reconnect");
        for (String invalid : new String[]{null, "", "JQWR-LQYH", "JQWRLQYH", "KMPX", token.substring(1),
                token + token, token.replace('_', '/')}) {
            check(relay(invalid, secret).helloJson().contains("\"token\":\"\""), "invalid token restored");
        }
        String fresh = relay(token, "bad").helloJson();
        check(fresh.contains("\"token\":\"\"") && Pattern.compile("\"secret\":\"[0-9a-f]{32}\"")
                .matcher(fresh).find(), "missing secret must start a fresh room");
        client.requestPairCode();
        check(!client.isConnected() && client.publicUrl() == null && client.pairUrl() == null,
                "disconnected client exposed a URL");

        String origin = "https://remote.adsnooze.tv";
        String url = origin + "/p/KMPX";
        long now = 1_800_000_000_000L, expires = now + 600_000;
        RelayRemoteClient.Pairing pairing = client.parsePairing("KMPX", url, expires, 600, now);
        check(pairing != null && "KMPX".equals(pairing.pairCode) && url.equals(pairing.pairUrl)
                && pairing.pairExpiresAtMs == expires, "pair code and link");
        check(QrCode.encode(pairing.pairUrl).version <= 3, "compact QR");
        check(!pairing.needsRefresh(expires - 15_001) && pairing.needsRefresh(expires - 15_000)
                && pairing.needsRefresh(expires), "refresh window");
        check(client.parsePairing("KMPX", url, expires - 3_600_000, 600, now).pairExpiresAtMs == expires,
                "clock skew");
        check(client.parsePairing("KMPX", url, now, 0, now) == null, "expired code");
        for (String bad : new String[]{"IOAA", "OOPS", "JQWR-LQYH", "JQWRLQYH", "KMP1", "kmpx", "KMP", token}) {
            check(client.parsePairing(bad, origin + "/p/" + bad, expires, 600, now) == null, "invalid pair code");
        }
        for (String bad : new String[]{origin + "/r/" + token, origin + "/p/AAAA", url + "?token=" + token,
                "http://remote.adsnooze.tv/p/KMPX", "https://remote.adsnooze.tv@elsewhere.org/p/KMPX"}) {
            check(client.parsePairing("KMPX", bad, expires, 600, now) == null, "unsafe scan URL");
        }
    }

    private void flags(String token) throws Exception {
        request("/api/flag", token, null, 404);
        check(forwarded.isEmpty(), "flag must be an authenticated POST");
        long now = System.currentTimeMillis();
        history.record(now - 61_000, false, 0f, 0f, 0f, -96f);
        history.record(now - 1000, false, 0.04123f, 0.89102f, 0.03206f, -24.14f);
        dimmed = true; // current TV state wins over the last tick
        String report = request("/api/flag", token, "{\"kind\":\"auto\",\"note\":\"a\\\"b\\nc\"}", 200);
        check(report.equals(forwarded.poll(1, TimeUnit.SECONDS)), "LAN forwarded a different report");
        Matcher header = Pattern.compile("^\\{\"ok\":true,\"id\":\"(flg_[0-9a-f]{12})\",\"ts_utc_ms\":(\\d+),")
                .matcher(report);
        check(header.find(), "flag header");
        long ts = Long.parseLong(header.group(2));
        check(ts >= now && ts <= System.currentTimeMillis(), "UTC flag time");
        check(event.equals("flag " + header.group(1) + " false_dim"), "private event only contains ID and kind");
        check(report.substring(header.end()).equals(
                "\"source\":\"phone_remote\",\"kind\":\"false_dim\",\"tv_name\":\"\",\"device_model\":\"SHIELD Android TV\","
                + "\"app_version\":\"2.0.0-rc6\",\"model_version\":\"apex-eff-v2.1\",\"active_app\":\"com.fox.one\","
                + "\"dim_at_flag\":true,\"fused_prob_at_flag\":0.9123,\"rms_dbfs_at_flag\":-22.4,"
                + "\"note\":\"a\\\"b\\nc\",\"game_id\":null,\"recent_ticks\":[{\"ts_ms\":" + (now - 1000)
                + ",\"dim\":false,\"p_ad\":0.0412,\"p_game\":0.891,\"p_studio\":0.0321,\"rms_dbfs\":-24.1}]}"),
                "flag contract, rounding, escaping and expiry");

        history.clear();
        dimmed = false;
        String bright = request("/api/flag", token, "{}", 200);
        check(bright.contains("\"kind\":\"missed_ad\"") && bright.contains("\"dim_at_flag\":false")
                && bright.endsWith("\"recent_ticks\":[]}") && !bright.contains(header.group(1)), "bright flag, unique ID");
        check(flagMoment("", "").contains("\"kind\":\"missed_ad\""), "empty kind");
        check(flagMoment("bad_unmute", "").contains("\"kind\":\"bad_unmute\""), "explicit kind");

        // Keep all 65 timestamps within the minute so only the capacity limit evicts the first five.
        long start = System.currentTimeMillis() - 58_000;
        for (int i = 0; i < 65; i++) history.record(start + i * 900, true, 1f, 0f, 0f, -20f);
        String full = flagMoment("auto", "");
        Matcher times = Pattern.compile("\"ts_ms\":(\\d+)").matcher(full);
        for (int i = 5; i < 65; i++) {
            check(times.find() && Long.parseLong(times.group(1)) == start + i * 900, "ring order at " + i);
        }
        check(!times.find(), "more than 60 ticks");
    }

    private void run() throws Exception {
        check(server.start(), "bind");
        String token = server.sessionToken();
        try {
            for (String path : new String[]{"/", "/index.html", "/api/status", "/api/diag", "/api/diag?format=text", "/api/apps",
                    "/api/compat"}) {
                request(path, null, null, 403);
                request(path, "wrong", null, 403);
            }
            request("/api/diag?token=wrong&format=text", null, null, 403);
            for (String path : new String[]{"/api/toggle-detect", "/api/toggle-dim", "/api/test-dim", "/api/flag",
                    "/api/settings", "/api/auto-arm-apps", "/api/compat",
                    "/api/check-update", "/api/install-update",
                    "/api/check_update", "/api/install_update"}) {
                request(path + "?token=" + token, null, "{}", 403);
            }
            check(calls.get() == 0, "unauthenticated backend call");
            String html = request("/?token=" + token, null, null, 200);
            check(html.contains("const TOKEN='" + token + "'"), "pairing");
            check(html.split("fetch\\(", -1).length == 2 && html.contains("headers:{'X-AdSnooze-Token':TOKEN"),
                    "every browser request goes through one authenticated call");
            check(!html.contains("http://") && !html.contains("https://"), "page depends on another host");
            check(html.contains("id='flag'") && html.contains("act('flag',{kind:'auto'})"), "LAN flag button");
            flags(token);
            check("status".equals(request("/api/status", token, null, 200)), "status header");
            check("status".equals(request("/api/status?token=" + token, null, null, 200)), "status query");
            check("diagnostics".equals(request("/api/diag", token, null, 200)), "diagnostics header");
            check("text".equals(request("/api/diag?format=text&token=" + token, null, null, 200)), "text query");
            check("apps".equals(request("/api/apps", token, null, 200)), "app picker");
            check("check started".equals(request("/api/compat", token, "{}", 200)), "start check");
            check("check progress".equals(request("/api/compat", token, null, 200)), "check progress");
            request("/api/install-update", token, null, 404);
            check("check".equals(request("/api/check-update", token, "{}", 200)), "check update");
            check("install".equals(request("/api/install-update", token, "{}", 200)), "install update");
            String apps = "{\"auto_arm_apps\":[\"org.example\"]}";
            check(apps.equals(request("/api/auto-arm-apps", token, apps, 200)), "save apps");
            check("93".equals(request("/api/settings", token, "{\"dim_pct\":93}", 200)), "save settings");
            try (Socket stalled = new Socket("127.0.0.1", server.boundPort())) {
                stalled.setSoTimeout(2000);
                stalled.getOutputStream().write("GET /".getBytes(StandardCharsets.US_ASCII));
                request("/api/status", token, null, 200);
                server.stop();
                try {
                    check(stalled.getInputStream().read() == -1, "client still open after shutdown");
                } catch (SocketException reset) {
                    // Closing a socket with unread request bytes can also reset the connection.
                }
            }
        } finally {
            server.stop();
        }
        check(!server.isRunning(), "stop");
    }

    private String request(String path, String token, String body, int expected) throws Exception {
        URL url = new URL("http://127.0.0.1:" + server.boundPort() + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(2000);
        conn.setReadTimeout(2000);
        if (token != null) conn.setRequestProperty("X-AdSnooze-Token", token);
        try {
            if (body != null) {
                conn.setDoOutput(true);
                try (java.io.OutputStream out = conn.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            check(conn.getResponseCode() == expected, "expected HTTP " + expected);
            check("no-store".equals(conn.getHeaderField("Cache-Control")), "cache policy");
            try (InputStream in = expected == 200 ? conn.getInputStream() : conn.getErrorStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                for (int n; (n = in.read(buffer)) != -1; ) bytes.write(buffer, 0, n);
                String response = bytes.toString("UTF-8");
                if (expected == 403) check(!response.contains(server.sessionToken()), "leaked token");
                return response;
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
