package tv.adsnooze.app;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Settings (files/adsnooze.properties) and the event log (files/adsnooze.log, rotated to adsnooze.log.1), in the
 * app's external files dir (/sdcard/Android/data/tv.adsnooze.app/files), or the internal files dir when external
 * storage is unavailable. The last crash (last_crash.txt) goes to the internal files dir. Settings:
 *   detect_on=0|1        ad detection on (off again when the TV sleeps)
 *   detector_mode=act    act (drive the dims) | shadow (log only)
 *   quiet=4              volume during a dim (device media volume range)
 *   dim=0.99             picture darkness during a dim, 0..1
 *   record=0|1           keep the per-second detector scores (files/detector/adnet_<day>.csv); off by default
 */
final class Store {
    private Store() {}
    private static final String TAG = "AdSnooze";
    private static final long LOG_MAX_BYTES = 500_000;
    private static final String CRASH_FILE = "last_crash.txt";
    // Separate from the class lock, so a slow log write never blocks settings reads.
    private static final Object LOG_LOCK = new Object();
    private static final AtomicBoolean crashHandlerInstalled = new AtomicBoolean();

    private static volatile File cachedBaseDir;

    /** The app's external files dir, or its internal one when external storage is unavailable. Never null. */
    static File baseDir(Context context) {
        File cached = cachedBaseDir;
        if (cached != null) return cached;
        File ext = context.getExternalFilesDir(null);
        File d = ext != null ? ext : context.getFilesDir();
        d.mkdirs();
        if (ext != null) cachedBaseDir = d;
        return d;
    }

    static File file(Context context) { return new File(baseDir(context), "adsnooze.properties"); }

    static void log(Context context, String message) {
        Log.i(TAG, message);
        logPrivate(context, message);
    }

    /** Append to the app's rotating log without copying private events to logcat. */
    static void logPrivate(Context context, String message) {
        String stamp = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
        synchronized (LOG_LOCK) {
            File file = new File(baseDir(context), "adsnooze.log");
            if (file.length() > LOG_MAX_BYTES) {
                // Keep the previous half of the history; never delete the current log, even if the rename fails.
                File old = new File(file.getPath() + ".1");
                File backup = new File(file.getPath() + ".old");
                if (old.exists()) old.renameTo(backup);
                if (file.renameTo(old)) {
                    backup.delete();
                } else if (backup.exists()) {
                    backup.renameTo(old); // restore .1; keep current log intact
                }
            }
            try (FileWriter w = new FileWriter(file, true)) {
                w.write(stamp + " " + message + "\n");
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Records uncaught exceptions to last_crash.txt in the internal files dir (fast, no log lock, no external storage
     * that could hang a dying process) and to logcat, then hands them on to the previous handler (which still kills
     * the process as usual). Safe to call more than once.
     */
    static void installCrashHandler(Context context) {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        final File crashFile = new File(appCtx.getFilesDir(), CRASH_FILE);
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try { Log.e(TAG, "CRASH [" + t.getName() + "]", e); } catch (Throwable ignored) { }
            try {
                StringWriter trace = new StringWriter();
                try (PrintWriter pw = new PrintWriter(trace)) { e.printStackTrace(pw); }
                String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                try (FileWriter w = new FileWriter(crashFile, false)) {
                    w.write(stamp + " [" + t.getName() + "] " + e + "\n\n" + trace);
                }
            } catch (Throwable ignored) {
            }
            if (previous != null) {
                previous.uncaughtException(t, e);
            } else {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });
    }

    /** First non-empty line of last_crash.txt (at most 160 chars), or null when there is none. */
    static String readLastCrash(Context context) {
        File f = new File(context.getFilesDir(), CRASH_FILE);
        if (!f.isFile()) f = new File(baseDir(context), CRASH_FILE); // written there by versions before 1.8.2
        try {
            if (!f.isFile()) return null;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                for (String line; (line = r.readLine()) != null; ) {
                    line = line.trim();
                    if (!line.isEmpty()) return line.length() > 160 ? line.substring(0, 160) : line;
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    /** Last {@code maxLines} lines of adsnooze.log (oldest first), or an empty list when unavailable. */
    static List<String> readLogTail(Context context, int maxLines) {
        if (maxLines <= 0) return Collections.emptyList();
        synchronized (LOG_LOCK) {
            File f = new File(baseDir(context), "adsnooze.log");
            if (!f.isFile()) return Collections.emptyList();
            ArrayDeque<String> ring = new ArrayDeque<>(maxLines);
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                for (String line; (line = r.readLine()) != null; ) {
                    if (ring.size() == maxLines) ring.removeFirst();
                    ring.addLast(line);
                }
            } catch (IOException | RuntimeException ignored) {
            }
            return new ArrayList<>(ring);
        }
    }

    /** Comma-separated package names configured for Zero-Button Auto-Arm. */
    static Set<String> autoArmApps(Context context) {
        String raw = string(context, "auto_arm_apps", "");
        Set<String> out = new LinkedHashSet<>();
        if (raw.isEmpty()) return out;
        for (String part : raw.split(",")) {
            String pkg = part.trim();
            if (!pkg.isEmpty()) out.add(pkg);
        }
        return out;
    }

    /** Default enabled once the user has picked at least one auto-arm app, unless explicitly disabled. */
    static boolean autoArmEnabled(Context context) {
        String v = string(context, "auto_arm_enabled", null);
        if (v != null) return "1".equals(v);
        return !autoArmApps(context).isEmpty();
    }

    /** Atomically persists auto_arm_apps and (when provided or initializing first app) auto_arm_enabled. */
    static synchronized boolean saveAutoArmApps(Context context, Collection<String> packages, Boolean enabled) {
        TreeSet<String> sorted = new TreeSet<>();
        if (packages != null) {
            for (String p : packages) {
                if (p != null) {
                    String t = p.trim();
                    if (!t.isEmpty()) sorted.add(t);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String p : sorted) {
            if (sb.length() > 0) sb.append(',');
            sb.append(p);
        }
        Properties current = read(context);
        Properties next = new Properties();
        next.putAll(current);
        next.setProperty("auto_arm_apps", sb.toString());
        if (enabled != null) {
            next.setProperty("auto_arm_enabled", enabled ? "1" : "0");
        } else if (!current.containsKey("auto_arm_enabled") && !sorted.isEmpty()) {
            next.setProperty("auto_arm_enabled", "1");
        }
        return write(context, next);
    }

    static String relayToken(Context context) { return string(context, "relay_token", ""); }
    static String relaySecret(Context context) { return string(context, "relay_secret", ""); }

    /** Change both credentials in one atomic write. A pairing code never goes to disk. */
    static synchronized boolean saveRelayPairing(Context context, String token, String secret) {
        Properties next = (Properties) read(context).clone();
        next.remove("relay_code");
        if (token == null) {
            next.remove("relay_token");
            next.remove("relay_secret");
        } else {
            next.setProperty("relay_token", token);
            next.setProperty("relay_secret", secret);
        }
        return write(context, next);
    }

    static boolean lanRemoteEnabled(Context context) {
        return intValue(context, "lan_remote", 1) == 1;
    }

    static boolean snoozeHalftime(Context context) {
        return intValue(context, "snooze_halftime", 0) == 1;
    }

    static boolean dimLogo(Context context) {
        return intValue(context, "dim_logo", 0) == 1;
    }

    static float dimLevel(Context context, float fallback) {
        try {
            String v = string(context, "dim", string(context, "dim_level", null));
            return v == null ? fallback : Math.max(0f, Math.min(1f, Float.parseFloat(v)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static int intValue(Context context, String key, int fallback) {
        try {
            String v = string(context, key, null);
            return v == null ? fallback : Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static synchronized String string(Context context, String key, String fallback) {
        String v = read(context).getProperty(key);
        return v == null ? fallback : v.trim();
    }

    /** Copy-on-write: the cached settings change only once the new file is safely on disk. */
    static synchronized boolean set(Context context, String key, String value) {
        Properties next = new Properties();
        next.putAll(read(context));
        next.setProperty(key, value);
        return write(context, next);
    }

    static synchronized ModelFiles.Slot modelSlot(Context context, boolean previous) {
        Properties p = read(context);
        if (previous) return new ModelFiles.Slot(p.getProperty(ModelFiles.PREVIOUS, ""),
                p.getProperty(ModelFiles.PREVIOUS_VERSION, "0"));
        return new ModelFiles.Slot(p.getProperty(ModelFiles.ACTIVE, p.getProperty("models_active_dir", "")),
                p.getProperty(ModelFiles.VERSION, "0"));
    }

    static synchronized boolean saveModels(Context context, ModelFiles.Slot active, ModelFiles.Slot previous) {
        Properties next = (Properties) read(context).clone();
        next.remove("models_active_dir"); // pre-updater setting
        next.setProperty(ModelFiles.ACTIVE, active.name);
        next.setProperty(ModelFiles.VERSION, active.version);
        next.setProperty(ModelFiles.PREVIOUS, previous.name);
        next.setProperty(ModelFiles.PREVIOUS_VERSION, previous.version);
        return write(context, next);
    }

    static synchronized boolean remove(Context context, String key) {
        Properties current = read(context);
        if (!current.containsKey(key)) return true;
        Properties next = new Properties();
        next.putAll(current);
        next.remove(key);
        return write(context, next);
    }

    static synchronized boolean saveVolume(Context context, int saved, int applied) {
        Properties next = (Properties) read(context).clone();
        next.setProperty("saved_volume", String.valueOf(saved));
        next.setProperty("applied_quiet", String.valueOf(applied));
        return write(context, next);
    }

    static synchronized void clearVolume(Context context) {
        Properties next = (Properties) read(context).clone();
        next.remove("saved_volume");
        next.remove("applied_quiet");
        write(context, next);
    }

    static synchronized boolean savePlaybackSettings(Context context, Integer darkness, Integer quiet,
                                                     String mode, Boolean badge, Boolean autoArm) {
        return savePlaybackSettings(context, darkness, quiet, mode, badge, autoArm, null, null);
    }

    static synchronized boolean savePlaybackSettings(Context context, Integer darkness, Integer quiet,
                                                     String mode, Boolean badge, Boolean autoArm, Boolean snoozeHalftime) {
        return savePlaybackSettings(context, darkness, quiet, mode, badge, autoArm, snoozeHalftime, null);
    }

    static synchronized boolean savePlaybackSettings(Context context, Integer darkness, Integer quiet,
                                                     String mode, Boolean badge, Boolean autoArm,
                                                     Boolean snoozeHalftime, Boolean dimLogo) {
        Properties next = (Properties) read(context).clone();
        if (darkness != null) {
            String level = String.valueOf(darkness / 100f);
            next.setProperty("dim", level);
            if (next.containsKey("dim_level")) next.setProperty("dim_level", level);
        }
        if (quiet != null) {
            next.setProperty("quiet", String.valueOf(quiet));
            if (next.containsKey("quiet_vol")) next.setProperty("quiet_vol", String.valueOf(quiet));
        }
        if (mode != null) next.setProperty("volume_mode", mode);
        if (badge != null) next.setProperty("dim_badge", badge ? "1" : "0");
        if (autoArm != null) next.setProperty("auto_arm_enabled", autoArm ? "1" : "0");
        if (snoozeHalftime != null) next.setProperty("snooze_halftime", snoozeHalftime ? "1" : "0");
        if (dimLogo != null) next.setProperty("dim_logo", dimLogo ? "1" : "0");
        return write(context, next);
    }

    // Never mutated once cached (writers copy it), so readers can't see half an update.
    private static Properties cache;
    private static String cachePath;
    private static long cacheMtime = -1L, cacheLength = -1L, cacheCheckedNs = 0L;
    private static final long STAT_TTL_NS = 1_500_000_000L;

    /** Cached; re-checks external edits at most every 1.5 s to avoid Android 12 FUSE stat storms. */
    private static Properties read(Context context) {
        long now = System.nanoTime();
        if (cache != null && now - cacheCheckedNs < STAT_TTL_NS) return cache;
        File f = file(context);
        String path = f.getPath();
        boolean exists = f.exists();
        long mtime = exists ? f.lastModified() : 0L, length = exists ? f.length() : 0L;
        cacheCheckedNs = now;
        if (cache != null && path.equals(cachePath) && mtime == cacheMtime && length == cacheLength) return cache;
        Properties p = new Properties();
        if (exists) {
            try {
                AtomicFile af = new AtomicFile(f);
                try (InputStream in = af.openRead()) { p.load(in); }
            } catch (IOException | IllegalArgumentException e) {
                if (cache != null && path.equals(cachePath)) {
                    // Keep the last good settings rather than falling back to defaults on a bad read.
                    Log.w(TAG, "can't read " + f + "; keeping the cached settings", e);
                    return cache;
                }
                Log.w(TAG, "can't read " + f, e);
            }
        }
        cache = p;
        cachePath = path;
        cacheMtime = mtime;
        cacheLength = length;
        return p;
    }

    /** Atomic (AtomicFile): a crash or a full disk never leaves half a file, and never removes the valid one. */
    private static boolean write(Context context, Properties p) {
        File f = file(context);
        AtomicFile af = new AtomicFile(f);
        FileOutputStream out = null;
        try {
            out = af.startWrite();
            p.store(out, "AdSnooze settings");
            out.flush();
            af.finishWrite(out);
        } catch (IOException | RuntimeException e) {
            if (out != null) af.failWrite(out);
            Log.w(TAG, "can't save " + f, e);
            return false;
        }
        cache = p;
        cachePath = f.getPath();
        cacheMtime = f.lastModified();
        cacheLength = f.length();
        cacheCheckedNs = System.nanoTime();
        return true;
    }
}
