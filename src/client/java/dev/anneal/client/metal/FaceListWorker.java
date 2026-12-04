package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.lwjgl.system.MemoryUtil;

/**
 * Development-only worker for the original terrain path. Player builds never start it.
 * The render thread hands immutable {@link Request}s over in {@code FaceSkip.Frame.build()}
 * and stages finished {@link Result}s in {@code FaceSkip.upload()}.
 *
 * <p>List rebuilding can arrive in bursts as sections become visible or the camera moves.
 * The worker keeps this work out of the render thread.
 *
 * <p>Invariant: the render thread never waits for the worker. Submission uses {@code offer} (a full queue leaves the
 * mesh queued for a later frame) and the drain takes only results already published.
 *
 * <p>Exactness: the worker runs the same pure {@link FaceSkip#buildList} on the same inputs the render thread would have
 * used; a list is drawn only where its stored validity region admits the current eye, so a late list is exact too.
 */
public final class FaceListWorker {
    private FaceListWorker() {}

    static final int KEEP_ALL = 0, EMPTY = 1, LIST = 2, FAILED = 3;

    record Request(FaceSkipMesh mesh, long epoch, int ox, int oy, int oz, double eyeX, double eyeY, double eyeZ,
                   double focal, double corner, double epsilonPx) {}

    /** One built list. A LIST result owns {@code address} (memAlloc) until its consumer frees it. */
    static final class Result {
        final Request request; final int kind; final FaceSkipList list; final long address; final int bytes;
        Result(Request request, int kind, FaceSkipList list, long address, int bytes) {
            this.request = request; this.kind = kind; this.list = list; this.address = address; this.bytes = bytes;
        }
        void free() { if (address != 0) MemoryUtil.nmemFree(address); }
    }

    interface Executor {
        /** Never blocks. False when the request was not taken. */
        boolean submit(Request r);
        /** Hands over every published result, in completion order. Never blocks. */
        void drain(Consumer<Result> sink);
        /** Drops queued requests (results already built still arrive and are discarded by their epoch). */
        void clear();
    }

    static volatile boolean requested = dev.anneal.BuildProfile.DEVELOPMENT;
    static void configure(JsonObject json) { if (dev.anneal.BuildProfile.DEVELOPMENT) requested = MetalBackend.flag(json, "face_skip_worker", true); }
    public static boolean enabled() { return dev.anneal.BuildProfile.DEVELOPMENT && requested && !failed; }
    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) requested = on; }

    static final AtomicLong submitted = new AtomicLong(), built = new AtomicLong(), busyNanos = new AtomicLong();
    static volatile boolean failed;
    private static volatile Throwable firstFailure;
    private static volatile String disabledReason="",noticeFailure="";
    private static volatile Executor thread;

    /** The helper thread's executor if it was started, else null (never starts it). */
    static Executor existing() { return thread; }

    /** The helper thread's executor, started lazily; null when it failed (callers then build synchronously). */
    static Executor thread() {
        if (!dev.anneal.BuildProfile.DEVELOPMENT || failed) return null;
        Executor current = thread;
        return current != null ? current : thread(ThreadExecutor::new);
    }

    static Executor thread(java.util.function.Supplier<Executor> create) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT || failed) return null;
        Executor t = thread;
        if (t != null) return t;
        synchronized (FaceListWorker.class) {
            if (!dev.anneal.BuildProfile.DEVELOPMENT || failed) return null;
            if (thread == null) {
                try { thread = create.get(); }
                catch (Throwable error) { fail("startup",error); return null; }
            }
            return failed ? null : thread;
        }
    }

    private static synchronized void fail(String where,Throwable error) {
        if (firstFailure != null) { failed = true;return; }
        firstFailure = error;disabledReason = where + ": " + error;
        failed = true;
        try { dev.anneal.client.support.Notices.warn("face-list-worker", "Face list worker is off for this session",
                "Face lists will be built on the render thread. " + disabledReason); }
        catch (RuntimeException | LinkageError reporting) { noticeFailure = reporting.toString();if (reporting != error) error.addSuppressed(reporting); }
        try { dev.anneal.client.AnnealClient.LOGGER.error("Anneal face list worker failed; lists are built on the render thread from now on", error); }
        catch (RuntimeException | LinkageError reporting) { if (reporting != error) error.addSuppressed(reporting); }
    }

    private static final class ThreadExecutor implements Executor {
        private final ArrayBlockingQueue<Request> in = new ArrayBlockingQueue<>(4096);
        private final ConcurrentLinkedQueue<Result> out = new ConcurrentLinkedQueue<>();

        ThreadExecutor() {
            var t = new Thread(this::loop, "Anneal face lists");
            t.setDaemon(true);
            t.start();
        }

        private void loop() {
            double[] margins = new double[FaceSkipGeometry.TAU_CAP.length];
            var scratchBuilt = new FaceSkipGeometry.Built();
            while (true) {
                Request r;
                try { r = in.take(); } catch (InterruptedException e) { return; }
                long t0 = System.nanoTime();
                Result result;
                try { result = FaceSkip.buildList(r, margins, scratchBuilt); }
                catch (Throwable error) {
                    fail("build",error);
                    result = new Result(r, FAILED, null, 0, 0);
                }
                busyNanos.addAndGet(System.nanoTime() - t0);
                built.incrementAndGet();
                out.add(result);
            }
        }

        @Override public boolean submit(Request r) {
            if (failed || !in.offer(r)) return false;
            submitted.incrementAndGet();
            return true;
        }

        @Override public void drain(Consumer<Result> sink) { Result r; while ((r = out.poll()) != null) sink.accept(r); }

        @Override public void clear() { in.clear(); }
    }

    static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("requested", requested);
        o.addProperty("enabled", enabled());
        o.addProperty("disabled_reason", disabledReason);
        o.addProperty("notice_failure", noticeFailure);
        o.addProperty("failed", failed);
        o.addProperty("submitted", submitted.get());
        o.addProperty("built", built.get());
        o.addProperty("busy_ms", busyNanos.get() / 1_000_000);
        return o;
    }
}
