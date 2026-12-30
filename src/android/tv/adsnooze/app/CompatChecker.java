package tv.adsnooze.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** Four plain-language checks, shown on the TV and on the phone. Callers keep start() and poll() on one thread. */
final class CompatChecker {
    enum State { RUN, PASS, WARN, FAIL }

    interface Results {
        void show(int index, State state, String detail, String fix);
    }

    static final String[] TITLES = {"Service & permission", "Sound output", "Volume control", "Live audio & speed"};
    /** The only check that needs time; the others answer at once. */
    static final int LIVE = 3;
    private static final int SERVICE = 0, OUTPUT = 1, VOLUME = 2;
    private static final long COMPAT_MAX_MS = 10_000L;
    private static final long COMPAT_EARLY_EXIT_MS = 3_000L;
    private static final long RECENT_LIVE_WINDOW_MS = 60_000L;

    private final Context ctx;
    private final Results results;
    private final State[] states = new State[TITLES.length];
    private final String[] details = new String[TITLES.length], fixes = new String[TITLES.length];
    private long compatStartMs;
    private long compatLiveSinceMs;

    /** {@code results} may be null when the caller reads {@link #json()} instead. */
    CompatChecker(Context ctx, Results results) {
        this.ctx = ctx;
        this.results = results;
    }

    void start() {
        probeService();
        probeOutput();
        probeVolume();
        startLiveProbe();
    }

    boolean running() { return states[LIVE] == State.RUN; }

    static State worst(State[] states) {
        State worst = State.PASS;
        for (State state : states) if (state.compareTo(worst) > 0) worst = state;
        return worst;
    }

    JSONObject json() throws JSONException {
        JSONArray checks = new JSONArray();
        for (int i = 0; i < TITLES.length; i++) {
            checks.put(new JSONObject().put("title", TITLES[i]).put("state", states[i].name())
                    .put("detail", details[i]).put("fix", fixes[i] == null ? "" : fixes[i]));
        }
        return new JSONObject().put("running", running())
                .put("overall", running() ? State.RUN.name() : worst(states).name()).put("checks", checks);
    }

    private void report(int index, State state, String detail, String fix) {
        states[index] = state;
        details[index] = detail;
        fixes[index] = fix;
        if (results != null) results.show(index, state, detail, fix);
    }

    private void probeService() {
        boolean allowed = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!SnoozeService.isConnected()) {
            boolean enabled = DiagnosticsReporter.isAccessibilityEnabledInSettings(ctx);
            report(SERVICE, State.FAIL, enabled ? "The AdSnooze service is on but hasn’t started."
                    : "The AdSnooze service is off.",
                    enabled ? "In TV Settings → Accessibility, switch AdSnooze off and on again."
                            : "Turn it on from step 1 on the AdSnooze home screen.");
        } else if (!allowed) {
            report(SERVICE, State.WARN, "The service is on. Audio permission isn’t granted yet.",
                    "On the TV, choose Allow Audio Capture. If asked, pick Entire screen.");
        } else if (!CaptureService.running) {
            if (!SnoozeService.detectionOn(ctx)) {
                report(SERVICE, State.PASS, "AdSnooze is ready (standing by while off).", null);
            } else {
                report(SERVICE, State.WARN, "AdSnooze is on, waiting for audio capture to start.",
                        "On the TV, choose Start Listening. If asked, pick Entire screen.");
            }
        } else {
            report(SERVICE, State.PASS, "AdSnooze is on and listening to this TV.", null);
        }
    }

    private void probeOutput() {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) {
            report(OUTPUT, State.WARN, "This device doesn’t report its sound output.", "Check the TV’s sound settings.");
            return;
        }
        String output = primaryOutputType(am);
        boolean surround = false;
        for (AudioDeviceInfo device : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            for (int encoding : device.getEncodings()) surround |= isSurround(encoding);
        }
        DiagnosticsReporter.Health now = new DiagnosticsReporter.Health(ctx);
        boolean hearing = now.fresh && !now.blocked && now.rmsDb > -90f;
        if (!surround) {
            report(OUTPUT, State.PASS, "Playing in stereo through " + output + ". Nothing to change.", null);
        } else if (hearing) {
            report(OUTPUT, State.PASS, "Playing through " + output + ". Dolby is available, and AdSnooze can still hear.", null);
        } else {
            report(OUTPUT, State.WARN, "Playing through " + output + ", which can switch to Dolby or DTS.",
                    "If AdSnooze can’t hear an app, set TV sound output to Stereo or PCM.");
        }
    }

    private void probeVolume() {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if ("none".equals(Store.string(ctx, "volume_mode", "auto"))) {
            report(VOLUME, State.PASS, "Break Audio is set to Picture Only, so the sound stays as it is.", null);
            return;
        }
        VolumeController volume = SnoozeService.volume();
        int max = am == null ? 0 : am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0 || am.isVolumeFixed() || (volume != null && Boolean.FALSE.equals(volume.streamStatus()))) {
            report(VOLUME, State.WARN, "A soundbar or receiver controls the volume here.",
                    "Keep Break Audio on Auto or Duck. AdSnooze will ask the app to play softer instead.");
        } else {
            report(VOLUME, State.PASS, "AdSnooze can lower the volume and bring it back (now "
                    + am.getStreamVolume(AudioManager.STREAM_MUSIC) + " of " + max + ").", null);
        }
    }

    private void startLiveProbe() {
        boolean allowed = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!SnoozeService.isConnected()) {
            report(LIVE, State.WARN, "Waiting for the AdSnooze service.", "Turn on the service first, then check again.");
            return;
        }
        if (!allowed) {
            report(LIVE, State.WARN, "Waiting for audio permission.", "Choose Allow Audio Capture below, then check again.");
            return;
        }
        if (!SnoozeService.detectionOn(ctx) || !CaptureService.running) {
            report(LIVE, State.WARN, "AdSnooze is in standby, so live audio isn’t being measured yet.",
                    "Choose Start Listening (with a game or show playing) to test live audio and speed.");
            return;
        }
        compatStartMs = SystemClock.elapsedRealtime();
        compatLiveSinceMs = 0L;
        report(LIVE, State.RUN, "Listening to your TV…", null);
    }

    void poll() {
        if (!running()) return;
        long now = SystemClock.elapsedRealtime();
        long elapsed = now - compatStartMs;
        if (!CaptureService.running || !SnoozeService.detectionOn(ctx)) {
            report(LIVE, State.WARN, "AdSnooze turned off during the check.", "Turn on Enable AdSnooze, then check again.");
            return;
        }
        long updated = AudioTap.lastAudioUpdateMs;
        boolean fresh = updated > 0 && (now - updated) < 5_000L;
        if (fresh && AudioTap.captureBlocked) {
            boolean netflix = SnoozeService.isKnownCaptureBlockedApp(SnoozeService.foreground());
            report(LIVE, State.FAIL,
                    netflix ? "Netflix blocks internal TV audio capture (DRM)."
                            : "Something is playing, but its sound is Dolby or copy-protected.",
                    netflix ? "AdSnooze can’t hear Netflix on Android TV — changing TV sound settings won’t bypass its DRM."
                            : "Set TV sound output to Stereo or PCM. If that doesn’t help, this app blocks capture.");
            return;
        }
        float rms = AudioTap.lastRmsDb;
        long secUs = AudioTap.lastSecondUs;
        if (fresh && rms > -90f && secUs > 0) {
            if (compatLiveSinceMs == 0L) compatLiveSinceMs = now;
            if (now - compatLiveSinceMs < COMPAT_EARLY_EXIT_MS && elapsed < COMPAT_MAX_MS) {
                report(LIVE, State.RUN, String.format(Locale.US, "Hearing your TV at %.0f dBFS. Confirming…", rms), null);
                return;
            }
            boolean slow = secUs >= 150_000L;
            report(LIVE, slow ? State.WARN : State.PASS, String.format(Locale.US,
                    "Hearing your TV at %.0f dBFS. Each second of sound takes %.1f ms to check.", rms, secUs / 1000.0),
                    slow ? "Close other apps on the TV for faster detection." : null);
            return;
        }
        compatLiveSinceMs = 0;
        long recentMs = AudioTap.lastLiveAudioMs;
        if (recentMs > 0 && (now - recentMs) <= RECENT_LIVE_WINDOW_MS && elapsed >= COMPAT_EARLY_EXIT_MS) {
            float recentRms = AudioTap.lastLiveRmsDb;
            long recentSecUs = AudioTap.lastLiveSecondUs;
            if (recentRms > -90f && recentSecUs > 0) {
                boolean slow = recentSecUs >= 150_000L;
                report(LIVE, slow ? State.WARN : State.PASS, String.format(Locale.US,
                        "Heard your TV moments ago at %.0f dBFS. Each second of sound takes %.1f ms to check.",
                        recentRms, recentSecUs / 1000.0),
                        slow ? "Close other apps on the TV for faster detection." : null);
                return;
            }
        }
        if (elapsed >= COMPAT_MAX_MS) {
            report(LIVE, State.WARN, "AdSnooze is listening, but the TV was silent.",
                    "Start a game or show, then hold your AdSnooze button or check from Snooze Remote.");
        } else {
            report(LIVE, State.RUN, "Listening to your TV… " + Math.min(10, elapsed / 1000L + 1) + " of 10 seconds", null);
        }
    }

    private static String primaryOutputType(AudioManager am) {
        AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        String fallback = "the TV speakers";
        for (AudioDeviceInfo d : outputs) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_HDMI_EARC || t == AudioDeviceInfo.TYPE_HDMI_ARC
                    || t == AudioDeviceInfo.TYPE_HDMI) return audioDeviceTypeName(t);
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_USB_DEVICE
                    || t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_LINE_DIGITAL) {
                fallback = audioDeviceTypeName(t);
            }
        }
        return fallback;
    }

    private static String audioDeviceTypeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_HDMI_ARC: return "HDMI ARC";
            case AudioDeviceInfo.TYPE_HDMI_EARC: return "HDMI eARC";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "Bluetooth";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB audio";
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return "optical audio";
            case AudioDeviceInfo.TYPE_LINE_ANALOG: return "line out";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "headphones";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "the TV speakers";
            default: return "this TV";
        }
    }

    private static boolean isSurround(int encoding) {
        switch (encoding) {
            case AudioFormat.ENCODING_AC3:
            case AudioFormat.ENCODING_E_AC3:
            case AudioFormat.ENCODING_E_AC3_JOC:
            case AudioFormat.ENCODING_DOLBY_TRUEHD:
            case AudioFormat.ENCODING_DOLBY_MAT:
            case AudioFormat.ENCODING_AC4:
            case AudioFormat.ENCODING_DTS:
            case AudioFormat.ENCODING_DTS_HD: return true;
            default: return false;
        }
    }
}
