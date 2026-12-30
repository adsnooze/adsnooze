package tv.adsnooze.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;

/**
 * Holds the MediaProjection and runs AudioTap only while ad detection is on and the screen is awake.
 * When detection is off or the SHIELD sleeps, AudioTap releases AudioRecord completely.
 */
public class CaptureService extends Service {
    static final String EXTRA_RESULT_CODE = "resultCode", EXTRA_DATA = "data";
    static volatile boolean running;
    // Grant changes and worker completion are serialized on the main looper.
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private MediaProjection.Callback callback;
    private AudioTap audioTap;
    // The current capture's failure already reached SnoozeService (so onDestroy doesn't report it twice).
    private boolean failureReported;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Every start must reach startForeground, even one that stops right away (Android 12+ crashes otherwise),
        // so it comes before anything that touches storage.
        boolean foreground = enterForeground();
        Store.installCrashHandler(this);
        if (intent == null) {
            if (projection == null) stopSelf(startId);
            return START_NOT_STICKY;
        }

        // Check the new grant before giving up the current one: a bad start must not kill healthy capture.
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        if (resultCode != Activity.RESULT_OK || data == null) {
            Store.log(this, "capture start without a valid grant (result " + resultCode + ")");
            if (projection == null) captureFailed(startId, "capture start without a grant");
            return START_NOT_STICKY;
        }
        if (projection != null) stopCapture("capture replaced");
        failureReported = false;
        if (!foreground) {
            captureFailed(startId, "capture service couldn't enter the foreground");
            return START_NOT_STICKY;
        }
        try {
            MediaProjection grant = getSystemService(MediaProjectionManager.class).getMediaProjection(resultCode, data);
            if (grant == null) throw new IllegalStateException("no projection granted");
            projection = grant;
            callback = new MediaProjection.Callback() {
                @Override public void onStop() {
                    if (projection == grant) captureFailed(startId, "projection revoked");
                }
            };
            grant.registerCallback(callback, main);
            File dir = dataDir();
            dir.mkdirs();
            PowerManager pm = getSystemService(PowerManager.class);
            audioTap = new AudioTap(this, dir,
                    () -> pm.isInteractive() && SnoozeService.isConnected() && SnoozeService.detectionOn(this));
            audioTap.start(grant, () -> main.post(() -> {
                if (projection == grant) captureFailed(startId, "audio worker stopped");
            }));
            running = true;
            SnoozeService.onCaptureStarted();
            Store.log(this, "capture service ready (data: " + dir + ")");
            new Thread(() -> cleanOldLogs(dir), "cleanup").start();
        } catch (RuntimeException e) {
            captureFailed(startId, "capture startup failed: " + e);
        }
        return START_NOT_STICKY;
    }

    /** Minimal and free of storage I/O, so startForeground runs as early as possible (only a failure is logged). */
    private boolean enterForeground() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel("capture", "AdSnooze", NotificationManager.IMPORTANCE_MIN));
            Notification notif = new Notification.Builder(this, "capture").setContentTitle("AdSnooze")
                    .setContentText("Ready to snooze commercials").setSmallIcon(android.R.drawable.ic_lock_silent_mode).build();
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            return true;
        } catch (RuntimeException e) {
            Store.log(this, "startForeground failed: " + e);
            return false;
        }
    }

    private void captureFailed(int startId, String why) {
        Store.log(this, why);
        failureReported = true;
        stopCapture(why);
        SnoozeService.captureFailed(this, why);
        stopSelf(startId);
    }

    private void stopCapture(String why) {
        running = false;
        if (audioTap != null) {
            audioTap.stop();
            audioTap = null;
        }
        SnoozeService.releaseAutoDim(why);
        MediaProjection old = projection;
        projection = null;
        if (old != null) {
            try { old.unregisterCallback(callback); } catch (RuntimeException e) {
                Store.log(this, "projection callback cleanup failed: " + e);
            }
            callback = null;
            try { old.stop(); } catch (RuntimeException e) {
                Store.log(this, "projection stop failed: " + e);
            }
        }
    }

    private File dataDir() {
        return new File(Store.baseDir(this), "detector");
    }

    private void cleanOldLogs(File dir) {
        try {
            int keepDays = Store.intValue(this, "keep_days", 14);
            long cutoff = System.currentTimeMillis() - keepDays * 86_400_000L;
            File[] files = dir.listFiles();
            if (files == null) return;
            long freed = 0; int n = 0;
            for (File f : files) {
                String name = f.getName();
                boolean old = f.lastModified() < cutoff && (name.startsWith("adnet_") || name.startsWith("raw_")
                        || name.startsWith("audio_") || name.startsWith("ondevice") || name.startsWith("yam_") || name.startsWith("fp_"));
                if (!old) continue;
                long len = f.length();
                if (f.delete()) { freed += len; n++; }
            }
            if (n > 0) Store.log(this, "cleanup: deleted " + n + " old files (" + freed / 1_000_000 + " MB)");
        } catch (RuntimeException ignored) { }
    }

    @Override
    public void onDestroy() {
        if (running || projection != null) {
            Store.log(this, "capture service destroyed while capturing");
            stopCapture("capture service destroyed");
            if (!failureReported) {
                failureReported = true;
                SnoozeService.captureFailed(this, "capture service stopped");
            }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
