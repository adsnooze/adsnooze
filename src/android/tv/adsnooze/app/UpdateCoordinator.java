package tv.adsnooze.app;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.security.GeneralSecurityException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** One process-wide updater. Service, TV and remote callers never wait for network or model I/O. */
final class UpdateCoordinator {
    private static final String DEFAULT_UPDATE_URL =
            "https://releases.adsnooze.tv/latest.json";
    private static final String LAST = "last_update_check_ms";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> new Thread(r, "updates"));
    private static boolean busy;
    private static int pendingSession = -1;
    private static volatile UpdateManifest.Apk offer;
    private static volatile String source = "", detail = "";
    static volatile String state = "idle";
    static volatile int progress;

    private static String endpoint(Context ctx) {
        return UpdateManifest.endpoint(Store.string(ctx, "update_url", DEFAULT_UPDATE_URL));
    }

    private static boolean allowed(Context ctx, boolean automatic) {
        return !SnoozeService.dimmed() && (!automatic || SnoozeService.isConnected())
                && ctx.getSystemService(PowerManager.class).isInteractive();
    }

    static void daily(Context ctx) {
        long now = System.currentTimeMillis();
        long last;
        try {
            last = Long.parseLong(Store.string(ctx, LAST, "0"));
        } catch (NumberFormatException invalid) {
            last = 0;
        }
        if (last > 0 && last <= now && now - last < TimeUnit.DAYS.toMillis(1)) return;
        request(ctx, false, true);
    }

    /** Returns an immediate rejection reason, or null once queued. */
    static String request(Context ctx, boolean install) {
        return request(ctx, install, false);
    }

    private static synchronized String request(Context context, boolean install, boolean automatic) {
        Context ctx = context.getApplicationContext();
        if (busy || "ready_to_install".equals(state)) return "An update is in progress";
        String url = endpoint(ctx);
        if (!url.equals(source)) {
            source = url;
            offer = null;
            state = "idle";
            detail = "";
        }
        if (url.isEmpty()) return "Updates disabled";
        if (!allowed(ctx, automatic)) return "TV dimmed or asleep";
        UpdateManifest.Apk apk = offer;
        if (install && apk == null) return "Check for an update first";
        busy = true;
        progress = 0;
        detail = "";
        state = install ? "downloading" : "checking";
        if (!install) offer = null;
        WORKER.execute(() -> {
            try {
                UpdateIO io = new UpdateIO(() -> allowed(ctx, automatic), () -> url.equals(endpoint(ctx)));
                io.check();
                if (install) {
                    AppUpdater.install(ctx, apk, io);
                } else {
                    if (!Store.set(ctx, LAST, Long.toString(System.currentTimeMillis())))
                        throw new IOException("Cannot persist update check");
                    check(ctx, url, io);
                }
            } catch (UpdateIO.IntegrityException mismatch) {
                if (install) offer = null;
                failed(ctx, "Update failed integrity check");
            } catch (InterruptedIOException interrupted) {
                failed(ctx, "Update interrupted or timed out");
            } catch (GeneralSecurityException invalid) {
                if (install) offer = null;
                failed(ctx, "Update signature or package verification failed");
            } catch (Exception | LinkageError | StackOverflowError failure) {
                // Network exceptions and JSON errors may contain private URLs. Never forward their messages.
                failed(ctx, "Update " + state + " failed (" + failure.getClass().getSimpleName() + ")");
            } finally {
                synchronized (UpdateCoordinator.class) { busy = false; }
            }
        });
        return null;
    }

    private static void check(Context ctx, String url, UpdateIO io) throws Exception {
        UpdateManifest release = UpdateManifest.parse(io.manifest(url));
        release.verify(AppUpdater.releaseKey(ctx));
        io.check();
        long current = AppUpdater.installedVersion(ctx);
        UpdateManifest.Apk next = release.apk.available(current, Build.VERSION.SDK_INT) ? release.apk : null;
        Store.log(ctx, next == null ? "No compatible app update" : "App update available: " + next.name);
        try {
            ModelUpdater.apply(ctx, release.models, current, io);
        } catch (Exception | LinkageError failure) {
            offer = next;
            failed(ctx, failure instanceof UpdateIO.IntegrityException ? "Model update failed integrity check"
                    : "Model update failed (" + failure.getClass().getSimpleName() + ")");
            return;
        }
        offer = next;
        if (offer == null) detail = "Up to date";
        state = offer == null ? "idle" : "available";
    }

    static synchronized void awaitingConfirmation(Context ctx, int id) {
        if (pendingSession == id) return;
        pendingSession = id;
        state = "ready_to_install";
        new Handler(Looper.getMainLooper()).postDelayed(() -> expireSession(ctx, id), TimeUnit.MINUTES.toMillis(10));
    }

    private static synchronized void expireSession(Context ctx, int id) {
        if (pendingSession != id) return;
        failed(ctx, "Installer confirmation timed out");
        try {
            ctx.getPackageManager().getPackageInstaller().abandonSession(id);
        } catch (RuntimeException ignored) { }
    }

    static synchronized boolean acceptingResult(int id) {
        // A receiver may cold-start the process after the installer took the foreground.
        return pendingSession == id || (pendingSession == -1 && !busy && "idle".equals(state));
    }

    static void permissionNeeded(Context ctx) {
        String prompt = "Allow AdSnooze under Install unknown apps, then choose Install again";
        detail = prompt;
        state = "available";
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(ctx, prompt, Toast.LENGTH_LONG).show());
    }

    static synchronized void failed(Context ctx, String why) {
        pendingSession = -1;
        detail = why;
        state = "error";
        Store.log(ctx, why);
    }

    static synchronized void installed(Context ctx) {
        pendingSession = -1;
        offer = null;
        detail = "Installed";
        state = "idle";
        Store.log(ctx, "App update installed");
    }

    static UpdateManifest.Apk available(Context ctx) {
        return source.equals(endpoint(ctx)) ? offer : null;
    }

    static String summary(Context ctx) {
        String url = endpoint(ctx);
        if (url.isEmpty()) return "Updates disabled";
        if (!url.equals(source)) return "Check for updates";
        UpdateManifest.Apk apk = offer;
        if ("downloading".equals(state)) return "Downloading " + progress + "%";
        if ("ready_to_install".equals(state)) return "Confirm installation on TV";
        if ("checking".equals(state)) return "Checking for updates…";
        if ("verifying".equals(state)) return "Verifying APK…";
        if (!detail.isEmpty()) return detail;
        return apk == null ? "Check for updates" : "v" + apk.name + " available";
    }

    static void fields(Context ctx, Map<String, Object> data) {
        UpdateManifest.Apk apk = available(ctx);
        data.put("update_available", apk != null);
        data.put("update_version", apk == null ? "" : apk.name);
        data.put("update_state", source.equals(endpoint(ctx)) ? state : "idle");
        data.put("update_progress", progress);
        data.put("update_status", summary(ctx));
        data.put("models_version", Models.version(ctx));
    }
}
