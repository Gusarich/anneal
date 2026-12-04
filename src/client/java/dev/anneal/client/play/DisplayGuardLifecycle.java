package dev.anneal.client.play;

import java.util.function.Consumer;

/** Owns the ordinary HUD probe and atomically rejects results from retired workers. */
final class DisplayGuardLifecycle {
    interface Probe { Result read() throws InterruptedException; }
    interface Starter { void start(Thread thread); }
    record Result(String warning, Runnable commit) {}

    private static final class Session { Thread thread; }
    private final Probe probe;
    private final Consumer<Throwable> onFailure;
    private final Starter starter;
    private final long initialMillis, intervalMillis;
    private boolean enabled;
    private Session current;
    private String warning;
    private Throwable failure;

    DisplayGuardLifecycle(Probe probe, Consumer<Throwable> onFailure, long initialMillis, long intervalMillis) {
        this(probe, onFailure, initialMillis, intervalMillis, Thread::start);
    }

    DisplayGuardLifecycle(Probe probe, Consumer<Throwable> onFailure, long initialMillis, long intervalMillis, Starter starter) {
        if (initialMillis < 0 || intervalMillis <= 0) throw new IllegalArgumentException("display guard cadence");
        this.probe = probe;
        this.onFailure = onFailure;
        this.starter = starter;
        this.initialMillis = initialMillis;
        this.intervalMillis = intervalMillis;
    }

    synchronized void setEnabled(boolean enabled) {
        if (enabled == this.enabled) return;
        this.enabled = enabled;
        Session old = current;
        current = null;
        warning = null;
        if (old != null) old.thread.interrupt();
        if (!enabled) return;
        failure = null;
        Session next = new Session();
        current = next;
        try {
            next.thread = new Thread(() -> loop(next), "Anneal display guard");
            next.thread.setDaemon(true);
            next.thread.setPriority(Thread.MIN_PRIORITY);
            starter.start(next.thread);
        } catch (Throwable error) {
            fail(next, error);
        }
    }

    synchronized String warning() { return warning; }
    synchronized boolean active() { return current != null; }
    synchronized Throwable failure() { return failure; }
    private synchronized boolean current(Session session) { return current == session; }

    private synchronized void publish(Session session, Result result) {
        if (current != session) return;
        warning = result.warning();
        if (result.commit() != null) result.commit().run();
    }

    private synchronized void fail(Session session, Throwable error) {
        if (current != session) return;
        current = null;
        warning = null;
        failure = error;
        if (session.thread != null) {
            try { session.thread.interrupt(); }
            catch (Throwable cleanup) { if (cleanup != error) error.addSuppressed(cleanup); }
        }
        // Keep enabled latched: ordinary HUD updates cannot start a failing probe every frame.
        try {
            onFailure.accept(error);
        } catch (Throwable reporting) {
            if (reporting != error) error.addSuppressed(reporting);
        }
    }

    private void loop(Session session) {
        try {
            Thread.sleep(initialMillis);
            while (current(session)) {
                Result result = probe.read();
                publish(session, result);
                if (!current(session)) return;
                Thread.sleep(intervalMillis);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            fail(session, interrupted);
        } catch (Throwable error) {
            fail(session, error);
        } finally {
            synchronized (this) {
                if (current == session) {
                    current = null;
                    warning = null;
                }
            }
        }
    }
}
