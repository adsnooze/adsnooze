package tv.adsnooze.app;

import android.content.Context;

import tv.adsnooze.app.ModelFiles.Slot;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Bundled fallback and downloaded generations share one atomic settings pointer. */
final class Models {
    static final String[] FILES = UpdateManifest.FILES;
    private static String tested;
    private static volatile String bundledVersion;
    private static final String[] LEGACY_FILES = {
            "yamnet.tflite", "ondevice_models.json", "fp_lib.bin", "voice.bin", "voice_lstm.tflite", "crews.bin",
            "scratch.tflite", "memory.tflite", "semantic.tflite"
    };
    private static final String LEGACY_DIR = "models";
    private static final String STAGE_SUFFIX = "_stage";

    static Slot active(Context ctx) { return Store.modelSlot(ctx, false); }
    static Slot previous(Context ctx) { return Store.modelSlot(ctx, true); }

    private static String bundledVersion(Context ctx) throws IOException {
        if (bundledVersion == null) {
            try (InputStream in = ctx.getAssets().open("models/detector.properties")) {
                bundledVersion = ModelFiles.modelVersion(in);
            }
        }
        return bundledVersion;
    }

    // Also report the effective version before the first detector load or after an APK upgrade.
    static String version(Context ctx) {
        Slot current = active(ctx);
        try {
            String bundled = bundledVersion(ctx);
            return current.downloaded() && UpdateManifest.Models.newer(current.version, bundled)
                    ? current.version : bundled;
        } catch (IOException invalid) {
            return current.version;
        }
    }

    static File modelDir(Context context) {
        File root = context.getFilesDir();
        Slot slot = active(context);
        return new File(root, slot.complete(root) ? slot.name : LEGACY_DIR);
    }

    static void probe(File dir) throws IOException {
        try (CommercialDetector detector = new CommercialDetector(dir, (dim, probability) -> {
            if (!Float.isFinite(probability)) throw new IllegalStateException("Invalid detector output");
        })) {
            // Exact silence bypasses inference in libaeff. Exercise one real, non-silent tick.
            short[] tick = new short[CommercialDetector.BLOCK_SAMPLES];
            tick[0] = 8192;
            detector.accept(tick, 0, tick.length);
        }
    }

    static synchronized boolean publish(Context ctx, Slot next, Slot expected) {
        Slot current = active(ctx);
        if (!expected.name.equals(current.name) || !expected.version.equals(current.version)
                || !Store.saveModels(ctx, next, current)) return false;
        tested = next.name;
        return true;
    }

    static synchronized boolean install(Context context) {
        File filesDir = context.getFilesDir();
        Slot current = active(context);
        String base;
        try {
            base = bundledVersion(context);
        } catch (IOException invalid) {
            Store.log(context, "Invalid bundled model configuration");
            return false;
        }
        if (current.downloaded() && UpdateManifest.Models.newer(current.version, base)) {
            try {
                Slot fallback = previous(context);
                // A previous APK's extracted bundle must never override this APK's assets.
                if (!fallback.downloaded() || !UpdateManifest.Models.newer(fallback.version, base))
                    fallback = new Slot("", "0");
                Slot usable = ModelFiles.recover(filesDir, current, fallback, dir -> {
                    if (!dir.getName().equals(tested)) probe(dir);
                },
                        (active, backup) -> Store.saveModels(context, active, backup));
                if (usable != null) {
                    if (usable != current) Store.log(context, "Model rolled back to " + usable.name);
                    tested = usable.name;
                    return true;
                }
                Store.log(context, "Model load failed, falling back to bundled Apex-Eff model");
            } catch (IOException failed) {
                Store.log(context, "Model rollback failed");
                return false;
            }
        }
        long version, installed;
        try {
            android.content.pm.PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            version = pi.getLongVersionCode(); installed = pi.lastUpdateTime;
        } catch (Exception e) {
            version = -1; installed = -1;
        }
        String dirName = "models_" + version + "_" + installed;
        File target = new File(filesDir, dirName);
        Slot bundled = new Slot(dirName, base);
        if (dirName.equals(current.name) && bundled.complete(filesDir)) {
            return base.equals(current.version) || Store.saveModels(context, bundled, new Slot("", "0"));
        }

        long t0 = System.currentTimeMillis();
        File stage = new File(filesDir, dirName + STAGE_SUFFIX);
        try {
            ModelFiles.deleteTree(stage);
            if (!stage.mkdirs() && !stage.isDirectory()) throw new IOException("mkdir " + stage);
            for (String f : FILES) {
                File dst = new File(stage, f);
                copyAsset(context, "models/" + f, dst);
                if (!dst.isFile() || dst.length() <= 0) throw new IOException("empty model file " + dst);
            }
            // A target with this build's name is never the folder in use (that one is complete and published, or
            // we returned above): it is left over from an interrupted install.
            if (target.exists()) {
                ModelFiles.deleteTree(target);
                if (target.exists()) throw new IOException("couldn't clear stale " + target);
            }
            if (!stage.renameTo(target)) throw new IOException("rename " + stage + " -> " + target);
            if (!bundled.complete(filesDir)) throw new IOException("incomplete model folder " + target);
            if (!Store.saveModels(context, bundled, new Slot("", "0"))) throw new IOException("can't save models");
            tested = null;
            cleanUp(context, filesDir, target);
            Store.log(context, "installed Apex-Eff models for app version " + version + " in " + target
                    + " (" + (System.currentTimeMillis() - t0) + " ms)");
            return true;
        } catch (IOException | RuntimeException e) {
            ModelFiles.deleteTree(stage);
            Store.log(context, "couldn't install bundled models: " + e);
            return false;
        }
    }

    private static void copyAsset(Context context, String asset, File dst) throws IOException {
        try (InputStream in = context.getAssets().open(asset); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            out.getFD().sync();
        }
    }

    /**
     * Older model folders (files/models and other builds' models_*, including abandoned stages), legacy model files,
     * and the external-storage copies v1.8.1 and older kept.
     */
    private static void cleanUp(Context context, File filesDir, File keep) {
        File[] siblings = filesDir.listFiles();
        if (siblings != null) {
            for (File d : siblings) {
                String name = d.getName();
                if (!d.isDirectory() || d.equals(keep) || name.startsWith("models_staging_")) continue;
                if (name.equals(LEGACY_DIR) || name.startsWith(LEGACY_DIR + "_")) {
                    ModelFiles.deleteTree(d);
                    if (d.exists()) Store.log(context, "couldn't delete old model folder " + d);
                }
            }
        }
        File ext = context.getExternalFilesDir(null);
        if (ext == null) return;
        for (String old : LEGACY_FILES) delete(context, new File(ext, old));
        for (String f : FILES) {
            delete(context, new File(ext, f));
            delete(context, new File(ext, f + ".tmp"));
        }
    }

    private static void delete(Context context, File f) {
        if (f.exists() && !f.delete()) Store.log(context, "couldn't delete old model file " + f);
    }
}
