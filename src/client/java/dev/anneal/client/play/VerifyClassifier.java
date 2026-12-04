package dev.anneal.client.play;

import java.util.BitSet;

/**
 * Classifies repeated pixel captures without depending on Minecraft types.
 *
 * <p>A pixel is stable when all captures of one setting agree. It flickers when either
 * setting is unstable. A consistent difference requires both settings to be stable and
 * unequal. The balanced eight-capture order gives a random two-state pixel a 1/128 chance
 * of appearing consistent, versus 1/8 with four captures. Alternating capture noise is
 * classified as flicker. The result also includes the batch's unchanged-setting control.
 */
public final class VerifyClassifier {
    private VerifyClassifier() {}

    /** ABGR pixels as NativeImage.getPixel returns them. */
    public interface Pixels { int get(int capture, int x, int y); }
    /** 0 same, 1 consistent, 2 flicker. */
    public interface Mask { void set(int x, int y, int cls); }

    public record Result(String status, long consistent, long flicker, long pixels, int maxDelta, long[] deltaHist,
                         int components, int largestComponent, int[] bbox, long floor) {}

    public static final String PASS = "PASS", NOISE = "NOISE", SMALL = "SMALL", DIFF = "DIFF", INCONCLUSIVE = "INCONCLUSIVE";
    static final int COMPONENT_LIMIT = 1_000_000;

    /** SMALL allows at most 0.001% of the pixels (36 at 2560x1440), and at least 36 on small images. */
    static double smallLimit(long pixels) { return Math.max(36, 0.00001 * pixels); }

    public static Result classify(Pixels px, int width, int height, boolean[] sequence, long floor, double maxFlickerFraction, Mask maskOut) {
        int firstOff = -1, firstOn = -1;
        for (int k = 0; k < sequence.length; k++) {
            if (!sequence[k] && firstOff < 0) firstOff = k;
            if (sequence[k] && firstOn < 0) firstOn = k;
        }
        long pixels = (long) width * height, consistent = 0, flicker = 0;
        int maxDelta = 0;
        long[] hist = new long[4];
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = -1, y1 = -1;
        BitSet diff = new BitSet();
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) {
                int off = px.get(firstOff, x, y), on = px.get(firstOn, x, y);
                boolean stable = true;
                for (int k = 0; k < sequence.length && stable; k++) {
                    int v = px.get(k, x, y);
                    stable = v == (sequence[k] ? on : off);
                }
                int cls = 0;
                if (!stable) { flicker++; cls = 2; }
                else if (off != on) {
                    consistent++;
                    cls = 1;
                    int d = 0;
                    for (int shift = 0; shift < 32; shift += 8) d = Math.max(d, Math.abs(((off >>> shift) & 0xFF) - ((on >>> shift) & 0xFF)));
                    maxDelta = Math.max(maxDelta, d);
                    hist[d == 1 ? 0 : d == 2 ? 1 : d <= 8 ? 2 : 3]++;
                    x0 = Math.min(x0, x); y0 = Math.min(y0, y); x1 = Math.max(x1, x); y1 = Math.max(y1, y);
                    if (consistent <= COMPONENT_LIMIT) diff.set(y * width + x);
                }
                if (maskOut != null) maskOut.set(x, y, cls);
            }
        int components = 0, largest = 0;
        if (consistent > 0 && consistent <= COMPONENT_LIMIT) {
            int[] stack = new int[64];
            BitSet seen = new BitSet();
            for (int i = diff.nextSetBit(0); i >= 0; i = diff.nextSetBit(i + 1)) {
                if (seen.get(i)) continue;
                components++;
                int size = 0, top = 0;
                stack[top++] = i;
                seen.set(i);
                while (top > 0) {
                    int p = stack[--top];
                    size++;
                    int x = p % width, y = p / width;
                    int[] next = {x > 0 ? p - 1 : -1, x < width - 1 ? p + 1 : -1, y > 0 ? p - width : -1, y < height - 1 ? p + width : -1};
                    for (int q : next) {
                        if (q < 0 || !diff.get(q) || seen.get(q)) continue;
                        seen.set(q);
                        if (top == stack.length) stack = java.util.Arrays.copyOf(stack, stack.length * 2);
                        stack[top++] = q;
                    }
                }
                largest = Math.max(largest, size);
            }
        }
        String status;
        if (flicker > maxFlickerFraction * pixels) status = INCONCLUSIVE;
        else if (consistent == 0) status = PASS;
        else if (floor >= 0 && consistent <= floor && maxDelta <= 1 && largest <= 4) status = NOISE;
        else if (maxDelta <= 1 && largest <= 4 && consistent <= smallLimit(pixels)) status = SMALL;
        else status = DIFF;
        int[] bbox = x1 < 0 ? null : new int[]{x0, y0, x1, y1};
        return new Result(status, consistent, flicker, pixels, maxDelta, hist, components, largest, bbox, floor);
    }
}
