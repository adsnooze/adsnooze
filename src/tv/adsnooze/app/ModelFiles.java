package tv.adsnooze.app;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** Private, immutable generations. The settings transaction is the sole publication point. */
final class ModelFiles {
    static final String ACTIVE = "active_models_dir", VERSION = "installed_models_version";
    static final String PREVIOUS = "previous_models_dir", PREVIOUS_VERSION = "previous_models_version";
    private static final String PREFIX = "models_staging_";
    private static final String CHECKSUM = "verified.sha256";

    interface Loader { void load(File dir) throws IOException; }
    interface Publisher { boolean save(Slot active, Slot previous); }

    static final class Slot {
        final String name, version;

        Slot(String name, String version) {
            this.name = name.matches("models(_-?[0-9]+_-?[0-9]+|_staging_[0-9.]+_[0-9]+)?") ? name : "";
            this.version = version;
        }

        boolean downloaded() { return name.startsWith(PREFIX); }

        boolean complete(File root) {
            if (name.isEmpty()) return false;
            File dir = new File(root, name);
            if (Files.isSymbolicLink(dir.toPath())) return false;
            for (String f : UpdateManifest.FILES) {
                File file = new File(dir, f);
                int limit = f.equals("detector.properties") ? UpdateManifest.MAX_PROPERTIES : UpdateManifest.MAX_MODEL;
                if (!file.isFile() || Files.isSymbolicLink(file.toPath())
                        || file.length() == 0 || file.length() > limit) return false;
            }
            return true;
        }
    }

    static void update(File root, UpdateManifest.Models models, Slot current, Slot previous,
                       UpdateIO io, Loader loader, Publisher publisher) throws IOException {
        io.check();
        prune(root, current, previous);
        Slot next = new Slot(PREFIX + models.version + "_" + System.currentTimeMillis(), models.version);
        File stage = new File(root, next.name);
        if (!stage.mkdir()) throw new IOException("Cannot create model stage");
        boolean committed = false;
        try {
            for (Map.Entry<String, UpdateManifest.Asset> e : models.files.entrySet())
                io.download(e.getValue(), new File(stage, e.getKey()), null);
            io.check();
            sanitize(new File(stage, "detector.properties"), models.version);
            if (!next.complete(root)) throw new IOException("Invalid staged model files");
            // Preserve the verified generation's identity across restarts, including sanitized properties.
            try (FileOutputStream out = new FileOutputStream(new File(stage, CHECKSUM))) {
                out.write(checksum(stage, models.version));
                out.getFD().sync();
            }
            // Probe before switching. A failed constructor (or even process death) leaves current live.
            io.check();
            loader.load(stage);
            io.check();
            committed = publisher.save(next, current);
            if (!committed) throw new IOException("Cannot publish models");
        } finally {
            if (!committed) deleteTree(stage);
        }
        prune(root, next, current);
    }

    /** On cold start also handle missing files and changes to the native runtime. */
    static Slot recover(File root, Slot current, Slot previous, Loader loader, Publisher publisher)
            throws IOException {
        if (usable(root, current, loader)) return current;
        if (!usable(root, previous, loader)) return null;
        if (!publisher.save(previous, new Slot("", "0"))) throw new IOException("Cannot roll back");
        return previous;
    }

    private static byte[] checksum(File dir, String version) throws IOException {
        MessageDigest digest = UpdateIO.sha256();
        digest.update(version.getBytes(StandardCharsets.US_ASCII));
        byte[] buffer = new byte[32768];
        for (String name : UpdateManifest.FILES) {
            MessageDigest file = UpdateIO.sha256();
            try (InputStream in = Files.newInputStream(new File(dir, name).toPath())) {
                for (int n; (n = in.read(buffer)) != -1; ) file.update(buffer, 0, n);
            }
            digest.update(file.digest());
        }
        return digest.digest();
    }

    private static boolean usable(File root, Slot slot, Loader loader) {
        try {
            if (!slot.complete(root)) return false;
            File dir = new File(root, slot.name);
            if (slot.downloaded()) {
                File saved = new File(dir, CHECKSUM);
                if (saved.length() != 32 || !MessageDigest.isEqual(Files.readAllBytes(saved.toPath()),
                        checksum(dir, slot.version))) return false;
            }
            loader.load(dir);
            return true;
        } catch (IOException | RuntimeException | LinkageError failed) {
            return false;
        }
    }

    /** Shared by the release generator, the packaged fallback and OTA staging. */
    static String modelVersion(InputStream in) throws IOException {
        Properties p = new Properties();
        try {
            p.load(in);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid detector properties", malformed);
        }
        String version = p.getProperty("model_version", "").trim();
        if (!UpdateManifest.Models.validVersion(version)
                || !"apex-eff-v2.1".equals(p.getProperty("engine", "").trim())
                || !Integer.toString(AeffV21Policy.KIND).equals(p.getProperty("policy_kind", "").trim()))
            throw new IOException("Invalid Apex-Eff version, engine or policy kind");
        validate(p);
        return version;
    }

    private static void sanitize(File file, String expectedVersion) throws IOException {
        StringBuilder text = new StringBuilder();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                Files.newInputStream(file.toPath()), StandardCharsets.ISO_8859_1))) {
            for (String line; (line = in.readLine()) != null; ) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("#") && !trimmed.startsWith("!")) text.append(line).append('\n');
            }
        }
        byte[] bytes = text.toString().getBytes(StandardCharsets.ISO_8859_1);
        if (!expectedVersion.equals(modelVersion(new ByteArrayInputStream(bytes))))
            throw new IOException("Model version does not match manifest");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
            out.getFD().sync();
        }
    }

    private static void validate(Properties p) throws IOException {
        Set<String> expected = new HashSet<>(Arrays.asList(UpdateManifest.FILES));
        expected.remove("detector.properties");
        for (String name : p.getProperty("models", "").split(",", -1)) {
            if (!expected.remove(name.trim())) throw new IOException("Invalid models list");
        }
        if (!expected.isEmpty() || !p.getProperty("library", "").trim().isEmpty())
            throw new IOException("Expected self-contained Apex-Eff model");
        String policy = p.getProperty("policy", "").trim();
        if (!policy.isEmpty()) {
            String[] parts = policy.split(",", -1);
            if (parts.length != AeffV21Policy.FROZEN.length) throw new IOException("Invalid policy length");
            for (String part : parts) {
                try {
                    if (!Double.isFinite(Double.parseDouble(part.trim()))) throw new IOException("Invalid policy value");
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid policy value", e);
                }
            }
        }
    }

    private static void prune(File root, Slot current, Slot previous) {
        File[] dirs = root.listFiles();
        if (dirs == null) return;
        for (File dir : dirs) {
            String name = dir.getName();
            if (dir.isDirectory() && new Slot(name, "0").downloaded()
                    && !name.equals(current.name) && !name.equals(previous.name))
                deleteTree(dir);
        }
    }

    static void deleteTree(File f) {
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) for (File child : children) deleteTree(child);
        }
        f.delete();
    }
}
