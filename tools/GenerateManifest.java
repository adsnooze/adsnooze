package tv.adsnooze.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;

/** Offline release helper. Uses only the JDK and never exports the private key. */
public final class GenerateManifest {
    private final StringBuilder payload = new StringBuilder("AdSnooze release v1\n");
    private final String base;

    private GenerateManifest(String base) {
        URI uri = URI.create(UpdateManifest.https(base));
        if (uri.getRawQuery() != null) throw new IllegalArgumentException("Expected release directory");
        this.base = base;
    }

    private String asset(File file, int limit) throws Exception {
        String url = UpdateManifest.https(base + "/" + file.getName());
        if (url.length() > 4096 || file.length() <= 0 || file.length() > limit)
            throw new IllegalArgumentException("Invalid asset: " + file);
        MessageDigest hash = UpdateIO.sha256();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[32768];
            for (int n; (n = in.read(buf)) != -1; ) hash.update(buf, 0, n);
        }
        String digest = UpdateIO.hex(hash.digest());
        payload.append(url).append('\n').append(digest).append('\n').append(file.length()).append('\n');
        return "\"url\":\"" + url + "\",\"sha256\":\"" + digest + "\",\"size_bytes\":" + file.length();
    }

    private String sign(String fingerprint, String path, String alias) throws Exception {
        char[] password = System.getenv("KS_PASS").toCharArray();
        KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
        try (InputStream in = new FileInputStream(path)) { keys.load(in, password); }
        byte[] cert = keys.getCertificate(alias).getEncoded();
        if (!fingerprint.equalsIgnoreCase(UpdateIO.hex(UpdateIO.sha256().digest(cert))))
            throw new IllegalArgumentException("Use the APK's single signing identity");
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign((PrivateKey) keys.getKey(alias, password));
        signer.update(payload.toString().getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(signer.sign());
    }

    private static String escape(String notes) {
        StringBuilder out = new StringBuilder();
        for (char c : notes.toCharArray()) {
            if (c < 32 || c == '"' || c == '\\') out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        GenerateManifest gen = new GenerateManifest(args[0]);
        String models = args[1], notes = args[3], name = args[4];
        int minApp = Integer.parseInt(args[2]), code = Integer.parseInt(args[5]), sdk = Integer.parseInt(args[6]);
        if (!UpdateManifest.Models.validVersion(models) || !name.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
                || minApp < 1 || minApp > code || sdk < 1 || notes.length() > 8192)
            throw new IllegalArgumentException("Invalid release metadata");
        try (InputStream properties = new FileInputStream("adnet_models/detector.properties")) {
            if (!models.equals(ModelFiles.modelVersion(properties)))
                throw new IllegalArgumentException("Model version differs from detector.properties");
        }
        gen.payload.append(name).append('\n').append(code).append('\n').append(sdk).append('\n');
        String apk = gen.asset(new File("adsnooze.apk"), UpdateManifest.MAX_APK);
        gen.payload.append(Base64.getEncoder().encodeToString(notes.getBytes(StandardCharsets.UTF_8))).append('\n')
                .append(models).append('\n').append(minApp).append('\n');
        StringBuilder files = new StringBuilder();
        for (String key : UpdateManifest.FILES) {
            gen.payload.append(key).append('\n');
            if (files.length() > 0) files.append(",\n");
            files.append("    \"").append(key).append("\":{").append(gen.asset(new File("adnet_models", key),
                    key.equals("detector.properties") ? UpdateManifest.MAX_PROPERTIES : UpdateManifest.MAX_MODEL))
                    .append('}');
        }
        String json = "{\n  \"apk\":{\"version_name\":\"" + name + "\",\"version_code\":" + code
                + ",\"min_sdk\":" + sdk + "," + apk + ",\"release_notes\":\"" + escape(notes) + "\"},\n"
                + "  \"models\":{\"version\":\"" + models + "\",\"min_app_version_code\":" + minApp
                + ",\"files\":{\n" + files + "\n  }},\n  \"signature\":\"" + gen.sign(args[7], args[8], args[9])
                + "\"\n}\n";
        byte[] encoded = json.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > UpdateManifest.MAX_JSON) throw new IllegalArgumentException("Manifest too large");
        System.out.write(encoded);
        if (System.out.checkError()) throw new java.io.IOException("Failed to write manifest");
    }
}
