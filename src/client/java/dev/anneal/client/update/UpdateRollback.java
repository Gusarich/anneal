package dev.anneal.client.update;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** Keeps a verified local copy of the previous jar outside the mods directory. */
public final class UpdateRollback {
    private static final String JAR = "previous.jar", RECORD = "restore.json";
    /** Metadata holds two hashes and a filename. Bound malformed or replaced records before reading them. */
    private static final long MAX_RECORD_BYTES = 8192;
    private UpdateRollback() {}

    public record Saved(Path directory, String previousFile, String previousHash, String installedHash, long created) {
        public Path jar() { return directory.resolve(JAR); }
    }

    /**
     * Prepare recovery before changing an installed jar. The installed hash makes this record usable only after
     * the matching update succeeds, including when the process exits before old-backup cleanup finishes.
     */
    static Saved prepare(Path currentJar, Path staging, String installedHash) throws IOException {
        requireHash(installedHash);
        String name = currentJar.getFileName().toString();
        requireFileName(name);
        String hash = UpdateInstaller.sha256(currentJar);
        Path root = staging.resolve("rollback");
        Files.createDirectories(root);
        Path directory = Files.createTempDirectory(root, installedHash + "-");
        try {
            Path copy = directory.resolve(JAR);
            Files.copy(currentJar, copy);
            force(copy);
            if (!hash.equals(UpdateInstaller.sha256(copy)) || !hash.equals(UpdateInstaller.sha256(currentJar)))
                throw new IOException("The installed jar changed while its restore copy was being made");
            var saved = new Saved(directory, name, hash, installedHash, System.currentTimeMillis());
            var json = new JsonObject();
            json.addProperty("format", 1);
            json.addProperty("previous_file", name);
            json.addProperty("previous_sha256", hash);
            json.addProperty("installed_sha256", installedHash);
            json.addProperty("created_millis", saved.created());
            Path temporary = directory.resolve(RECORD + ".tmp");
            Files.writeString(temporary, json.toString(), StandardOpenOption.CREATE_NEW);
            force(temporary);
            Files.move(temporary, directory.resolve(RECORD), StandardCopyOption.ATOMIC_MOVE);
            return saved;
        } catch (IOException | RuntimeException failure) {
            try { discardPrepared(directory); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** Returns the previous version for this exact installed jar, or null when there is none. */
    public static Saved available(Path currentJar, Path staging) throws IOException {
        if (currentJar == null || !Files.isRegularFile(currentJar)) return null;
        Path root = staging.resolve("rollback");
        if (!Files.isDirectory(root)) return null;
        String currentHash = UpdateInstaller.sha256(currentJar);
        Saved newest = null;
        try (var paths = Files.list(root)) {
            for (Path directory : paths.toList()) {
                if (!directory.getFileName().toString().startsWith(currentHash + "-")
                        || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
                // An interrupted preparation never published a complete record.
                if (!Files.isRegularFile(directory.resolve(RECORD), LinkOption.NOFOLLOW_LINKS)) continue;
                Saved saved = read(directory);
                if (!saved.installedHash().equals(currentHash)) throw new IOException("Restore metadata does not match its folder");
                if (newest == null || saved.created() > newest.created()) newest = saved;
            }
        }
        if (newest != null && (!Files.isRegularFile(newest.jar(), LinkOption.NOFOLLOW_LINKS)
                || !newest.previousHash().equals(UpdateInstaller.sha256(newest.jar()))))
            throw new IOException("The saved previous jar failed its integrity check");
        return newest;
    }

    /** Restore is an explicit action. The original backup remains available for manual recovery. */
    public static Path restore(Path currentJar, Path staging) throws IOException, UpdateFailure {
        Saved saved = available(currentJar, staging);
        if (saved == null) throw new IOException("No previous version is saved for this installed jar");
        Path current = currentJar.toAbsolutePath().normalize();
        Path target = current.getParent().resolve(saved.previousFile());
        if (Files.exists(target) && !Files.isSameFile(target, current)
                && !saved.previousHash().equals(UpdateInstaller.sha256(target)))
            throw new IOException("A different file already uses the previous jar's name");
        Path part = Files.createTempFile(staging, "anneal-restore-", ".part");
        boolean placed = false;
        try {
            Files.copy(saved.jar(), part, StandardCopyOption.REPLACE_EXISTING);
            force(part);
            if (!saved.previousHash().equals(UpdateInstaller.sha256(part))
                    || !saved.installedHash().equals(UpdateInstaller.sha256(current)))
                throw new IOException("The restore source or installed jar changed");
            UpdateInstaller.placeBeforeExit(part, target, current);
            placed = true;
            return target;
        } finally {
            // A cleanup problem cannot misreport a completed restore as a failed replacement.
            try {
                Files.deleteIfExists(part);
            } catch (IOException cleanup) {
                if (!placed) throw cleanup;
                org.slf4j.LoggerFactory.getLogger("anneal").warn("Restore completed; temporary file cleanup failed", cleanup);
            }
        }
    }

    /** Cleanup cannot turn a successful update into a failed update. Return a warning when it is incomplete. */
    static String keepOnly(Saved keep) {
        try (var paths = Files.list(keep.directory().getParent())) {
            for (Path directory : paths.toList()) {
                if (directory.equals(keep.directory()) || !ownedDirectoryName(directory)
                        || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(directory.resolve(RECORD), LinkOption.NOFOLLOW_LINKS)) continue;
                read(directory);
                deleteCompleted(directory);
            }
            return null;
        } catch (IOException | RuntimeException failure) {
            return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        }
    }

    /** Only this attempt's own prepared files may be removed after a refused update. */
    static void discard(Saved saved) throws IOException {
        discardPrepared(saved.directory());
    }

    private static Saved read(Path directory) throws IOException {
        Path record = directory.resolve(RECORD);
        if (Files.size(record) > MAX_RECORD_BYTES) throw new IOException("Restore metadata is too large");
        try {
            var json = JsonParser.parseString(Files.readString(record)).getAsJsonObject();
            if (json.get("format").getAsInt() != 1) throw new IOException("Unsupported restore metadata");
            String name = json.get("previous_file").getAsString();
            String before = json.get("previous_sha256").getAsString();
            String after = json.get("installed_sha256").getAsString();
            long created = json.get("created_millis").getAsLong();
            requireFileName(name);
            requireHash(before);
            requireHash(after);
            if (created < 0 || !directory.getFileName().toString().startsWith(after + "-"))
                throw new IOException("Invalid restore metadata");
            return new Saved(directory, name, before, after, created);
        } catch (RuntimeException failure) {
            throw new IOException("Restore metadata could not be read", failure);
        }
    }

    private static void requireHash(String hash) throws IOException {
        if (hash == null || !hash.matches("[0-9a-f]{64}")) throw new IOException("Invalid restore checksum");
    }

    private static void requireFileName(String name) throws IOException {
        if (name == null || !name.endsWith(".jar") || name.contains("/") || name.contains("\\")
                || Path.of(name).getNameCount() != 1)
            throw new IOException("Invalid previous jar filename");
    }

    private static boolean ownedDirectoryName(Path directory) {
        return directory.getFileName().toString().matches("[0-9a-f]{64}-[0-9]+");
    }

    private static void deleteCompleted(Path directory) throws IOException {
        try (var children = Files.list(directory)) {
            if (children.anyMatch(p -> !p.getFileName().toString().equals(JAR) && !p.getFileName().toString().equals(RECORD)))
                throw new IOException("A restore folder contains unexpected files");
        }
        Files.deleteIfExists(directory.resolve(JAR));
        Files.delete(directory.resolve(RECORD));
        Files.delete(directory);
    }

    private static void discardPrepared(Path directory) throws IOException {
        Files.deleteIfExists(directory.resolve(RECORD + ".tmp"));
        Files.deleteIfExists(directory.resolve(RECORD));
        Files.deleteIfExists(directory.resolve(JAR));
        Files.deleteIfExists(directory);
    }

    private static void force(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
    }
}
