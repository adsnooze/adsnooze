package tv.adsnooze.app;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** One release. Only authenticated metadata may be used for downloads. */
final class UpdateManifest {
    static final int MAX_JSON = 64 * 1024;
    static final int MAX_APK = 64 * 1024 * 1024;
    static final int MAX_MODEL = 32 * 1024 * 1024;
    static final int MAX_PROPERTIES = 64 * 1024;
    static final String[] FILES = {"detector.properties", "aeff_v21_i8.aeff"};

    static class Asset {
        final String url, sha256;
        final int size;

        Asset(JSONObject data, int limit) throws JSONException {
            url = https(string(data, "url", 4096));
            sha256 = string(data, "sha256", 64);
            if (!sha256.matches("[a-fA-F0-9]{64}")) throw new JSONException("Invalid SHA-256");
            size = positive(data, "size_bytes", limit);
        }

        void appendTo(StringBuilder out) {
            out.append(url).append('\n').append(sha256).append('\n').append(size).append('\n');
        }
    }

    static final class Apk extends Asset {
        final String name, notes;
        final int code, minSdk;

        Apk(JSONObject data) throws JSONException {
            super(data, MAX_APK);
            name = string(data, "version_name", 64);
            if (!name.matches("[A-Za-z0-9][A-Za-z0-9._+-]*")) throw new JSONException("Invalid version name");
            code = positive(data, "version_code", Integer.MAX_VALUE);
            minSdk = positive(data, "min_sdk", Integer.MAX_VALUE);
            notes = string(data, "release_notes", 8192);
        }

        void verifySigner(byte[] current, byte[] archive) throws GeneralSecurityException {
            MessageDigest digest = UpdateIO.sha256();
            if (current.length == 0 || archive.length == 0
                    || !MessageDigest.isEqual(digest.digest(current), digest.digest(archive)))
                throw new GeneralSecurityException("APK signer mismatch");
        }

        boolean available(long current, int sdk) {
            return current > 0 && code > current && sdk >= minSdk;
        }
    }

    static final class Models {
        final String version;
        final int minApp;
        final Map<String, Asset> files;

        Models(JSONObject data) throws JSONException {
            version = string(data, "version", 40);
            if (!validVersion(version)) throw new JSONException("Invalid model version");
            minApp = positive(data, "min_app_version_code", Integer.MAX_VALUE);
            JSONObject entries = data.getJSONObject("files");
            if (entries.length() != FILES.length) throw new JSONException("Expected " + FILES.length + " model files");
            Map<String, Asset> assets = new LinkedHashMap<>();
            for (String key : FILES) {
                assets.put(key, new Asset(entries.getJSONObject(key),
                        key.equals("detector.properties") ? MAX_PROPERTIES : MAX_MODEL));
            }
            files = Collections.unmodifiableMap(assets);
        }

        boolean available(String installed, long app) {
            return app >= minApp && newer(version, installed);
        }

        static boolean newer(String candidate, String installed) {
            if (!validVersion(candidate) || !validVersion(installed)) return false;
            String[] a = candidate.split("\\."), b = installed.split("\\.");
            for (int i = 0; i < Math.max(a.length, b.length); i++) {
                int next = i < a.length ? Integer.parseInt(a[i]) : 0;
                int current = i < b.length ? Integer.parseInt(b[i]) : 0;
                if (next != current) return next > current;
            }
            return false;
        }

        static boolean validVersion(String v) {
            return v.matches("[0-9]{1,9}(\\.[0-9]{1,9}){0,3}");
        }
    }

    final Apk apk;
    final Models models;
    private final String signature;

    private UpdateManifest(JSONObject root) throws JSONException {
        apk = new Apk(root.getJSONObject("apk"));
        models = new Models(root.getJSONObject("models"));
        signature = root.has("signature") ? string(root, "signature", 2048) : "";
    }

    static UpdateManifest parse(String json) throws JSONException {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > MAX_JSON || json.indexOf('\0') >= 0)
            throw new JSONException("Invalid manifest size or encoding");
        JSONTokener tokener = new JSONTokener(json);
        JSONObject root = new JSONObject(tokener);
        if (tokener.nextClean() != 0) throw new JSONException("Trailing data");
        return new UpdateManifest(root);
    }

    // Domain separation and fixed field order. The only multiline field is Base64-encoded.
    byte[] signingBytes() {
        StringBuilder out = new StringBuilder("AdSnooze release v1\n");
        out.append(apk.name).append('\n').append(apk.code).append('\n').append(apk.minSdk).append('\n');
        apk.appendTo(out);
        out.append(Base64.getEncoder().encodeToString(apk.notes.getBytes(StandardCharsets.UTF_8))).append('\n');
        out.append(models.version).append('\n').append(models.minApp).append('\n');
        for (String key : FILES) {
            out.append(key).append('\n');
            models.files.get(key).appendTo(out);
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    void verify(PublicKey key) throws GeneralSecurityException {
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(key);
        verifier.update(signingBytes());
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(signature);
        } catch (IllegalArgumentException badEncoding) {
            throw new GeneralSecurityException("Invalid signature encoding", badEncoding);
        }
        if (signature.isEmpty() || !signature.equals(Base64.getEncoder().encodeToString(decoded))
                || !verifier.verify(decoded))
            throw new GeneralSecurityException("Invalid release signature");
    }

    static String endpoint(String setting) {
        return "off".equalsIgnoreCase(setting) || "none".equalsIgnoreCase(setting) ? "" : setting;
    }

    static String https(String url) {
        URI uri = URI.create(url);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || url.length() > 8192)
            throw new IllegalArgumentException("Expected HTTPS URL");
        return url;
    }

    private static int positive(JSONObject json, String key, int max) throws JSONException {
        Object value = json.get(key);
        if (!(value instanceof Integer || value instanceof Long)
                || ((Number) value).longValue() < 1 || ((Number) value).longValue() > max)
            throw new JSONException("Invalid " + key);
        return ((Number) value).intValue();
    }

    private static String string(JSONObject json, String key, int max) throws JSONException {
        Object value = json.get(key);
        if (!(value instanceof String) || ((String) value).length() > max
                || !StandardCharsets.UTF_8.newEncoder().canEncode((String) value))
            throw new JSONException("Invalid " + key);
        return (String) value;
    }
}
