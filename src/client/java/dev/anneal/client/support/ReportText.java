package dev.anneal.client.support;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/** Bounded log excerpts with credential and player data removed. No game state is read here. */
final class ReportText {
    static final int MAX_LOG_BYTES = 4 << 20;
    private static final String NATIVE_LAUNCH = "=== Anneal native launch ";
    private static final String KEYS = "(?:[\\w.-]*(?:token|password|secret|api[_-]?key|secret[_-]?access[_-]?key|authorization|session(?:[_.-]?(?:id|key))?)"
        + "|[\\w.-]*(?:user[_.-]?name|proxy[_.-]?user)|uuid|xuid|client[_.-]?id|server[_.-]?address|world[_.-]?name)";
    private static final Pattern PRIVATE_KEY = Pattern.compile("(?i)" + KEYS);
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)(?<![\\w.-])(?:[\"']?--(" + KEYS
        + ")[\"']?(?:[ \\t]*=\\s*|\\s+|[ \\t]*,[ \\t]*)|[\"']?-D(" + KEYS
        + ")[\"']?\\s*=\\s*|[\"']?(" + KEYS + ")[\"']?\\s*[:=]\\s*)");
    private static final Pattern CONNECT = Pattern.compile("(Connecting to )([^,\\s]+)(, ?\\d+)?");
    private static final Pattern IPV4 = Pattern.compile("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b");
    private static final Pattern UUID = Pattern.compile("(?i)(?<![0-9a-f])[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?![0-9a-f])");
    private static final Pattern IPV6 = Pattern.compile("(?<![\\w:])(?:[0-9a-fA-F]{0,4}:){2,}[0-9a-fA-F:.]*(?:%[\\w.-]+)?(?![\\w:])");
    private static final Pattern URL = Pattern.compile("(?i)https?://[^\\s<>\"']+");
    private static final String[] SECTIONS = {"Native frames:", "Java frames:", "Stack:", "Current thread (",
        "VM Arguments:", "Environment Variables:", "Dynamic libraries:", "Heap:", "Registers:"};

    private ReportText() {}

    /** The same private field names apply to structured settings and log records. */
    static boolean privateKey(String key) { return PRIVATE_KEY.matcher(key).matches(); }

    static String read(Path file, String player) throws IOException {
        return read(file, player, MAX_LOG_BYTES);
    }

    static String read(Path file, String player, int limit) throws IOException {
        if (limit < 128) throw new IllegalArgumentException("Log excerpt limit is too small");
        try (var channel = Files.newByteChannel(file)) {
            long size = channel.size();
            if (size <= limit) return scrub(window(channel, 0, (int) size), player);
            int headBytes = limit / 4;
            int tailBytes = limit - headBytes;
            String head = completeHead(window(channel, 0, headBytes));
            String tail = completeTail(window(channel, size - tailBytes, tailBytes));
            return "[Anneal report: log truncated from " + size + " bytes. Read at most " + limit + " bytes.]\n"
                + scrub(head, player) + "\n[Anneal report: middle and partial boundary records omitted.]\n"
                + scrub(tail, player);
        }
    }

    static String readNewestNativeLaunch(Path file, String player) throws IOException {
        return readNewestNativeLaunch(file, player, MAX_LOG_BYTES);
    }

    static String readNewestNativeLaunch(Path file, String player, int limit) throws IOException {
        if (limit < 128) throw new IllegalArgumentException("Log excerpt limit is too small");
        try (var channel = Files.newByteChannel(file)) {
            long size = channel.size();
            long start = Math.max(0, size - limit);
            String tail = window(channel, start, (int) (size - start));
            if (tail.isEmpty()) return "";
            int marker = tail.lastIndexOf(NATIVE_LAUNCH);
            while (marker >= 0) {
                if (marker == 0 ? start == 0 : tail.charAt(marker - 1) == '\n')
                    return scrub(tail.substring(marker), player);
                marker = tail.lastIndexOf(NATIVE_LAUNCH, marker - 1);
            }
            // Never attach an older launch's head when the current launch is larger than this window.
            return "[Anneal report: native launch header not found in the bounded tail. Read at most " + limit
                + " bytes; partial boundary records omitted.]\n" + scrub(completeTail(tail), player);
        }
    }

    private static String window(SeekableByteChannel channel, long start, int count) throws IOException {
        var buffer = ByteBuffer.allocate(count);
        channel.position(start);
        while (buffer.hasRemaining() && channel.read(buffer) > 0) {}
        // Native crash output can contain incomplete UTF-8. Keep the readable text instead of losing the report.
        return new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8);
    }

    private static String completeHead(String text) {
        return text.substring(0, text.lastIndexOf('\n') + 1);
    }

    private static String completeTail(String text) {
        // The first line, or its wrapped continuation, can be a value whose credential key was cut off.
        // Resume only at a log record, crash section or stack frame. A giant partial line is never retained.
        int start = text.indexOf('\n') + 1;
        if (start == 0) return "";
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            if (end < 0) end = text.length();
            if (recordStart(text.substring(start, end))) return text.substring(start);
            start = end + 1;
        }
        return "";
    }

    private static boolean recordStart(String line) {
        boolean time = line.length() >= 10 && line.charAt(0) == '[' && line.charAt(3) == ':'
            && line.charAt(6) == ':' && (line.charAt(9) == ']' || line.charAt(9) == '.');
        if (time || line.startsWith("---------------") || line.startsWith("=== Anneal native launch ")
                || line.startsWith("-- ") && line.endsWith(" --")) return true;
        for (String label : SECTIONS)
            if (line.startsWith(label)) return true;
        String frame = line.stripLeading();
        if (frame.startsWith("at ") && frame.contains("(") && frame.endsWith(")")) return true;
        if (frame.length() < 3 || !Character.isWhitespace(frame.charAt(1))) return false;
        String rest = frame.substring(1).stripLeading();
        if (rest.isEmpty()) return false;
        return switch (frame.charAt(0)) {
            case 'C', 'V' -> rest.startsWith("[") || rest.startsWith("0x");
            case 'v' -> rest.startsWith("~StubRoutines");
            case 'J' -> Character.isDigit(rest.charAt(0));
            case 'j' -> rest.contains("(") && rest.contains(")");
            default -> false;
        };
    }

    static String scrub(String text, String player) {
        String safe = credentials(withoutEnvironment(text));
        safe = safe.replaceAll("/Users/[^/\\\\\\r\\n\"<>]+", "/Users/<user>");
        safe = safe.replaceAll("(?im)(\\b(?:monitor[ _-]*)?serial(?:[ _-]*number)?[ \\t]*[:=][ \\t]*)[^\\r\\n,}]+", "$1<redacted>");

        var out = new StringBuilder(safe.length());
        int start = 0, end;
        do {
            end = safe.indexOf('\n', start);
            String line = safe.substring(start, end < 0 ? safe.length() : end);
            if (!line.contains("[CHAT]")) {
                line = CONNECT.matcher(line).replaceAll("$1<server>");
                line = IPV4.matcher(line).replaceAll("<ip>");
                line = IPV6.matcher(line).replaceAll(match -> {
                    String value = match.group();
                    return value.contains("::") || value.chars().filter(c -> c == ':').count() >= 3
                        ? "<ip>" : java.util.regex.Matcher.quoteReplacement(value);
                });
                line = UUID.matcher(line).replaceAll("<id>");
                line = URL.matcher(line).replaceAll("<url>");
                if (player != null && player.length() >= 3) line = line.replace(player, "<player>");
                out.append(line).append('\n');
            }
            start = end + 1;
        } while (end >= 0);
        return out.toString();
    }

    /** Native crash reports can dump arbitrary environment values. They are not diagnostic settings. */
    private static String withoutEnvironment(String text) {
        var out = new StringBuilder(text.length());
        boolean environment = false;
        for (String line : text.split("\\n", -1)) {
            if (line.strip().equals("Environment Variables:")) {
                out.append("Environment Variables:\n[Environment values omitted.]\n");
                environment = true;
                continue;
            }
            if (environment) {
                if (!recordStart(line) && !line.startsWith("Signal Handlers:")) continue;
                environment = false;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    private static String credentials(String text) {
        var out = new StringBuilder(text.length());
        var matcher = CREDENTIAL.matcher(text);
        int start = 0;
        while (matcher.find(start)) {
            int value = matcher.end();
            out.append(text, start, value);
            String key = matcher.group(1) != null ? matcher.group(1) : matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
            int end = value;
            int lineEnd = text.indexOf('\n', value);
            if (text.substring(matcher.start(), value).contains("\n")
                    && recordStart(text.substring(value, lineEnd < 0 ? text.length() : lineEnd))) {
                start = value;
                continue;
            }
            if (value < text.length() && (text.charAt(value) == '"' || text.charAt(value) == '\'')) {
                char quote = text.charAt(value);
                QuoteEnd quoted = quotedEnd(text, value);
                end = quoted.end();
                out.append(quote).append("<redacted>");
                if (quoted.closed()) out.append(quote);
            } else {
                end = matcher.group(3) == null ? wordEnd(text, value) : fieldEnd(text, value);
                if (key.toLowerCase(Locale.ROOT).endsWith("authorization")) {
                    int schemeEnd = wordEnd(text, value);
                    String scheme = text.substring(value, schemeEnd);
                    if (scheme.equalsIgnoreCase("Bearer") || scheme.equalsIgnoreCase("Basic")) {
                        out.append(scheme).append(' ');
                        if (matcher.group(3) == null) end = authorizationEnd(text, schemeEnd);
                    }
                }
                end = continuationEnd(text, end);
                out.append("<redacted>");
            }
            start = end;
        }
        out.append(text, start, text.length());
        return out.toString();
    }

    private record QuoteEnd(int end, boolean closed) {}

    private static QuoteEnd quotedEnd(String text, int value) {
        char quote = text.charAt(value);
        int end = value + 1;
        while (end < text.length() && text.charAt(end) != quote) {
            if (text.charAt(end) == '\\' && end + 1 < text.length()) end++;
            end++;
        }
        if (end < text.length()) return new QuoteEnd(end + 1, true);
        int line = text.indexOf('\n', value);
        while (line >= 0) {
            int next = text.indexOf('\n', line + 1);
            if (recordStart(text.substring(line + 1, next < 0 ? text.length() : next))) return new QuoteEnd(line, false);
            line = next;
        }
        return new QuoteEnd(end, false);
    }

    private static int authorizationEnd(String text, int schemeEnd) {
        int credential = schemeEnd;
        while (credential < text.length() && Character.isWhitespace(text.charAt(credential))) credential++;
        if (credential == text.length()) return schemeEnd;
        int lineEnd = text.indexOf('\n', credential);
        // A missing credential must not consume the next frame, record or command-line option.
        if (recordStart(text.substring(credential, lineEnd < 0 ? text.length() : lineEnd))
                || text.startsWith("--", credential) || text.startsWith("-D", credential)) return schemeEnd;
        char first = text.charAt(credential);
        return first == '"' || first == '\'' ? quotedEnd(text, credential).end() : wordEnd(text, credential);
    }

    private static int wordEnd(String text, int start) {
        int end = start;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end)) && ",;}&])".indexOf(text.charAt(end)) < 0) end++;
        return end;
    }

    private static int fieldEnd(String text, int start) {
        int end = start;
        while (end < text.length() && "\r\n,;}&])".indexOf(text.charAt(end)) < 0) end++;
        return end;
    }

    private static int continuationEnd(String text, int start) {
        // Without quotes, a wrapped value has no reliable end. Redact the rest of its paragraph.
        // A blank line or a new log record, crash section or frame ends the paragraph.
        int end = start;
        while (end < text.length()) {
            int next = end;
            while (next < text.length() && (text.charAt(next) == ' ' || text.charAt(next) == '\t' || text.charAt(next) == '\r')) next++;
            if (next == text.length() || text.charAt(next) != '\n') break;
            int lineEnd = text.indexOf('\n', next + 1);
            if (lineEnd < 0) lineEnd = text.length();
            String line = text.substring(next + 1, lineEnd);
            if (line.isBlank() || recordStart(line)) break;
            end = lineEnd;
        }
        return end;
    }
}
