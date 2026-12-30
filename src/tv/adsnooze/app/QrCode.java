package tv.adsnooze.app;

import java.nio.charset.StandardCharsets;

/**
 * Zero-dependency pure-Java ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level L, Versions 1–5,
 * supporting up to 106 UTF-8 bytes). Produces an exact scannable matrix with Reed-Solomon GF(256)
 * error correction, finder/alignment/timing/format patterns, and full 8-mask penalty evaluation.
 */
public final class QrCode {
    private static final int[] DATA_CODEWORDS = {0, 19, 34, 55, 80, 108};
    private static final int[] EC_CODEWORDS   = {0,  7, 10, 15, 20,  26};
    private static final int[] ALIGN_CENTER   = {0,  0, 18, 22, 26,  30};
    private static final int ECC_L_FORMAT_BITS = 1; // ISO/IEC 18004: L = 01
    private static final int GF_POLY = 0x11D;       // x^8 + x^4 + x^3 + x^2 + 1
    private static final int FORMAT_BCH_POLY = 0x537;
    private static final int FORMAT_XOR_MASK = 0x5412;

    public final int version;
    public final int size;
    public final int mask;
    private final boolean[][] modules;

    private QrCode(int version, int mask, boolean[][] modules) {
        this.version = version;
        this.size = modules.length;
        this.mask = mask;
        this.modules = modules;
    }

    /** True if module (x, y) is dark; false if light or outside bounds. */
    public boolean get(int x, int y) {
        return x >= 0 && y >= 0 && x < size && y < size && modules[y][x];
    }

    /**
     * Renders the QR matrix with a quiet zone into a packed ARGB pixel array of size
     * {@code (size + 2 * quietModules) * modulePx} squared, ready for {@code Bitmap.createBitmap}.
     */
    public int[] renderArgb(int modulePx, int quietModules, int darkArgb, int lightArgb) {
        if (modulePx <= 0) throw new IllegalArgumentException("modulePx must be positive");
        if (quietModules < 0) throw new IllegalArgumentException("quietModules must be non-negative");
        int totalModules = size + quietModules * 2;
        int dim = totalModules * modulePx;
        int[] pixels = new int[dim * dim];
        for (int py = 0; py < dim; py++) {
            int my = py / modulePx - quietModules;
            int rowOff = py * dim;
            for (int px = 0; px < dim; px++) {
                int mx = px / modulePx - quietModules;
                pixels[rowOff + px] = get(mx, my) ? darkArgb : lightArgb;
            }
        }
        return pixels;
    }

    /** Encodes a UTF-8 string into an ISO/IEC 18004 QR code (Byte mode, ECC-L, Versions 1–5). */
    public static QrCode encode(String text) {
        if (text == null) throw new IllegalArgumentException("text must not be null");
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        int version = pickVersion(payload.length);
        byte[] data = buildDataCodewords(payload, DATA_CODEWORDS[version]);
        byte[] ec = reedSolomon(data, EC_CODEWORDS[version]);
        byte[] all = new byte[data.length + ec.length];
        System.arraycopy(data, 0, all, 0, data.length);
        System.arraycopy(ec, 0, all, data.length, ec.length);

        int size = 17 + 4 * version;
        boolean[][] base = new boolean[size][size];
        boolean[][] isFunc = new boolean[size][size];
        drawFunctionPatterns(base, isFunc, version);
        drawCodewords(base, isFunc, all);

        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] bestModules = null;
        for (int m = 0; m < 8; m++) {
            boolean[][] cand = applyMask(base, isFunc, m);
            drawFormatBits(cand, isFunc, m);
            int p = penaltyScore(cand);
            if (p < bestPenalty) {
                bestPenalty = p;
                bestMask = m;
                bestModules = cand;
            }
        }
        return new QrCode(version, bestMask, bestModules);
    }

    private static int pickVersion(int byteLen) {
        for (int v = 1; v < DATA_CODEWORDS.length; v++) {
            // 4-bit mode + 8-bit length = 12 bits; terminator is 0..4 bits so max payload = dataCodewords - 2.
            if (byteLen <= DATA_CODEWORDS[v] - 2) return v;
        }
        throw new IllegalArgumentException("QR payload too long: " + byteLen + " bytes (max 106)");
    }

    private static byte[] buildDataCodewords(byte[] payload, int dataCap) {
        int capBits = dataCap * 8;
        byte[] out = new byte[dataCap];
        int bitPos = 0;
        bitPos = appendBits(out, bitPos, 0x4, 4);               // Byte mode indicator
        bitPos = appendBits(out, bitPos, payload.length, 8);    // 8-bit char count (V1-V9)
        for (byte b : payload) bitPos = appendBits(out, bitPos, b & 0xFF, 8);
        int term = Math.min(4, capBits - bitPos);
        bitPos += term; // array is zero-initialized
        int rem = bitPos & 7;
        if (rem != 0) bitPos += 8 - rem;
        int byteIdx = bitPos / 8;
        int pad = 0xEC;
        while (byteIdx < dataCap) {
            out[byteIdx++] = (byte) pad;
            pad = (pad == 0xEC) ? 0x11 : 0xEC;
        }
        return out;
    }

    private static int appendBits(byte[] buf, int bitPos, int value, int count) {
        for (int i = count - 1; i >= 0; i--) {
            if (((value >>> i) & 1) != 0) {
                buf[bitPos >>> 3] |= (byte) (1 << (7 - (bitPos & 7)));
            }
            bitPos++;
        }
        return bitPos;
    }

    private static byte[] reedSolomon(byte[] data, int ecLen) {
        int[] gen = new int[ecLen];
        gen[ecLen - 1] = 1;
        int root = 1;
        for (int i = 0; i < ecLen; i++) {
            for (int j = 0; j < ecLen; j++) {
                gen[j] = gfMul(gen[j], root);
                if (j + 1 < ecLen) gen[j] ^= gen[j + 1];
            }
            root = gfMul(root, 2);
        }
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int j = 0; j < ecLen; j++) {
                rem[j] ^= gfMul(gen[j], factor);
            }
        }
        byte[] ec = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) ec[i] = (byte) rem[i];
        return ec;
    }

    private static int gfMul(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * GF_POLY);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    private static void drawFunctionPatterns(boolean[][] m, boolean[][] isFunc, int version) {
        int size = m.length;
        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFunc(m, isFunc, 6, i, (i & 1) == 0);
            setFunc(m, isFunc, i, 6, (i & 1) == 0);
        }
        // Three 7x7 finder patterns + 1-module light separators
        drawFinder(m, isFunc, 3, 3);
        drawFinder(m, isFunc, size - 4, 3);
        drawFinder(m, isFunc, 3, size - 4);
        // Alignment pattern (Versions 2-5 have a single alignment pattern at (c, c))
        int c = ALIGN_CENTER[version];
        if (c > 0) drawAlignment(m, isFunc, c, c);
        // Dark module
        setFunc(m, isFunc, 8, size - 8, true);
        // Reserve format info cells (real bits written after mask scoring)
        drawFormatBits(m, isFunc, 0);
    }

    private static void drawFinder(boolean[][] m, boolean[][] isFunc, int cx, int cy) {
        int size = m.length;
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x >= 0 && x < size && y >= 0 && y < size) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    setFunc(m, isFunc, x, y, dist != 2 && dist != 4);
                }
            }
        }
    }

    private static void drawAlignment(boolean[][] m, boolean[][] isFunc, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunc(m, isFunc, cx + dx, cy + dy, dist != 1);
            }
        }
    }

    private static void drawFormatBits(boolean[][] m, boolean[][] isFunc, int mask) {
        int data = (ECC_L_FORMAT_BITS << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * FORMAT_BCH_POLY);
        int bits = ((data << 10) | rem) ^ FORMAT_XOR_MASK;
        int size = m.length;

        // First copy around top-left finder
        for (int i = 0; i <= 5; i++) setFunc(m, isFunc, 8, i, ((bits >>> i) & 1) != 0);
        setFunc(m, isFunc, 8, 7, ((bits >>> 6) & 1) != 0);
        setFunc(m, isFunc, 8, 8, ((bits >>> 7) & 1) != 0);
        setFunc(m, isFunc, 7, 8, ((bits >>> 8) & 1) != 0);
        for (int i = 9; i < 15; i++) setFunc(m, isFunc, 14 - i, 8, ((bits >>> i) & 1) != 0);

        // Second copy along top-right and bottom-left finders
        for (int i = 0; i < 8; i++) setFunc(m, isFunc, size - 1 - i, 8, ((bits >>> i) & 1) != 0);
        for (int i = 8; i < 15; i++) setFunc(m, isFunc, 8, size - 15 + i, ((bits >>> i) & 1) != 0);
        setFunc(m, isFunc, 8, size - 8, true);
    }

    private static void setFunc(boolean[][] m, boolean[][] isFunc, int x, int y, boolean dark) {
        m[y][x] = dark;
        isFunc[y][x] = true;
    }

    private static void drawCodewords(boolean[][] m, boolean[][] isFunc, byte[] codewords) {
        int size = m.length;
        int bitIdx = 0;
        int totalBits = codewords.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            boolean upward = ((right + 1) & 2) == 0;
            for (int vert = 0; vert < size; vert++) {
                int y = upward ? size - 1 - vert : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!isFunc[y][x]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = (((codewords[bitIdx >>> 3] & 0xFF) >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        m[y][x] = dark;
                    }
                }
            }
        }
    }

    private static boolean[][] applyMask(boolean[][] base, boolean[][] isFunc, int mask) {
        int size = base.length;
        boolean[][] out = new boolean[size][size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                boolean invert = !isFunc[y][x] && maskBit(mask, x, y);
                out[y][x] = base[y][x] ^ invert;
            }
        }
        return out;
    }

    private static boolean maskBit(int mask, int x, int y) {
        switch (mask) {
            case 0: return ((x + y) & 1) == 0;
            case 1: return (y & 1) == 0;
            case 2: return x % 3 == 0;
            case 3: return (x + y) % 3 == 0;
            case 4: return ((y / 2 + x / 3) & 1) == 0;
            case 5: return ((x * y) & 1) + (x * y) % 3 == 0;
            case 6: return ((((x * y) & 1) + (x * y) % 3) & 1) == 0;
            case 7: return ((((x + y) & 1) + (x * y) % 3) & 1) == 0;
            default: throw new IllegalArgumentException("bad mask " + mask);
        }
    }

    private static int penaltyScore(boolean[][] m) {
        int size = m.length;
        int penalty = 0;

        // N1 + N3 on rows
        for (int y = 0; y < size; y++) {
            boolean runColor = m[y][0];
            int runLen = 1;
            int[] hist = new int[7];
            for (int x = 1; x < size; x++) {
                if (m[y][x] == runColor) {
                    runLen++;
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5);
                    if (!runColor) penalty += finderLikePenalty(hist, runLen);
                    else shiftHist(hist, runLen);
                    runColor = m[y][x];
                    runLen = 1;
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5);
            if (!runColor) penalty += finderLikePenalty(hist, runLen);
        }

        // N1 + N3 on columns
        for (int x = 0; x < size; x++) {
            boolean runColor = m[0][x];
            int runLen = 1;
            int[] hist = new int[7];
            for (int y = 1; y < size; y++) {
                if (m[y][x] == runColor) {
                    runLen++;
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5);
                    if (!runColor) penalty += finderLikePenalty(hist, runLen);
                    else shiftHist(hist, runLen);
                    runColor = m[y][x];
                    runLen = 1;
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5);
            if (!runColor) penalty += finderLikePenalty(hist, runLen);
        }

        // N2: 2x2 same-color blocks
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) {
                    penalty += 3;
                }
            }
        }

        // N4: dark ratio balance
        int dark = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (m[y][x]) dark++;
            }
        }
        int total = size * size;
        int k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1;
        if (k > 0) penalty += k * 10;
        return penalty;
    }

    private static void shiftHist(int[] h, int runLen) {
        System.arraycopy(h, 0, h, 1, h.length - 1);
        h[0] = runLen;
    }

    private static int finderLikePenalty(int[] h, int lightRunLen) {
        shiftHist(h, lightRunLen);
        int n = h[1];
        if (n > 0 && h[2] == n && h[3] == 3 * n && h[4] == n && h[5] == n) {
            if (h[0] >= 4 * n || h[6] >= 4 * n) return 40;
        }
        return 0;
    }
}
