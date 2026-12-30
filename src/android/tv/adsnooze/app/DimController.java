package tv.adsnooze.app;

import android.content.Context;
import android.os.Handler;
import android.os.SystemClock;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Arbitration between detector, phone and setup preview on one serial worker. */
final class DimController {
    private final Context ctx;
    private final Handler main;
    private final ScheduledExecutorService worker;
    private final BooleanSupplier asleep;
    private final OverlayController overlay;
    private final VolumeController volume;
    private boolean automatic;
    private volatile long manualAt;
    private volatile long pictureSince;
    private volatile ScheduledFuture<?> preview;
    private long lastAutoDim;
    private long overrideUntil;

    DimController(Context ctx, Handler main, ScheduledExecutorService worker, BooleanSupplier asleep,
                  OverlayController overlay, VolumeController volume) {
        this.ctx = ctx;
        this.main = main;
        this.worker = worker;
        this.asleep = asleep;
        this.overlay = overlay;
        this.volume = volume;
    }

    boolean dimmed() { return pictureSince != 0 || volume.isQuiet(); }

    long manualAgeMs() {
        long start = manualAt;
        return start == 0 || !dimmed() ? 0 : SystemClock.elapsedRealtime() - start;
    }

    long pictureAgeMs() {
        long start = pictureSince;
        return start == 0 ? 0 : SystemClock.elapsedRealtime() - start;
    }

    void detector(Boolean sound, Boolean picture) {
        if (asleep.getAsBoolean()) return;
        boolean wantSound = sound == null ? volume.isQuiet() : sound;
        boolean wantPicture = picture == null ? pictureSince != 0 : picture;
        if (!wantSound && !wantPicture) {
            overrideUntil = 0;
            restore("detector");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now < overrideUntil || !SnoozeService.detectionOn(ctx)) return;
        // A real break supersedes a preview, but never takes over a manual dim.
        if (manualAt != 0 && dimmed()) return;
        cancelPreview();
        automatic = true;
        lastAutoDim = now;
        setPicture(wantPicture, "detector");
        if (wantSound) volume.quiet("detector");
        else volume.restore("detector");
    }

    void releaseAutoDim(String why) {
        if (automatic && !asleep.getAsBoolean()) restore(why);
    }

    void dismissByKey(String keyName) {
        if (asleep.getAsBoolean() || !dimmed()) return;
        long now = SystemClock.elapsedRealtime();
        if (automatic) overrideUntil = now + 30_000;
        restore(automatic ? "Remote key " + keyName + " (override auto-dim)" : "Remote key " + keyName);
    }

    void toggle() {
        if (asleep.getAsBoolean()) return;
        long now = SystemClock.elapsedRealtime();
        if (automatic && now - lastAutoDim < 2500) return;
        if (dimmed()) {
            if (automatic) overrideUntil = now + 30_000;
            restore(automatic ? "Dim button (override auto-dim)" : "Dim button");
        } else {
            cancelPreview();
            automatic = false;
            manualAt = now;
            setPicture(true, "Dim button");
            volume.quiet("Dim button");
        }
    }

    boolean canPreview() {
        return !asleep.getAsBoolean() && (!dimmed() || preview != null);
    }

    boolean testDim() {
        if (!canPreview()) return false;
        cancelPreview();
        setPicture(true, "setup test");
        volume.quiet("setup test");
        preview = worker.schedule(() -> restore("setup test"), 5, TimeUnit.SECONDS);
        return true;
    }

    private void cancelPreview() {
        if (preview != null) preview.cancel(false);
        preview = null;
    }

    void restore(String why) {
        cancelPreview();
        setPicture(false, why);
        volume.restore(why);
        automatic = false;
        manualAt = 0;
    }

    private void setPicture(boolean dark, String why) {
        if (dark == (pictureSince != 0)) return;
        long start = dark ? SystemClock.elapsedRealtime() : 0;
        pictureSince = start;
        if (dark) {
            main.post(() -> {
                if (pictureSince == start && !asleep.getAsBoolean() && !overlay.show(start)) {
                    pictureSince = 0;
                }
            });
        } else {
            main.post(overlay::hide);
        }
        Store.log(ctx, why + (dark ? ": picture dark" : ": picture back"));
    }

    void settingsChanged(boolean mode, boolean quiet, boolean picture) {
        volume.settingsChanged(mode, quiet, pictureSince != 0);
        if (picture) main.post(() -> {
            if (pictureSince != 0 && !asleep.getAsBoolean()) overlay.updateAlpha();
        });
    }
}
