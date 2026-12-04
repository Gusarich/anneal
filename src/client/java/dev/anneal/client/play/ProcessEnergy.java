package dev.anneal.client.play;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

/**
 * Process CPU energy and CPU time from {@code proc_pid_rusage(pid, RUSAGE_INFO_V6)}.
 * The developer recorder samples these counters through Java FFM once a second.
 *
 * <p>The struct layout comes from {@code sys/resource.h}. Time fields use Mach ticks and
 * are converted with the runtime timebase. Energy fields use nanojoules. The counters cover
 * CPU work, not GPU or display energy. Runnable time includes time waiting for a CPU.
 *
 * <p>All values except physical footprint are cumulative. Consumers subtract consecutive
 * samples. A failed call returns false and the recorder skips the sample.
 */
public final class ProcessEnergy {
    private ProcessEnergy() {}

    static final int FLAVOR_V6 = 6, SIZE_V6 = 464;
    // Byte offsets in struct rusage_info_v6 (16-byte uuid, then uint64 fields).
    static final long USER = 16, SYSTEM = 24, PKG_IDLE_WKUPS = 32, INTERRUPT_WKUPS = 40, PHYS_FOOTPRINT = 72,
        QOS_DEFAULT = 160, QOS_MAINTENANCE = 168, QOS_BACKGROUND = 176, QOS_UTILITY = 184, QOS_LEGACY = 192,
        QOS_USER_INITIATED = 200, QOS_USER_INTERACTIVE = 208, INSTRUCTIONS = 248, CYCLES = 256, BILLED_ENERGY = 264,
        SERVICED_ENERGY = 272, RUNNABLE = 288, USER_P = 304, SYSTEM_P = 312, P_INSTRUCTIONS = 320, P_CYCLES = 328,
        ENERGY_NJ = 336, P_ENERGY_NJ = 344;

    /**
     * energy.csv.gz columns after time_ns. *_ns values are converted from Mach ticks.
     * *_nj values use nanojoules. Other counters retain their reported units.
     */
    public static final String[] COLUMNS = {"energy_nj", "p_energy_nj", "user_ns", "system_ns", "user_p_ns", "system_p_ns",
        "runnable_ns", "qos_default_ns", "qos_maintenance_ns", "qos_background_ns", "qos_utility_ns", "qos_legacy_ns",
        "qos_user_initiated_ns", "qos_user_interactive_ns", "instructions", "cycles", "p_instructions", "p_cycles",
        "billed_energy_nj", "serviced_energy_nj", "pkg_idle_wakeups", "interrupt_wakeups", "phys_footprint"};
    /** Struct offset of each column; ticks[i] says whether it is a time in mach ticks. */
    static final long[] OFFSETS = {ENERGY_NJ, P_ENERGY_NJ, USER, SYSTEM, USER_P, SYSTEM_P, RUNNABLE, QOS_DEFAULT,
        QOS_MAINTENANCE, QOS_BACKGROUND, QOS_UTILITY, QOS_LEGACY, QOS_USER_INITIATED, QOS_USER_INTERACTIVE, INSTRUCTIONS,
        CYCLES, P_INSTRUCTIONS, P_CYCLES, BILLED_ENERGY, SERVICED_ENERGY, PKG_IDLE_WKUPS, INTERRUPT_WKUPS, PHYS_FOOTPRINT};
    static final boolean[] TICKS = {false, false, true, true, true, true, true, true, true, true, true, true, true,
        true, false, false, false, false, false, false, false, false, false};

    private static final MethodHandle RUSAGE;
    private static final MemorySegment BUFFER;
    private static final long NUMER, DENOM;
    private static final int PID;
    private static final String STATE;

    static {
        MethodHandle rusage = null;
        MemorySegment buffer = null;
        long numer = 0, denom = 0;
        String state;
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
            state = "unavailable: not macOS";
        } else {
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup lookup = linker.defaultLookup();
                if (lookup.find("proc_pid_rusage").isEmpty()) {
                    try {   // libproc lives in libSystem (the dyld shared cache); dlopen finds it by this path
                        lookup = lookup.or(SymbolLookup.libraryLookup("/usr/lib/libSystem.B.dylib", Arena.global()));
                    } catch (RuntimeException notLoadable) {
                        // keep the default lookup: the symbol check below reports it
                    }
                }
                rusage = lookup.find("proc_pid_rusage").map(s -> linker.downcallHandle(s, FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))).orElse(null);
                MethodHandle timebase = lookup.find("mach_timebase_info").map(s -> linker.downcallHandle(s,
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))).orElse(null);
                buffer = Arena.global().allocate(SIZE_V6, 8);
                if (rusage == null || timebase == null) {
                    state = "unavailable: proc_pid_rusage or mach_timebase_info not found";
                    rusage = null;
                } else {
                    MemorySegment info = Arena.global().allocate(8, 4);
                    int rc = (int) timebase.invokeExact(info);
                    numer = Integer.toUnsignedLong(info.get(ValueLayout.JAVA_INT, 0));
                    denom = Integer.toUnsignedLong(info.get(ValueLayout.JAVA_INT, 4));
                    if (rc != 0 || numer == 0 || denom == 0) {
                        state = "unavailable: mach_timebase_info failed";
                        rusage = null;
                    } else {
                        state = "proc_pid_rusage RUSAGE_INFO_V6, timebase " + numer + "/" + denom;
                    }
                }
            } catch (Throwable unavailable) {
                rusage = null;
                state = "unavailable: " + unavailable;
            }
        }
        RUSAGE = rusage;
        BUFFER = buffer;
        NUMER = numer;
        DENOM = denom;
        PID = (int) ProcessHandle.current().pid();
        STATE = state;
    }

    /** "proc_pid_rusage RUSAGE_INFO_V6, timebase 125/3", or why it is unavailable (session.json energy_source). */
    public static String source() {
        return STATE;
    }

    public static boolean available() {
        return RUSAGE != null;
    }

    /** Fills out[0..COLUMNS.length) with the current values; false (out untouched) when unavailable or the call fails. */
    public static synchronized boolean sample(long[] out) {
        if (RUSAGE == null || out.length < COLUMNS.length) return false;
        try {
            int rc = (int) RUSAGE.invokeExact(PID, FLAVOR_V6, BUFFER);
            if (rc != 0) return false;
            for (int i = 0; i < OFFSETS.length; i++) {
                long raw = BUFFER.get(ValueLayout.JAVA_LONG, OFFSETS[i]);
                out[i] = TICKS[i] ? ticksToNs(raw, NUMER, DENOM) : raw;
            }
            return true;
        } catch (Throwable error) {
            return false;
        }
    }

    /** Mach ticks to nanoseconds (125/3 on Apple silicon: 41.67 ns per tick); exact while ticks x numer fits a long. */
    static long ticksToNs(long ticks, long numer, long denom) {
        if (numer == denom) return ticks;
        long high = Math.multiplyHigh(ticks, numer), low = ticks * numer;
        if ((high == 0 && low >= 0) || (high == -1 && low < 0)) return low / denom;
        return (long) ((double) ticks * numer / denom);
    }
}
