package dev.anneal.client.update;

import java.util.regex.Pattern;

/**
 * An Anneal version: {@code 0.2.0+mc26.3} stable, {@code 0.2.0-preview.1+mc26.3} preview,
 * {@code 0.2.0-ci.57+mc26.3.1a2b3c4} CI and {@code 0.2.0-local+mc26.3.1a2b3c4} local. Ordered by SemVer precedence:
 * build metadata (after "+") never counts, a release sorts after its pre-releases, and dot-separated pre-release parts
 * compare as numbers when both are numbers ({@code preview.10} after {@code preview.9}). Two versions that differ only
 * in build metadata compare as equal although {@link #equals} tells them apart.
 */
public record ReleaseVersion(String text, long major, long minor, long patch, String pre, String build)
        implements Comparable<ReleaseVersion> {

    /** STABLE and PREVIEW builds are for players and can update; CI, local and unknown pre-releases never update. */
    public enum Kind { STABLE, PREVIEW, DEVELOPMENT }

    private static final String NUMBER = "(0|[1-9][0-9]{0,8})";
    private static final String IDS = "[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*";
    private static final Pattern FORMAT = Pattern.compile(
        NUMBER + "\\." + NUMBER + "\\." + NUMBER + "(?:-(" + IDS + "))?(?:\\+(" + IDS + "))?");
    private static final Pattern PREVIEW = Pattern.compile("preview\\.[1-9][0-9]{0,8}");

    /** The version, or null when {@code s} is not one (no "v" prefix, no missing or zero-padded parts). */
    public static ReleaseVersion parse(String s) {
        if (s == null || s.length() > 128) return null;
        var m = FORMAT.matcher(s);
        if (!m.matches()) return null;
        return new ReleaseVersion(s, Long.parseLong(m.group(1)), Long.parseLong(m.group(2)), Long.parseLong(m.group(3)),
            m.group(4) == null ? "" : m.group(4), m.group(5) == null ? "" : m.group(5));
    }

    public Kind kind() {
        if (pre.isEmpty()) return Kind.STABLE;
        return PREVIEW.matcher(pre).matches() ? Kind.PREVIEW : Kind.DEVELOPMENT;
    }

    /**
     * The Minecraft version a stable or preview build names in its build metadata ({@code mc26.3} gives 26.3), or null.
     * CI and local builds add a commit after it, so for them this is not reliable and is not used.
     */
    public String minecraft() {
        return build.startsWith("mc") && build.length() > 2 ? build.substring(2) : null;
    }

    /** Without build metadata: "0.2.0", "0.2.0-preview.1". */
    public String plain() {
        int plus = text.indexOf('+');
        return plus < 0 ? text : text.substring(0, plus);
    }

    /** How players see it, as in release titles: "0.2.0", "0.2.0 Preview 1". */
    public String label() {
        String base = major + "." + minor + "." + patch;
        if (kind() == Kind.PREVIEW) return base + " Preview " + pre.substring("preview.".length());
        return plain();
    }

    @Override
    public int compareTo(ReleaseVersion o) {
        int c = Long.compare(major, o.major);
        if (c == 0) c = Long.compare(minor, o.minor);
        if (c == 0) c = Long.compare(patch, o.patch);
        if (c != 0) return c;
        if (pre.isEmpty() || o.pre.isEmpty()) return pre.isEmpty() == o.pre.isEmpty() ? 0 : pre.isEmpty() ? 1 : -1;
        String[] a = pre.split("\\."), b = o.pre.split("\\.");
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            boolean an = numeric(a[i]), bn = numeric(b[i]);
            if (an && bn) c = compareNumbers(a[i], b[i]);
            else if (an) c = -1;   // numbers sort before words
            else if (bn) c = 1;
            else c = a[i].compareTo(b[i]);
            if (c != 0) return c;
        }
        return Integer.compare(a.length, b.length);
    }

    public boolean newerThan(ReleaseVersion o) {
        return compareTo(o) > 0;
    }

    private static boolean numeric(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }

    /** Decimal strings of any length, leading zeros ignored. */
    private static int compareNumbers(String a, String b) {
        a = a.replaceFirst("^0+(?=.)", "");
        b = b.replaceFirst("^0+(?=.)", "");
        return a.length() != b.length() ? Integer.compare(a.length(), b.length()) : a.compareTo(b);
    }

    @Override
    public String toString() {
        return text;
    }
}
