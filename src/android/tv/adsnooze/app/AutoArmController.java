package tv.adsnooze.app;

import android.content.Context;
import android.os.Handler;
import android.view.accessibility.AccessibilityEvent;

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Main-looper state machine. Tracks foreground apps and hands ownership to Auto-Start when enabled. */
final class AutoArmController {
    private static final long DEBOUNCE_MS = 1_500L;
    private static final long DISARM_APP_GRACE_MS = 4_000L;
    private static final long DISARM_HOME_GRACE_MS = 60_000L;
    private final Context ctx;
    private final Handler main;
    private final BooleanSupplier asleep;
    private final BiConsumer<Boolean, String> setDetection;
    private final Set<String> launchers;
    private final Runnable evaluate = this::evaluateForeground;
    private final Runnable disarm = this::disarmIfAway;
    private volatile String foreground;
    private String manualOffForPkg;
    private String consentDeclinedForPkg;
    private String pendingConsent;
    private boolean autoArmed;
    private boolean disarmFast;

    AutoArmController(Context ctx, Handler main, BooleanSupplier asleep, BiConsumer<Boolean, String> setDetection) {
        this.ctx = ctx;
        this.main = main;
        this.asleep = asleep;
        this.setDetection = setDetection;
        launchers = AppCatalog.launchers(ctx.getPackageManager());
    }

    String foreground() { return foreground; }

    void onWindowChanged(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.getPackageName() == null) return;
        String pkg = event.getPackageName().toString();
        if (isTransientSystemPackage(pkg)) return;
        foreground = AppCatalog.isLauncher(launchers, pkg) ? null : pkg;
        main.removeCallbacks(evaluate);
        main.postDelayed(evaluate, DEBOUNCE_MS);
    }

    void configChanged() {
        main.removeCallbacks(evaluate);
        if (isAutoArmActive()) {
            if (SnoozeService.detectionOn(ctx)) autoArmed = true;
            main.postDelayed(evaluate, DEBOUNCE_MS);
        } else {
            stopTracking();
        }
    }

    void manualToggle(boolean on) {
        stopTracking();
        if (on) {
            manualOffForPkg = consentDeclinedForPkg = null;
            if (isSelected()) autoArmed = true;
        } else if (isSelected()) {
            manualOffForPkg = foreground;
        }
    }

    void captureStarted() { pendingConsent = null; }

    void captureFailed() {
        if (pendingConsent != null) {
            consentDeclinedForPkg = pendingConsent;
            Store.log(ctx, "auto-arm: suppressing repeat consent prompt for " + pendingConsent);
        }
        stopTracking();
    }

    void reset() {
        main.removeCallbacks(evaluate);
        stopTracking();
        foreground = manualOffForPkg = consentDeclinedForPkg = null;
    }

    private void stopTracking() {
        main.removeCallbacks(disarm);
        autoArmed = false;
        disarmFast = false;
        pendingConsent = null;
    }

    private boolean isAutoArmActive() {
        return Store.autoArmEnabled(ctx) && !Store.autoArmApps(ctx).isEmpty();
    }

    private boolean isSelected() {
        return foreground != null && Store.autoArmEnabled(ctx) && Store.autoArmApps(ctx).contains(foreground);
    }

    private void evaluateForeground() {
        if (asleep.getAsBoolean()) return;
        if (isSelected()) {
            main.removeCallbacks(disarm);
            disarmFast = false;
            if (!foreground.equals(manualOffForPkg)) manualOffForPkg = null;
            if (!foreground.equals(consentDeclinedForPkg)) consentDeclinedForPkg = null;
            if (SnoozeService.detectionOn(ctx)) {
                autoArmed = true;
                return;
            }
            if (manualOffForPkg != null || consentDeclinedForPkg != null) return;
            autoArmed = true;
            pendingConsent = CaptureService.running ? null : foreground;
            setDetection.accept(true, "auto-arm: " + foreground);
        } else {
            manualOffForPkg = consentDeclinedForPkg = pendingConsent = null;
            if (autoArmed) {
                boolean inOtherApp = foreground != null;
                boolean scheduled = main.hasCallbacks(disarm);
                if (!scheduled || (inOtherApp && !disarmFast)) {
                    main.removeCallbacks(disarm);
                    disarmFast = inOtherApp;
                    long grace = inOtherApp ? DISARM_APP_GRACE_MS : DISARM_HOME_GRACE_MS;
                    main.postDelayed(disarm, grace);
                    Store.log(ctx, "auto-arm: left armed apps"
                            + (inOtherApp ? " (" + foreground + "), disarming in 4s" : ", disarming in 60s"));
                }
            }
        }
    }

    private void disarmIfAway() {
        if (!autoArmed || isSelected()) return;
        boolean fast = disarmFast;
        stopTracking();
        if (SnoozeService.detectionOn(ctx)) {
            setDetection.accept(false, fast ? "auto-disarm (switched app)" : "auto-disarm (60s grace elapsed)");
        }
    }

    private boolean isTransientSystemPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.equals(ctx.getPackageName())) return true;
        return "android".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "com.android.permissioncontroller".equals(pkg)
                || "com.google.android.permissioncontroller".equals(pkg)
                || "com.android.packageinstaller".equals(pkg)
                || "com.google.android.packageinstaller".equals(pkg)
                || "com.google.android.gms".equals(pkg)
                || "com.google.android.katniss".equals(pkg)
                || "com.android.inputmethod.latin".equals(pkg)
                || "com.google.android.inputmethod.latin".equals(pkg)
                || "com.android.providers.media".equals(pkg)
                || "com.android.providers.media.module".equals(pkg);
    }
}
