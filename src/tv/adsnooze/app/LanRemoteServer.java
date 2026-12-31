package tv.adsnooze.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Local phone remote. The TV QR link is the only unauthenticated source of the session token. */
public final class LanRemoteServer {
    public static final int PORT = 8765;
    private static final int SOCKET_TIMEOUT_MS = 3_000;
    private static final int MAX_HEADER_BYTES = 8_192;
    private static final int MAX_BODY_BYTES = 4_096;
    private static final int MAX_WORKERS = 4;
    private static final int QUEUE_CAPACITY = 16;

    public interface Backend {
        String statusJson(String lanUrl);
        String diagJson();
        String diagText();
        String toggleDetect(String lanUrl);
        String toggleDim();
        String testDim();
        String flagMoment(String kind, String note);
        String checkUpdate();
        String installUpdate();
        String updateSettings(Map<String, String> params);
        String listInstalledApps();
        String setAutoArmApps(String json);
        /** Starts the compatibility check when {@code restart} is set, and always returns its progress. */
        String compatJson(boolean restart);
        void log(String message);
    }

    private final int port;
    private final Backend backend;
    private final Consumer<String> forwardFlag;
    private final byte[] tokenBytes;
    private final String tokenHex;
    private volatile boolean running;
    private volatile ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile ThreadPoolExecutor workers;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

    public LanRemoteServer(int port, Backend backend) {
        this(port, backend, report -> {});
    }

    LanRemoteServer(int port, Backend backend, Consumer<String> forwardFlag) {
        if (backend == null) throw new IllegalArgumentException("backend must not be null");
        this.port = port;
        this.backend = backend;
        this.forwardFlag = forwardFlag;
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : raw) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        this.tokenHex = sb.toString();
        this.tokenBytes = tokenHex.getBytes(StandardCharsets.US_ASCII);
    }

    public String sessionToken() {
        return tokenHex;
    }

    private static volatile String cachedLanIp;
    private static volatile long cachedLanIpNs;

    String pairingUrl() {
        long now = System.nanoTime();
        String ip = cachedLanIp;
        if (ip == null || now - cachedLanIpNs > 15_000_000_000L) {
            ip = findLanIpv4();
            cachedLanIp = ip;
            cachedLanIpNs = now;
        }
        return ip == null ? null : "http://" + ip + ":" + boundPort() + "/?token=" + tokenHex;
    }

    public int boundPort() {
        ServerSocket ss = serverSocket;
        return ss != null ? ss.getLocalPort() : port;
    }

    public boolean isRunning() {
        ServerSocket socket = serverSocket;
        return running && socket != null && !socket.isClosed();
    }

    public synchronized boolean start() {
        if (running) return true;
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port), 16);
        } catch (IOException e) {
            if (ss != null) try { ss.close(); } catch (IOException ignored) { }
            backend.log("LAN remote bind failed on port " + port + ": " + e.getMessage());
            return false;
        }
        serverSocket = ss;
        running = true;
        AtomicInteger tid = new AtomicInteger(1);
        workers = new ThreadPoolExecutor(
                MAX_WORKERS, MAX_WORKERS, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                r -> {
                    Thread t = new Thread(r, "lan-remote-" + tid.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
        workers.allowCoreThreadTimeOut(true);
        ServerSocket bound = ss;
        acceptThread = new Thread(() -> acceptLoop(bound), "lan-remote-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        String url = localUrl(ss.getLocalPort());
        backend.log("LAN remote started on " + (url != null ? url : "port " + ss.getLocalPort()));
        return true;
    }

    public synchronized void stop() {
        boolean wasRunning = running;
        running = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignored) { }
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        for (Socket client : clients) closeQuietly(client);
        clients.clear();
        if (wasRunning) backend.log("LAN remote stopped");
    }

    private void acceptLoop(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            Socket client;
            try {
                client = ss.accept();
            } catch (IOException e) {
                if (!running || ss.isClosed()) break;
                continue;
            }
            clients.add(client);
            ThreadPoolExecutor pool = workers;
            if (pool == null || !running || ss.isClosed()) {
                clients.remove(client);
                closeQuietly(client);
                break;
            }
            try {
                pool.execute(() -> handleClient(client));
            } catch (RejectedExecutionException e) {
                try {
                    client.setSoTimeout(500);
                    sendResponse(client.getOutputStream(), 503, "Service Unavailable",
                            "application/json; charset=utf-8", "{\"ok\":false,\"error\":\"busy\"}");
                } catch (IOException ignored) {
                } finally {
                    clients.remove(client);
                    closeQuietly(client);
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 2048);
            OutputStream out = s.getOutputStream();

            // Immediately reject TLS ClientHello (0x16) from HTTPS-First browsers (e.g. Brave)
            // so they fall back to HTTP in <5ms instead of blocking readLine() for 3 seconds.
            in.mark(1);
            int first = in.read();
            if (first < 0 || first == 0x16) return;
            in.reset();

            String requestLine = readLine(in, MAX_HEADER_BYTES);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendResponse(out, 400, "Bad Request", "application/json; charset=utf-8",
                        "{\"ok\":false,\"error\":\"bad request\"}");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawTarget = parts[1];
            String path = rawTarget;
            String query = "";
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                query = rawTarget.substring(qIdx + 1);
            }

            Map<String, String> headers = new HashMap<>();
            int headerBytes = requestLine.length();
            while (true) {
                String line = readLine(in, MAX_HEADER_BYTES - headerBytes);
                if (line == null || line.isEmpty()) break;
                headerBytes += line.length() + 2;
                if (headerBytes > MAX_HEADER_BYTES) {
                    sendResponse(out, 431, "Request Header Fields Too Large",
                            "application/json; charset=utf-8", "{\"ok\":false,\"error\":\"headers too large\"}");
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            int contentLength = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                try {
                    contentLength = Integer.parseInt(cl);
                } catch (NumberFormatException e) {
                    sendResponse(out, 400, "Bad Request", "application/json; charset=utf-8",
                            "{\"ok\":false,\"error\":\"invalid content-length\"}");
                    return;
                }
                if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                    sendResponse(out, 413, "Payload Too Large", "application/json; charset=utf-8",
                            "{\"ok\":false,\"error\":\"body too large\"}");
                    return;
                }
            }

            byte[] body = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(body, read, contentLength - read);
                if (n < 0) break;
                read += n;
            }
            String bodyStr = read > 0 ? new String(body, 0, read, StandardCharsets.UTF_8) : "";

            if (!running || read != contentLength) return;
            String hostHdr = headers.get("host");
            String lanUrl = (hostHdr != null && !hostHdr.isEmpty() && isSafeHostHeader(hostHdr))
                    ? "http://" + hostHdr
                    : localUrl(boundPort());
            if (lanUrl == null) lanUrl = "http://127.0.0.1:" + boundPort();

            route(method, path, query, headers, bodyStr, lanUrl, out);
        } catch (IOException | RuntimeException ignored) {
            // Client disconnected or sent an incomplete request.
        } finally {
            clients.remove(socket);
        }
    }

    private void route(String method, String path, String query, Map<String, String> headers,
                       String body, String lanUrl, OutputStream out) throws IOException {
        boolean get = "GET".equals(method);
        Map<String, String> params = get ? parseParams(query) : Collections.emptyMap();
        if (!isValidToken(headers.get("x-adsnooze-token")) && !isValidToken(params.get("token"))) {
            sendResponse(out, 403, "Forbidden", "application/json; charset=utf-8",
                    "{\"ok\":false,\"error\":\"Scan the QR code on your TV to connect\"}");
            return;
        }
        if (get) {
            if ("/".equals(path) || "/index.html".equals(path)) {
                sendResponse(out, 200, "OK", "text/html; charset=utf-8", buildHtmlPage(tokenHex));
                return;
            }
            if ("/api/apps".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.listInstalledApps());
                return;
            }
            if ("/api/compat".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.compatJson(false));
                return;
            }
            if ("/api/status".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.statusJson(lanUrl));
                return;
            }
            if ("/api/diag".equals(path)) {
                if ("text".equals(params.get("format"))) {
                    sendResponse(out, 200, "OK", "text/plain; charset=utf-8", backend.diagText());
                } else {
                    sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.diagJson());
                }
                return;
            }
            sendResponse(out, 404, "Not Found", "application/json; charset=utf-8",
                    "{\"ok\":false,\"error\":\"not found\"}");
            return;
        }

        if ("POST".equals(method)) {
            if ("/api/flag".equals(path)) {
                Map<String, String> flag = parseParams(body);
                String report = backend.flagMoment(flag.getOrDefault("kind", "auto"), flag.getOrDefault("note", ""));
                try {
                    sendResponse(out, 200, "OK", "application/json; charset=utf-8", report);
                } finally {
                    // Even a phone that disconnects immediately after tapping asked for review.
                    forwardFlag.accept(report);
                }
                return;
            }
            if ("/api/check-update".equals(path) || "/api/check_update".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.checkUpdate());
                return;
            }
            if ("/api/install-update".equals(path) || "/api/install_update".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.installUpdate());
                return;
            }
            if ("/api/auto-arm-apps".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.setAutoArmApps(body));
                return;
            }
            if ("/api/compat".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.compatJson(true));
                return;
            }
            if ("/api/toggle-detect".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.toggleDetect(lanUrl));
                return;
            }
            if ("/api/toggle-dim".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.toggleDim());
                return;
            }
            if ("/api/test-dim".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.testDim());
                return;
            }
            if ("/api/settings".equals(path)) {
                sendResponse(out, 200, "OK", "application/json; charset=utf-8", backend.updateSettings(parseParams(body)));
                return;
            }
            sendResponse(out, 404, "Not Found", "application/json; charset=utf-8",
                    "{\"ok\":false,\"error\":\"not found\"}");
            return;
        }

        sendResponse(out, 405, "Method Not Allowed", "application/json; charset=utf-8",
                "{\"ok\":false,\"error\":\"method not allowed\"}");
    }

    private boolean isValidToken(String supplied) {
        if (supplied == null) return false;
        byte[] other = supplied.getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(tokenBytes, other);
    }

    private static boolean isSafeHostHeader(String host) {
        if (host.length() > 64) return false;
        String bare = host;
        int colon = bare.lastIndexOf(':');
        if (colon > 0 && bare.indexOf(']') < colon) bare = bare.substring(0, colon);
        if ("localhost".equalsIgnoreCase(bare)) return true;
        // Restrict to numeric IPv4/IPv6 literals to block DNS-rebinding Host headers.
        for (int i = 0; i < bare.length(); i++) {
            char c = bare.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || c == '.' || c == ':' || c == '[' || c == ']'
                    || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return !bare.isEmpty();
    }

    private static String readLine(InputStream in, int maxBytes) throws IOException {
        if (maxBytes <= 0) return null;
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        int count = 0;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') {
                if (++count > maxBytes) throw new IOException("line too long");
                buf.write(b);
            }
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void sendResponse(OutputStream out, int code, String reason,
                                     String contentType, String body) throws IOException {
        byte[] payload = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Referrer-Policy: no-referrer\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "X-Frame-Options: DENY\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.flush();
    }

    /** Parses flat JSON objects or URL-encoded form parameters without external dependencies. */
    static Map<String, String> parseParams(String body) {
        if (body == null) return Collections.emptyMap();
        String s = body.trim();
        if (s.isEmpty()) return Collections.emptyMap();
        Map<String, String> out = new HashMap<>();
        if (s.startsWith("{") && s.endsWith("}")) {
            String inner = s.substring(1, s.length() - 1).trim();
            int i = 0, n = inner.length();
            while (i < n) {
                while (i < n && (inner.charAt(i) == ' ' || inner.charAt(i) == ',' || inner.charAt(i) == '\n'
                        || inner.charAt(i) == '\r' || inner.charAt(i) == '\t')) i++;
                if (i >= n) break;
                if (inner.charAt(i) != '"') break;
                int[] next = new int[1];
                String key = readJsonString(inner, i, next);
                i = next[0];
                while (i < n && Character.isWhitespace(inner.charAt(i))) i++;
                if (i >= n || inner.charAt(i) != ':') break;
                i++;
                while (i < n && Character.isWhitespace(inner.charAt(i))) i++;
                if (i >= n) break;
                String val;
                if (inner.charAt(i) == '"') {
                    val = readJsonString(inner, i, next);
                    i = next[0];
                } else {
                    int start = i;
                    while (i < n && inner.charAt(i) != ',' && !Character.isWhitespace(inner.charAt(i))) i++;
                    val = inner.substring(start, i);
                }
                if (key != null && !key.isEmpty()) out.put(key, val);
            }
            return out;
        }
        for (String pair : s.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8").trim();
                String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim();
                if (!k.isEmpty()) out.put(k, v);
            } catch (Exception ignored) { }
        }
        return out;
    }

    private static String readJsonString(String s, int startQuote, int[] nextPos) {
        StringBuilder sb = new StringBuilder();
        int i = startQuote + 1, n = s.length();
        while (i < n) {
            char c = s.charAt(i++);
            if (c == '\\' && i < n) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': case '\\': case '/': sb.append(esc); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    default: sb.append(esc); break;
                }
            } else if (c == '"') {
                nextPos[0] = i;
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        nextPos[0] = n;
        return sb.toString();
    }

    public static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Finds the device's best local IPv4 address (preferring Wi-Fi/Ethernet site-local addresses). */
    public static String findLanIpv4() {
        String preferred = null;
        String siteLocal = null;
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                try {
                    if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                } catch (SocketException ignored) {
                    continue;
                }
                String name = nif.getName() != null ? nif.getName().toLowerCase(Locale.US) : "";
                if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("rmnet")
                        || name.startsWith("ccmni") || name.startsWith("p2p") || name.startsWith("dummy")) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null) continue;
                    if (addr.isSiteLocalAddress()) {
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                            preferred = ip;
                        } else if (siteLocal == null) {
                            siteLocal = ip;
                        }
                    } else if (fallback == null) {
                        fallback = ip;
                    }
                }
            }
        } catch (SocketException | RuntimeException ignored) {
        }
        if (preferred != null) return preferred;
        if (siteLocal != null) return siteLocal;
        return fallback;
    }

    public static String localUrl(int port) {
        String ip = findLanIpv4();
        return ip != null ? "http://" + ip + ":" + port : null;
    }

    private static void closeQuietly(Socket s) {
        try { s.close(); } catch (IOException ignored) { }
    }

    /** The whole page is self-contained, because this server is what's left when the internet is down. */
    private static String buildHtmlPage(String token) {
        return "<!doctype html><html lang='en'><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1,viewport-fit=cover'><meta name='theme-color' content='#101216'>"
                + "<title>AdSnooze Remote</title><link rel='icon' href='data:,'><style>"
                + ":root{--bg:#101216;--card:#191c22;--raise:#242932;--line:rgba(255,255,255,.07);--text:#f3f4f6;--sub:#9ca3af;--on:#34d399;--warn:#fbbf24;color-scheme:dark}"
                + "*{box-sizing:border-box;margin:0;-webkit-tap-highlight-color:transparent}"
                + "html,body{height:100%;overflow:hidden;overscroll-behavior:none}"
                + "body{position:fixed;inset:0 0 auto;height:100dvh;display:flex;flex-direction:column;background:var(--bg);color:var(--text);font:400 16px/1.4 -apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;padding:env(safe-area-inset-top) env(safe-area-inset-right) 0 env(safe-area-inset-left);--row:clamp(44px,6.6dvh,60px);--gap:clamp(6px,1.2dvh,12px)}"
                + "button,input{font:inherit;color:inherit;border:0;background:none;padding:0}button{cursor:pointer;touch-action:manipulation;-webkit-user-select:none;user-select:none}"
                + "header,main{width:100%;max-width:500px;margin:0 auto}header{flex:none;display:flex;justify-content:space-between;align-items:center;height:46px;padding:0 18px}h1{font-size:22px;line-height:1.1;letter-spacing:-.025em}"
                + "main{flex:1;min-height:0;display:flex;flex-direction:column}"
                + "#link{font-size:12.5px;font-weight:600;padding:5px 11px;border-radius:99px;background:var(--card);color:var(--warn)}.live #link{color:var(--on)}"
                + "section{display:none;flex:1;min-height:0;flex-direction:column;gap:var(--gap);padding:2px 14px var(--gap);overflow:hidden auto}section.open{display:flex}section>*{flex:none}"
                + "h2{font-size:12.5px;font-weight:600;color:var(--sub)}.card{background:var(--card);border-radius:18px;padding:2px 14px}"
                + ".row{display:flex;align-items:center;gap:10px;min-height:var(--row);padding:4px 0}.row+.row,.row+.two,.s+.row{border-top:1px solid var(--line)}"
                + ".two{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));column-gap:25px}.two .row+.row{border:0;position:relative}.two .row+.row::before{content:'';position:absolute;left:-13px;top:10px;bottom:10px;border-left:1px solid var(--line)}"
                + ".grow{flex:1;min-width:0}.t{font-size:15px;font-weight:600;line-height:1.25;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.s{font-size:12.5px;color:var(--sub);line-height:1.3}.row .s{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.row>.t{flex:none}.row>.grow.t{flex:1}"
                + "#now{padding:8px 14px;border-radius:16px}#now.on{background:rgba(52,211,153,.13)}#now.warn{background:rgba(251,191,36,.13)}#now.warn .t{color:var(--warn)}"
                + ".btn{display:block;width:100%;min-height:44px;border-radius:14px;background:var(--raise);font-weight:600}.btn:active{transform:scale(.97)}.main{background:var(--text);color:#101216}"
                + "#dim{flex:1 1 0;min-height:68px;max-height:320px;border-radius:22px;font-size:21px;background:linear-gradient(180deg,#2a303b,#1e222a)}#dim.dim{background:linear-gradient(180deg,#153d31,#122a24)}"
                + "#flag{align-self:center;min-height:44px;padding:0 20px;border-radius:99px;color:#bae6fd;border:1px solid var(--line);transition:background .2s}#flag svg{vertical-align:-3px;margin-right:8px}#flag:disabled{color:var(--sub)}#flag.done{color:var(--on);background:#153d31}"
                + ".sw{flex:none;position:relative;width:48px;height:29px;border-radius:99px;background:#3a404b;transition:background .2s}.sw::before{content:'';position:absolute;inset:-9px}"
                + ".sw::after{content:'';position:absolute;top:3px;left:3px;width:23px;height:23px;border-radius:50%;background:#fff;transition:transform .2s}"
                + ".sw[aria-checked=true]{background:var(--on)}.sw[aria-checked=true]::after{transform:translateX(19px)}"
                + "input[type=range]{flex:1;min-width:0;height:40px;accent-color:var(--on);touch-action:none}#darkV{width:42px;text-align:right;font-size:15px;font-weight:600}"
                + ".seg{flex:1;max-width:260px;margin-left:auto;display:grid;grid-template-columns:repeat(3,1fr);background:var(--bg);border-radius:12px;padding:3px}"
                + ".seg button{height:34px;border-radius:9px;font-size:14px;font-weight:600;color:var(--sub)}.seg button[aria-checked=true]{background:#3a404b;color:var(--text)}#modeS{padding-bottom:8px}"
                + ".step{display:flex;align-items:center}.step button{width:44px;height:36px;border-radius:12px;background:var(--raise);font-size:22px;line-height:1}.step output{min-width:36px;text-align:center;font-weight:600}.step.off{opacity:.32;pointer-events:none}"
                + ".find{display:flex;gap:8px;align-items:center}#find{flex:1;min-width:0;height:42px;border-radius:14px;background:var(--card);padding:0 14px}.chip{height:42px;padding:0 13px;border-radius:14px;background:var(--card);font-size:14px;font-weight:600;color:var(--sub);white-space:nowrap}"
                + "#only[aria-pressed=true]{background:var(--on);color:#062b1e}.chip[aria-expanded=true]{background:var(--raise);color:var(--text)}"
                + "#list{flex:1;min-height:120px;overflow:hidden auto;overscroll-behavior:contain;-webkit-overflow-scrolling:touch;background:var(--card);border-radius:18px;padding:0 14px 6px}#list h2{position:sticky;top:0;z-index:1;background:var(--card);padding:10px 0 6px}"
                + ".copy{display:grid;gap:7px;padding:10px 14px}.fine{font-size:12px;color:var(--sub);text-align:center}.bar{display:flex;justify-content:space-between;align-items:center}.bar .chip{height:36px;border-radius:99px}"
                + ".grid{display:grid;grid-template-columns:1fr 1fr;gap:8px}.check{background:var(--card);border-radius:14px;padding:9px 11px;min-width:0}.check .t{font-size:13.5px}.check .s{font-size:12px;margin-top:2px}"
                + ".PASS{color:var(--on)}.WARN,.FAIL,.fix{color:var(--warn)}.reading .check .s{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.reading .fine{display:none}"
                + "pre{flex:1;min-height:90px;font:12px/1.55 ui-monospace,Menlo,monospace;color:#cbd5e1;background:#0b0c0f;border-radius:14px;padding:11px;white-space:pre-wrap;overflow-wrap:anywhere;overflow:auto;overscroll-behavior:contain;-webkit-overflow-scrolling:touch}"
                + "nav{flex:none;display:flex;justify-content:center;padding:5px 12px calc(5px + env(safe-area-inset-bottom));border-top:1px solid var(--line)}"
                + "nav button{flex:1;max-width:158px;height:42px;font-size:14px;font-weight:600;color:var(--sub);border-radius:14px}nav button[aria-selected=true]{color:var(--text);background:var(--card)}"
                + "#toast{position:fixed;left:50%;bottom:calc(64px + env(safe-area-inset-bottom));transform:translateX(-50%);width:max-content;max-width:calc(100vw - 40px);padding:10px 18px;border-radius:99px;background:#343a46;font-size:14.5px;font-weight:600;opacity:0;pointer-events:none;transition:opacity .2s}#toast.show{opacity:1}"
                + "body:not(.live) .needs{opacity:.38;pointer-events:none}"
                + "@media (max-height:599px){#modeS{display:none}}@media (max-height:679px){.fixes .d{display:none}}"
                + "@media (max-height:480px) and (orientation:landscape){body{--row:40px;--gap:6px}header,main{max-width:900px}header{height:36px}#dim{min-height:44px}#remote.open{display:grid;grid-template:auto 1fr auto auto/1fr 1fr;column-gap:12px}#now,#dim,#flag,#test{grid-column:1}#auto{grid-area:1/2}#more{grid-area:2/2/5/2;align-self:start}}"
                + "</style></head><body>"
                + "<header><h1 id='title'>Remote</h1><div id='link'>Connecting</div></header><main>"
                + "<section id='remote' class='open'>"
                + "<div class='card' id='now'><div class='t'>Finding your TV…</div><div class='s'></div></div>"
                + "<button class='btn needs' id='dim'>Dim Screen</button>"
                + "<button class='chip needs' id='flag' aria-live='polite' disabled><svg width='16' height='16' viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2' stroke-linejoin='round' aria-hidden='true'><path d='M5 22V4q3-3 8-1t7 0v11q-3 2-7 0t-8 1'/></svg><span>Flag moment</span></button>"
                + "<div class='card needs' id='auto'>"
                + "<div class='row'><div class='grow'><div class='t'>Enable AdSnooze</div><div class='s'>Dims commercials automatically</div></div><button class='sw' id='det' role='switch' aria-label='Enable AdSnooze'></button></div>"
                + "<div class='two'><div class='row'><div class='grow'><div class='t'>Auto-Start</div><div class='s' id='armS'></div></div><button class='sw arm' role='switch' aria-label='Auto-Start'></button></div>"
                + "<div class='row'><div class='grow'><div class='t'>Timer</div><div class='s'>In the corner</div></div><button class='sw' id='badge' role='switch' aria-label='Corner Timer'></button></div></div>"
                + "<div class='two'><div class='row'><div class='grow'><div class='t'>Halftime</div><div class='s'>Dim studio</div></div><button class='sw' id='ht' role='switch' aria-label='Snooze Halftime'></button></div>"
                + "<div class='row'><div class='grow'><div class='t'>Logo</div><div class='s'>Bounce on dim</div></div><button class='sw' id='logo' role='switch' aria-label='Bouncing Logo'></button></div></div></div>"
                + "<div class='card needs' id='more'>"
                + "<div class='row'><label class='t' for='dark'>Darkness</label><input type='range' id='dark' min='0' max='100'><span id='darkV'></span></div>"
                + "<div class='row'><div class='t'>Break Audio</div><div class='seg' id='mode' role='radiogroup' aria-label='Break Audio'><button role='radio' data-v='auto'>Auto</button><button role='radio' data-v='duck'>Duck</button><button role='radio' data-v='none'>Picture</button></div></div>"
                + "<div class='s' id='modeS'></div>"
                + "<div class='row'><div class='grow'><div class='t'>Quiet Volume</div><div class='s' id='quietS'></div></div><div class='step' id='quiet'><button data-d='-1' aria-label='Quieter'>−</button><output></output><button data-d='1' aria-label='Louder'>+</button></div></div></div>"
                + "<button class='btn needs' id='test'>Test 2-Second Dim</button></section>"
                + "<section id='apps'><div class='card needs'><div class='row'><div class='grow'><div class='t'>Auto-Start</div><div class='s'>On in checked apps, off 60s after you leave</div></div><button class='sw arm' role='switch' aria-label='Auto-Start'></button></div></div>"
                + "<div class='find needs'><input id='find' type='search' placeholder='Filter apps…' aria-label='Filter apps' autocomplete='off'><button class='chip' id='only' aria-pressed='false'>0 selected</button></div><div id='list' class='needs'></div></section>"
                + "<section id='support'><div class='card copy needs'><button class='btn main' id='copy'>Copy Support Code</button><div class='fine'>Includes recent TV activity. Send it only to support.</div></div>"
                + "<div class='bar needs'><h2>Compatibility</h2><button class='chip' id='recheck'>Check Again</button></div><div class='grid needs' id='checks'></div>"
                + "<div class='bar needs'><button class='chip' id='viewLog' aria-controls='log' aria-expanded='false'>View Log</button></div><pre id='log' tabindex='0' aria-label='Activity log' hidden></pre></section></main>"
                + "<nav role='tablist'><button role='tab' data-t='remote' aria-selected='true'>Remote</button><button role='tab' data-t='apps'>Apps</button><button role='tab' data-t='support'>Support</button></nav>"
                + "<div id='toast' role='status'></div>"
                + "<script>"
                + "const TOKEN='" + token + "';"
                + "const el=(id)=>document.getElementById(id);"
                + "const make=(tag,cls,value)=>{const e=document.createElement(tag);e.className=cls;if(value)e.textContent=value;return e;};"
                + "let s={},tab='remote',busy=0,queued=false,polling=false,apps=null,picks=new Set(),patch={},timer=0,note=0,report='';"
                + "async function api(path,body){const r=await fetch('/api/'+path,{method:body?'POST':'GET',cache:'no-store',headers:{'X-AdSnooze-Token':TOKEN,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined});if(!r.ok)throw Error(r.status);return r.json();}"
                + "function toast(m){el('toast').textContent=m;el('toast').className='show';clearTimeout(note);note=setTimeout(()=>{el('toast').className='';},1800);}"
                + "const flag=el('flag');let flagging=false;"
                + "async function poll(){if(document.hidden||busy||queued||polling)return;polling=true;try{const next=await api('status');if(busy||queued)return;s=next;document.body.classList.add('live');el('link').textContent='● Local';render();}catch(e){document.body.classList.remove('live');flag.disabled=true;el('link').textContent='TV offline';}finally{polling=false;}}"
                + "async function act(path,body,saved){busy++;try{const r=await api(path,body||{});if(r.ok===false)toast(/asleep/.test(r.error)&&!/dimmed/.test(r.error)?'Your TV is asleep':/dimmed/.test(r.error)?'The screen is already dimmed':'That didn’t save. Try again.');else if(saved)toast(saved);return r;}catch(e){toast('Your TV didn’t answer');return{ok:false};}finally{busy--;poll();}}"
                + "function set(key,value,wait){s[key]=patch[key]=value;render();queued=true;clearTimeout(timer);timer=setTimeout(()=>{const body=patch;patch={};queued=false;act('settings',body,'Saved ✓');},wait||0);}"
                + "const flip=(e,on)=>e.setAttribute('aria-checked',String(!!on));"
                + "function render(){"
                + "const app=s.foreground_label||'',now=s.awake===false?['','Your TV is asleep','Wake it to use the remote']:s.capture_blocked?['warn','Dolby Passthrough','Set TV sound output to Stereo/PCM. Some apps also block listening.']:s.dimmed?['on','Screen Dimmed','Playback continues underneath']:s.detection_on&&!s.capture_running?['warn','Check your TV','Choose Allow there to finish']:s.detection_on?['on',app?'Watching '+app:'AdSnooze On',s.audio_live?'Listening for commercials':'Waiting for sound']:['','AdSnooze Off','Turn it on when your game starts'];"
                + "el('now').className='card '+now[0];el('now').querySelector('.t').textContent=now[1];el('now').querySelector('.s').textContent=now[2];"
                + "el('dim').textContent=s.dimmed?'Restore Screen':'Dim Screen';el('dim').classList.toggle('dim',!!s.dimmed);"
                + "if(!flagging){flag.disabled=!document.body.classList.contains('live')||!s.detection_on||!s.capture_running||s.capture_blocked||s.awake===false;flag.lastChild.textContent=s.dimmed?'Flag false dim':'Flag missed ad';}"
                + "flip(el('det'),s.detection_on);for(const e of document.querySelectorAll('.arm'))flip(e,s.auto_arm_enabled);el('armS').textContent=!s.auto_arm_count?'Choose apps':(s.auto_arm_enabled?'In ':'Paused, ')+s.auto_arm_count+(s.auto_arm_count===1?' app':' apps');flip(el('badge'),s.dim_badge);flip(el('ht'),!!s.snooze_halftime);flip(el('logo'),!!s.dim_logo);"
                + "el('dark').value=s.dim_pct;el('darkV').textContent=s.dim_pct?s.dim_pct+'%':'Off';"
                + "const mode=s.audio_action==='duck'||s.audio_action==='none'?s.audio_action:'auto';for(const b of el('mode').children)flip(b,b.dataset.v===mode);"
                + "el('quiet').className='step'+(mode==='auto'?'':' off');el('quiet').querySelector('output').textContent=s.quiet_vol;"
                + "el('quietS').textContent=mode==='auto'?'TV volume during a break':mode==='duck'?'Not used with Duck':'Not used with Picture';el('modeS').textContent=mode==='auto'?'Turns the TV volume down, then brings it back.':mode==='duck'?'Apps play softer. Best with soundbars.':'Darkens the picture and leaves the sound alone.';"
                + "if(apps){if(!busy)picks=new Set(s.auto_arm_apps||[]);el('only').textContent=picks.size+' selected';const q=el('find').value.trim().toLowerCase(),only=el('only').getAttribute('aria-pressed')==='true';for(const g of el('list').querySelectorAll('.group')){let n=0;for(const r of g.children){const on=picks.has(r.dataset.pkg),hit=r.dataset.find.includes(q)&&(!only||on);flip(r.lastChild,on);r.style.display=hit?'':'none';if(hit)n++;}g.previousSibling.style.display=n?'':'none';}}"
                + "}"
                + "async function loadApps(){try{const r=await api('apps');if(!r.apps)throw 0;apps=r.apps;el('list').replaceChildren();"
                + "for(const sports of[true,false]){const group=apps.filter((a)=>a.streaming===sports);if(!group.length)continue;const card=make('div','group');"
                + "for(const a of group){const row=make('label','row'),sw=make('button','sw');row.dataset.pkg=a.package;row.dataset.find=a.label.toLowerCase();sw.setAttribute('role','switch');sw.setAttribute('aria-label',a.label);"
                + "sw.onclick=()=>{if(!picks.delete(a.package))picks.add(a.package);s.auto_arm_apps=[...picks];render();act('auto-arm-apps',{auto_arm_apps:[...picks]},'Saved ✓');};"
                + "row.append(make('div','grow t',a.label),sw);card.append(row);}"
                + "el('list').append(make('h2','',sports?'Sports & Streaming':'All other apps'),card);}render();}catch(e){el('list').replaceChildren(make('h2','','Couldn’t read the apps on your TV.'));}}"
                + "async function check(){try{let r=await api('compat',{});for(;;){el('checks').replaceChildren(...r.compat.checks.map((c)=>{const card=make('div','check'),line=make('div',c.fix?'s fixes':'s');line.append(make('b',c.state,{PASS:'✓ Good',RUN:'…',WARN:'Check',FAIL:'Fix'}[c.state]),make('span','d',' '+c.detail),make('span','fix',c.fix?' '+c.fix:''));card.append(make('div','t',c.title),line);return card;}));if(!r.compat.running||tab!=='support')break;await new Promise((ok)=>setTimeout(ok,900));r=await api('compat');}}catch(e){toast('Your TV didn’t answer');}}"
                + "async function loadReport(){try{report=(await api('diag')).text||'';el('log').textContent=report;}catch(e){el('log').textContent='Your TV didn’t answer.';}}"
                + "function view(show){el('log').hidden=!show;el('viewLog').textContent=show?'Hide Log':'View Log';el('viewLog').setAttribute('aria-expanded',String(show));el('support').classList.toggle('reading',show);}"
                + "async function copy(){if(!report)await loadReport();const t=make('textarea','');t.value=report;t.readOnly=true;t.style.cssText='position:fixed;opacity:0';document.body.append(t);t.select();const ok=report&&document.execCommand('copy');t.remove();if(!ok)view(true);toast(ok?'Copied ✓':'Press and hold the text below to copy');}"
                + "el('dim').onclick=()=>act('toggle-dim');el('det').onclick=()=>act('toggle-detect');el('test').onclick=()=>act('test-dim',{},'Look at your TV…');"
                + "flag.onclick=async()=>{flagging=flag.disabled=true;flag.lastChild.textContent='Flagging…';const r=await act('flag',{kind:'auto'});"
                + "if(r.ok){flag.classList.add('done');flag.lastChild.textContent='Flagged on TV';}setTimeout(()=>{flag.classList.remove('done');flagging=false;render();},r.ok?3000:0);};"
                + "for(const e of document.querySelectorAll('.arm'))e.onclick=()=>{if(!s.auto_arm_enabled&&!s.auto_arm_count)toast('Choose an app first');else set('auto_arm_enabled',!s.auto_arm_enabled);};el('badge').onclick=()=>set('dim_badge',!s.dim_badge);el('ht').onclick=()=>set('snooze_halftime',!s.snooze_halftime);el('logo').onclick=()=>set('dim_logo',!s.dim_logo);"
                + "el('dark').oninput=()=>set('dim_pct',Number(el('dark').value),260);"
                + "for(const b of el('mode').children)b.onclick=()=>set('audio_action',b.dataset.v);"
                + "for(const b of el('quiet').querySelectorAll('button'))b.onclick=()=>set('quiet_vol',Math.max(0,Math.min(s.max_vol,s.quiet_vol+Number(b.dataset.d))),380);"
                + "el('find').oninput=render;el('only').onclick=()=>{el('only').setAttribute('aria-pressed',String(el('only').getAttribute('aria-pressed')!=='true'));render();};el('viewLog').onclick=()=>view(el('log').hidden);el('copy').onclick=copy;el('recheck').onclick=()=>check();"
                + "for(const b of document.querySelectorAll('nav button'))b.onclick=()=>{tab=b.dataset.t;for(const o of document.querySelectorAll('nav button')){o.setAttribute('aria-selected',String(o===b));el(o.dataset.t).classList.toggle('open',o===b);}el('title').textContent=b.textContent;if(tab==='apps')loadApps();if(tab==='support'){loadReport();check();}};"
                + "poll();setInterval(poll,1500);"
                + "</script></body></html>";
    }
}
