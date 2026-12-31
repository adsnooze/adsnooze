package tv.adsnooze.app;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/** Owns service lifetime, capture consent and the ordering of power and detector events. */
public class SnoozeService extends AccessibilityService {
    static final String DETECT_KEY = "detect_on";
    private static final String ACTION_AUTO = "tv.adsnooze.app.AUTO_DIM";
    private static volatile SnoozeService instance;
    private static volatile Boolean cachedDetectOn;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private AutoArmController autoArm;
    private OverlayController overlay;
    private VolumeController volume;
    private DimController dim;
    private PhoneRemote remote;
    private RemoteButtonController remoteButton;
    private ConnectivityManager.NetworkCallback netCallback;
    private boolean screenRegistered, autoRegistered, swallowBackUp;
    // Main announces sleep immediately. Only the worker can finish a wake after restoring audio.
    private volatile long sleepGeneration, recoveredGeneration;

    static boolean dimmed() {
        SnoozeService s = instance;
        return s != null && s.dim.dimmed();
    }

    String flagMoment(String kind, String note) {
        if (instance != this) return "{\"ok\":false,\"error\":\"service unavailable\"}";
        String env = DiagnosticsReporter.audioEnvironment(this,
                CaptureService.running && AudioTap.lastAudioUpdateMs > 0 && !AudioTap.captureBlocked);
        String base = note == null ? "" : note.trim();
        String enriched = base.isEmpty() ? "env: " + env : base + " | env: " + env;
        if (enriched.length() > 512) enriched = enriched.substring(0, 512);
        return AudioTap.flags.flagMoment(kind, enriched, dim.dimmed(), AudioTap.lastProbability, AudioTap.lastRmsDb,
                Build.MODEL, DiagnosticsReporter.rawVersionName(this), autoArm.foreground(),
                message -> Store.logPrivate(this, message));
    }

    private final Runnable updateTick = new Runnable() {
        @Override public void run() {
            if (instance != SnoozeService.this) return;
            runWorker(() -> {
                if (!sleepInProgress() && !dim.dimmed()) UpdateCoordinator.daily(SnoozeService.this);
            });
            main.postDelayed(this, 30 * 60_000L);
        }
    };

    static boolean isConnected() { return instance != null; }
    static boolean detectionOn(Context ctx) {
        Boolean cached = cachedDetectOn;
        if (cached != null) return cached;
        boolean on = Store.intValue(ctx, DETECT_KEY, 0) == 1;
        cachedDetectOn = on;
        return on;
    }

    static void forceStopCapture(Context ctx) {
        cachedDetectOn = false;
        Store.set(ctx, DETECT_KEY, "0");
        AudioTap.requestReset();
        try { ctx.stopService(new Intent(ctx, CaptureService.class)); } catch (RuntimeException ignored) { }
    }

    static String foreground() {
        SnoozeService s = instance;
        return s == null ? null : s.autoArm.foreground();
    }

    static VolumeController volume() {
        SnoozeService s = instance;
        return s == null ? null : s.volume;
    }

    static RelayRemoteClient.Pairing phonePairing() {
        SnoozeService s = instance;
        return s == null ? null : s.remote.pairing();
    }

    static void requestPairCode() {
        SnoozeService s = instance;
        if (s != null) s.remote.requestPairCode();
    }

    static String lanRemoteUrl() {
        SnoozeService s = instance;
        return s == null ? null : s.remote.lanUrl();
    }

    static boolean remoteRunning() {
        SnoozeService s = instance;
        return s != null && s.remote.running();
    }

    static boolean setRemoteEnabled(Context ctx, boolean enabled) {
        if (!Store.set(ctx, "lan_remote", enabled ? "1" : "0")) return false;
        SnoozeService s = instance;
        if (s != null) {
            s.remote.sync();
        }
        return true;
    }

    static boolean resetPhonePairing(Context ctx) {
        SnoozeService s = instance;
        if (s != null) {
            s.remote.resetPairing();
            return true;
        }
        return Store.saveRelayPairing(ctx, null, null);
    }

    static void onAutoArmConfigChanged() {
        SnoozeService s = instance;
        if (s != null) s.main.post(() -> {
            if (instance == s) s.autoArm.configChanged();
        });
    }

    static void toggleDetectionFromUi() {
        SnoozeService s = instance;
        if (s != null) s.toggleDetection("dashboard");
    }

    static boolean enableDetectionFromUi(String why) {
        SnoozeService s = instance;
        if (s == null) return false;
        s.autoArm.manualToggle(true);
        s.setDetection(true, why);
        return true;
    }

    private void toggleDetection(String why) {
        boolean on = !detectionOn(this);
        autoArm.manualToggle(on);
        setDetection(on, why);
    }

    static boolean runTestDim() {
        SnoozeService s = instance;
        return s != null && s.dim.canPreview() && s.runWorker(s.dim::testDim);
    }

    static void startKeyLearn(RemoteButtonController.LearnListener listener) {
        SnoozeService s = instance;
        if (s != null && s.remoteButton != null) s.remoteButton.startLearn(listener);
    }

    static void cancelKeyLearn() {
        SnoozeService s = instance;
        if (s != null && s.remoteButton != null) s.remoteButton.cancelLearn();
    }

    static long manualDimAgeMs() {
        SnoozeService s = instance;
        return s == null ? 0 : s.dim.manualAgeMs();
    }

    static void fromDevice(AudioTap source, long generation, boolean dim) {
        SnoozeService s = instance;
        if (s != null) s.runWorker(() -> {
            if (source.isCurrent(generation) && detectionOn(s)) s.dim.detector(dim, dim);
        });
    }

    static void releaseAutoDim(String why) {
        SnoozeService s = instance;
        if (s != null) s.runWorker(() -> s.dim.releaseAutoDim(why));
    }

    private boolean runWorker(Runnable action) {
        try {
            worker.execute(() -> { if (instance == this) action.run(); });
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private boolean sleepInProgress() {
        return instance != this || sleepGeneration != recoveredGeneration
                || !getSystemService(PowerManager.class).isInteractive();
    }

    private final BroadcastReceiver autoReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String sound = intent.getStringExtra("sound"), picture = intent.getStringExtra("picture");
            runWorker(() -> dim.detector(sound == null ? null : "quiet".equals(sound),
                    picture == null ? null : "dark".equals(picture)));
        }
    };

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                sleepGeneration++;
                autoArm.reset();
                if (remoteButton != null) remoteButton.reset();
                String why = "TV going to sleep";
                if (detectionOn(context)) saveDetection(false, why);
                runWorker(() -> dim.restore(why));
                overlay.destroy();
                AudioTap.requestReset();
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                long waking = sleepGeneration;
                runWorker(() -> {
                    if (waking != sleepGeneration) return;
                    if (!volume.isQuiet() && getSystemService(PowerManager.class).isInteractive()) {
                        VolumeController.restorePendingVolume(context, "TV on", false);
                    }
                    recoveredGeneration = waking;
                });
                AudioTap.wake();
                if (remote != null) remote.reconnectNow();
            }
        }
    };

    private void registerCompat(BroadcastReceiver r, IntentFilter f) {
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(r, f);
    }

    private void registerDebugReceiver(BroadcastReceiver r, IntentFilter f) {
        // Allow adb shell to drive test builds, without accepting broadcasts from ordinary apps.
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, "android.permission.DUMP", null, Context.RECEIVER_EXPORTED);
        else registerReceiver(r, f, "android.permission.DUMP", null);
    }

    @Override
    protected void onServiceConnected() {
        Store.installCrashHandler(this);
        if (instance == this) return;
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        overlay = new OverlayController(this, main);
        volume = new VolumeController(this, main, worker, this::sleepInProgress);
        dim = new DimController(this, main, worker, this::sleepInProgress, overlay, volume);
        autoArm = new AutoArmController(this, main, this::sleepInProgress, this::setDetection);
        remote = new PhoneRemote(this, new RemoteBridge(this, main, worker, dim, volume,
                () -> instance == this, () -> toggleDetection("lan_remote")));
        remoteButton = new RemoteButtonController(this, main,
                () -> runWorker(dim::toggle), this::openSetupActivity);
        instance = this;
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerCompat(screen, f);
        screenRegistered = true;
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm != null) {
                netCallback = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) {
                        if (remote != null) remote.reconnectNow();
                    }
                };
                cm.registerDefaultNetworkCallback(netCallback);
            }
        } catch (RuntimeException ignored) {
            netCallback = null;
        }
        if (Store.intValue(this, "debug_hooks", 0) == 1) {
            registerDebugReceiver(autoReceiver, new IntentFilter(ACTION_AUTO));
            autoRegistered = true;
        }
        if (detectionOn(this) && !CaptureService.running) {
            if (CaptureActivity.isConsentPending()) {
                main.postDelayed(consentWatchdog, 30_000);
            } else {
                saveDetection(false, "capture lost on restart");
                Toast.makeText(this, "AdSnooze detection paused after restart — turn on when ready", Toast.LENGTH_SHORT).show();
            }
        }
        Store.log(this, "AdSnooze service connected");
        runWorker(() -> {
            if (!sleepInProgress()) VolumeController.restorePendingVolume(this, "AdSnooze restarted", false);
        });
        remote.sync();
        main.postDelayed(updateTick, 30_000L);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (instance == this) autoArm.onWindowChanged(event);
    }

    static boolean isWakeKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_GUIDE:
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                return true;
            default:
                return false;
        }
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        if (instance != this || event == null) return false;
        if (remoteButton != null && remoteButton.onKeyEvent(event)) return true;
        int code = event.getKeyCode();
        boolean isBack = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE;
        if (isBack && event.getAction() == KeyEvent.ACTION_UP && swallowBackUp) {
            swallowBackUp = false;
            return true;
        }
        if (isBack && event.getAction() == KeyEvent.ACTION_DOWN) swallowBackUp = false;
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                && dim != null && dim.pictureAgeMs() > 0 && isWakeKey(code)) {
            String keyName = RemoteButtonController.friendlyKeyName(code);
            runWorker(() -> dim.dismissByKey(keyName));
            if (isBack) {
                swallowBackUp = true;
                return true;
            }
        }
        return false;
    }

    private void openSetupActivity() {
        try {
            Intent i = new Intent(this, SetupActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);
        } catch (RuntimeException e) {
            Store.log(this, "couldn't open AdSnooze from remote button: " + e.getMessage());
        }
    }

    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        if (instance == this) {
            instance = null;
            cachedDetectOn = false;
            Store.set(this, DETECT_KEY, "0");
            AudioTap.requestReset();
            if (CaptureService.running) {
                try { stopService(new Intent(this, CaptureService.class)); } catch (RuntimeException ignored) { }
            }
        }
        if (netCallback != null) {
            try {
                ConnectivityManager cm = getSystemService(ConnectivityManager.class);
                if (cm != null) cm.unregisterNetworkCallback(netCallback);
            } catch (RuntimeException ignored) { }
            netCallback = null;
        }
        if (screenRegistered) unregisterReceiver(screen);
        if (autoRegistered) unregisterReceiver(autoReceiver);
        if (remote != null) remote.close();
        if (remoteButton != null) remoteButton.reset();
        if (autoArm != null) autoArm.reset();
        if (overlay != null) overlay.destroy();
        if (volume != null) volume.unregister();
        main.removeCallbacksAndMessages(null);
        // Shut down from the worker so pending audio restoration cannot be discarded with delayed tasks.
        worker.execute(() -> {
            try {
                if (volume != null) volume.restore("service disconnected");
            } finally {
                worker.shutdown();
            }
        });
        super.onDestroy();
    }

    private void saveDetection(boolean on, String why) {
        if (!on) main.removeCallbacks(consentWatchdog);
        boolean wasOn = detectionOn(this);
        cachedDetectOn = on;
        if (on && !wasOn) Store.set(this, "detect_on_since", String.valueOf(System.currentTimeMillis()));
        Store.set(this, DETECT_KEY, on ? "1" : "0");
        Store.log(this, "ad detection turned " + (on ? "on" : "off") + " (" + why + ")");
    }

    private final Runnable consentWatchdog = new Runnable() {
        @Override public void run() {
            if (instance != SnoozeService.this || !detectionOn(SnoozeService.this) || CaptureService.running) return;
            // Consent can remain pending longer than one watchdog interval.
            if (CaptureActivity.isConsentPending()) main.postDelayed(this, 30_000);
            else captureFailed(SnoozeService.this, "capture consent timed out");
        }
    };

    private void setDetection(boolean on, String why) {
        saveDetection(on, why);
        if (on) {
            AudioTap.wake();
            if (!CaptureService.running) {
                main.removeCallbacks(consentWatchdog);
                main.postDelayed(consentWatchdog, 30_000);
                if (!CaptureActivity.launch(this)) captureFailed(this, "couldn't open capture consent");
            }
        } else {
            releaseAutoDim("ad detection off");
            AudioTap.requestReset();
        }
    }

    static void autoOff(AudioTap source, long generation, String why) {
        SnoozeService s = instance;
        if (s != null) s.main.post(() -> {
            if (instance == s && source.isCurrent(generation) && detectionOn(s)) {
                s.autoArm.reset();
                s.setDetection(false, why);
            }
        });
    }

    static void onCaptureStarted() {
        SnoozeService s = instance;
        if (s != null) {
            s.main.removeCallbacks(s.consentWatchdog);
            s.autoArm.captureStarted();
        }
    }

    static void captureFailed(Context context, String why) {
        SnoozeService s = instance;
        if (s != null) {
            s.main.removeCallbacks(s.consentWatchdog);
            s.autoArm.captureFailed();
        }
        if (!detectionOn(context)) return;
        if (s == null) Store.set(context, DETECT_KEY, "0");
        else s.saveDetection(false, why);
    }

    private long lastCaptureAlertMs = -1;
    private String lastCaptureAlertPackage;

    static boolean isKnownCaptureBlockedApp(String pkg) {
        return "com.netflix.ninja".equals(pkg) || "com.netflix.mediaclient".equals(pkg);
    }

    static void onCaptureStatusChanged(boolean blocked) {
        SnoozeService s = instance;
        if (!blocked || s == null) return;
        s.main.post(() -> {
            if (instance != s) return;
            long now = SystemClock.elapsedRealtime();
            String pkg = s.autoArm.foreground();
            if (s.lastCaptureAlertMs >= 0 && now - s.lastCaptureAlertMs < 300_000
                    && Objects.equals(pkg, s.lastCaptureAlertPackage)) return;
            s.lastCaptureAlertMs = now;
            s.lastCaptureAlertPackage = pkg;
            String msg = isKnownCaptureBlockedApp(pkg)
                    ? "Netflix blocks TV audio capture (DRM) — AdSnooze can't hear Netflix"
                    : "AdSnooze can't hear audio — switch TV/box audio to Stereo/PCM, or this app blocks capture";
            Toast.makeText(s, msg, Toast.LENGTH_LONG).show();
        });
    }
}
