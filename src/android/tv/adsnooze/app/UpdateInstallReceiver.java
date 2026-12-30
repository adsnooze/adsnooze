package tv.adsnooze.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/** Explicit, non-exported receiver for our per-session PackageInstaller callback. */
public final class UpdateInstallReceiver extends BroadcastReceiver {
    static String action(int id) { return "tv.adsnooze.app.INSTALL." + id; }

    @Override public void onReceive(Context ctx, Intent result) {
        int id = result.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (id < 0 || !action(id).equals(result.getAction()) || !UpdateCoordinator.acceptingResult(id)) return;
        int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            try {
                Intent confirm = result.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    UpdateCoordinator.awaitingConfirmation(ctx.getApplicationContext(), id);
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                }
            } catch (RuntimeException unavailable) {
                // Some TVs have no handler for the confirmation intent.
            }
            try {
                ctx.getPackageManager().getPackageInstaller().abandonSession(id);
            } catch (RuntimeException ignored) { }
            UpdateCoordinator.failed(ctx, "Cannot open Android installer");
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            UpdateCoordinator.installed(ctx);
        } else {
            UpdateCoordinator.failed(ctx, "Android installation failed (" + status + ")");
        }
    }
}
