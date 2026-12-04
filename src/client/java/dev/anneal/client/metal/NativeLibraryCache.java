package dev.anneal.client.metal;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** Verifies and atomically repairs the bundled library cache without loading native code. */
final class NativeLibraryCache {
    static final int MAX_RESOURCE_BYTES = 64 * 1024 * 1024;
    static final String LIBRARY = "libanneal_metal.dylib";
    static final String LOCK = ".extract.lock";
    private static final ReentrantLock PROCESS_LOCK = new ReentrantLock();

    interface Storage {
        void write(Path temp, byte[] bytes) throws IOException;
        void publish(Path temp, Path target) throws IOException;
    }

    static final Storage DISK = new Storage() {
        @Override public void write(Path temp, byte[] bytes) throws IOException {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
        }

        @Override public void publish(Path temp, Path target) throws IOException {
            // Both paths are siblings. An unsupported atomic move fails; never copy into the final file.
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    };

    private NativeLibraryCache() {}

    static Path extract(Path root, InputStream resource) throws IOException {
        return extract(root, resource, MAX_RESOURCE_BYTES, DISK);
    }

    /** The smaller bound and storage seam exercise this same extraction path with synthetic failures. */
    static Path extract(Path root, InputStream resource, int limit, Storage storage) throws IOException {
        Objects.requireNonNull(resource, "bundled native library");
        Objects.requireNonNull(storage, "native cache storage");
        if (limit < 1 || limit > MAX_RESOURCE_BYTES) throw new IllegalArgumentException("native library byte bound");
        byte[] bytes = resource.readNBytes(limit + 1);
        if (bytes.length == 0) throw new IOException("Anneal bundled native library is empty");
        if (bytes.length > limit) throw new IOException("Anneal bundled native library exceeds the byte bound");
        byte[] digest = sha256().digest(bytes);
        Path dir = root.resolve(HexFormat.of().formatHex(digest));
        Path target = dir.resolve(LIBRARY);
        Files.createDirectories(dir);
        if (matches(target, bytes.length, digest)) return target;

        try {
            PROCESS_LOCK.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            var failure = new InterruptedIOException("Interrupted while waiting for Anneal native cache repair");
            failure.initCause(interrupted);
            throw failure;
        }
        try {
            // Keep this file permanently: unlinking it could split processes across different lock inodes.
            try (var channel = FileChannel.open(dir.resolve(LOCK), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); var lock = channel.lock()) {
                if (!lock.isValid()) throw new IOException("Anneal native cache lock is invalid");
                if (matches(target, bytes.length, digest)) return target;
                return repair(target, bytes, digest, storage);
            }
        } finally {
            PROCESS_LOCK.unlock();
        }
    }

    private static Path repair(Path target, byte[] bytes, byte[] digest, Storage storage) throws IOException {
        Path temp = null;
        Throwable failure = null;
        try {
            temp = Files.createTempFile(target.getParent(), ".anneal-native-", ".tmp");
            storage.write(temp, bytes);
            if (!matches(temp, bytes.length, digest)) throw new IOException("Anneal native cache temp verification failed");
            // A valid final file is never renamed over: dyld may already have mapped its inode.
            if (matches(target, bytes.length, digest)) return target;
            storage.publish(temp, target);
            if (!matches(target, bytes.length, digest)) throw new IOException("Anneal native cache verification failed");
            return target;
        } catch (IOException | RuntimeException | Error original) {
            failure = original;
            throw original;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException | RuntimeException cleanup) {
                    if (failure != null) failure.addSuppressed(cleanup);
                    else throw cleanup;
                }
            }
        }
    }

    private static boolean matches(Path path, int length, byte[] digest) throws IOException {
        try {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() != length) return false;
            var actual = sha256();
            try (var stream = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[8192];
                int remaining = length;
                while (remaining > 0) {
                    int read = stream.read(buffer, 0, Math.min(remaining, buffer.length));
                    if (read < 0) return false;
                    if (read == 0) continue;
                    actual.update(buffer, 0, read);
                    remaining -= read;
                }
                if (stream.read() != -1) return false;
            }
            return MessageDigest.isEqual(actual.digest(), digest);
        } catch (NoSuchFileException absent) {
            return false;
        }
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("SHA-256 is unavailable for Anneal native cache verification", unavailable);
        }
    }
}
