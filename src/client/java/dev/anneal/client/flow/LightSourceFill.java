package dev.anneal.client.flow;

import java.util.concurrent.atomic.AtomicLong;

/** A successful full fill replaces its partial attempts. Exhaustion retains the first failure. */
final class LightSourceFill {
    private LightSourceFill() {}

    static int run(Runnable fill, AtomicLong retries, AtomicLong failures) {
        RuntimeException first = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try { fill.run(); return attempt; }
            catch (RuntimeException error) {
                if (first == null) first = error;
                else if (first != error) first.addSuppressed(error);
                if (attempt == 2) {
                    failures.incrementAndGet();
                    throw first;
                }
                retries.incrementAndGet();
            }
        }
        throw new AssertionError("Unreachable light-source retry state");
    }

    /** A changed witness makes even a throwing verification scan inconclusive. */
    static int compare(java.util.function.BooleanSupplier current, java.util.function.IntSupplier differences) {
        if (!current.getAsBoolean()) return -1;
        int different;
        try { different = differences.getAsInt(); }
        catch (RuntimeException error) {
            if (!current.getAsBoolean()) return -1;
            throw error;
        }
        return current.getAsBoolean() ? different : -1;
    }

    static void requireMatch(int different, String detail) {
        if (different != 0) throw new IllegalStateException("Light-source verification failed: " + detail);
    }
}
