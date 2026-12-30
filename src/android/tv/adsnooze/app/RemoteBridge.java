package tv.adsnooze.app;

import android.os.Handler;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** Both transports call from network threads. Only consent and detection run on the main looper. */
final class RemoteBridge implements LanRemoteServer.Backend {
    private final SnoozeService ctx;
    private final Handler main;
    private final Executor worker;
    private final DimController dim;
    private final VolumeController volume;
    private final BooleanSupplier active;
    private final Runnable toggleDetection;
    private final Object compatLock = new Object();
    private CompatChecker compat;
    private volatile Set<String> knownApps = Collections.emptySet();
    private volatile String nativePages;
    private String labeledPkg, foregroundLabel = "";

    RemoteBridge(SnoozeService ctx, Handler main, Executor worker, DimController dim, VolumeController volume,
                 BooleanSupplier active, Runnable toggleDetection) {
        this.ctx = ctx;
        this.main = main;
        this.worker = worker;
        this.dim = dim;
        this.volume = volume;
        this.active = active;
        this.toggleDetection = toggleDetection;
    }

    @Override public void log(String message) { Store.log(ctx, message); }
    @Override public String flagMoment(String kind, String note) { return ctx.flagMoment(kind, note); }
    @Override public String diagJson() { return new DiagnosticsReporter(ctx, 30).json(); }
    @Override public String diagText() { return new DiagnosticsReporter(ctx, 30).text(); }

    @Override public String statusJson(String url) {
        DiagnosticsReporter.Health h = new DiagnosticsReporter.Health(ctx);
        Map<String, Object> data = h.fields();
        data.put("detection_on", h.detection);
        data.put("dimmed", dim.dimmed());
        boolean audioLive = h.fresh && h.rmsDb > -90f;
        data.put("audio_live", audioLive);
        data.put("second_ms", Math.round(h.secondUs / 10.0) / 100.0);
        if (h.fresh && !h.blocked) {
            data.put("p_ad", Math.round(AudioTap.lastProbability * 1000.0) / 1000.0);
            data.put("p_game", Math.round(AudioTap.lastProbGame * 1000.0) / 1000.0);
            data.put("mid_db", Math.round(AudioTap.lastMidDb * 10.0) / 10.0);
            data.put("side_db", Math.round(AudioTap.lastSideDb * 10.0) / 10.0);
            data.put("lr_corr", Math.round(AudioTap.lastLrCorr * 100.0) / 100.0);
            data.put("spec", AudioTap.specSnapshotBase64());
            data.put("hist_ad", intArrayJson(AudioTap.adHistorySnapshot()));
            data.put("hist_game", intArrayJson(AudioTap.gameHistorySnapshot()));
        }
        int darkness = Math.max(90, Math.min(100, Math.round(Store.dimLevel(ctx, OverlayController.DEFAULT_DIM) * 100)));
        int level = volume.quietLevel();
        int max = volume.maxVolume();
        String mode = Store.string(ctx, "volume_mode", "auto");
        data.put("dim_pct", darkness);
        data.put("dim_percent", darkness);
        data.put("dim_badge", Store.intValue(ctx, "dim_badge", 1) == 1);
        data.put("dim_logo", Store.dimLogo(ctx));
        data.put("snooze_halftime", Store.snoozeHalftime(ctx));
        data.put("quiet_vol", level);
        data.put("quiet_level", level);
        data.put("max_vol", max);
        data.put("max_volume", max);
        data.put("audio_action", mode);
        data.put("volume_mode", "none".equals(mode) ? "picture" : mode);
        data.put("auto_arm_enabled", Store.autoArmEnabled(ctx));
        Set<String> armed = Store.autoArmApps(ctx);
        data.put("auto_arm_count", armed.size());
        data.put("auto_arm_apps", armed);
        data.put("foreground_label", label(h.foreground));
        data.put("awake", awake());
        data.put("dimmed_ms", dim.pictureAgeMs());
        data.put("dim_manual", dim.manualAgeMs() > 0);
        data.put("audio_ducking", "System ducking".equals(VolumeController.summary(ctx, volume)));
        data.put("native_pages", nativePages());
        data.put("lan_url", url == null ? "" : url);
        data.put("version", DiagnosticsReporter.rawVersionName(ctx));
        UpdateCoordinator.fields(ctx, data);
        return new JSONObject(data).toString();
    }

    private static JSONArray intArrayJson(int[] vals) {
        JSONArray arr = new JSONArray();
        for (int v : vals) arr.put(v);
        return arr;
    }

    /** Read once: the installed library can't change while this process runs. */
    private String nativePages() {
        if (nativePages == null) nativePages = DiagnosticsReporter.inspectNativeElfAlignment(ctx);
        return nativePages;
    }

    private synchronized String label(String pkg) {
        if (pkg == null) return "";
        if (!pkg.equals(labeledPkg)) {
            foregroundLabel = AppCatalog.label(ctx.getPackageManager(), pkg);
            labeledPkg = pkg;
        }
        return foregroundLabel;
    }

    private boolean awake() { return ctx.getSystemService(PowerManager.class).isInteractive(); }

    @Override public String checkUpdate() { return update(false); }
    @Override public String installUpdate() { return update(true); }

    private String update(boolean install) {
        if (!active.getAsBoolean()) return error("service unavailable");
        String reason = UpdateCoordinator.request(ctx, install);
        return reason == null ? "{\"ok\":true}" : error(reason);
    }

    @Override public String toggleDetect(String url) {
        String result = dispatch(main::post, () -> {
            toggleDetection.run();
            return null;
        });
        return result == null ? statusJson(url) : result;
    }

    @Override public String toggleDim() {
        return dispatch(worker, () -> {
            boolean before = dim.dimmed();
            dim.toggle();
            // The controller ignores a press while asleep and right after an automatic dim. Say so.
            if (dim.dimmed() == before) return error(awake() ? "just dimmed" : "TV is asleep");
            return "{\"ok\":true,\"dimmed\":" + !before + "}";
        });
    }

    /** Starts a check or reads its progress. The phone polls, so nothing here waits for audio. */
    @Override public String compatJson(boolean restart) {
        try {
            synchronized (compatLock) {
                if (restart || compat == null) {
                    compat = new CompatChecker(ctx, null);
                    compat.start();
                } else {
                    compat.poll();
                }
                return new JSONObject().put("ok", true).put("compat", compat.json()).toString();
            }
        } catch (JSONException e) {
            return error("check unavailable");
        }
    }

    @Override public String testDim() {
        return dispatch(worker, () -> dim.testDim() ? "{\"ok\":true}" : error("already dimmed or asleep"));
    }

    @Override public String listInstalledApps() {
        List<AppCatalog.AppEntry> entries = loadApps();
        Set<String> selected = Store.autoArmApps(ctx);
        JSONArray apps = new JSONArray();
        try {
            for (AppCatalog.AppEntry entry : entries) {
                apps.put(new JSONObject().put("package", entry.pkg).put("label", entry.label)
                        .put("streaming", entry.streaming).put("selected", selected.contains(entry.pkg)));
            }
            return new JSONObject().put("ok", true).put("apps", apps)
                    .put("auto_arm_enabled", Store.autoArmEnabled(ctx))
                    .put("auto_arm_apps", new JSONArray(selected)).toString();
        } catch (JSONException e) {
            return error("app list unavailable");
        }
    }

    private List<AppCatalog.AppEntry> loadApps() {
        List<AppCatalog.AppEntry> entries = AppCatalog.load(ctx);
        Set<String> known = new HashSet<>();
        for (AppCatalog.AppEntry entry : entries) known.add(entry.pkg);
        knownApps = known;
        return entries;
    }

    @Override public String setAutoArmApps(String json) {
        try {
            JSONObject request = new JSONObject(json);
            JSONArray apps = request.getJSONArray("auto_arm_apps");
            Boolean enabled = bool(request.has("auto_arm_enabled") ? request.getString("auto_arm_enabled") : null);
            Set<String> selected = new LinkedHashSet<>();
            for (int i = 0; i < apps.length(); i++) selected.add(apps.getString(i));
            // Listing every app takes a slow TV about a second, so each tap reuses the list the phone just loaded.
            if (!knownApps.containsAll(selected)) loadApps();
            if (!knownApps.containsAll(selected)) return error("unknown app");
            return dispatch(worker, () -> {
                if (!Store.saveAutoArmApps(ctx, selected, enabled)) return error("could not save apps");
                SnoozeService.onAutoArmConfigChanged();
                return new JSONObject().put("ok", true).put("auto_arm_apps", new JSONArray(selected))
                        .put("auto_arm_enabled", Store.autoArmEnabled(ctx)).toString();
            });
        } catch (JSONException | IllegalArgumentException e) {
            return error("invalid auto-arm apps");
        }
    }

    @Override public String updateSettings(Map<String, String> params) {
        try {
            Integer darkness = number(params.get("dim_pct"), 90, 100);
            Integer quiet = number(params.get("quiet_vol"), 0, volume.maxVolume());
            String mode = params.get("audio_action");
            Boolean arm = bool(params.get("auto_arm_enabled"));
            Boolean badge = bool(params.get("dim_badge"));
            Boolean logo = bool(params.get("dim_logo"));
            Boolean halftime = bool(params.get("snooze_halftime"));
            if (mode != null && !"auto".equals(mode) && !"none".equals(mode)
                    && !"duck".equals(mode) && !"stream".equals(mode)) return error("invalid audio action");
            if (darkness == null && quiet == null && mode == null && arm == null && badge == null && logo == null && halftime == null) {
                return error("no settings provided");
            }
            return dispatch(worker, () -> {
                boolean changed = mode != null && !mode.equals(Store.string(ctx, "volume_mode", "auto"));
                boolean armChanged = arm != null && arm != Store.autoArmEnabled(ctx);
                if (!Store.savePlaybackSettings(ctx, darkness, quiet, mode, badge, arm, halftime, logo)) {
                    return error("could not save settings");
                }
                if (armChanged) SnoozeService.onAutoArmConfigChanged();
                dim.settingsChanged(changed, quiet != null, darkness != null || badge != null || logo != null);
                return statusJson("");
            });
        } catch (IllegalArgumentException e) {
            return error("invalid settings");
        }
    }

    private static Boolean bool(String value) {
        if (value == null) return null;
        if ("1".equals(value) || "true".equalsIgnoreCase(value)) return true;
        if ("0".equals(value) || "false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException();
    }

    private static Integer number(String value, int min, int max) {
        if (value == null) return null;
        float n = Float.parseFloat(value);
        if (!Float.isFinite(n)) throw new IllegalArgumentException();
        return Math.max(min, Math.min(max, Math.round(n)));
    }

    private String dispatch(Executor executor, Callable<String> action) {
        FutureTask<String> task = new FutureTask<>(() ->
                active.getAsBoolean() ? action.call() : error("service unavailable"));
        try {
            executor.execute(task);
            return task.get(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RejectedExecutionException | ExecutionException | TimeoutException e) {
            log("Remote action failed: " + e.getClass().getSimpleName());
        }
        task.cancel(false);
        return error("service unavailable");
    }

    private static String error(String message) {
        return "{\"ok\":false,\"error\":" + JSONObject.quote(message) + "}";
    }
}
