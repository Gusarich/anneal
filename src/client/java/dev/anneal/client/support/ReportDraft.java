package dev.anneal.client.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** An immutable, reviewed report and its owned upload copy. Deliberate exports are separate files. */
public final class ReportDraft {
    /** Matches the report service upload limit. Read at most one byte beyond it. */
    static final int MAX_UPLOAD_BYTES = 20 * 1024 * 1024;
    private final Path archive;
    private final String digest;
    private final Map<String, String> entries;

    private ReportDraft(Path archive, String digest, Map<String, String> entries) {
        this.archive = archive;
        this.digest = digest;
        this.entries = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(entries));
    }

    static ReportDraft create(Path folder, Map<String, String> entries) throws IOException {
        Files.createDirectories(folder);
        Path archive = Files.createTempFile(folder, "anneal-report-", ".zip");
        boolean complete = false;
        try {
            try (var out = new ZipOutputStream(Files.newOutputStream(archive))) {
                for (var entry : entries.entrySet()) {
                    out.putNextEntry(new ZipEntry(entry.getKey()));
                    out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                    out.closeEntry();
                }
            }
            var draft = new ReportDraft(archive, hash(archive), entries);
            complete = true;
            return draft;
        } finally {
            if (!complete) Files.deleteIfExists(archive);
        }
    }

    public Path archive() { return archive; }
    public Map<String, String> entries() { return entries; }

    /** Upload only the bytes whose contents the review screen showed. */
    public void verify() throws IOException {
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS) || !hash(archive).equals(digest))
            throw new IOException("The report file changed. Create a new report before sending it.");
    }

    /** The HTTP body uses this exact snapshot, never a file reopened after verification. */
    public synchronized byte[] uploadBytes() throws IOException {
        byte[] bytes = readBounded(archive);
        if (!hash(bytes).equals(digest))
            throw new IOException("The report file changed. Create a new report before sending it.");
        return bytes;
    }

    static byte[] readBounded(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The report is not a regular file.");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_UPLOAD_BYTES + 1);
            if (bytes.length > MAX_UPLOAD_BYTES)
                throw new IOException("The report is larger than the 20 MB upload limit.");
            return bytes;
        }
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    /** Called only after a successful upload or an explicit cancellation. Failed uploads remain available. */
    public synchronized void discardUploadCopy() throws IOException {
        verify();
        Files.delete(archive);
    }

    public synchronized Path saveCopy() throws IOException {
        byte[] reviewed = uploadBytes();
        Path copy = Files.createTempFile(archive.getParent(), "anneal-saved-report-", ".zip");
        try {
            Files.write(copy, reviewed);
            return copy;
        } catch (IOException e) {
            Files.deleteIfExists(copy);
            throw e;
        }
    }

    private static String hash(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[16384];
                for (int count; (count = input.read(buffer)) >= 0;) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
