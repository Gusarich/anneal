package dev.anneal.client.metal;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * {@code encode_filter}: a PassRecorder sink that skips state ops equal to what this sink issued to the open encoder
 * since its begin (see {@link EncodeFilter}). Tables: pipeline; uniform buffers 0-15 (handle, offset); texture slots
 * 0-15, shared by UNIFORM_TEXTURE (view, sampler) and TEXEL_BUFFER (buffer, offset, length, format) with a kind tag;
 * vertex buffers 16-31 (handle, offset); index buffer (handle, bytes); scissor. Everything is forgotten at begin, end,
 * a clear pass and {@link #external} (native binds outside this sink). Every Sink method is forwarded.
 */
final class FilteringSink<T> implements PassRecorder.Sink<T> {
    private static final long UNKNOWN = Long.MIN_VALUE;
    private final PassRecorder.Sink<T> next;
    /** Per pass: whether this pass is filtered (decided at begin). */
    private boolean active;
    private long pipeline = UNKNOWN;
    private final long[] uniform = new long[32];          // 16 x (handle, offset)
    private final long[] texture = new long[16 * 5];      // 16 x (kind, a, b, c, d); kind 17 or 29
    private final long[] vertex = new long[32];           // slots 16..31 x (handle, offset)
    private long indexHandle = UNKNOWN, indexBytes = UNKNOWN;
    private final long[] scissor = new long[4];
    private boolean scissorKnown;
    FilteringSink(PassRecorder.Sink<T> next) { this.next = next; forget(); }

    private void forget() {
        pipeline = UNKNOWN;
        Arrays.fill(uniform, UNKNOWN); Arrays.fill(texture, UNKNOWN); Arrays.fill(vertex, UNKNOWN);
        indexHandle = UNKNOWN; indexBytes = UNKNOWN; scissorKnown = false;
    }

    @Override public void begin(long[] block, int length) { next.begin(block, length); forget(); active = EncodeFilter.allowed(); EncodeFilter.resetsBegin++; }
    @Override public void end() { next.end(); forget(); EncodeFilter.resetsEnd++; }
    @Override public void external() { forget(); EncodeFilter.resetsExternal++; next.external(); }
    @Override public void pushConstants(ByteBuffer data) { next.pushConstants(data); }
    @Override public void clearPass(T color, float red, float green, float blue, float alpha, T depth, double depthValue, int mip) {
        next.clearPass(color, red, green, blue, alpha, depth, depthValue, mip); forget(); EncodeFilter.resetsClear++;
    }
    @Override public boolean closed(T texture) { return next.closed(texture); }
    @Override public int width(T texture, int mip) { return next.width(texture, mip); }
    @Override public int height(T texture, int mip) { return next.height(texture, mip); }
    @Override public boolean deferrable(T texture) { return next.deferrable(texture); }

    @Override
    public void state(int op, long a, long b, long c, long d, long e) {
        if (op >= 0 && op < 32) EncodeFilter.seen[op]++;
        if (active && repeats(op, a, b, c, d, e)) {
            EncodeFilter.skipped[op]++;
            return;
        }
        next.state(op, a, b, c, d, e);
        record(op, a, b, c, d, e);
    }

    /** Whether the op's arguments equal what this sink last issued for its key. */
    boolean repeats(int op, long a, long b, long c, long d, long e) {
        switch (op) {
            case PassRecorder.PIPELINE: return pipeline != UNKNOWN && pipeline == a;
            case PassRecorder.UNIFORM_BUFFER: return a >= 0 && a < 16 && uniform[2 * (int) a] == b && uniform[2 * (int) a + 1] == c && b != UNKNOWN;
            case PassRecorder.UNIFORM_TEXTURE: { if (a < 0 || a >= 16) return false; int t = 5 * (int) a; return texture[t] == 17 && texture[t + 1] == b && texture[t + 2] == c; }
            case PassRecorder.TEXEL_BUFFER: { if (a < 0 || a >= 16) return false; int t = 5 * (int) a; return texture[t] == 29 && texture[t + 1] == b && texture[t + 2] == c && texture[t + 3] == d && texture[t + 4] == e; }
            case PassRecorder.VERTEX_BUFFER: { if (a < 16 || a >= 32) return false; int v = 2 * ((int) a - 16); return vertex[v] == b && vertex[v + 1] == c && b != UNKNOWN; }
            case PassRecorder.INDEX_BUFFER: return indexHandle != UNKNOWN && indexHandle == a && indexBytes == b;
            case PassRecorder.SCISSOR: return scissorKnown && scissor[0] == a && scissor[1] == b && scissor[2] == c && scissor[3] == d;
            default: return false;
        }
    }

    private void record(int op, long a, long b, long c, long d, long e) {
        switch (op) {
            case PassRecorder.PIPELINE -> pipeline = a;
            case PassRecorder.UNIFORM_BUFFER -> { if (a >= 0 && a < 16) { uniform[2 * (int) a] = b; uniform[2 * (int) a + 1] = c; } }
            case PassRecorder.UNIFORM_TEXTURE -> { if (a >= 0 && a < 16) { int t = 5 * (int) a; texture[t] = 17; texture[t + 1] = b; texture[t + 2] = c; texture[t + 3] = UNKNOWN; texture[t + 4] = UNKNOWN; } }
            case PassRecorder.TEXEL_BUFFER -> { if (a >= 0 && a < 16) { int t = 5 * (int) a; texture[t] = 29; texture[t + 1] = b; texture[t + 2] = c; texture[t + 3] = d; texture[t + 4] = e; } }
            case PassRecorder.VERTEX_BUFFER -> { if (a >= 16 && a < 32) { int v = 2 * ((int) a - 16); vertex[v] = b; vertex[v + 1] = c; } }
            case PassRecorder.INDEX_BUFFER -> { indexHandle = a; indexBytes = b; }
            case PassRecorder.SCISSOR -> { scissor[0] = a; scissor[1] = b; scissor[2] = c; scissor[3] = d; scissorKnown = true; }
            default -> { }
        }
    }
}
