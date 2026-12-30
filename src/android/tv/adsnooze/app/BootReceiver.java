package tv.adsnooze.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

public final class BootReceiver extends BroadcastReceiver {
    private static long lastRun;
    private static String lastAction;

    @Override public void onReceive(Context ctx, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        long now = SystemClock.elapsedRealtime();
        if (action.equals(lastAction) && now - lastRun < 5_000L) return;
        lastAction = action;
        lastRun = now;

        Store.installCrashHandler(ctx);
        boolean stale = SnoozeService.detectionOn(ctx) && !CaptureService.running && !CaptureActivity.isConsentPending();
        if (stale) Store.set(ctx, SnoozeService.DETECT_KEY, "0");
        if (!CaptureService.running) {
            AudioTap.captureBlocked = false;
            AudioTap.lastAudioUpdateMs = 0L;
            AudioTap.lastRmsDb = -96f;
            AudioTap.lastSecondUs = AudioTap.lastBoundaryUs = 0L;
        }
        // A connected service owns recovery, including any already active dim.
        if (!SnoozeService.isConnected()) VolumeController.restorePendingVolume(ctx, "boot watchdog", false);
        Store.log(ctx, "boot watchdog: action=" + action.substring(action.lastIndexOf('.') + 1)
                + " acc_enabled=" + DiagnosticsReporter.isAccessibilityEnabledInSettings(ctx)
                + " acc_bound=" + SnoozeService.isConnected()
                + " capture=" + CaptureService.running + " stale_detect_cleared=" + stale
                + " auto_arm=" + Store.autoArmApps(ctx).size() + " apps");
    }
}
