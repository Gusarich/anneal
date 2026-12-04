package dev.anneal.client.update;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Downloads, checks and installs one release. Every failure leaves the running Anneal's jar where it was.
 *
 * <ol>
 *   <li>Refuses without a release key or a valid signature, before downloading anything.</li>
 *   <li>Downloads to {@code <staging>/<file>.part}. A part left by an earlier try is resumed with an HTTP range
 *   request; more bytes than the release has are refused, fewer leave the part for the next try.</li>
 *   <li>The size and the SHA-256 must match the signed entry; a part that does not match is deleted. The part is
 *   flushed to disk first, so a power cut after the swap cannot leave a half-written jar.</li>
 *   <li>The new jar is moved into the folder of the running jar under its final name in one atomic rename (copied
 *   there under a hidden temporary name first when the staging folder is on another volume). Fabric ignores the
 *   temporary name, so it never sees a half-written jar.</li>
 *   <li>A verified copy of the old jar is saved outside mods before replacement. The old active jar is then
 *   removed; macOS keeps its open file readable. If removal fails, the new jar is removed again. Quitting
 *   Minecraft waits up to five seconds for this swap. Older restore copies are cleaned up only after success.</li>
 * </ol>
 */
public final class UpdateInstaller {
    private UpdateInstaller() {}

    /** Download progress, from the download thread: bytes on disk so far of {@code total}. */
    public interface Progress {
        void bytes(long done, long total);
    }

    public record Installation(Path jar, String restoreCleanupWarning) {}

    /** Installs a verified release and retains the previous jar for recovery. */
    public static Installation install(ReleaseList.Entry e, String minecraft, PublicKey key, Path currentJar, Path staging,
                               String userAgent, Progress progress) throws UpdateFailure, InterruptedException {
        if (key == null) throw new UpdateFailure(UpdateFailure.Problem.NO_KEY, null);
        if (!ReleaseSignature.verify(key, e.fields(minecraft), e.signature()))
            throw new UpdateFailure(UpdateFailure.Problem.BAD_SIGNATURE, null);
        if (!UpdateHttp.allowed(e.url())) throw new UpdateFailure(UpdateFailure.Problem.INSECURE_LINK, e.url().toString());
        if (currentJar == null || !Files.isRegularFile(currentJar) || !currentJar.getFileName().toString().endsWith(".jar")
                || currentJar.toAbsolutePath().getParent() == null)
            throw new UpdateFailure(UpdateFailure.Problem.NOT_A_JAR, String.valueOf(currentJar));
        Path jar = currentJar.toAbsolutePath().normalize();
        Path target = jar.getParent().resolve(e.file());
        Path part = staging.resolve(e.file() + ".part");
        try {
            Files.createDirectories(staging);
            removeOtherParts(staging, part);
        } catch (IOException x) {
            throw new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, describe(x));
        }
        download(e, part, userAgent, progress);
        try {
            try (var channel = FileChannel.open(part, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            if (!sha256(part).equals(e.sha256())) {
                delete(part);
                throw new UpdateFailure(UpdateFailure.Problem.CHECKSUM, null);
            }
        } catch (UpdateFailure f) {
            throw f;
        } catch (IOException x) {
            throw new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, describe(x));
        }
        UpdateRollback.Saved saved;
        try {
            saved = UpdateRollback.prepare(jar, staging, e.sha256());
        } catch (IOException failure) {
            throw new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, describe(failure));
        }
        try {
            placeBeforeExit(part, target, jar);
        } catch (UpdateFailure failure) {
            try { UpdateRollback.discard(saved); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        return new Installation(target, UpdateRollback.keepOnly(saved));
    }

    /** Leaves {@code part} holding exactly {@code e.size()} bytes, or throws. */
    static void download(ReleaseList.Entry e, Path part, String userAgent, Progress progress) throws UpdateFailure, InterruptedException {
        HttpClient client = UpdateHttp.client();
        try {
            long have = Files.exists(part) ? size(part) : 0;
            if (have > e.size()) {
                delete(part);
                have = 0;
            }
            // Two rounds at most: a range the server answers wrongly is retried once from the start.
            for (int round = 0; round < 2 && have < e.size(); round++) {
                try (var opened = UpdateHttp.open(client, e.url(), userAgent, have)) {
                    boolean append;
                    if (have > 0 && opened.status() == 206 && rangeStart(opened.contentRange()) == have) {
                        append = true;
                    } else if (opened.status() == 200) {
                        append = false;
                        have = 0;
                    } else if (have > 0 && (opened.status() == 206 || opened.status() == 416)) {
                        delete(part);
                        have = 0;
                        continue;
                    } else {
                        throw new UpdateFailure(UpdateFailure.Problem.HTTP_STATUS, String.valueOf(opened.status()));
                    }
                    if (opened.contentLength() > e.size() - have) {
                        delete(part);
                        throw new UpdateFailure(UpdateFailure.Problem.TOO_LARGE, null);
                    }
                    try (OutputStream out = new Counting(open(part, append), have, e.size(), progress)) {
                        UpdateHttp.copy(opened.body(), out, e.size() - have);
                    } catch (UpdateFailure f) {
                        if (f.problem() == UpdateFailure.Problem.TOO_LARGE) delete(part);
                        throw f;
                    }
                    have = size(part);
                }
            }
            if (have < e.size()) throw new UpdateFailure(UpdateFailure.Problem.INCOMPLETE, have + " of " + e.size() + " bytes");
        } catch (UpdateFailure f) {
            throw f;
        } catch (IOException x) {
            // What is left is the connection: the file operations above report their own failures.
            throw new UpdateFailure(UpdateFailure.Problem.NETWORK, x.getMessage() == null ? x.getClass().getSimpleName() : x.getMessage());
        } finally {
            UpdateHttp.stop(client);
        }
    }

    /** The part file for writing, at its end or emptied. */
    private static OutputStream open(Path part, boolean append) throws UpdateFailure {
        try {
            return Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException x) {
            throw new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, describe(x));
        }
    }

    private static long size(Path part) throws UpdateFailure {
        try {
            return Files.size(part);
        } catch (IOException x) {
            throw new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, describe(x));
        }
    }

    private static void delete(Path part) throws UpdateFailure {
        try {
            Files.deleteIfExists(part);
        } catch (IOException x) {
            throw new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, describe(x));
        }
    }

    /** The first byte of a "Content-Range: bytes 100-999/1000" header, or -1. */
    static long rangeStart(String header) {
        if (header == null) return -1;
        var m = java.util.regex.Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").matcher(header.trim());
        return m.matches() ? Long.parseLong(m.group(1)) : -1;
    }

    /** {@link #place}, with Minecraft's exit held back (up to five seconds) until the swap is done. */
    static void placeBeforeExit(Path part, Path target, Path currentJar) throws UpdateFailure {
        var done = new CountDownLatch(1);
        var hook = new Thread(() -> {
            try {
                done.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // exit now
            }
        }, "Anneal update finishing");
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException closing) {
            throw new UpdateFailure(UpdateFailure.Problem.MOVE_FAILED, "Minecraft is closing");
        }
        try {
            place(part, target, currentJar);
        } finally {
            done.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException closing) {
                // the hook is running and returns at once
            }
        }
    }

    /** Moves the checked jar into place and deletes the old one; on failure exactly one Anneal jar stays. */
    static void place(Path part, Path target, Path currentJar) throws UpdateFailure {
        boolean sameFile;
        try {
            // Resolve spelling and case to the same directory entry, not merely the same inode.
            // A separate hard link or symlink must not be overwritten or mistaken for the active jar.
            boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            sameFile = exists && !Files.isSymbolicLink(target)
                && target.toRealPath().equals(currentJar.toRealPath());
            if (exists && !sameFile)
                throw new FileAlreadyExistsException(target.toString(), null, "another file already uses this name");
            moveIntoPlace(part, target);
        } catch (IOException x) {
            throw new UpdateFailure(UpdateFailure.Problem.MOVE_FAILED, describe(x));
        }
        // From here the new jar is in place: only the old one is left to remove.
        if (sameFile) return;   // the rename already replaced the old jar
        try {
            Files.delete(currentJar);
        } catch (NoSuchFileException gone) {
            // already gone: nothing left to remove
        } catch (IOException x) {
            try {
                Files.delete(target);
            } catch (IOException y) {
                throw new UpdateFailure(UpdateFailure.Problem.TWO_JARS, target.toString());
            }
            throw new UpdateFailure(UpdateFailure.Problem.OLD_JAR_STUCK, describe(x));
        }
    }

    /** Throws only while the new jar is not yet in place; cleanup after the rename never fails the update. */
    private static void moveIntoPlace(Path part, Path target) throws IOException {
        try {
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (AtomicMoveNotSupportedException otherVolume) {
            // copied next to the target first, then renamed there
        }
        Path tmp = target.resolveSibling(".anneal-update-" + Long.toHexString(System.nanoTime()) + ".tmp");
        try {
            Files.copy(part, tmp, StandardCopyOption.REPLACE_EXISTING);
            try (var channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException x) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // a hidden .tmp file is ignored by Fabric
            }
            throw x;
        }
        try {
            Files.deleteIfExists(part);
        } catch (IOException ignored) {
            // the next update removes leftover parts
        }
    }

    /** Deletes partial downloads of other releases. */
    private static void removeOtherParts(Path staging, Path keep) throws IOException {
        try (var files = Files.list(staging)) {
            for (Path p : (Iterable<Path>) files::iterator)
                if (p.getFileName().toString().endsWith(".part") && !p.equals(keep)) Files.deleteIfExists(p);
        }
    }

    /** What a file error says, without Java class names: "Operation not permitted: /path". */
    static String describe(IOException x) {
        if (x instanceof AccessDeniedException a) return "permission denied: " + a.getFile();
        if (x instanceof NoSuchFileException n) return "not found: " + n.getFile();
        if (x instanceof FileSystemException f && f.getReason() != null)
            return f.getReason() + (f.getFile() == null ? "" : ": " + f.getFile());
        return x.getMessage() != null ? x.getMessage() : x.getClass().getSimpleName();
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 << 10];
            int n;
            while ((n = in.read(buffer)) > 0) digest.update(buffer, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException x) {
            throw new IllegalStateException(x);
        }
    }

    /** Reports bytes on disk (earlier ones included) as they are written; a disk error is not a network error. */
    private static final class Counting extends FilterOutputStream {
        private final long total;
        private final Progress progress;
        private long done;

        Counting(OutputStream out, long done, long total, Progress progress) {
            super(out);
            this.done = done;
            this.total = total;
            this.progress = progress;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
            } catch (IOException x) {
                throw new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, describe(x));
            }
            done += len;
            if (progress != null) progress.bytes(done, total);
        }
    }
}
