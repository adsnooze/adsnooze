package tv.adsnooze.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Handler;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static android.media.AudioManager.STREAM_MUSIC;

/** Audio changes and recovery are serialized with dim decisions on the service worker. */
final class VolumeController {
    private static final String SAVED = "saved_volume";
    private static final String APPLIED = "applied_quiet";
    private final Context ctx;
    private final AudioManager audio;
    private final Handler main;
    private final ScheduledExecutorService worker;
    private final BooleanSupplier asleep;
    private volatile Boolean streamWorks;
    private volatile boolean quiet;
    private volatile AudioFocusRequest focus;
    private ScheduledFuture<?> modeChange;

    private final AudioDeviceCallback outputs = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) { invalidate(devices); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) { invalidate(devices); }

        private void invalidate(AudioDeviceInfo[] devices) {
            for (AudioDeviceInfo device : devices) {
                if (device.isSink()) streamWorks = null;
            }
        }
    };

    VolumeController(Context ctx, Handler main, ScheduledExecutorService worker, BooleanSupplier asleep) {
        this.ctx = ctx;
        this.main = main;
        this.worker = worker;
        this.asleep = asleep;
        audio = ctx.getSystemService(AudioManager.class);
        audio.registerAudioDeviceCallback(outputs, main);
    }

    void unregister() {
        audio.unregisterAudioDeviceCallback(outputs);
    }

    Boolean streamStatus() { return streamWorks; }
    boolean isQuiet() { return quiet; }

    static String summary(Context ctx, VolumeController volume) {
        String mode = Store.string(ctx, "volume_mode", "auto");
        if ("none".equals(mode)) return "Picture only";
        if ("duck".equals(mode) || ctx.getSystemService(AudioManager.class).isVolumeFixed()
                || (volume != null && (volume.focus != null || Boolean.FALSE.equals(volume.streamWorks)))) {
            return "System ducking";
        }
        return volume != null && Boolean.TRUE.equals(volume.streamWorks) ? "Media volume" : "Auto (media volume)";
    }

    int maxVolume() { return audio.getStreamMaxVolume(STREAM_MUSIC); }

    int quietLevel() {
        return quietLevel(ctx, maxVolume());
    }

    private static int quietLevel(Context ctx, int max) {
        // Keep the original four steps on small scales, use 16 on a 0–100 output.
        int fallback = max > 30 ? Math.round(max * 0.16f) : 4;
        return Math.max(0, Math.min(max, Store.intValue(ctx, "quiet", Store.intValue(ctx, "quiet_vol", fallback))));
    }

    void quiet(String why) {
        if (quiet) return;
        String mode = Store.string(ctx, "volume_mode", "auto");
        if ("none".equals(mode)) return;
        boolean forceStream = "stream".equals(mode);
        if (!"duck".equals(mode) && (!audio.isVolumeFixed() || forceStream) && lower(why, forceStream)) return;
        duck(why);
    }

    private boolean lower(String why, boolean forceStream) {
        int now = audio.getStreamVolume(STREAM_MUSIC);
        int target = Math.min(now, quietLevel());
        int saved = Store.intValue(ctx, SAVED, -1);
        if (saved < 0 || now != Store.intValue(ctx, APPLIED, -1)) saved = now;
        // Persist ownership before touching the stream, including if the process dies during setStreamVolume.
        if (!Store.saveVolume(ctx, saved, target)) return false;
        int applied = now;
        if (now > target) {
            applied = setVolume(ctx, audio, target);
            streamWorks = applied != now;
            if (applied == now && !forceStream) {
                Store.clearVolume(ctx);
                return false;
            }
            if (applied != target) Store.set(ctx, APPLIED, String.valueOf(applied));
        }
        quiet = true;
        Store.log(ctx, why + ": volume " + now + " -> " + applied + ", sound quiet");
        return true;
    }

    private static int setVolume(Context ctx, AudioManager audio, int level) {
        try {
            audio.setStreamVolume(STREAM_MUSIC, level, 0);
        } catch (RuntimeException e) {
            Store.log(ctx, "setStreamVolume failed: " + e);
        }
        return audio.getStreamVolume(STREAM_MUSIC);
    }

    private static void unmute(Context ctx, AudioManager audio) {
        try {
            audio.adjustStreamVolume(STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        } catch (RuntimeException e) {
            Store.log(ctx, "adjustStreamVolume(UNMUTE) failed: " + e);
        }
    }

    private void duck(String why) {
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(change -> {
                    if (change < 0 && focus != null) AudioTap.captureGain = 1f;
                }, main)
                .build();
        int result = audio.requestAudioFocus(request);
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focus = request;
            quiet = true;
            AudioTap.captureGain = duckCompensation();
            Store.log(ctx, why + ": ducked");
        } else {
            Store.log(ctx, why + ": duck refused (" + result + ")");
        }
    }

    private float duckCompensation() {
        try {
            return Math.max(1f, Math.min(20f, Float.parseFloat(Store.string(ctx, "duck_comp", "1"))));
        } catch (NumberFormatException e) {
            return 1f;
        }
    }

    void settingsChanged(boolean modeChanged, boolean quietChanged, boolean pictureDark) {
        if (modeChanged) {
            cancelModeChange();
            if (pictureDark) {
                modeChange = worker.schedule(() -> {
                    modeChange = null;
                    if (asleep.getAsBoolean()) return;
                    restore("audio action changed");
                    quiet("audio action changed");
                }, 800, TimeUnit.MILLISECONDS);
            } else {
                restore("audio action changed");
            }
        } else if (quietChanged && quiet && focus == null && !asleep.getAsBoolean()) {
            int saved = Store.intValue(ctx, SAVED, -1);
            int applied = Store.intValue(ctx, APPLIED, -1);
            if (saved >= 0 && audio.getStreamVolume(STREAM_MUSIC) == applied
                    && (applied == 0 || !audio.isStreamMute(STREAM_MUSIC))) {
                int target = Math.min(saved, quietLevel());
                if (target > 0 && (applied == 0 || audio.isStreamMute(STREAM_MUSIC))) unmute(ctx, audio);
                int level = setVolume(ctx, audio, target);
                if (target > 0 && audio.isStreamMute(STREAM_MUSIC)) unmute(ctx, audio);
                Store.set(ctx, APPLIED, String.valueOf(level));
            }
        }
    }

    private void cancelModeChange() {
        if (modeChange != null) modeChange.cancel(false);
        modeChange = null;
    }

    void restore(String why) {
        cancelModeChange();
        if (!quiet) return;
        if (focus != null) {
            AudioFocusRequest request = focus;
            focus = null;
            AudioTap.captureGain = 1f;
            audio.abandonAudioFocusRequest(request);
            Store.log(ctx, why + ": duck released");
        } else {
            restorePendingVolume(ctx, why, asleep.getAsBoolean());
        }
        quiet = false;
    }

    static void restorePendingVolume(Context ctx, String why, boolean sleeping) {
        int saved = Store.intValue(ctx, SAVED, -1);
        if (saved < 0) return;
        AudioManager audio = ctx.getSystemService(AudioManager.class);
        int now = audio.getStreamVolume(STREAM_MUSIC);
        int applied = Store.intValue(ctx, APPLIED, -1);
        if (applied < 0) applied = Math.min(saved, quietLevel(ctx, audio.getStreamMaxVolume(STREAM_MUSIC)));
        // A route change during sleep can briefly report another output's level.
        if (now == applied && (applied == 0 || !audio.isStreamMute(STREAM_MUSIC))) {
            boolean muted = saved > 0 && (applied == 0 || audio.isStreamMute(STREAM_MUSIC));
            if (muted) unmute(ctx, audio);
            int restored = now == saved ? now : setVolume(ctx, audio, saved);
            if (saved > 0 && audio.isStreamMute(STREAM_MUSIC)) unmute(ctx, audio);
            Store.log(ctx, why + ": restored volume " + now + " -> " + restored + (muted ? " (unmuted)" : ""));
            if (restored == now && saved != now) return;
        } else if (sleeping) {
            Store.log(ctx, why + ": deferring volume restore until wake");
            return;
        } else {
            Store.log(ctx, why + ": volume left at " + now + " (changed while quiet)");
        }
        Store.clearVolume(ctx);
    }
}
