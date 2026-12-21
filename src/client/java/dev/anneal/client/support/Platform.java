package dev.anneal.client.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Mac this game runs on: operating system, chip, memory and cores. Read once, before any mixin applies, so it uses
 * no Minecraft classes. Every value comes from the JVM or {@code sysctl}; nothing is guessed from a model list except
 * the GPU family, which follows from the chip generation (M1 = Apple 7, M2 = Apple 8, M3/M4/A18 Pro = Apple 9, M5 = Apple 10).
 *
 * <p>Testing: {@code anneal-simulate-hardware.json} in the game directory overrides any of {@code os}, {@code arch},
 * {@code os_version}, {@code chip}, {@code memory_gb}, {@code cpu_cores}, {@code rosetta}. A simulated
 * profile is always shown as such in the settings and in reports.
 */
public final class Platform {
    /** The oldest macOS the native library is built for (build.gradle buildMetal, -mmacosx-version-min). */
    public static final int MIN_MACOS_MAJOR = 15;
    public static final String MIN_MACOS = "15.0";
    private static final Pattern M_CHIP = Pattern.compile("\\bM(\\d+)\\s*(Pro|Max|Ultra)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern A_CHIP = Pattern.compile("\\bA(\\d+)\\s*(Pro|Max|Ultra|Bionic)?", Pattern.CASE_INSENSITIVE);

    public record Info(String os, String arch, String osVersion, int osMajor, int osMinor, boolean rosetta,
                       String chip, int chipGeneration, String chipTier, String model, long memoryBytes,
                       int cpuCores, boolean simulated) {
        public boolean mac() { return os.toLowerCase(Locale.ROOT).contains("mac"); }
        public boolean arm64() { return arch.equals("aarch64") || arch.equals("arm64"); }
        public int memoryGb() { return (int) Math.round(memoryBytes / (double) (1L << 30)); }
        /** Metal GPU family name for the chip generation ("Apple 7" for M1 ...), or "unknown". */
        public String gpuFamily() {
            if (chipGeneration > 0) {
                return switch (chipGeneration) {
                    case 1 -> "Apple 7";
                    case 2 -> "Apple 8";
                    case 3, 4 -> "Apple 9";
                    case 5 -> "Apple 10";
                    default -> "Apple 10 or newer";
                };
            }
            if (chip != null) {
                Matcher a = A_CHIP.matcher(chip);
                if (a.find()) {
                    try {
                        int gen = Integer.parseInt(a.group(1));
                        return switch (gen) {
                            case 14 -> "Apple 7";
                            case 15, 16 -> "Apple 8";
                            case 17, 18 -> "Apple 9";
                            case 19 -> "Apple 10";
                            default -> gen > 19 ? "Apple 10 or newer" : "unknown";
                        };
                    } catch (NumberFormatException ignored) {
                        return "unknown";
                    }
                }
            }
            return "unknown";
        }
        /** Total physical CPU cores, independent of the number or names of core classes. */
        public String summary() {
            return String.format(Locale.ROOT, "%s, %d GB%s, %s %s%s", chip, memoryGb(),
                cpuCores > 0 ? ", " + cpuCores + " CPU cores" : "",
                mac() ? "macOS" : os, osVersion, simulated ? " (simulated)" : "");
        }
    }

    private static volatile Info info;

    private Platform() {}

    public static Info info() {
        Info i = info;
        if (i == null) {
            synchronized (Platform.class) {
                if (info == null) info = detect(Path.of(""));
                i = info;
            }
        }
        return i;
    }

    /**
     * Why Anneal cannot run on this computer, or null when it can. Apple silicon (M1 or later), a native arm64 Java (not
     * Rosetta) and macOS {@value #MIN_MACOS} or newer.
     */
    public static String unsupportedReason(Info i) {
        if (!i.mac()) return "Anneal requires macOS " + MIN_MACOS + " or newer on Apple silicon. This computer runs " + i.os() + ".";
        if (i.rosetta()) return "Java runs through Rosetta. Anneal requires Apple silicon (arm64) Java.";
        if (!i.arm64()) return "Anneal requires an Apple silicon Mac and arm64 Java. This Java build uses " + i.arch() + ".";
        if (i.osMajor() < MIN_MACOS_MAJOR) return "Anneal requires macOS " + MIN_MACOS + " or newer. This Mac runs macOS " + i.osVersion() + ". Minecraft will use its vanilla renderer.";
        return null;
    }

    static Info detect(Path gameDir) {
        String os = System.getProperty("os.name", "unknown");
        String arch = System.getProperty("os.arch", "unknown").toLowerCase(Locale.ROOT);
        String osVersion = System.getProperty("os.version", "0");
        boolean mac = os.toLowerCase(Locale.ROOT).contains("mac");
        String chip = mac ? sysctl("machdep.cpu.brand_string") : null;
        long memory = mac ? parseLong(sysctl("hw.memsize")) : Runtime.getRuntime().maxMemory();
        int cores = mac ? (int) parseLong(sysctl("hw.physicalcpu")) : 0;
        String model = mac ? sysctl("hw.model") : null;
        boolean rosetta = mac && "1".equals(sysctl("sysctl.proc_translated"));
        boolean simulated = false;
        Path file = gameDir.resolve("anneal-simulate-hardware.json");
        if (dev.anneal.BuildProfile.DEVELOPMENT && Files.isRegularFile(file)) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                simulated = true;
                os = string(text, "os", os);
                arch = string(text, "arch", arch);
                osVersion = string(text, "os_version", osVersion);
                chip = string(text, "chip", chip);
                String gb = string(text, "memory_gb", null);
                if (gb != null) memory = (long) (Double.parseDouble(gb) * (1L << 30));
                String cpu = string(text, "cpu_cores", null);
                if (cpu != null) cores = Integer.parseInt(cpu);
                else {
                    String pc = string(text, "p_cores", null);
                    String ec = string(text, "e_cores", null);
                    if (pc != null && ec != null) cores = Integer.parseInt(pc) + Integer.parseInt(ec);
                }
                rosetta = Boolean.parseBoolean(string(text, "rosetta", Boolean.toString(rosetta)));
            } catch (IOException | RuntimeException ex) {
                simulated = false;
            }
        }
        int[] version = version(osVersion);
        if (chip == null || chip.isBlank()) chip = mac ? "unknown Mac" : arch;
        Matcher m = M_CHIP.matcher(chip);
        int generation = 0;
        String tier = "";
        if (m.find()) {
            try {
                generation = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                generation = 0;
            }
            tier = m.group(2) == null ? "" : m.group(2);
        } else {
            Matcher a = A_CHIP.matcher(chip);
            if (a.find() && a.group(2) != null) tier = a.group(2);
        }
        return new Info(os, arch, osVersion, version[0], version[1], rosetta, chip.trim(), generation, tier,
            model == null ? "" : model.trim(), memory, cores, simulated);
    }

    /** Called once from the mixin plugin with the game directory, so a simulated profile is read from there. */
    public static synchronized void init(Path gameDir) {
        if (info == null) info = detect(gameDir);
    }

    private static int[] version(String v) {
        String[] parts = v.split("[^0-9]+");
        int major = 0, minor = 0;
        try {
            if (parts.length > 0 && !parts[0].isEmpty()) major = Integer.parseInt(parts[0]);
            if (parts.length > 1 && !parts[1].isEmpty()) minor = Integer.parseInt(parts[1]);
        } catch (NumberFormatException ignored) {
            // an odd version string stays 0.0 and is reported as such
        }
        return new int[] {major, minor};
    }

    private static long parseLong(String s) {
        if (s == null) return 0;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** One sysctl value, or null when the key does not exist or sysctl fails. */
    static String sysctl(String key) {
        try {
            Process p = new ProcessBuilder("/usr/sbin/sysctl", "-n", key).redirectErrorStream(false).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(2, TimeUnit.SECONDS) || p.exitValue() != 0) return null;
            String s = new String(out, StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : s;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** A flat JSON string or number member, without a JSON library (this runs before the game's libraries load). */
    static String string(String json, String key, String fallback) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\"([^\"]*)\"|(-?[0-9.]+)|(true|false))").matcher(json);
        if (!m.find()) return fallback;
        if (m.group(2) != null) return m.group(2);
        if (m.group(3) != null) return m.group(3);
        return m.group(4);
    }
}
