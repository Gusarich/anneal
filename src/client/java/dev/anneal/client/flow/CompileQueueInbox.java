package dev.anneal.client.flow;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Section compile tasks enter a lock-free inbox ahead of vanilla's task queue.
 * Workers drain the inbox under the queue monitor before choosing their next task;
 * the render thread never needs that monitor.
 *
 * <p>A poll sees every completed offer preceding its drain, in offer order, after
 * the tasks drained earlier. Vanilla still selects tasks and applies its quota
 * and cancellation rules.
 */
public final class CompileQueueInbox {
    private CompileQueueInbox() {}

    private static volatile boolean enabled = true;
    private static final AtomicLong offers = new AtomicLong();

    /** Implemented by SectionTaskDynamicQueue (CompileQueueInboxMixin). */
    public interface Owner {
        void anneal$offer(Object task);
        int anneal$inboxSize();
    }

    public static void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        if (!json.has("compile_queue_nolock")) { enabled = true; return; }
        var v = json.get("compile_queue_nolock");
        if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("compile_queue_nolock must be boolean");
        enabled = v.getAsBoolean();
    }

    public static boolean enabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || enabled; }
    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = on; }

    /** From the dispatcher's add call sites: true when the task went to the inbox (the caller then skips vanilla's add). */
    public static boolean offer(Object queue, Object task) {
        if (!enabled() || !(queue instanceof Owner owner)) return false;
        owner.anneal$offer(task);
        offers.incrementAndGet();
        return true;
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled());
        o.addProperty("offers", offers.get());
        return o;
    }

    /** The inbox itself, shared by the mixin and the contract model. */
    public static final class Inbox<T> {
        private final ConcurrentLinkedQueue<T> queue = new ConcurrentLinkedQueue<>();
        private final AtomicInteger size = new AtomicInteger();

        public void offer(T task) { queue.add(task); size.incrementAndGet(); }

        /** Moves every queued task, in offer order, to the end of {@code into}. Call inside the owner's monitor. */
        public void drainTo(List<T> into) {
            T t;
            while ((t = queue.poll()) != null) { size.decrementAndGet(); into.add(t); }
        }

        public int size() { return Math.max(0, size.get()); }
    }
}
