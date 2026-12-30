package tv.adsnooze.app;

import java.util.ArrayDeque;
import java.util.UUID;
import java.util.function.Consumer;

/** Only numeric detector summaries cross from inference to the remote. Never retain a capture block. */
final class FlagHistory {
    private static final int SECONDS = 60;
    private final ArrayDeque<Tick> ticks = new ArrayDeque<>(SECONDS);

    private static final class Tick {
        final long time;
        final boolean dim;
        final double ad, game, studio, rms;

        Tick(long time, boolean dim, float ad, float game, float studio, float rms) {
            this.time = time;
            this.dim = dim;
            this.ad = probability(ad);
            this.game = probability(game);
            this.studio = probability(studio);
            this.rms = level(rms);
        }

        void appendTo(StringBuilder json) {
            json.append("{\"ts_ms\":").append(time).append(",\"dim\":").append(dim)
                    .append(",\"p_ad\":").append(ad).append(",\"p_game\":").append(game)
                    .append(",\"p_studio\":").append(studio).append(",\"rms_dbfs\":").append(rms).append('}');
        }
    }

    private static double probability(float p) {
        return Float.isFinite(p) ? Math.round(p * 10000.0) / 10000.0 : 0.0;
    }

    private static double level(float rms) {
        return Float.isFinite(rms) ? Math.round(rms * 10.0) / 10.0 : -96.0;
    }

    synchronized void record(long time, boolean dim, float ad, float game, float studio, float rms) {
        if (!ticks.isEmpty() && time < ticks.getLast().time) ticks.clear(); // clock moved backwards
        if (ticks.size() == SECONDS) ticks.removeFirst();
        ticks.addLast(new Tick(time, dim, ad, game, studio, rms));
    }

    synchronized void clear() { ticks.clear(); }

    // Copy references only. Neither JSON formatting nor event logging holds up inference.
    private synchronized Tick[] snapshot() {
        return ticks.toArray(new Tick[0]);
    }

    String flagMoment(String kind, String note, boolean dim, float ad, float rms,
                      String model, String version, String app, Consumer<String> log) {
        kind = kind == null ? "" : kind.trim();
        if (kind.isEmpty() || "auto".equals(kind)) kind = dim ? "false_dim" : "missed_ad";
        if (!kind.matches("[a-z_]{1,32}")) return "{\"ok\":false,\"error\":\"Invalid flag kind\"}";
        if (note != null && note.length() > 512) note = note.substring(0, 512);
        long now = System.currentTimeMillis();
        Tick[] recent = snapshot();
        String id = "flg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        StringBuilder json = new StringBuilder(6400);
        json.append("{\"ok\":true,\"id\":\"").append(id).append("\",\"ts_utc_ms\":").append(now)
                .append(",\"source\":\"phone_remote\",\"kind\":\"").append(kind)
                .append("\",\"tv_name\":\"\",\"device_model\":\"").append(LanRemoteServer.jsonEscape(model))
                .append("\",\"app_version\":\"").append(LanRemoteServer.jsonEscape(version))
                .append("\",\"model_version\":\"apex-eff-v2.1\",\"active_app\":\"").append(LanRemoteServer.jsonEscape(app))
                .append("\",\"dim_at_flag\":").append(dim).append(",\"fused_prob_at_flag\":").append(probability(ad))
                .append(",\"rms_dbfs_at_flag\":").append(level(rms))
                .append(",\"note\":\"").append(LanRemoteServer.jsonEscape(note))
                .append("\",\"game_id\":null,\"recent_ticks\":[");
        boolean first = true;
        for (Tick tick : recent) {
            if (tick.time > now || now - tick.time >= SECONDS * 1000L) continue;
            if (!first) json.append(',');
            tick.appendTo(json);
            first = false;
        }
        log.accept("flag " + id + " " + kind);
        return json.append("]}").toString();
    }
}
