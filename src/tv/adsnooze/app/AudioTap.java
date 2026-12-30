package tv.adsnooze.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight 48 kHz stereo playback capture feeding CommercialDetector (native Apex-Eff v2.1, 4 Hz).
 * Properly stops and releases AudioRecord whenever detection is off or the screen sleeps,
 * leaving zero AudioFlinger capture sessions open while idle, and recreates AudioRecord
 * from the live MediaProjection when detection turns back on.
 * Lazy-loads the native Apex-Eff model only when detection is active and unloads it when idle
 * (immediately on screen-off, or after IDLE_UNLOAD_MS while awake).
 *
 * Hot-path execution optimizations:
 * - Zero-allocation recycled Block pool between audio-reader and audio-tap worker.
 * - Single-pass pre-gain peak/sumSq measurement fused with branch-free duck gain compensation.
 * - Native exact-silence hold inside libaeff.so: short pauses/buffering freeze state without undimming.
 * - Cached `record` setting check (refreshed every 5 s instead of stat() on external storage every 1 s).
 * - Zero-allocation microsecond latency telemetry (lastSecondUs, lastBoundaryUs) for on-device diagnostics.
 */
final class AudioTap {
    interface Gate { boolean active(); }

    private static final int RATE = 48000, BLOCK = RATE / 4;
    private static final long IDLE_UNLOAD_MS = 30_000L;
    private static final long IDLE_POLL_MS = 5_000L;
    private static final Object WAKE_LOCK = new Object();
    /** Set by SnoozeService while it ducks the playing app: undo the duck so the detector hears normal level. */
    static volatile float captureGain = 1f;
    private static final int MAX_FAILURES = 3;
    private static final long READ_TIMEOUT_MS = 3_000L;
    private static final int QUEUE_BLOCKS = 8;                 // 2 s of audio between reader and inference
    private static final long READER_JOIN_MS = 2_000L;
    private static final int BLOCKS_PER_SECOND = RATE / BLOCK;
    private static final int BLOCKED_AFTER_SEC = 6;
    private static final int LONG_IDLE_RESET_SEC = 10 * 60;    // 10 min pause/idle before wiping engine state
    private static final int MANUAL_RELEASE_TICKS = 12;        // 3 s at 4 Hz
    private static final int SILENT_PEAK_SQ = 16 * 16;         // ~ -66 dBFS
    private static final int SILENCE_OFF_SEC = 30 * 60;
    private static final long SLOW_INFERENCE_MS = 750L;
    private static final long WARN_INTERVAL_MS = 60_000L;
    private static final long RECORD_POLL_MS = 5_000L;

    /** Capture level of the last full second (before captureGain), in dBFS; -96 for digital silence. */
    static volatile float lastRmsDb = -96f;
    /** Latest 250 ms decision, including changes since the last full-second summary. */
    static volatile float lastProbability;
    /** Latest game and studio probabilities from the native detector (0..1). */
    static volatile float lastProbGame = 0f;
    static volatile float lastProbStudio = 0f;
    /** Last full-second stereo Mid/Side levels (dBFS) and L-R correlation (-1..1). */
    static volatile float lastMidDb = -96f;
    static volatile float lastSideDb = -96f;
    static volatile float lastLrCorr = 0f;
    static final FlagHistory flags = new FlagHistory();
    private static final int SPEC_BANDS = 16;          // 16 log-spaced bands (62 Hz - 7.8 kHz)
    private static final int SPEC_FRAMES = 16;         // 2.0 s @ 8 Hz (2 frames / 250 ms block)
    private static final int FFT_N = 512;              // 32 ms @ 16 kHz (3:1 decimated from 48 kHz)
    private static final int HIST_LEN = 30;            // 30 s rolling p(ad) / p(game)
    private static final int[] BAND_EDGES = {2, 3, 4, 6, 8, 11, 15, 20, 27, 36, 48, 64, 85, 112, 148, 196, 252};
    private static final float[] HANN = new float[FFT_N];
    private static final float[] FFT_COS = new float[FFT_N / 2];
    private static final float[] FFT_SIN = new float[FFT_N / 2];
    static {
        for (int i = 0; i < FFT_N; i++) HANN[i] = (float) (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (FFT_N - 1)));
        for (int i = 0; i < FFT_N / 2; i++) {
            double a = -2.0 * Math.PI * i / FFT_N;
            FFT_COS[i] = (float) Math.cos(a);
            FFT_SIN[i] = (float) Math.sin(a);
        }
    }
    private static final Object TELEMETRY_LOCK = new Object();
    private static final byte[] specRing = new byte[SPEC_FRAMES * SPEC_BANDS];
    private static int specPos, specCount;
    private static final int[] histAd = new int[HIST_LEN];
    private static final int[] histGame = new int[HIST_LEN];
    private static int histPos, histCount;
    /** Wall time of the last inference window (rounded ms), kept for SetupActivity health card. */
    static volatile long lastInferenceMs = 0L;
    /** Exact cumulative detector processing time across all 4 blocks of the last second, in microseconds. */
    static volatile long lastSecondUs = 0L;
    /** Exact wall time of the 4th (decision boundary) block of the last second, in microseconds. */
    static volatile long lastBoundaryUs = 0L;
    /** Capture delivers digital zeros while the TV plays: the app blocks capture, or the audio is passed through. */
    static volatile boolean captureBlocked = false;
    /** SystemClock.elapsedRealtime() of the last level update; 0 while capture is idle or stopped. */
    static volatile long lastAudioUpdateMs = 0L;
    /** Most recent non-silent, non-blocked live audio measurement (persists briefly across Home/app pauses). */
    static volatile long lastLiveAudioMs = 0L;
    static volatile float lastLiveRmsDb = -96f;
    static volatile long lastLiveSecondUs = 0L;

    private static final ExecutorService AUDIO = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "audio-tap"));
    private static volatile long resetGeneration;

    static void requestReset() {
        synchronized (WAKE_LOCK) {
            resetGeneration++;
            WAKE_LOCK.notifyAll();
        }
    }

    static void wake() {
        synchronized (WAKE_LOCK) { WAKE_LOCK.notifyAll(); }
    }

    private static void pushSpec(byte[] bands) {
        synchronized (TELEMETRY_LOCK) {
            System.arraycopy(bands, 0, specRing, specPos * SPEC_BANDS, SPEC_BANDS);
            specPos = (specPos + 1) % SPEC_FRAMES;
            if (specCount < SPEC_FRAMES) specCount++;
        }
    }

    static String specSnapshotBase64() {
        byte[] out;
        synchronized (TELEMETRY_LOCK) {
            if (specCount == 0) return "";
            out = new byte[specCount * SPEC_BANDS];
            int start = (specPos - specCount + SPEC_FRAMES) % SPEC_FRAMES;
            for (int i = 0; i < specCount; i++) {
                int src = ((start + i) % SPEC_FRAMES) * SPEC_BANDS;
                System.arraycopy(specRing, src, out, i * SPEC_BANDS, SPEC_BANDS);
            }
        }
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static void pushHist(float pAd, float pGame) {
        int a = Math.max(0, Math.min(100, Math.round(pAd * 100f)));
        int g = Math.max(0, Math.min(100, Math.round(pGame * 100f)));
        synchronized (TELEMETRY_LOCK) {
            histAd[histPos] = a;
            histGame[histPos] = g;
            histPos = (histPos + 1) % HIST_LEN;
            if (histCount < HIST_LEN) histCount++;
        }
    }

    private static int[] snapshotRing(int[] ring, int pos, int count) {
        int[] out = new int[count];
        int start = (pos - count + ring.length) % ring.length;
        for (int i = 0; i < count; i++) out[i] = ring[(start + i) % ring.length];
        return out;
    }

    static int[] adHistorySnapshot() {
        synchronized (TELEMETRY_LOCK) { return snapshotRing(histAd, histPos, histCount); }
    }

    static int[] gameHistorySnapshot() {
        synchronized (TELEMETRY_LOCK) { return snapshotRing(histGame, histPos, histCount); }
    }

    /** Recycled 0.25 s PCM block carrying its sequence number and read-time duck compensation. */
    private static final class Block {
        final short[] pcm;
        long seq;
        float gain;
        Block(short[] pcm) { this.pcm = pcm; }
    }

    private static final Block POISON_BLOCK = new Block(new short[0]);

    private static final class CaptureSession {
        final AudioRecord rec;
        final int bufferFrames;
        final long pollSleepMaxMs;
        final ArrayBlockingQueue<Block> queue = new ArrayBlockingQueue<>(QUEUE_BLOCKS);
        final ArrayBlockingQueue<Block> free = new ArrayBlockingQueue<>(QUEUE_BLOCKS + 2);
        final Object queueLock = new Object();
        final AtomicInteger dropped = new AtomicInteger();
        volatile boolean open = true;
        volatile RuntimeException error;
        volatile long lastProgressMs;
        Thread thread;

        CaptureSession(AudioRecord rec) {
            this.rec = rec;
            int frames;
            try {
                frames = rec.getBufferSizeInFrames();
            } catch (RuntimeException e) {
                frames = 0;
            }
            bufferFrames = Math.max(0, frames);
            long bufMs = Math.max(20L, bufferFrames * 1000L / RATE);
            pollSleepMaxMs = Math.min(25L, Math.max(5L, bufMs / 4));
            lastProgressMs = SystemClock.elapsedRealtime();
        }
    }

    private final Context context;
    private final File dir;
    private final Gate gate;
    private volatile boolean running;

    private CaptureSession session;
    private boolean quarantined;
    private long expectedSeq;
    private CommercialDetector detector;
    private long generation;
    private boolean dark;
    private int manualGameStreak;
    private final SimpleDateFormat tf = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final SimpleDateFormat df = new SimpleDateFormat("yyyyMMdd", Locale.US);
    private FileWriter csv;
    private String csvDay;
    private boolean cachedRecord;
    private long lastRecordCheckMs = -RECORD_POLL_MS;
    private boolean decisionFired;
    private long accumAcceptNs;
    private long lastTickNs;
    private long lastSlowLogMs = -WARN_INTERVAL_MS, lastDropLogMs = -WARN_INTERVAL_MS, lastGapLogMs = -WARN_INTERVAL_MS;
    private int levelBlocks, peakSq, zeroWhileActiveSec, silenceSec, inactiveSec, pausedZeroSec;
    private boolean seenAudio, idleResetPending;
    private long sumSq, levelSamples;
    private long lSqSum, rSqSum, mSqSum, sSqSum, lrDotSum, stereoFrames;
    private final float[] fftRe = new float[FFT_N];
    private final float[] fftIm = new float[FFT_N];
    private final float[] specDb = new float[SPEC_BANDS];
    private final byte[] specBands = new byte[SPEC_BANDS];
    private float specFloorDb = -52f, specCeilDb = -12f;

    AudioTap(Context context, File dir, Gate gate) {
        this.context = context;
        this.dir = dir;
        this.gate = gate;
    }

    void start(MediaProjection projection, Runnable onStopped) {
        running = true;
        AUDIO.execute(() -> {
            try {
                if (!running) return;
                if (!Models.install(context)) {
                    Store.log(context, "model install failed; stopping audio tap");
                    return;
                }
                loop(projection);
            } catch (RuntimeException | LinkageError e) {
                Store.log(context, "audio tap stopped: " + e);
            } finally {
                running = false;
                try {
                    closeSession();
                    unloadDetector("stopped");
                    closeCsv();
                    resetLevels();
                } finally {
                    onStopped.run();
                }
            }
        });
    }

    void stop() {
        running = false;
        wake();
    }

    boolean isCurrent(long decisionGeneration) {
        return running && decisionGeneration == resetGeneration;
    }

    private boolean active() {
        return isCurrent(generation) && gate.active();
    }

    private void waitForWake(long ms) {
        synchronized (WAKE_LOCK) {
            if (!isCurrent(generation)) return;
            try { WAKE_LOCK.wait(ms); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                running = false;
            }
        }
    }

    private void openRecord(MediaProjection proj) {
        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build();
        int minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufBytes = minBuf > 0 ? Math.max(BLOCK * 4 * 4, minBuf * 2) : BLOCK * 4 * 4;
        AudioRecord r = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(bufBytes)
                .setAudioPlaybackCaptureConfig(cfg)
                .build();
        CaptureSession s;
        try {
            if (!active()) {
                r.release();
                return;
            }
            r.startRecording();
            if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("recorder did not start");
            }
            s = new CaptureSession(r);
        } catch (RuntimeException e) {
            try { r.stop(); } catch (RuntimeException ignored) { }
            try { r.release(); } catch (RuntimeException ignored) { }
            throw e;
        }
        Thread t = new Thread(() -> readLoop(s), "audio-reader");
        s.thread = t;
        session = s;
        expectedSeq = 0L;
        t.start();
        Store.log(context, "audio capture opened (48k stereo, " + (s.bufferFrames * 4) + " B actual, "
                + bufBytes + " B requested, poll <= " + s.pollSleepMaxMs + " ms)");
    }

    private void closeSession() {
        CaptureSession s = session;
        session = null;
        expectedSeq = 0L;
        if (s == null) return;
        s.open = false;
        Thread t = s.thread;
        boolean stopped = false;
        if (t != null) {
            t.interrupt();
            joinQuietly(t, READER_JOIN_MS);
            if (t.isAlive()) {
                Store.log(context, "audio reader didn't stop within " + READER_JOIN_MS + " ms; stopping recorder");
                try { s.rec.stop(); } catch (RuntimeException ignored) { }
                stopped = true;
                joinQuietly(t, READER_JOIN_MS);
            }
            if (t.isAlive()) {
                Store.log(context, "audio reader wedged after stop; quarantining recorder");
                quarantined = true;
                return;
            }
        }
        if (!stopped) {
            try { s.rec.stop(); } catch (RuntimeException ignored) { }
        }
        try { s.rec.release(); } catch (RuntimeException ignored) { }
        drainQueue(s);
        Store.log(context, "audio capture released");
    }

    private static void joinQuietly(Thread t, long ms) {
        boolean interrupted = Thread.interrupted();
        long deadline = SystemClock.elapsedRealtime() + ms;
        for (long left = ms; t.isAlive() && left > 0; left = deadline - SystemClock.elapsedRealtime()) {
            try {
                t.join(left);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static void drainQueue(CaptureSession s) {
        synchronized (s.queueLock) {
            for (Block b; (b = s.queue.poll()) != null; ) recycle(s, b);
        }
    }

    private static void recycle(CaptureSession s, Block b) {
        if (b != null && b != POISON_BLOCK && b.pcm.length == BLOCK * 2) s.free.offer(b);
    }

    private void readLoop(CaptureSession s) {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); } catch (RuntimeException ignored) { }
        Block blk = null;
        long nextSeq = 0L;
        try {
            while (s.open) {
                if (blk == null) {
                    blk = s.free.poll();
                    if (blk == null) blk = new Block(new short[BLOCK * 2]);
                }
                short[] buf = blk.pcm;
                int got = 0;
                long deadline = SystemClock.elapsedRealtime() + READ_TIMEOUT_MS;
                while (s.open && got < buf.length) {
                    int n = s.rec.read(buf, got, buf.length - got, AudioRecord.READ_NON_BLOCKING);
                    if (n < 0) throw new IllegalStateException("AudioRecord.read returned " + n);
                    got += n;
                    if (got == buf.length) break;
                    if (SystemClock.elapsedRealtime() >= deadline) throw new IllegalStateException("audio read timed out");
                    long needMs = (buf.length - got) * 1000L / (RATE * 2);
                    long sleepMs = Math.min(s.pollSleepMaxMs, Math.max(5L, needMs));
                    Thread.sleep(sleepMs);
                }
                if (got < buf.length) break;
                blk.seq = nextSeq++;
                blk.gain = captureGain;
                Block ready = blk;
                blk = null;
                synchronized (s.queueLock) {
                    if (!s.queue.offer(ready)) {
                        Block old = s.queue.poll();
                        if (old != null) {
                            recycle(s, old);
                            s.dropped.incrementAndGet();
                        }
                        s.queue.offer(ready);
                    }
                }
                s.lastProgressMs = SystemClock.elapsedRealtime();
            }
        } catch (InterruptedException e) {
            // closeSession()
        } catch (Throwable e) {
            if (s.open) {
                s.error = e instanceof RuntimeException ? (RuntimeException) e : new IllegalStateException(e);
                synchronized (s.queueLock) {
                    while (!s.queue.offer(POISON_BLOCK)) {
                        Block old = s.queue.poll();
                        if (old != null) recycle(s, old);
                    }
                }
            }
        }
    }

    private Block nextBlock(CaptureSession s) {
        RuntimeException err = s.error;
        if (err != null) throw err;
        if (SystemClock.elapsedRealtime() - s.lastProgressMs >= READ_TIMEOUT_MS) {
            throw new IllegalStateException("audio reader stalled");
        }
        Block blk;
        try {
            blk = s.queue.poll(100, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
            return null;
        }
        err = s.error;
        if (err != null) {
            if (blk != null) recycle(s, blk);
            throw err;
        }
        if (blk == POISON_BLOCK) throw new IllegalStateException("audio reader stopped");
        if (blk == null) {
            Thread t = s.thread;
            if (t != null && !t.isAlive()) {
                RuntimeException late = s.error;
                throw late != null ? late : new IllegalStateException("audio reader exited");
            }
        }
        return blk;
    }

    private CommercialDetector loadDetector() {
        try {
            File modelDir = Models.modelDir(context);
            if (!new File(modelDir, "detector.properties").exists()) {
                Store.log(context, "adnet detector.properties missing");
                return null;
            }
            long t0 = SystemClock.elapsedRealtime();
            CommercialDetector detector = new CommercialDetector(modelDir, this::decision);
            detector.setSnoozeHalftime(Store.snoozeHalftime(context));
            Store.log(context, "Apex-Eff v2.1 detector loaded (" + (SystemClock.elapsedRealtime() - t0) + " ms)");
            return detector;
        } catch (Throwable e) {
            Store.log(context, "Apex-Eff detector failed to load: " + e);
            return null;
        }
    }

    private boolean isRecordEnabled() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastRecordCheckMs >= RECORD_POLL_MS) {
            lastRecordCheckMs = now;
            cachedRecord = Store.intValue(context, "record", 0) == 1;
            CommercialDetector d = detector;
            if (d != null) d.setSnoozeHalftime(Store.snoozeHalftime(context));
        }
        return cachedRecord;
    }

    private void decision(boolean dim, float prob) {
        decisionFired = true;
        if (!active()) return;
        lastProbability = prob;
        CommercialDetector d = detector;
        lastProbGame = d != null ? d.lastPG() : 0f;
        lastProbStudio = d != null ? d.lastPS() : 0f;
        boolean gated = d != null && d.lastGated();
        if (dim != dark) {
            dark = dim;
            manualGameStreak = 0;
            Store.log(context, String.format(Locale.US, "apex: %s p=%.3f z=%.2f [%d.%01dms/s] [ACTIVE]",
                    dim ? "DIM" : "BRIGHT", prob, d != null ? d.lastZA() : 0f,
                    lastSecondUs / 1000L, (lastSecondUs % 1000L) / 100L));
            SnoozeService.fromDevice(this, generation, dim);
        } else if (!dim && !gated && SnoozeService.manualDimAgeMs() >= 15_000) {
            if (prob <= 0.20f) {
                if (++manualGameStreak >= MANUAL_RELEASE_TICKS) {
                    manualGameStreak = 0;
                    Store.log(context, String.format(Locale.US, "apex: BRIGHT (auto-release manual dim) p=%.3f [ACTIVE]", prob));
                    SnoozeService.fromDevice(this, generation, false);
                }
            } else {
                manualGameStreak = 0;
            }
        } else if (!gated) {
            manualGameStreak = 0;
        }
        if (!isRecordEnabled()) {
            closeCsv();
            return;
        }
        try {
            Date t = new Date();
            String day = df.format(t);
            if (!day.equals(csvDay)) {
                if (csv != null) csv.close();
                File af = new File(dir, "adnet_" + day + ".csv");
                boolean fresh = !af.exists();
                csv = new FileWriter(af, true);
                if (fresh) csv.write("time,dim,prob,z_a,z_brk,p_g,p_s,gated\n");
                csvDay = day;
            }
            csv.write(String.format(Locale.US, "%s,%d,%.4f,%.3f,%.3f,%.3f,%.3f,%d\n",
                    tf.format(t), dim ? 1 : 0, prob,
                    d != null ? d.lastZA() : 0f, d != null ? d.lastZBrk() : 0f,
                    d != null ? d.lastPG() : 0f, d != null ? d.lastPS() : 0f, gated ? 1 : 0));
            csv.flush();
        } catch (IOException ignored) { }
    }

    private void closeCsv() {
        if (csv == null) return;
        try { csv.close(); } catch (IOException ignored) { }
        csv = null;
        csvDay = null;
    }

    private void unloadDetector(String why) {
        if (detector == null) return;
        try { detector.close(); } catch (Throwable ignored) { }
        detector = null;
        Store.log(context, "Apex-Eff detector unloaded (" + why + ")");
    }

    private void resetDetector(String why) {
        SnoozeService.releaseAutoDim(why);
        dark = false;
        manualGameStreak = 0;
        accumAcceptNs = 0L;
        lastTickNs = 0L;
        if (detector != null) detector.reset();
    }

    private void resetLevels() {
        levelBlocks = 0;
        peakSq = 0;
        sumSq = 0L;
        levelSamples = 0L;
        lSqSum = rSqSum = mSqSum = sSqSum = lrDotSum = stereoFrames = 0L;
        zeroWhileActiveSec = 0;
        silenceSec = 0;
        inactiveSec = 0;
        pausedZeroSec = 0;
        seenAudio = false;
        idleResetPending = false;
        accumAcceptNs = 0L;
        lastTickNs = 0L;
        lastAudioUpdateMs = 0L;
        lastInferenceMs = 0L;
        lastSecondUs = 0L;
        lastBoundaryUs = 0L;
        lastLiveAudioMs = 0L;
        lastLiveRmsDb = -96f;
        lastLiveSecondUs = 0L;
        lastRmsDb = -96f;
        lastProbability = 0f;
        lastProbGame = 0f;
        lastProbStudio = 0f;
        lastMidDb = -96f;
        lastSideDb = -96f;
        lastLrCorr = 0f;
        specFloorDb = -52f;
        specCeilDb = -12f;
        synchronized (TELEMETRY_LOCK) {
            specPos = specCount = histPos = histCount = 0;
        }
        flags.clear();
        captureBlocked = false;
    }

    /** Compute 2 frames (8 Hz) of 16-band log-spaced spectrum from pre-gain 48 kHz stereo PCM. */
    private void analyzeSpectrum(short[] block, int len) {
        // 2 windows per 250 ms block (at frames 2000 and 8000), decimated 3:1 -> 16 kHz (512 samples = 32 ms)
        final int totalFrames = len / 2;
        final int spanFrames = FFT_N * 3;
        if (totalFrames < spanFrames) return;
        for (int w = 0; w < 2; w++) {
            final int startFrame = w == 0
                    ? Math.min(totalFrames - spanFrames, totalFrames / 6)
                    : Math.max(0, totalFrames - spanFrames - totalFrames / 6);
            for (int k = 0; k < FFT_N; k++) {
                int idx = (startFrame + k * 3) * 2;
                float mono = (block[idx] + block[idx + 1]) * (0.5f / 32768f);
                fftRe[k] = mono * HANN[k];
                fftIm[k] = 0f;
            }
            // Bit-reversal permutation
            for (int i = 1, j = 0; i < FFT_N; i++) {
                int bit = FFT_N >> 1;
                for (; (j & bit) != 0; bit >>= 1) j ^= bit;
                j ^= bit;
                if (i < j) {
                    float tr = fftRe[i]; fftRe[i] = fftRe[j]; fftRe[j] = tr;
                }
            }
            // Iterative Radix-2 Cooley-Tukey FFT
            for (int size = 2; size <= FFT_N; size <<= 1) {
                int half = size >> 1, step = FFT_N / size;
                for (int i = 0; i < FFT_N; i += size) {
                    for (int k = 0, tw = 0; k < half; k++, tw += step) {
                        float wr = FFT_COS[tw], wi = FFT_SIN[tw];
                        int u = i + k, v = u + half;
                        float tr = wr * fftRe[v] - wi * fftIm[v];
                        float ti = wr * fftIm[v] + wi * fftRe[v];
                        fftRe[v] = fftRe[u] - tr;
                        fftIm[v] = fftIm[u] - ti;
                        fftRe[u] += tr;
                        fftIm[u] += ti;
                    }
                }
            }
            float frameMax = -90f, frameMin = 0f;
            for (int b = 0; b < SPEC_BANDS; b++) {
                int lo = BAND_EDGES[b], hi = BAND_EDGES[b + 1];
                float energy = 0f;
                for (int k = lo; k < hi; k++) {
                    float r = fftRe[k], im = fftIm[k];
                    energy += r * r + im * im;
                }
                float rms = (float) Math.sqrt(energy / Math.max(1, hi - lo)) / (FFT_N * 0.25f);
                // +0.8 dB/band tilt so vocals, whistles & treble sparkle alongside bass/crowd
                float vDb = rms > 1e-6f ? (float) (20.0 * Math.log10(rms)) + b * 0.8f : -96f;
                specDb[b] = vDb;
                if (vDb > frameMax) frameMax = vDb;
                if (vDb > -90f && vDb < frameMin) frameMin = vDb;
            }
            if (frameMax > -80f) {
                // Fast-attack / slow-release AGC to keep broadcast EQ & spectrogram super expressive
                specCeilDb = frameMax > specCeilDb ? specCeilDb + (frameMax - specCeilDb) * 0.35f
                        : specCeilDb + (frameMax - specCeilDb) * 0.03f;
                float targetFloor = Math.max(-72f, Math.min(specCeilDb - 24f, frameMin - 4f));
                specFloorDb = specFloorDb + (targetFloor - specFloorDb) * 0.06f;
            }
            float span = Math.max(18f, specCeilDb - specFloorDb);
            for (int b = 0; b < SPEC_BANDS; b++) {
                float norm = (specDb[b] - specFloorDb) / span;
                if (norm <= 0f) specBands[b] = 0;
                else if (norm >= 1f) specBands[b] = 99;
                else specBands[b] = (byte) Math.round(Math.pow(norm, 1.35) * 99.0);
            }
            pushSpec(specBands);
        }
    }

    /** Single-pass pre-gain peak/sumSq/stereo measurement fused with duck gain compensation, then detector accept(). */
    private void process(Block blk, AudioManager am) {
        final short[] block = blk.pcm;
        final int len = block.length;
        // Analyze pre-gain 16-band spectrum before duck compensation mutates PCM
        analyzeSpectrum(block, len);
        int peak = peakSq;
        long sq = 0L, lSq = 0L, rSq = 0L, mSq = 0L, sSq = 0L, lrDot = 0L;
        final float g = blk.gain;
        if (g == 1f) {
            for (int i = 0; i + 1 < len; i += 2) {
                final int l = block[i], r = block[i + 1];
                final int lp = l * l, rp = r * r;
                if (lp > peak) peak = lp;
                if (rp > peak) peak = rp;
                sq += lp + rp;
                lSq += lp;
                rSq += rp;
                lrDot += (long) l * r;
                final int m = (l + r) >> 1, s = (l - r) >> 1;
                mSq += (long) m * m;
                sSq += (long) s * s;
            }
        } else {
            for (int i = 0; i + 1 < len; i += 2) {
                final int l = block[i], r = block[i + 1];
                final int lp = l * l, rp = r * r;
                if (lp > peak) peak = lp;
                if (rp > peak) peak = rp;
                sq += lp + rp;
                lSq += lp;
                rSq += rp;
                lrDot += (long) l * r;
                final int m = (l + r) >> 1, s = (l - r) >> 1;
                mSq += (long) m * m;
                sSq += (long) s * s;
                final int sl = Math.round(l * g), sr = Math.round(r * g);
                block[i] = (short) (sl > 32767 ? 32767 : (sl < -32768 ? -32768 : sl));
                block[i + 1] = (short) (sr > 32767 ? 32767 : (sr < -32768 ? -32768 : sr));
            }
        }
        peakSq = peak;
        sumSq += sq;
        levelSamples += len;
        lSqSum += lSq;
        rSqSum += rSq;
        mSqSum += mSq;
        sSqSum += sSq;
        lrDotSum += lrDot;
        stereoFrames += len / 2;
        boolean secBoundary = ++levelBlocks >= BLOCKS_PER_SECOND;
        if (secBoundary) endOfSecond(am);

        if (!active()) return;
        if (sq == 0L && (!seenAudio || idleResetPending || (captureBlocked && !dark))) {
            accumAcceptNs = 0L;
            lastProbability = 0f;
            lastProbGame = 0f;
            lastProbStudio = 0f;
            if (secBoundary) {
                pushHist(0f, 0f);
                flags.record(System.currentTimeMillis(), SnoozeService.dimmed(), 0f, 0f, 0f, lastRmsDb);
            }
            return;
        }
        if (sq > 0L) {
            seenAudio = true;
            if (idleResetPending) {
                idleResetPending = false;
                Store.log(context, "Apex-Eff detector reset (audio resumed after long idle/blocked silence)");
                resetDetector("audio resumed after idle");
            }
        }
        decisionFired = false;
        long t0 = System.nanoTime();
        detector.accept(block, 0, len);
        long dtNs = System.nanoTime() - t0;
        accumAcceptNs += dtNs;
        lastTickNs = dtNs;
        if (secBoundary && decisionFired) {
            if (isCurrent(generation)) {
                pushHist(lastProbability, detector.lastPG());
                flags.record(System.currentTimeMillis(), SnoozeService.dimmed(),
                        lastProbability, detector.lastPG(), detector.lastPS(), lastRmsDb);
            }
            long totalUs = accumAcceptNs / 1_000L;
            long tickUs = lastTickNs / 1_000L;
            accumAcceptNs = 0L;
            lastSecondUs = totalUs;
            lastBoundaryUs = tickUs;
            if (lastRmsDb > -90f && !captureBlocked && totalUs > 0L) {
                lastLiveAudioMs = SystemClock.elapsedRealtime();
                lastLiveRmsDb = lastRmsDb;
                lastLiveSecondUs = totalUs;
            }
            long dtMs = (totalUs + 500L) / 1_000L;
            lastInferenceMs = dtMs;
            long nowMs = SystemClock.elapsedRealtime();
            if (dtMs > SLOW_INFERENCE_MS && nowMs - lastSlowLogMs >= WARN_INTERVAL_MS) {
                lastSlowLogMs = nowMs;
                Store.log(context, "slow inference: " + dtMs + " ms/s (tick=" + tickUs + " us)");
            }
        }
    }

    private void endOfSecond(AudioManager am) {
        double rms = Math.sqrt(sumSq / (double) Math.max(1L, levelSamples));
        float rmsDb = rms > 1e-6 ? (float) (20.0 * Math.log10(rms / 32768.0)) : -96f;
        double frames = Math.max(1.0, stereoFrames);
        double mRms = Math.sqrt(mSqSum / frames);
        double sRms = Math.sqrt(sSqSum / frames);
        float midDb = mRms > 1e-6 ? (float) (20.0 * Math.log10(mRms / 32768.0)) : -96f;
        float sideDb = sRms > 1e-6 ? (float) (20.0 * Math.log10(sRms / 32768.0)) : -96f;
        double lrNorm = Math.sqrt((double) lSqSum * (double) rSqSum);
        float lrCorr = lrNorm > 1e-6 ? (float) Math.max(-1.0, Math.min(1.0, lrDotSum / lrNorm)) : 0f;
        int peak = peakSq;
        levelBlocks = 0;
        peakSq = 0;
        sumSq = 0L;
        levelSamples = 0L;
        lSqSum = rSqSum = mSqSum = sSqSum = lrDotSum = stereoFrames = 0L;
        long now = SystemClock.elapsedRealtime();
        lastRmsDb = rmsDb;
        lastMidDb = midDb;
        lastSideDb = sideDb;
        lastLrCorr = lrCorr;
        lastAudioUpdateMs = now;
        boolean live = active();

        if (peak > 0) {
            zeroWhileActiveSec = 0;
            inactiveSec = 0;
            pausedZeroSec = 0;
            if (captureBlocked) {
                captureBlocked = false;
                Store.log(context, "audio capture signal restored (rms=" + Math.round(rmsDb) + " dBFS)");
                if (live) SnoozeService.onCaptureStatusChanged(false);
            }
        } else if (isMediaPlaybackActive(am)) {
            inactiveSec = 0;
            pausedZeroSec = 0;
            if (++zeroWhileActiveSec >= BLOCKED_AFTER_SEC && !captureBlocked) {
                captureBlocked = true;
                if (!dark) idleResetPending = true;
                Store.log(context, "audio capture blocked or Dolby passthrough: "
                        + BLOCKED_AFTER_SEC + "s of digital zeros while media active");
                if (live) SnoozeService.onCaptureStatusChanged(true);
            }
        } else {
            zeroWhileActiveSec = 0;
            if (seenAudio && !idleResetPending && ++pausedZeroSec >= LONG_IDLE_RESET_SEC) {
                idleResetPending = true;
                Store.log(context, "audio idle for " + (LONG_IDLE_RESET_SEC / 60)
                        + "m (no playback); pausing detector until sound resumes");
            }
            if (captureBlocked && ++inactiveSec >= BLOCKED_AFTER_SEC) {
                captureBlocked = false;
                inactiveSec = 0;
                Store.log(context, "audio playback paused; clearing blocked warning");
                if (live) SnoozeService.onCaptureStatusChanged(false);
            }
        }

        if (peak < SILENT_PEAK_SQ) {
            if (++silenceSec >= SILENCE_OFF_SEC) {
                silenceSec = 0;
                if (live) {
                    Store.log(context, "30 min continuous silence: turning detection off");
                    SnoozeService.autoOff(this, generation, "30 min silence");
                }
            }
        } else {
            silenceSec = 0;
        }

        CaptureSession s = session;
        int dropped = s != null ? s.dropped.get() : 0;
        if (dropped > 0 && now - lastDropLogMs >= WARN_INTERVAL_MS) {
            lastDropLogMs = now;
            s.dropped.addAndGet(-dropped);
            Store.log(context, "inference behind: dropped " + dropped + " audio blocks (0.25 s each)");
        }
    }

    private static boolean isMediaPlaybackActive(AudioManager am) {
        try {
            return am != null && am.isMusicActive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void loop(MediaProjection projection) {
        PowerManager pm = context.getSystemService(PowerManager.class);
        AudioManager am = context.getSystemService(AudioManager.class);
        long idleSinceMs = 0L;
        int failures = 0;
        boolean wasActive = false;
        generation = resetGeneration;
        while (running) {
            if (quarantined) return;
            if (!gate.active()) {
                generation = resetGeneration;
                failures = 0;
                if (wasActive) {
                    closeSession();
                    if (quarantined) return;
                    resetDetector("capture idle");
                    closeCsv();
                    resetLevels();
                    idleSinceMs = SystemClock.elapsedRealtime();
                    wasActive = false;
                }
                long waitMs = IDLE_POLL_MS;
                if (detector != null) {
                    long remaining = IDLE_UNLOAD_MS - (SystemClock.elapsedRealtime() - idleSinceMs);
                    if (!pm.isInteractive()) unloadDetector("screen off");
                    else if (remaining <= 0) unloadDetector("idle");
                    else waitMs = Math.min(waitMs, remaining);
                }
                synchronized (WAKE_LOCK) {
                    if (!gate.active()) waitForWake(waitMs);
                }
                continue;
            }

            wasActive = true;
            if (generation != resetGeneration) {
                generation = resetGeneration;
                failures = 0;
                closeSession();
                if (quarantined) return;
                resetDetector("detector reset");
                resetLevels();
            }
            if (detector == null) {
                detector = loadDetector();
                if (!active()) continue;
                if (detector == null) {
                    if (++failures >= MAX_FAILURES) return;
                    waitForWake(1000L);
                    continue;
                }
                failures = 0;
            }
            if (!active()) continue;
            CaptureSession s;
            Block blk;
            try {
                if (session == null) openRecord(projection);
                s = session;
                if (s == null || (blk = nextBlock(s)) == null) continue;
            } catch (RuntimeException e) {
                closeSession();
                if (quarantined) return;
                if (!active()) continue;
                Store.log(context, "audio capture failed: " + e);
                resetDetector("audio capture failed");
                resetLevels();
                if (++failures >= MAX_FAILURES) return;
                waitForWake(1000L);
                continue;
            }
            failures = 0;
            try {
                if (blk.seq != expectedSeq) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastGapLogMs >= WARN_INTERVAL_MS) {
                        lastGapLogMs = now;
                        Store.log(context, "audio discontinuity (skipped " + (blk.seq - expectedSeq)
                                + " blocks): resetting detector");
                    }
                    resetDetector("audio drop gap");
                    resetLevels();
                }
                expectedSeq = blk.seq + 1;
                if (active()) process(blk, am);
            } finally {
                recycle(s, blk);
            }
        }
    }
}
