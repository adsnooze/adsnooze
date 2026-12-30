package tv.adsnooze.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/** Host JVM with AOSP JSON, or ART with a disposable loopback PKCS12 fixture. */
public final class UpdaterTest {
    private static final String CONFIG = "  # export\n!private\nmodels=aeff_v21_i8.aeff\n"
            + "engine=apex-eff-v2.1\npolicy_kind=1\nmodel_version=1\n";
    private final Map<String, byte[]> content = new ConcurrentHashMap<>();
    private final UpdateIO io = new UpdateIO(() -> true);
    private final File root;
    private String base;
    private ModelFiles.Slot active = new ModelFiles.Slot("models_36_1", "0");
    private ModelFiles.Slot backup = new ModelFiles.Slot("", "0");
    private int commits;

    private UpdaterTest(File root) {
        this.root = root;
        content.put("detector.properties", bytes(CONFIG));
        content.put("aeff_v21_i8.aeff", bytes("first"));
        content.put("app.apk", bytes("abc"));
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(new File("build").toPath());
        File root = Files.createTempDirectory(new File("build").toPath(), "updater-").toFile();
        try {
            relayActions();
            new UpdaterTest(root).run();
            if (args.length == 2) verifyRelease(new File(args[0]), new File(args[1]));
        } finally {
            ModelFiles.deleteTree(root);
        }
        System.out.println("PASS relay actions, release metadata, signatures, version gates, HTTPS, integrity, staging and rollback");
    }

    private static void relayActions() throws Exception {
        LanRemoteServer.Backend backend = (LanRemoteServer.Backend) Proxy.newProxyInstance(
                UpdaterTest.class.getClassLoader(), new Class<?>[]{LanRemoteServer.Backend.class},
                (proxy, method, args) -> method.getName().equals("statusJson") ? "{\"update_state\":\"idle\"}"
                        : new JSONObject().put("called", method.getName()).toString());
        RelayRemoteClient client = new RelayRemoteClient(backend);
        for (String[] rpc : new String[][]{{"install_update", "installUpdate"}, {"check_update", "checkUpdate"}}) {
            JSONObject res = client.response(new JSONObject().put("action", rpc[0]).put("id", "rpc1"));
            check(res.getBoolean("ok") && "rpc1".equals(res.getString("id"))
                    && rpc[1].equals(res.getString("called"))
                    && "idle".equals(res.getJSONObject("status").getString("update_state")), rpc[0]);
        }
    }

    private void run() throws Exception {
        // A disposable key trusted by this JVM only. Keep the platform hostname verifier intact.
        String fixture = System.getProperty("updater.testStore");
        File store = fixture == null ? new File(root, "loopback.p12") : new File(fixture);
        char[] password = "loopback".toCharArray();
        if (fixture == null) {
            Process keytool = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/keytool").getPath(),
                    "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048", "-keystore",
                    store.getPath(), "-storetype", "PKCS12", "-storepass", "loopback", "-dname", "CN=localhost",
                    "-ext", "SAN=ip:127.0.0.1").inheritIO().start();
            check(keytool.waitFor() == 0, "test key");
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store.toPath())) { keys.load(in, password); }
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, password);
        TrustManagerFactory tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(keys);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        SSLSocketFactory original = HttpsURLConnection.getDefaultSSLSocketFactory();
        try (ServerSocket server = ssl.getServerSocketFactory().createServerSocket(0, 8,
                InetAddress.getByName("127.0.0.1"))) {
            base = "https://127.0.0.1:" + server.getLocalPort() + "/";
            HttpsURLConnection.setDefaultSSLSocketFactory(ssl.getSocketFactory());
            Thread thread = new Thread(() -> serve(server));
            thread.setDaemon(true);
            thread.start();
            manifests((PrivateKey) keys.getKey("test", password), keys.getCertificate("test").getPublicKey());
            transfers();
            staging();
            if (Boolean.getBoolean("updater.native")) nativeStaging();
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(original);
        }
    }

    // The JDK's com.sun.net.httpserver does not exist on Android.
    private void serve(ServerSocket server) {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(5000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.US_ASCII));
                String request = reader.readLine();
                if (request == null) continue;
                String name = request.split(" ")[1].substring(1);
                for (String line; (line = reader.readLine()) != null && !line.isEmpty(); ) {}
                OutputStream out = socket.getOutputStream();
                if (name.startsWith("redirect")) {
                    String target = name.equals("redirect") ? "/app.apk"
                            : name.equals("redirect-loop") ? "/redirect-loop" : "http://127.0.0.1/";
                    out.write(bytes("HTTP/1.1 302 Found\r\nLocation: " + target
                            + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"));
                } else {
                    byte[] data = content.get(name);
                    out.write(bytes("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                            + Integer.toHexString(data.length) + "\r\n"));
                    out.write(data);
                    out.write(bytes("\r\n0\r\n\r\n"));
                }
                out.flush();
            } catch (IOException closed) {
                // The client deliberately closes connections on invalid responses.
            }
        }
    }

    private JSONObject asset(String name) throws JSONException {
        byte[] data = content.get(name);
        return new JSONObject().put("url", base + name).put("size_bytes", data.length)
                .put("sha256", UpdateIO.hex(UpdateIO.sha256().digest(data)));
    }

    private JSONObject release(String version) throws JSONException {
        JSONObject apk = asset("app.apk").put("version_name", "2.0").put("version_code", 37)
                .put("min_sdk", 29).put("release_notes", "Line 1\nLine 2");
        JSONObject files = new JSONObject();
        for (String name : UpdateManifest.FILES) files.put(name, asset(name));
        return new JSONObject().put("apk", apk).put("models", new JSONObject().put("version", version)
                .put("min_app_version_code", 35).put("files", files));
    }

    private void manifests(PrivateKey key, PublicKey pub) throws Exception {
        JSONObject json = release("2.10");
        String body = json.toString();
        UpdateManifest manifest = UpdateManifest.parse(body);
        check(manifest.apk.available(36, 29) && !manifest.apk.available(37, 29)
                && !manifest.apk.available(38, 35) && !manifest.apk.available(-1, 35)
                && !manifest.apk.available(36, 28), "strict app version and SDK");
        check(manifest.models.available("2.9", 35) && !manifest.models.available("2.10.0", 35)
                && !manifest.models.available("3", 35) && !manifest.models.available("0", 34), "model versions");
        manifest.apk.verifySigner(bytes("cert"), bytes("cert"));
        rejects(() -> manifest.apk.verifySigner(bytes("cert"), bytes("ceru")));
        rejects(() -> manifest.apk.verifySigner(bytes(""), bytes("")));
        rejects(() -> manifest.verify(pub));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key);
        signer.update(manifest.signingBytes());
        json.put("signature", Base64.getEncoder().encodeToString(signer.sign()));
        UpdateManifest.parse(json.toString()).verify(pub);
        String signed = json.toString();
        PublicKey wrong = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();
        rejectsSignature(signed, wrong);
        rejectsSignature(signed.replace("Line 1", "Line 0"), pub);
        rejectsSignature(new JSONObject(signed).put("signature", "!!").toString(), pub);
        json.getJSONObject("models").put("version", "3");
        rejectsSignature(json.toString(), pub);
        UpdateManifest.Models patch = UpdateManifest.parse(release("2.1.1").toString()).models;
        check(patch.available("2.1.0", 49) && !patch.available("2.1.1", 49)
                && !patch.available("2.1.1.0", 49) && !patch.available("2.2", 49), "no repeated OTA");
        for (String bad : new String[]{"", "{", "{}", "null", "[]", body + "{}", body + "\0ignored",
                body.replace("2.10", "../2"), body.replace("https:", "http:"),
                body.replace("aeff_v21_i8.aeff", "unknown"), body.replace("version_code", "other"),
                body.replace("ba7816bf", "za7816bf"), body.replace("min_sdk\":29", "min_sdk\":0")}) {
            rejects(() -> UpdateManifest.parse(bad));
        }
        for (Object value : new Object[]{-1, 0, 1.5, "3", false, UpdateManifest.MAX_APK + 1, Long.MAX_VALUE}) {
            json.getJSONObject("apk").put("size_bytes", value);
            rejects(() -> UpdateManifest.parse(json.toString()));
        }
        for (String name : UpdateManifest.FILES) {
            JSONObject modified = release("2");
            JSONObject file = modified.getJSONObject("models").getJSONObject("files").getJSONObject(name);
            file.put("size_bytes", 1 + (name.endsWith(".aeff") ? UpdateManifest.MAX_MODEL : UpdateManifest.MAX_PROPERTIES));
            rejects(() -> UpdateManifest.parse(modified.toString()));
            file.put("size_bytes", 1).put("url", "http://host/" + name);
            rejects(() -> UpdateManifest.parse(modified.toString()));
        }
        check(UpdateManifest.endpoint("OFF").isEmpty() && UpdateManifest.endpoint("none").isEmpty()
                && base.equals(UpdateManifest.endpoint(base)), "endpoint configuration");
        for (String url : new String[]{"http://host/file", "https:/file", "https://user@host", "file:/tmp",
                "https://host:65536", "https://host/#fragment", "//host/a", "https://host/\n"}) {
            rejects(() -> UpdateManifest.https(url));
        }
    }

    private void transfers() throws Exception {
        UpdateManifest.Apk apk = UpdateManifest.parse(release("1").toString()).apk;
        check(apk.sha256.equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), "SHA-256");
        check("abc".equals(io.manifest(base + "redirect")), "relative HTTPS redirect");
        rejects(() -> io.manifest(base + "redirect-http"));
        rejects(() -> io.manifest(base + "redirect-loop"));
        content.put("oversize", new byte[UpdateManifest.MAX_JSON + 1]);
        rejects(() -> io.manifest(base + "oversize"));
        File file = new File(root, "test.apk");
        int[] progress = {0};
        io.download(apk, file, n -> progress[0] = n);
        check(progress[0] == 3 && Arrays.equals(Files.readAllBytes(file.toPath()), bytes("abc")), "APK bytes");
        check(file.delete(), "remove APK");
        for (String broken : new String[]{"abb", "ab", "abcd"}) {
            content.put("app.apk", bytes(broken));
            rejects(() -> io.download(apk, file, null));
            check(!file.exists(), "bad cache removed");
            rejects(() -> io.copy(new ByteArrayInputStream(bytes(broken)), new ByteArrayOutputStream(), apk, null));
        }
        content.put("app.apk", bytes("abc"));
        rejects(() -> new UpdateIO(() -> false).download(apk, file, null));
        check(!file.exists(), "cancelled before download");
        AtomicBoolean same = new AtomicBoolean(true);
        rejects(() -> new UpdateIO(() -> true, same::get).download(apk, file, n -> same.set(false)));
        check(!file.exists(), "source changed during download");
    }

    private boolean commit(ModelFiles.Slot next, ModelFiles.Slot previous) {
        check(next.complete(root), "cannot publish partial generation");
        active = next;
        backup = previous;
        commits++;
        return true;
    }

    private void stage(String version, ModelFiles.Loader loader) throws Exception {
        ModelFiles.update(root, UpdateManifest.parse(release(version).toString()).models,
                active, backup, io, loader, this::commit);
    }

    private void staging() throws Exception {
        File original = new File(root, active.name);
        check(original.mkdir(), "initial models");
        for (String name : UpdateManifest.FILES) Files.write(new File(original, name).toPath(), content.get(name));
        ModelFiles.Slot first = active;
        File abandoned = new File(root, "models_staging_1_100");
        check(abandoned.mkdir(), "abandoned update");
        for (String name : UpdateManifest.FILES) {
            UpdateManifest.Models models = UpdateManifest.parse(release("1").toString()).models;
            byte[] good = content.get(name), changed = good.clone();
            changed[0] ^= 1;
            content.put(name, changed);
            try {
                ModelFiles.update(root, models, active, backup, io, dir -> {}, this::commit);
                throw new AssertionError("Tampered asset accepted");
            } catch (UpdateIO.IntegrityException expected) { }
            content.put(name, good);
            check(active == first && commits == 0 && stages() == 0, "tamper " + name);
        }
        for (String bad : new String[]{"!models=x", "models= ", "models=../file", CONFIG + "library=../file",
                CONFIG + "policy=1.0,2.0", CONFIG + "engine=trio", CONFIG + "model_version=2",
                CONFIG + "policy_kind=999", CONFIG + "model_version=x"}) {
            content.put("detector.properties", bytes(bad));
            rejects(() -> stage("1", dir -> {}));
        }
        content.put("detector.properties", bytes(CONFIG));
        rejects(() -> stage("1", dir -> { throw new IOException("probe failed"); }));
        UpdateManifest.Models candidate = UpdateManifest.parse(release("1").toString()).models;
        rejects(() -> ModelFiles.update(root, candidate, active, backup, io, dir -> {}, (n, p) -> false));
        AtomicBoolean allowed = new AtomicBoolean(true);
        rejects(() -> ModelFiles.update(root, candidate, active, backup, new UpdateIO(allowed::get),
                dir -> allowed.set(false), this::commit));
        AtomicBoolean configured = new AtomicBoolean(true);
        rejects(() -> ModelFiles.update(root, candidate, active, backup, new UpdateIO(() -> true, configured::get),
                dir -> configured.set(false), this::commit));
        check(commits == 0 && stages() == 0 && active.complete(root), "failed staging leaves active intact");
        stage("1", dir -> {
            check(active == first && commits == 0, "candidate invisible until probe succeeds");
            String properties = new String(Files.readAllBytes(new File(dir, "detector.properties").toPath()),
                    StandardCharsets.ISO_8859_1);
            check(properties.equals(CONFIG.substring(CONFIG.indexOf("models="))), "comments removed");
        });
        check(commits == 1 && backup == first && active.version.equals("1"), "atomic generation and version");
        ModelFiles.Slot one = active;
        content.put("detector.properties", bytes(CONFIG.replace("model_version=1", "model_version=2")));
        stage("2", dir -> {});
        check(stages() == 2 && backup == one && backup.complete(root), "previous generation survives");
        ModelFiles.Slot two = active;
        content.put("detector.properties", bytes(CONFIG.replace("model_version=1", "model_version=3")));
        stage("3", dir -> {});
        check(stages() == 2 && !one.complete(root) && backup == two, "prune oldest only");
        ModelFiles.Slot three = active;
        ModelFiles.Slot recovered = ModelFiles.recover(root, active, backup, dir -> {
            if (dir.getName().equals(three.name)) throw new IllegalStateException("incompatible");
        }, this::commit);
        check(recovered == two && active == two && active.version.equals("2") && active.complete(root)
                && commits == 4, "cold-start rollback restores version and folder");
        File installed = new File(root, two.name);
        for (String name : UpdateManifest.FILES) {
            File file = new File(installed, name);
            byte[] data = Files.readAllBytes(file.toPath());
            data[data.length - 1] ^= 1;
            Files.write(file.toPath(), data);
            check(ModelFiles.recover(root, active, backup, dir -> {
                throw new AssertionError("corruption reached native loader");
            }, this::commit) == null, "post-install corruption " + name);
            data[data.length - 1] ^= 1;
            Files.write(file.toPath(), data);
        }
    }

    /** Optional ARM ART check with the real model files and packaged libaeff.so. */
    private void nativeStaging() throws Exception {
        for (String name : UpdateManifest.FILES)
            content.put(name, Files.readAllBytes(new File("adnet_models", name).toPath()));
        String version = ModelFiles.modelVersion(new ByteArrayInputStream(content.get("detector.properties")));
        stage(version, Models::probe);
        ModelFiles.Slot good = active;
        byte[] model = content.get("aeff_v21_i8.aeff");
        model[0] ^= 1; // Generate matching metadata for a broken export.
        try {
            stage(version, Models::probe);
            throw new AssertionError("Invalid Apex-Eff header accepted");
        } catch (IOException expected) {
            check(expected.getMessage().contains("native engine failed"), "expected native rejection");
        }
        check(active == good, "bad model replaced the active set");
        Models.probe(new File(root, active.name));
        System.out.println("PASS native Apex-Eff probe, corrupt hash-matched model rejected, active set intact");
    }

    private int stages() {
        return root.list((dir, name) -> name.startsWith("models_staging_")).length;
    }

    private static void verifyRelease(File manifest, File certificate) throws Exception {
        UpdateManifest release = UpdateManifest.parse(new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8));
        try (InputStream cert = Files.newInputStream(certificate.toPath())) {
            release.verify(CertificateFactory.getInstance("X.509").generateCertificate(cert).getPublicKey());
        }
        verifyAsset(release.apk, new File("adsnooze.apk"));
        for (String name : UpdateManifest.FILES) verifyAsset(release.models.files.get(name), new File("adnet_models", name));
        System.out.println("PASS generated manifest against signing certificate and all three release assets");
    }

    private static void verifyAsset(UpdateManifest.Asset asset, File file) throws Exception {
        try (InputStream in = Files.newInputStream(file.toPath())) {
            new UpdateIO(() -> true).copy(in, new java.io.OutputStream() {
                public void write(int b) {}
                public void write(byte[] b, int offset, int n) {}
            }, asset, null);
        }
    }

    private static void rejectsSignature(String body, PublicKey key) throws Exception {
        try {
            UpdateManifest.parse(body).verify(key);
        } catch (GeneralSecurityException expected) {
            return;
        }
        throw new AssertionError("Untrusted signature accepted");
    }

    private interface Attempt { void run() throws Exception; }

    private static void rejects(Attempt attempt) throws Exception {
        try {
            attempt.run();
        } catch (JSONException | IOException | GeneralSecurityException | IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Unexpected acceptance");
    }

    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}
