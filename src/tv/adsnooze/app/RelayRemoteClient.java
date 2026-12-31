package tv.adsnooze.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

import org.json.JSONException;
import org.json.JSONObject;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Outbound WebSocket transport for the HTTPS phone remote. */
public final class RelayRemoteClient {
    public static final String DEFAULT_HOST = "remote.adsnooze.tv";
    public static final int DEFAULT_PORT = 443;
    public static final String DEFAULT_PATH = "/ws/tv";

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 35_000;

    private final String host;
    private final int port;
    private final String path;
    private final LanRemoteServer.Backend backend;
    private final SecureRandom rng = new SecureRandom();
    private final String secretHex;
    private final String origin;
    private final BiConsumer<String, String> onTokenAssigned;

    private volatile boolean running;
    private volatile boolean connected;
    private volatile String roomToken;
    private volatile Pairing pairing;
    private volatile long lastPairRequestNs;
    private volatile SSLSocket activeSocket;
    private final Object writeLock = new Object();
    private volatile OutputStream activeOut;
    private volatile boolean wakeRequested;
    private Thread loopThread;
    private ExecutorService cmdPool;

    static boolean validHost(String host) {
        if (host == null || host.length() > 253) return false;
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2 || !labels[labels.length - 1].matches("[a-zA-Z][a-zA-Z0-9-]*")) return false;
        for (String label : labels) {
            if (!label.matches("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")) return false;
        }
        return true;
    }

    public RelayRemoteClient(LanRemoteServer.Backend backend) {
        this(DEFAULT_HOST, DEFAULT_PORT, DEFAULT_PATH, null, null, null, backend);
    }

    public RelayRemoteClient(String host, int port, String path, LanRemoteServer.Backend backend) {
        this(host, port, path, null, null, null, backend);
    }

    public RelayRemoteClient(String host, int port, String path, String savedToken, String savedSecret,
                             BiConsumer<String, String> onTokenAssigned, LanRemoteServer.Backend backend) {
        if (!validHost(host)) throw new IllegalArgumentException("Invalid relay domain");
        this.host = host;
        this.port = port;
        this.path = path;
        this.origin = "https://" + host.toLowerCase(Locale.US) + (port == 443 ? "" : ":" + port);
        this.backend = backend;
        this.onTokenAssigned = onTokenAssigned;
        boolean hasSecret = savedSecret != null && savedSecret.matches("[0-9a-fA-F]{16,64}");
        secretHex = hasSecret ? savedSecret : generateSecret(rng);
        roomToken = hasSecret && validToken(savedToken) ? savedToken : "";
    }

    private static boolean validToken(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{22,43}");
    }

    String helloJson() {
        return "{\"type\":\"hello\",\"token\":\"" + roomToken + "\",\"secret\":\"" + secretHex + "\"}";
    }

    static String generateSecret(SecureRandom random) {
        byte[] raw = new byte[16];
        random.nextBytes(raw);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : raw) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    public boolean isConnected() { return running && connected; }

    /** Permanent phone bookmark. Never use this address for a TV QR or in status reports. */
    public String publicUrl() { return isConnected() ? origin + "/r/" + roomToken : null; }

    /** One immutable snapshot keeps the QR, letters and countdown in sync across a refresh. */
    static final class Pairing {
        final String pairCode, pairUrl;
        final long pairExpiresAtMs;

        Pairing(String code, String url, long expiresAt) {
            pairCode = code;
            pairUrl = url;
            pairExpiresAtMs = expiresAt;
        }

        boolean needsRefresh(long now) { return pairExpiresAtMs - now <= 15_000L; }
    }

    Pairing parsePairing(String code, String url, long expiresAt, long seconds, long now) {
        if (!code.matches("[A-HJ-NP-Z]{4}") || !url.equals(origin + "/p/" + code)
                || expiresAt <= 0 || seconds <= 0 || seconds > Integer.MAX_VALUE / 1000L) return null;
        // If the TV clock is off, count down the relay's remaining lifetime from receipt.
        long localExpiry = now + seconds * 1000L;
        if (Math.abs(expiresAt - localExpiry) > 5_000L) expiresAt = localExpiry;
        return expiresAt > now ? new Pairing(code, url, expiresAt) : null;
    }

    Pairing pairing() {
        Pairing current = pairing;
        return isConnected() && current != null && current.pairExpiresAtMs > System.currentTimeMillis()
                ? current : null;
    }

    /** Short-lived scan link only. A connected TV may have no active code. */
    public String pairUrl() {
        Pairing current = pairing();
        return current == null ? null : current.pairUrl;
    }

    /** Called on the remote control executor only while the dashboard is visible. */
    public void requestPairCode() {
        if (!isConnected()) return;
        long now = System.nanoTime(), last = lastPairRequestNs;
        if (last != 0 && now - last < 5_000_000_000L) return; // Bound retries for a delayed or lost reply.
        lastPairRequestNs = now;
        sendTextFrame("{\"type\":\"mint_pair\"}");
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        cmdPool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "relay-cmd");
            t.setDaemon(true);
            return t;
        });
        loopThread = new Thread(this::runLoop, "relay-remote");
        loopThread.setDaemon(true);
        loopThread.start();
    }

    public synchronized void stop() {
        running = false;
        connected = false;
        closeSocketQuietly();
        if (loopThread != null) {
            loopThread.interrupt();
            loopThread = null;
        }
        if (cmdPool != null) {
            cmdPool.shutdownNow();
            cmdPool = null;
        }
    }

    /** Nudge reconnect on network change or TV wake without blocking the caller. */
    public void reconnectNow() {
        if (!running) return;
        wakeRequested = true;
        if (!connected) {
            Thread t = loopThread;
            if (t != null) t.interrupt();
        }
    }

    public void pushStatusAsync() {
        if (!isConnected()) return;
        String st = backend.statusJson("");
        sendTextFrame("{\"type\":\"status\",\"data\":" + st + "}");
    }

    /** A LAN tap already has a report. Reuse the paired TV socket, with no offline queue. */
    void sendLanFlag(String reportJson) {
        if (isConnected()) sendTextFrame("{\"type\":\"lan_flag\",\"report\":" + reportJson + "}");
    }

    private void runLoop() {
        long backoffMs = 1_500L;
        while (running) {
            wakeRequested = false;
            long startedNs = System.nanoTime();
            try {
                connectAndServe();
                backoffMs = 1_500L;
                if (running && (System.nanoTime() - startedNs) < 10_000_000_000L) {
                    try { Thread.sleep(1_500L); } catch (InterruptedException ie) { if (!running) break; }
                }
            } catch (Exception e) {
                connected = false;
                closeSocketQuietly();
                if (!running) break;
                if (wakeRequested) {
                    backoffMs = 1_500L;
                    continue;
                }
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    if (!running) break;
                    backoffMs = 1_500L;
                    continue;
                }
                backoffMs = Math.min(10_000L, backoffMs * 2L);
            }
        }
        connected = false;
        closeSocketQuietly();
    }

    private void connectAndServe() throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket sock = (SSLSocket) factory.createSocket();
        activeSocket = sock;
        if (!running) throw new IOException("Relay stopped");
        SSLParameters tls = sock.getSSLParameters();
        tls.setEndpointIdentificationAlgorithm("HTTPS");
        if (host.indexOf(':') < 0 && !Character.isDigit(host.charAt(host.length() - 1))) {
            tls.setServerNames(Collections.singletonList(new SNIHostName(host)));
        }
        sock.setSSLParameters(tls);
        sock.setKeepAlive(true);
        sock.setTcpNoDelay(true);
        sock.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        sock.setSoTimeout(CONNECT_TIMEOUT_MS);
        sock.startHandshake();

        BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 4096);
        OutputStream out = sock.getOutputStream();
        activeOut = out;

        // RFC 6455 HTTP/1.1 Upgrade handshake
        byte[] keyBytes = new byte[16];
        rng.nextBytes(keyBytes);
        String wsKey = Base64.getEncoder().encodeToString(keyBytes);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + (port == 443 ? "" : ":" + port) + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String statusLine = readHeaderLine(in);
        if (statusLine == null || !statusLine.contains("101")) {
            throw new IOException("WS upgrade failed: " + statusLine);
        }
        while (true) {
            String line = readHeaderLine(in);
            if (line == null || line.isEmpty()) break;
        }
        sock.setSoTimeout(READ_TIMEOUT_MS);

        // Register TV room with relay
        sendTextFrame(helloJson());

        while (running && !sock.isClosed()) {
            int b0 = in.read();
            if (b0 < 0) break;
            int b1 = in.read();
            if (b1 < 0) break;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                int hi = in.read(), lo = in.read();
                if (hi < 0 || lo < 0) break;
                len = ((hi & 0xFF) << 8) | (lo & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int x = in.read();
                    if (x < 0) throw new EOFException();
                    len = (len << 8) | (x & 0xFFL);
                }
            }
            if (len < 0 || len > 65536) throw new IOException("Frame too large: " + len);
            byte[] mask = null;
            if (masked) {
                mask = readExact(in, 4);
            }
            byte[] payload = readExact(in, (int) len);
            if (masked && mask != null) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }

            if (opcode == 0x8) { // close
                break;
            } else if (opcode == 0x9) { // ping -> pong
                sendFrame(0xA, payload);
            } else if (opcode == 0x1) { // text
                handleMessage(new String(payload, StandardCharsets.UTF_8));
            }
        }
        // A refused hello must use the same backoff as a failed network connection.
        if (running && !connected) throw new EOFException("Relay closed before ready");
        connected = false;
        closeSocketQuietly();
    }

    private void handleMessage(String json) throws IOException {
        try {
            JSONObject message = new JSONObject(json);
            String type = message.getString("type");
            if ("ready".equals(type) && !connected) {
                String token = message.getString("token");
                if (!validToken(token) || !message.getString("url").equals(origin + "/r/" + token)) {
                    throw new IOException("Relay ready origin mismatch");
                }
                synchronized (this) {
                    if (!running) return;
                    if (!token.equals(roomToken) && onTokenAssigned != null) onTokenAssigned.accept(token, secretHex);
                    roomToken = token;
                    lastPairRequestNs = 0;
                    connected = true;
                }
                backend.log("Cloud remote ready");
                ExecutorService pool = cmdPool;
                if (pool != null && !pool.isShutdown()) pool.execute(this::pushStatusAsync);
                else pushStatusAsync();
            } else if ("pair_code".equals(type) && isConnected()) {
                Pairing next = parsePairing(message.getString("code"), message.getString("url"),
                        message.getLong("expires_at_ms"), message.getLong("expires_in_s"), System.currentTimeMillis());
                if (next != null) pairing = next;
            } else if ("cmd".equals(type) && isConnected()) {
                ExecutorService pool = cmdPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> {
                        try { sendTextFrame(response(message).toString()); }
                        catch (JSONException | RuntimeException ignored) { }
                    });
                } else {
                    sendTextFrame(response(message).toString());
                }
            }
        } catch (JSONException | IllegalArgumentException ignored) {
            // Ignore malformed relay frames without losing the session.
        }
    }

    JSONObject response(JSONObject message) throws JSONException {
        JSONObject reply = new JSONObject();
        try {
            String action = message.getString("action");
            JSONObject params = message.optJSONObject("params");
            if (params == null) params = message.optJSONObject("data");
            if (params == null) params = message.optJSONObject("payload");
            if (params == null) params = message.optJSONObject("args");
            if (params == null) params = message.optJSONObject("body");
            if (params == null) params = message;
            String result = null;
            switch (action) {
                case "get_status": break;
                case "check_update": result = backend.checkUpdate(); break;
                case "install_update": result = backend.installUpdate(); break;
                case "toggle_dim": if (!already(params, "dimmed")) result = backend.toggleDim(); break;
                case "toggle_detection":
                    if (!already(params, "detect_on")) result = backend.toggleDetect("");
                    break;
                case "test_dim": result = backend.testDim(); break;
                case "flag_moment":
                    JSONObject report = new JSONObject(backend.flagMoment(
                            params.optString("kind", "auto"), params.optString("note", "")));
                    if (report.optBoolean("ok")) {
                        reply.put("ok", true).put("report", report)
                                .put("flag_id", report.getString("id")).put("kind", report.getString("kind"));
                    } else {
                        reply.put("ok", false).put("error", report.optString("error", "Flag unavailable"));
                    }
                    return reply.put("type", "res").put("id", message.optString("id", ""));
                case "get_diag": reply.put("diag", backend.diagText()); break;
                case "set_settings":
                    JSONObject settings = params.optJSONObject("settings");
                    result = backend.updateSettings(settingsParams(settings == null ? params : settings));
                    break;
                case "list_apps": result = backend.listInstalledApps(); break;
                case "set_auto_arm_apps": result = backend.setAutoArmApps(params.toString()); break;
                case "run_compat": result = backend.compatJson(true); break;
                case "get_compat": result = backend.compatJson(false); break;
                default: throw new JSONException("Unknown action");
            }
            if (result != null) reply = new JSONObject(result);
            if (!reply.has("ok")) reply.put("ok", true);
            if (reply.has("detect_on")) {
                JSONObject status = reply.put("lan_url", "");
                reply = new JSONObject().put("ok", true).put("status", status);
            } else {
                reply.put("status", new JSONObject(backend.statusJson("")));
            }
        } catch (RuntimeException | JSONException e) {
            reply = new JSONObject().put("ok", false).put("error", "Invalid remote command");
        }
        return reply.put("type", "res").put("id", message.optString("id", ""));
    }

    /** A phone names the state it wants with {@code on}, so a tap on a stale screen can't flip the TV the wrong way. */
    private boolean already(JSONObject params, String field) throws JSONException {
        return params.has("on")
                && params.getBoolean("on") == new JSONObject(backend.statusJson("")).optBoolean(field);
    }

    private static Map<String, String> settingsParams(JSONObject settings) {
        Map<String, String> params = new HashMap<>();
        if (settings.has("dim_percent")) params.put("dim_pct", settings.optString("dim_percent"));
        if (settings.has("quiet_level")) params.put("quiet_vol", settings.optString("quiet_level"));
        if (settings.has("volume_mode")) {
            String mode = settings.optString("volume_mode");
            params.put("audio_action", "picture".equals(mode) ? "none" : mode);
        }
        for (String key : new String[]{"dim_pct", "quiet_vol", "audio_action", "auto_arm_enabled", "dim_badge", "dim_logo", "snooze_halftime"}) {
            if (settings.has(key)) params.put(key, settings.optString(key));
        }
        return params;
    }

    private void sendTextFrame(String text) {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendFrame(int opcode, byte[] payload) {
        if (activeOut == null) return;
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        int len = payload.length;
        ByteArrayOutputStream frame = new ByteArrayOutputStream(len + 10);
        frame.write(0x80 | (opcode & 0x0F));
        if (len < 126) {
            frame.write(0x80 | len);
        } else if (len < 65536) {
            frame.write(0x80 | 126);
            frame.write((len >> 8) & 0xFF);
            frame.write(len & 0xFF);
        } else {
            return;
        }
        frame.write(mask, 0, 4);
        for (int i = 0; i < len; i++) frame.write(payload[i] ^ mask[i & 3]);
        synchronized (writeLock) {
            OutputStream out = activeOut;
            if (out == null) return;
            try {
                out.write(frame.toByteArray());
                out.flush();
            } catch (IOException e) {
                if (out == activeOut) {
                    connected = false;
                    closeSocketQuietly();
                }
            }
        }
    }

    private void closeSocketQuietly() {
        pairing = null;
        activeOut = null;
        SSLSocket s = activeSocket;
        activeSocket = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 4096) throw new IOException("Header line too long");
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] out = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(out, off, len - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
        return out;
    }
}
