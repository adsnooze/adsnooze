package tv.adsnooze.app;

/** Apex-Eff (v2.1) on-device detector: raw 48 kHz stereo PCM in, dim/undim decision out (one call per 250 ms).
 *  Exact digital silence (pause/buffering) is held inside the engine: no state advances, the last decision repeats. */
public final class AeffNative {
    static { System.loadLibrary("aeff"); }
    private AeffNative() {}
    /** @param blob .aeff model bytes; @param policyKind 0 = hysteresis, 1 = semi-Markov;
     *  @param policy null (built-in defaults) or up to 32 doubles in the order of aeff_jni.c: the 23 v1 decoder fields, then
     *         the v2 wake-up entry rule (wake_ticks, wake_enter_z, wake_hi_ticks, wake_settle), then the v2.1 post-cut fast
     *         exit (pcx_cut, pcx_win, pcx_z, pcx_prog, pcx_ticks). Ship {@link AeffV21Policy#FROZEN}. */
    public static native long create(byte[] blob, int policyKind, double[] policy);
    /** @param pcm 24000 floats = 12000 interleaved L/R frames (250 ms at 48 kHz) in [-1, 1]; @param out optional float[13] raw
     *  outputs [z_a_sharp, z_brk, p_cls[7], p_cuts[3], dark_next]; @return 1 to dim the next 250 ms, -1 on bad arguments */
    public static native int step(long handle, float[] pcm, float[] out);
    /** @return 1 if the last step() held state on a tick of exact digital silence (v2 blobs), else 0 */
    public static native int lastGated(long handle);
    /** Clears all detector state. Call on foreground-app change, screen-off or long idle -- not on short silences. */
    public static native void reset(long handle);
    public static native void destroy(long handle);
}
