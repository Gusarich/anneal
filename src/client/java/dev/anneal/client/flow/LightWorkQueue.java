package dev.anneal.client.flow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The production light-worker queue. A fence completes after propagation, never just after dequeueing calls. */
final class LightWorkQueue<E, N> implements AutoCloseable {
    static final long TRANSITION_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int BATCH_LIMIT = 1024;

    private static final class SourceCount { int pending; }

    static final class Session<E, N> {
        final E engine;
        final long generation;
        final Set<Long> lightOn = ConcurrentHashMap.newKeySet();
        final ConcurrentLinkedQueue<N> notices = new ConcurrentLinkedQueue<>();
        private final IdentityHashMap<Object, SourceCount> sources = new IdentityHashMap<>();
        volatile Throwable failure;
        volatile boolean retired;
        boolean accepting = true;
        boolean runQueued;
        boolean failureReported;
        CompletableFuture<Throwable> transition;

        Session(E engine, long generation, Collection<Long> initialColumns) {
            this.engine = engine;
            this.generation = generation;
            lightOn.addAll(initialColumns);
        }
    }

    private static final class Work<E, N> {
        final Session<E, N> session;
        final Consumer<E> action;
        final long column;
        final int enable;
        final boolean run;
        final CompletableFuture<Throwable> fence;
        final Runnable released;

        Work(Session<E, N> session, Consumer<E> action, long column, int enable, boolean run,
                CompletableFuture<Throwable> fence, Runnable released) {
            this.session = session;
            this.action = action;
            this.column = column;
            this.enable = enable;
            this.run = run;
            this.fence = fence;
            this.released = released;
        }
    }

    private final Object intake = new Object();
    private final Object transitions = new Object();
    private final ArrayDeque<Work<E, N>> work = new ArrayDeque<>();
    private final Map<E, Throwable> poisoned = new IdentityHashMap<>();
    private final Consumer<E> propagate;
    private final Runnable workerStart;
    private final long transitionNanos;
    private volatile Session<E, N> current;
    private volatile Session<E, N> executing;
    private volatile Thread thread;
    private volatile boolean busy;
    private boolean stopping;
    private long generation;
    private ArrayList<N> batchNotices;
    final AtomicInteger pending = new AtomicInteger();
    final AtomicLong batches = new AtomicLong(), calls = new AtomicLong(), cancelled = new AtomicLong(),
        failedCalls = new AtomicLong(), failures = new AtomicLong(), busyNanos = new AtomicLong(), publications = new AtomicLong();
    volatile long maxBatchNanos;

    LightWorkQueue(Consumer<E> propagate, Runnable workerStart) {
        this(propagate, workerStart, TRANSITION_NANOS);
    }

    /** A shorter wait bound is injectable for deterministic contracts; production uses two seconds. */
    LightWorkQueue(Consumer<E> propagate, Runnable workerStart, long transitionNanos) {
        this.propagate = propagate;
        this.workerStart = workerStart;
        this.transitionNanos = transitionNanos;
    }

    Session<E, N> current() { return current; }
    Session<E, N> executing() { return executing; }
    boolean isWorker() { return Thread.currentThread() == thread; }

    Session<E, N> bind(E engine, Supplier<? extends Collection<Long>> seed) {
        synchronized (transitions) {
            Session<E, N> old = current;
            if (old != null && old.engine == engine && !old.retired) {
                healthy(old);
                return old;
            }
            synchronized (intake) {
                Throwable cause = poisoned.get(engine);
                if (cause != null) throw failed(cause);
            }
            if (old != null) {
                CompletableFuture<Throwable> fence;
                synchronized (intake) {
                    old.retired = true;
                    old.accepting = false;
                    fence = transitionFence(old);
                }
                // An exceptional result still proves quiescence. A timeout does not.
                await(fence);
                if (old.engine == engine && old.failure != null) throw failed(old.failure);
            }
            Collection<Long> columns = seed.get();
            synchronized (intake) {
                var next = new Session<E, N>(engine, ++generation, columns);
                current = next;
                publications.incrementAndGet();
                ensureWorker(next);
                return next;
            }
        }
    }

    /** Stop accepting an outgoing world's work. Release its binding after the worker is quiescent. */
    CompletableFuture<Throwable> retire() {
        synchronized (transitions) {
            Session<E, N> old = current;
            if (old == null) return CompletableFuture.completedFuture(null);
            CompletableFuture<Throwable> fence;
            synchronized (intake) {
                old.retired = true;
                old.accepting = false;
                fence = transitionFence(old);
            }
            return fence.thenApply(error -> {
                synchronized (intake) {
                    old.notices.clear();
                    old.lightOn.clear();
                    if (current == old) {
                        current = null;
                        publications.incrementAndGet();
                    }
                }
                return error;
            });
        }
    }

    /** Returns the successfully detached session so its last notices can still be applied to the current world. */
    Session<E, N> disable() {
        synchronized (transitions) {
            Session<E, N> old = current;
            if (old == null) return null;
            CompletableFuture<Throwable> fence;
            synchronized (intake) {
                old.accepting = false;
                fence = transitionFence(old);
            }
            Throwable error = await(fence);
            if (error != null) throw failed(error);
            synchronized (intake) {
                old.retired = true;
                current = null;
                publications.incrementAndGet();
            }
            return old;
        }
    }

    void flush() {
        var fence = completion();
        Throwable error = await(fence);
        if (error != null) throw failed(error);
    }

    CompletableFuture<Throwable> completion() {
        synchronized (intake) {
            Session<E, N> session = current;
            if (session == null) return CompletableFuture.completedFuture(null);
            // Closing intake is terminal: a later flush must not start new propagation behind its handoff fence.
            return !session.accepting || session.retired ? transitionFence(session) : enqueueFence(session);
        }
    }

    void submit(Session<E, N> session, Consumer<E> action, long column, int enable) {
        submit(session, action, column, enable, null, null);
    }

    /** Reservation and acceptance are atomic. Release runs once after execution or explicit cancellation. */
    void submit(Session<E, N> session, Consumer<E> action, long column, int enable, Runnable reserve, Runnable released) {
        synchronized (intake) {
            accepting(session);
            if (reserve != null) reserve.run();
            work.addLast(new Work<>(session, action, column, enable, false, null, released));
            pending.incrementAndGet();
            intake.notifyAll();
        }
    }

    /** Select the session before admission. A chunk's fill and queued edits share one reservation counter. */
    boolean submitSource(Session<E, N> session, Object chunk, Consumer<E> action, boolean onlyPending) {
        synchronized (intake) {
            accepting(session);
            java.util.Objects.requireNonNull(chunk);
            java.util.Objects.requireNonNull(action);
            SourceCount previous = session.sources.get(chunk);
            if (onlyPending && previous == null) return false;
            SourceCount count = previous == null ? new SourceCount() : previous;
            if (count.pending == Integer.MAX_VALUE) throw new IllegalStateException("Too many pending light-source calls");
            var item = new Work<>(session, action, 0, 0, false, null, () -> releaseSource(session, chunk, count));
            boolean reserved = false;
            try {
                if (previous == null) session.sources.put(chunk, count);
                count.pending++;
                reserved = true;
                work.addLast(item);
            } catch (RuntimeException | Error failure) {
                if (reserved) releaseSource(session, chunk, count);
                else if (previous == null && session.sources.get(chunk) == count) session.sources.remove(chunk);
                throw failure;
            }
            pending.incrementAndGet();
            intake.notifyAll();
            return true;
        }
    }

    private void releaseSource(Session<E, N> session, Object chunk, SourceCount count) {
        synchronized (intake) {
            if (session.sources.get(chunk) != count || count.pending == 0) return;
            if (--count.pending == 0) session.sources.remove(chunk);
        }
    }

    int sourcePending(Session<E, N> session, Object chunk) {
        synchronized (intake) {
            SourceCount count = session == null ? null : session.sources.get(chunk);
            return count == null ? 0 : count.pending;
        }
    }

    boolean sourceCheck(Session<E, N> session, Object chunk, java.util.function.BooleanSupplier unchanged) {
        synchronized (intake) {
            if (session == null || session != current || session.retired || session.failure != null) return false;
            SourceCount count = session.sources.get(chunk);
            return count != null && count.pending == 1 && unchanged.getAsBoolean();
        }
    }

    int sourceChunks() {
        synchronized (intake) { return current == null ? 0 : current.sources.size(); }
    }

    void requestRun(Session<E, N> session) {
        synchronized (intake) {
            accepting(session);
            if (session.runQueued) return;
            session.runQueued = true;
            work.addLast(new Work<>(session, null, 0, 0, true, null, null));
            intake.notifyAll();
        }
    }

    boolean deferNotice(N notice) {
        if (!isWorker()) return false;
        if (executing == null || batchNotices == null) throw new IllegalStateException("Light notice outside an engine batch");
        batchNotices.add(notice);
        return true;
    }

    void assertInlineAllowed(E engine) {
        synchronized (intake) {
            Throwable cause = poisoned.get(engine);
            if (cause != null) throw failed(cause);
            if (current != null && current.engine == engine)
                throw new IllegalStateException("The light worker still owns this engine");
        }
    }

    static void healthy(Session<?, ?> session) {
        if (session.failure != null) throw failed(session.failure);
    }

    long publicationStamp() {
        synchronized (intake) {
            Session<E, N> session = current;
            if (busy || session != null && (session.failure != null || session.retired || !session.accepting)) return -1L;
            return publications.get();
        }
    }

    int queuedRuns() {
        synchronized (intake) {
            int count = 0;
            for (var item : work) if (item.run) count++;
            return count;
        }
    }

    int queuedFences() {
        synchronized (intake) {
            int count = 0;
            for (var item : work) if (item.fence != null) count++;
            return count;
        }
    }

    private void accepting(Session<E, N> session) {
        healthy(session);
        if (session != current || !session.accepting || session.retired)
            throw new IllegalStateException("The light engine is changing ownership");
    }

    private CompletableFuture<Throwable> transitionFence(Session<E, N> session) {
        if (session.transition == null) session.transition = enqueueFence(session);
        return session.transition;
    }

    private CompletableFuture<Throwable> enqueueFence(Session<E, N> session) {
        var fence = new CompletableFuture<Throwable>();
        if (thread == null) fence.complete(session.failure);
        else {
            work.addLast(new Work<>(session, null, 0, 0, false, fence, null));
            intake.notifyAll();
        }
        return fence;
    }

    private Throwable await(CompletableFuture<Throwable> fence) {
        try {
            return fence.get(transitionNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            throw new IllegalStateException("The light worker has not completed its ownership fence", error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the light worker ownership fence", error);
        } catch (java.util.concurrent.ExecutionException error) {
            throw new IllegalStateException("The light worker ownership fence failed", error.getCause());
        }
    }

    private void ensureWorker(Session<E, N> session) {
        if (thread != null) return;
        var worker = new Thread(this::loop, "Anneal client light");
        worker.setDaemon(true);
        thread = worker;
        try { worker.start(); }
        catch (RuntimeException | Error error) {
            thread = null;
            fail(session, error);
            throw error;
        }
    }

    private void fail(Session<E, N> session, Throwable error) {
        synchronized (intake) {
            if (session.failure != null) return;
            session.failure = error;
            session.accepting = false;
            poisoned.put(session.engine, error);
            failures.incrementAndGet();
        }
    }

    private void loop() {
        try { workerStart.run(); }
        catch (Throwable error) { if (current != null) fail(current, error); }
        while (true) {
            Work<E, N> first;
            synchronized (intake) {
                while (work.isEmpty() && !stopping) {
                    try { intake.wait(); }
                    catch (InterruptedException ignored) { /* Only close controls this daemon's lifetime. */ }
                }
                if (work.isEmpty() && stopping) return;
                first = work.removeFirst();
            }
            batch(first);
            first = null; // The idle worker must not retain its last world's batch.
        }
    }

    private void batch(Work<E, N> first) {
        Session<E, N> session = first.session;
        var changes = new ArrayList<Work<E, N>>();
        batchNotices = new ArrayList<>();
        executing = session;
        busy = true;
        long start = System.nanoTime();
        CompletableFuture<Throwable> fence = null;
        int applied = 0;
        boolean requested = false;
        try {
            Work<E, N> item = first;
            for (int count = 0; item != null; count++) {
                if (item.action != null) {
                    try {
                        if (session.failure != null || session.retired) cancelled.incrementAndGet();
                        else {
                            item.action.accept(session.engine);
                            applied++;
                            if (item.enable != 0) changes.add(item);
                        }
                    } catch (Throwable error) {
                        failedCalls.incrementAndGet();
                        fail(session, error);
                    } finally {
                        try { if (item.released != null) item.released.run(); }
                        catch (Throwable error) { fail(session, error); }
                        pending.decrementAndGet();
                    }
                } else if (item.run) {
                    synchronized (intake) { session.runQueued = false; }
                    requested = true;
                } else {
                    fence = item.fence;
                    break;
                }
                synchronized (intake) {
                    item = count + 1 < BATCH_LIMIT && !work.isEmpty() && work.peekFirst().session == session ? work.removeFirst() : null;
                }
            }
            if (session.failure == null && !session.retired && (applied > 0 || requested || fence != null)) {
                try { propagate.accept(session.engine); }
                catch (Throwable error) { fail(session, error); }
            }
            synchronized (intake) {
                if (session.failure == null && !session.retired) {
                    for (var change : changes) {
                        if (change.enable > 0) session.lightOn.add(change.column);
                        else session.lightOn.remove(change.column);
                    }
                    session.notices.addAll(batchNotices);
                    if (applied > 0 || requested || fence != null) publications.incrementAndGet();
                }
            }
        } finally {
            long took = System.nanoTime() - start;
            busyNanos.addAndGet(took);
            if (took > maxBatchNanos) maxBatchNanos = took;
            batches.incrementAndGet();
            calls.addAndGet(applied);
            batchNotices = null;
            executing = null;
            busy = false;
            if (fence != null) fence.complete(session.failure);
        }
    }

    private static IllegalStateException failed(Throwable cause) {
        return new IllegalStateException("The light engine stopped after a worker failure", cause);
    }

    @Override public void close() {
        synchronized (transitions) {
            Session<E, N> session = current;
            if (session != null) {
                CompletableFuture<Throwable> fence;
                synchronized (intake) {
                    session.retired = true;
                    session.accepting = false;
                    fence = transitionFence(session);
                }
                await(fence);
            }
            synchronized (intake) {
                stopping = true;
                intake.notifyAll();
            }
        }
    }
}
