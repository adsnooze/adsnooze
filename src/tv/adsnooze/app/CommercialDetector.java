package tv.adsnooze.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Properties;

/**
 * 48 kHz stereo playback capture to 4 Hz (250 ms) dim decisions powered by native Apex-Eff v2.1.
 * Exact digital silence (pause / buffering) is held inside the native engine without advancing state.
 * Use one instance on one stream thread.
 */
public final class CommercialDetector implements AutoCloseable {
    public interface Listener {
        /** Called after each 250 ms block (12,000 stereo frames). dim=true requests a commercial dim. */
        void decision(boolean dim, float commercialProbability);
    }

    /** 12,000 interleaved stereo frames (24,000 samples) = 250 ms at 48 kHz. */
    static final int BLOCK_SAMPLES = 24_000;
    private static final float PCM16_SCALE = 1.0f / 32768.0f;

    private final Listener listener;
    private final float[] pcmBuf = new float[BLOCK_SAMPLES];
    private final float[] out13 = new float[13];
    private long handle;
    private int pcmFill;
    private boolean lastGated;
    private volatile boolean snoozeHalftime;
    private boolean htDim;
    private int htEnterStreak, htExitStreak;

    public CommercialDetector(File modelDir, Listener listener) throws IOException {
        this(modelDir, "detector.properties", listener);
    }

    public CommercialDetector(File modelDir, String propertiesName, Listener listener) throws IOException {
        if (listener == null) throw new IllegalArgumentException("Expected a decision listener");
        Properties config = new Properties();
        try (InputStream in = new FileInputStream(new File(modelDir, propertiesName))) {
            config.load(in);
        }
        String modelName = required(config, "models");
        if (modelName.indexOf(',') >= 0 || modelName.indexOf('/') >= 0 || modelName.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Expected single .aeff model file: " + modelName);
        }
        File modelFile = new File(modelDir, modelName);
        if (!modelFile.isFile() || modelFile.length() <= 0) {
            throw new IOException("Missing or empty model file " + modelFile);
        }
        int policyKind = Integer.parseInt(config.getProperty("policy_kind", String.valueOf(AeffV21Policy.KIND)).trim());
        double[] policy = parsePolicy(config.getProperty("policy", "").trim());
        byte[] blob = Files.readAllBytes(modelFile.toPath());
        long h = AeffNative.create(blob, policyKind, policy);
        if (h == 0L) throw new IOException("Apex-Eff native engine failed to initialize from " + modelName);
        this.handle = h;
        this.listener = listener;
    }

    private static double[] parsePolicy(String raw) {
        if (raw.isEmpty()) return AeffV21Policy.FROZEN;
        String[] parts = raw.split(",", -1);
        if (parts.length != AeffV21Policy.FROZEN.length) {
            throw new IllegalArgumentException("Expected " + AeffV21Policy.FROZEN.length
                    + " policy doubles, got " + parts.length);
        }
        double[] values = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            double v = Double.parseDouble(parts[i].trim());
            if (!Double.isFinite(v)) throw new IllegalArgumentException("Non-finite policy value at " + i);
            values[i] = v;
        }
        return values;
    }

    private static String required(Properties config, String key) {
        String value = config.getProperty(key, "").trim();
        if (value.isEmpty()) throw new IllegalArgumentException("Missing property " + key);
        return value;
    }

    public void accept(short[] interleavedPcm, int offset, int count) {
        if (handle == 0L) throw new IllegalStateException("Detector closed");
        int end = offset + count;
        int pos = offset;
        while (pos < end) {
            int take = Math.min(BLOCK_SAMPLES - pcmFill, end - pos);
            int dst = pcmFill;
            for (int i = 0; i < take; i++) {
                pcmBuf[dst + i] = interleavedPcm[pos + i] * PCM16_SCALE;
            }
            pos += take;
            pcmFill += take;
            if (pcmFill == BLOCK_SAMPLES) {
                pcmFill = 0;
                stepNative();
            }
        }
    }

    public void accept(float[] interleavedPcm, int offset, int count) {
        if (handle == 0L) throw new IllegalStateException("Detector closed");
        int end = offset + count;
        int pos = offset;
        while (pos < end) {
            int take = Math.min(BLOCK_SAMPLES - pcmFill, end - pos);
            System.arraycopy(interleavedPcm, pos, pcmBuf, pcmFill, take);
            pos += take;
            pcmFill += take;
            if (pcmFill == BLOCK_SAMPLES) {
                pcmFill = 0;
                stepNative();
            }
        }
    }

    private void stepNative() {
        int rc = AeffNative.step(handle, pcmBuf, out13);
        if (rc < 0) throw new IllegalStateException("AeffNative.step failed (" + rc + ")");
        lastGated = AeffNative.lastGated(handle) == 1;
        boolean baseDim = (rc == 1);
        boolean dim = snoozeHalftime ? stepHalftime(baseDim) : baseDim;
        float zA = out13[0];
        float prob = (float) (1.0 / (1.0 + Math.exp(-zA)));
        listener.decision(dim, prob);
    }

    /** Opt-in Halftime/Intermission Snooze (default OFF): uses the model's existing p_studio head (0 live G_FD). */
    private boolean stepHalftime(boolean baseDim) {
        if (lastGated) return htDim;
        float pG = out13[2], pR = out13[3], pO = out13[4], pS = out13[5];
        float pA = out13[6], pP = out13[7], pB = out13[8];
        float pLive = pG + pR + pO;
        if (!htDim) {
            if (baseDim) {
                htDim = true;
                htEnterStreak = 0;
                htExitStreak = 0;
            } else if (pS >= 0.65f && pG < 0.10f && pLive < 0.25f) {
                if (++htEnterStreak >= 48) { // 12 s sustained studio desk
                    htDim = true;
                    htEnterStreak = 0;
                    htExitStreak = 0;
                }
            } else {
                htEnterStreak = Math.max(0, htEnterStreak - 2);
            }
        } else {
            if (baseDim) {
                htExitStreak = 0;
            } else {
                boolean inStudioOrBreak = (pS + pA + pP + pB) >= 0.55f && pG < 0.20f && pLive < 0.40f;
                if (inStudioOrBreak) {
                    htExitStreak = 0;
                } else {
                    int need = (pG >= 0.35f || pLive >= 0.55f) ? 2 : 4;
                    if (++htExitStreak >= need) {
                        htDim = false;
                        htExitStreak = 0;
                    }
                }
            }
        }
        return htDim;
    }

    public void setSnoozeHalftime(boolean enabled) {
        if (snoozeHalftime != enabled) {
            snoozeHalftime = enabled;
            htDim = false;
            htEnterStreak = 0;
            htExitStreak = 0;
        }
    }

    boolean lastGated() { return lastGated; }
    float lastZA() { return out13[0]; }
    float lastZBrk() { return out13[1]; }
    float lastPG() { return out13[2]; }
    float lastPS() { return out13[5]; }

    public void reset() {
        pcmFill = 0;
        lastGated = false;
        htDim = false;
        htEnterStreak = 0;
        htExitStreak = 0;
        if (handle != 0L) AeffNative.reset(handle);
    }

    @Override public void close() {
        long h = handle;
        handle = 0L;
        pcmFill = 0;
        lastGated = false;
        if (h != 0L) AeffNative.destroy(h);
    }
}
