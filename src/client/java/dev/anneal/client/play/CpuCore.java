package dev.anneal.client.play;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

/**
 * Samples the calling thread's CPU number and the fastest performance level's CPU count.
 * The developer recorder samples the render thread at frame start and end.
 *
 * <p>The numeric CPU ordering used by the topology report is a diagnostic assumption.
 * A sample does not prove where the thread ran between samples, and the thread may move
 * immediately after the call.
 */
public final class CpuCore {
    private CpuCore() {}

    private static final MethodHandle CPU_NUMBER, SYSCTL, QOS_SELF;
    /** Render thread only (the recorder's frame start and end). */
    private static final MemorySegment OUT;

    static {
        MethodHandle cpu = null, sysctl = null, qos = null;
        MemorySegment out = null;
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
            try {
                Linker linker = Linker.nativeLinker();
                var lookup = linker.defaultLookup();
                cpu = lookup.find("pthread_cpu_number_np").map(s -> linker.downcallHandle(s,
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))).orElse(null);
                sysctl = lookup.find("sysctlbyname").map(s -> linker.downcallHandle(s, FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG))).orElse(null);
                qos = lookup.find("qos_class_self").map(s -> linker.downcallHandle(s,
                        FunctionDescriptor.of(ValueLayout.JAVA_INT))).orElse(null);
                out = Arena.global().allocate(ValueLayout.JAVA_LONG);
            } catch (Throwable unavailable) {
                cpu = null;
                sysctl = null;
                qos = null;
            }
        }
        CPU_NUMBER = cpu;
        SYSCTL = sysctl;
        QOS_SELF = qos;
        OUT = out;
    }

    /** The CPU the calling (render) thread is on now, or -1. */
    public static int current() {
        if (CPU_NUMBER == null) return -1;
        try {
            int rc = (int) CPU_NUMBER.invokeExact(OUT);
            return rc == 0 ? (int) OUT.get(ValueLayout.JAVA_LONG, 0) : -1;
        } catch (Throwable error) {
            return -1;
        }
    }

    /** The calling thread's macOS QoS class name ({@code qos_class_self}), or "unknown". */
    public static String qosSelf() {
        if (QOS_SELF == null) return "unknown";
        try {
            int q = (int) QOS_SELF.invokeExact();
            return switch (q) {
                case 0x21 -> "user_interactive";
                case 0x19 -> "user_initiated";
                case 0x15 -> "default";
                case 0x11 -> "utility";
                case 0x09 -> "background";
                case 0x00 -> "unspecified";
                default -> "0x" + Integer.toHexString(q);
            };
        } catch (Throwable error) {
            return "unknown";
        }
    }

    /** An integer sysctl (4 or 8 bytes), or -1. Any thread; allocates. */
    public static long sysctl(String name) {
        if (SYSCTL == null) return -1;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment value = arena.allocate(ValueLayout.JAVA_LONG);
            MemorySegment size = arena.allocate(ValueLayout.JAVA_LONG);
            size.set(ValueLayout.JAVA_LONG, 0, 8);
            int rc = (int) SYSCTL.invokeExact(arena.allocateFrom(name), value, size, MemorySegment.NULL, 0L);
            if (rc != 0) return -1;
            long n = size.get(ValueLayout.JAVA_LONG, 0);
            return n == 4 ? value.get(ValueLayout.JAVA_INT, 0) : n == 8 ? value.get(ValueLayout.JAVA_LONG, 0) : -1;
        } catch (Throwable error) {
            return -1;
        }
    }

    /** {ncpu, perflevel0 CPUs, first top-level CPU number} for session.json, or null when unknown. */
    public static com.google.gson.JsonObject layout() {
        long ncpu = sysctl("hw.ncpu"), top = sysctl("hw.perflevel0.logicalcpu"), levels = sysctl("hw.nperflevels");
        if (ncpu <= 0) return null;
        var o = new com.google.gson.JsonObject();
        o.addProperty("ncpu", ncpu);
        o.addProperty("perflevels", levels);
        o.addProperty("perflevel0_cpus", top);
        // Apple numbers the top level last (IODeviceTree cluster-type P = logical CPUs 12-17 on the M5 Max).
        if (top > 0 && top < ncpu) o.addProperty("top_level_from", ncpu - top);
        o.addProperty("sampling", CPU_NUMBER != null ? "pthread_cpu_number_np at frame start and end" : "unavailable");
        return o;
    }
}
