package tv.adsnooze.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** One report snapshot for TV, support text and phone JSON. */
final class DiagnosticsReporter {
    static final class Health {
        final boolean connected = SnoozeService.isConnected();
        final boolean capture = CaptureService.running;
        final boolean detection;
        final boolean fresh, blocked;
        final float rmsDb;
        final long secondUs, boundaryUs;
        final String foreground = SnoozeService.foreground();

        Health(Context ctx) {
            detection = SnoozeService.detectionOn(ctx);
            long updated = AudioTap.lastAudioUpdateMs;
            fresh = detection && capture && updated > 0 && SystemClock.elapsedRealtime() - updated < 10_000L;
            blocked = fresh && AudioTap.captureBlocked;
            rmsDb = fresh ? AudioTap.lastRmsDb : -96f;
            secondUs = fresh ? AudioTap.lastSecondUs : 0L;
            boundaryUs = fresh ? AudioTap.lastBoundaryUs : 0L;
        }

        Map<String, Object> fields() {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("ok", true);
            fields.put("service_connected", connected);
            fields.put("capture_running", capture);
            fields.put("detect_on", detection);
            fields.put("rms_db", Math.round(rmsDb * 10) / 10.0);
            fields.put("second_us", secondUs);
            fields.put("boundary_us", boundaryUs);
            fields.put("capture_blocked", blocked);
            fields.put("foreground_app", foreground == null ? "" : foreground);
            return fields;
        }
    }

    final String supportCode;
    final String summary;
    final String logText;
    private final Map<String, Object> fields;
    private final List<String> logs;

    DiagnosticsReporter(Context ctx, int logLines) {
        Health health = new Health(ctx);
        String version = rawVersionName(ctx);
        String abi = primaryAbi();
        String elf = inspectNativeElfAlignment(ctx);
        String crash = Store.readLastCrash(ctx);
        File dir = Models.modelDir(ctx);
        int count = 0;
        for (String name : Models.FILES) {
            File file = new File(dir, name);
            if (file.isFile() && file.length() > 0) count++;
        }
        int apps = Store.autoArmApps(ctx).size();
        boolean armed = Store.autoArmEnabled(ctx);
        String mode = Store.string(ctx, "volume_mode", "auto").toUpperCase(Locale.US);
        supportCode = buildSupportCode(health, version, abi, elf, apps, mode, crash != null);
        String access = health.connected ? "Connected" :
                (isAccessibilityEnabledInSettings(ctx) ? "Enabled (not bound)" : "Disabled");
        String rms = !health.fresh ? "idle" : health.blocked ? "BLOCKED (digital zeros)"
                : String.format(Locale.US, "%.1f dBFS", health.rmsDb);
        String latency = health.secondUs <= 0 ? "idle" : String.format(Locale.US,
                "%.1f ms/s (tick %.1f ms)", health.secondUs / 1000.0, health.boundaryUs / 1000.0);
        String audioEnv = audioEnvironment(ctx, health.fresh && !health.blocked);
        summary = "App: AdSnooze v" + version + " (code " + rawVersionCode(ctx) + ")"
                + "\nUpdates: " + UpdateCoordinator.summary(ctx)
                + " | Apex-Eff " + Models.version(ctx)
                + "\nAndroid: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + "\nCPU ABI: " + abi
                + "\n16 KB Native .so: " + elf
                + "\nModel Dir: " + dir.getName() + " (" + count + "/" + Models.FILES.length + " files)"
                + "\nAccessibility: " + access
                + "\nAudio Capture: " + (health.capture ? "Active" : "Not granted / idle")
                + "\nDetection: " + (health.detection ? "On" : "Off")
                + " | Audio Mode: " + VolumeController.summary(ctx, SnoozeService.volume())
                + "\nAudio Output: " + audioEnv
                + "\nLive Audio: " + rms + " | Engine Latency: " + latency
                + "\nForeground App: " + (health.foreground == null ? "(none / home)" : health.foreground)
                + "\nAuto-Arm: " + (armed ? "Enabled" : "Off") + " (" + apps + " apps)"
                + "\nPhone Remote: " + (SnoozeService.remoteRunning() ? "Running" : "Stopped")
                + "\nLast Crash: " + (crash == null ? "None" : crash);
        logs = Store.readLogTail(ctx, logLines);
        logText = logs.isEmpty() ? "(no log entries yet)" : String.join("\n", logs);
        fields = health.fields();
        UpdateCoordinator.fields(ctx, fields);
        fields.put("support_code", supportCode);
        fields.put("version", version);
        fields.put("android_release", Build.VERSION.RELEASE);
        fields.put("android_api", Build.VERSION.SDK_INT);
        fields.put("abi", abi);
        fields.put("elf_16kb", elf);
        fields.put("audio_env", audioEnv);
        fields.put("model_dir", dir.getName());
        fields.put("auto_arm_enabled", armed);
        fields.put("auto_arm_apps", Store.string(ctx, "auto_arm_apps", ""));
        fields.put("last_crash", crash == null ? "" : crash);
        fields.put("log_tail", logs);
    }

    String text() {
        return "Support Code: " + supportCode + "\n" + summary + "\n\n--- Last " + logs.size()
                + " log lines ---\n" + logText + "\n";
    }

    String json() {
        fields.put("text", text());
        return new JSONObject(fields).toString();
    }

    private static String buildSupportCode(Health h, String version, String abi, String elf, int apps,
                                           String mode, boolean crash) {
        String tag = elf.startsWith("16 KB") ? "16K" : elf.startsWith("Unknown") ? "UNK" : "4K";
        return String.format(Locale.US, "ADS-%s-API%d-%s-%s-SVC%d-CAP%d-DET%d-ARM%d-%s-%s",
                version.isEmpty() ? "?" : version, Build.VERSION.SDK_INT, abi, tag,
                h.connected ? 1 : 0, h.capture ? 1 : 0, h.detection ? 1 : 0,
                apps, mode, crash ? "CRASH" : "OK");
    }

    static String primaryAbi() {
        return Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "Unknown ABI";
    }

    /** Privacy-safe summary of surround setting, output devices/encodings and stereo field (zero audio or PII). */
    static String audioEnvironment(Context ctx, boolean includeStereo) {
        StringBuilder sb = new StringBuilder();
        try {
            int sur = Settings.Global.getInt(ctx.getContentResolver(), "encoded_surround_output", -1);
            String surName = sur == 0 ? "Auto" : sur == 1 ? "Never" : sur == 2 ? "Always" : sur == 3 ? "Manual" : "Unset";
            sb.append("surround=").append(surName).append('(').append(sur).append(')');
            String fmts = Settings.Global.getString(ctx.getContentResolver(), "encoded_surround_output_enabled_formats");
            if (fmts != null && !fmts.trim().isEmpty()) {
                String clean = fmts.trim();
                if (clean.length() > 40) clean = clean.substring(0, 40);
                sb.append(" fmts=").append(clean);
            }
        } catch (RuntimeException ignored) {
            sb.append("surround=?");
        }
        try {
            AudioManager am = ctx.getSystemService(AudioManager.class);
            if (am != null) {
                AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                StringBuilder ext = new StringBuilder(), builtin = new StringBuilder();
                int extCount = 0;
                for (AudioDeviceInfo d : devs) {
                    int t = d.getType();
                    String kind = outputKind(t);
                    if (kind == null) continue;
                    int maxCh = 0;
                    for (int c : d.getChannelCounts()) if (c > maxCh) maxCh = c;
                    String encs = formatEncodings(d.getEncodings());
                    String entry = kind + "(" + (maxCh > 0 ? maxCh + "ch" : "?ch") + (encs.isEmpty() ? "" : "," + encs) + ")";
                    if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        if (builtin.length() == 0) builtin.append(entry);
                    } else if (extCount < 3) {
                        if (ext.length() > 0) ext.append('+');
                        ext.append(entry);
                        extCount++;
                    }
                }
                sb.append(" out=").append(ext.length() > 0 ? ext : builtin.length() > 0 ? builtin : "none");
                sb.append(" fixed=").append(am.isVolumeFixed() ? 1 : 0);
            }
        } catch (RuntimeException ignored) { }
        if (includeStereo) {
            sb.append(String.format(Locale.US, " stereo=mid:%.1f/side:%.1f/lr:%.2f",
                    AudioTap.lastMidDb, AudioTap.lastSideDb, AudioTap.lastLrCorr));
        }
        sb.append(" mode=").append(Store.string(ctx, "volume_mode", "auto"))
                .append(" ht=").append(Store.snoozeHalftime(ctx) ? 1 : 0)
                .append(" sdk=").append(Build.VERSION.SDK_INT);
        return sb.toString();
    }

    private static String outputKind(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_HDMI_ARC: return "ARC";
            case 29: return "eARC"; // AudioDeviceInfo.TYPE_HDMI_EARC (API 31+)
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return "OPT";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "BT";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "SPK";
            default: return null;
        }
    }

    private static String formatEncodings(int[] encodings) {
        if (encodings == null || encodings.length == 0) return "";
        boolean pcm = false, ac3 = false, eac3 = false, atmos = false, dts = false, truehd = false;
        for (int e : encodings) {
            if (e == AudioFormat.ENCODING_PCM_16BIT || e == AudioFormat.ENCODING_PCM_FLOAT) pcm = true;
            else if (e == AudioFormat.ENCODING_AC3) ac3 = true;
            else if (e == AudioFormat.ENCODING_E_AC3) eac3 = true;
            else if (e == 18) atmos = true; // ENCODING_E_AC3_JOC
            else if (e == AudioFormat.ENCODING_DTS || e == AudioFormat.ENCODING_DTS_HD) dts = true;
            else if (e == AudioFormat.ENCODING_DOLBY_TRUEHD) truehd = true;
        }
        StringBuilder sb = new StringBuilder();
        if (pcm) sb.append("PCM");
        if (ac3) sb.append(sb.length() > 0 ? "/" : "").append("AC3");
        if (eac3) sb.append(sb.length() > 0 ? "/" : "").append("EAC3");
        if (atmos) sb.append(sb.length() > 0 ? "/" : "").append("ATMOS");
        if (dts) sb.append(sb.length() > 0 ? "/" : "").append("DTS");
        if (truehd) sb.append(sb.length() > 0 ? "/" : "").append("THD");
        return sb.toString();
    }

    static String rawVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "";
        } catch (Exception e) {
            return "";
        }
    }

    static long rawVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.getLongVersionCode();
        } catch (Exception e) {
            return -1L;
        }
    }

    static boolean isAccessibilityEnabledInSettings(Context ctx) {
        try {
            int enabled = Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled != 1) return false;
            String list = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null || list.isEmpty()) return false;
            String pkg = ctx.getPackageName();
            String full = pkg + "/" + SnoozeService.class.getName();
            String shortName = pkg + "/." + SnoozeService.class.getSimpleName();
            for (String item : list.split(":")) {
                String t = item.trim();
                if (t.equalsIgnoreCase(full) || t.equalsIgnoreCase(shortName)) return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    static String inspectNativeElfAlignment(Context ctx) {
        String name = "libaeff.so";
        String nativeDir = ctx.getApplicationInfo().nativeLibraryDir;
        if (nativeDir != null) {
            File so = new File(nativeDir, name);
            if (so.isFile()) {
                try (InputStream in = new FileInputStream(so)) {
                    return inspectElf(in, "extracted");
                } catch (IOException ignored) { }
            }
        }
        try (ZipFile apk = new ZipFile(ctx.getApplicationInfo().sourceDir)) {
            for (String abi : Build.SUPPORTED_ABIS) {
                ZipEntry entry = apk.getEntry("lib/" + abi + "/" + name);
                if (entry == null) continue;
                try (InputStream in = apk.getInputStream(entry)) {
                    return inspectElf(in, entry.getMethod() == ZipEntry.STORED ? "apk-uncompressed" : "apk");
                }
            }
        } catch (IOException | RuntimeException ignored) { }
        return "Unknown (" + name + " not readable)";
    }

    static String inspectElf(InputStream in, String source) throws IOException {
        byte[] header = new byte[4096];
        int size = 0;
        while (size < header.length) {
            int n = in.read(header, size, header.length - size);
            if (n <= 0) break;
            size += n;
        }
        String unknown = "Unknown ELF headers";
        ByteBuffer elf = ByteBuffer.wrap(header, 0, size);
        if (size < 64 || elf.getInt(0) != 0x7f454c46 || header[5] != 1) return unknown;
        elf.order(ByteOrder.LITTLE_ENDIAN);
        boolean wide = header[4] == 2;
        if (!wide && header[4] != 1) return unknown;
        long offset = wide ? elf.getLong(32) : Integer.toUnsignedLong(elf.getInt(28));
        int stride = Short.toUnsignedInt(elf.getShort(wide ? 54 : 42));
        int count = Short.toUnsignedInt(elf.getShort(wide ? 56 : 44));
        // Never claim alignment from a partial program header table.
        if (stride < (wide ? 56 : 32) || offset < 0 || offset > size - (long) count * stride) return unknown;
        long min = Long.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            int base = (int) offset + i * stride;
            if (elf.getInt(base) != 1) continue; // PT_LOAD
            long alignment = wide ? elf.getLong(base + 48) : Integer.toUnsignedLong(elf.getInt(base + 28));
            min = Math.min(min, alignment);
        }
        if (min <= 0 || min == Long.MAX_VALUE) return unknown;
        String label = min >= 0x4000L ? "16 KB aligned" : (min / 1024L) + " KB";
        return label + " (0x" + Long.toHexString(min) + (wide ? ", 64-bit, " : ", 32-bit, ") + source + ")";
    }
}
