package dev.anneal.client.support;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reversible mod-file changes. The journal is recorded before a jar is renamed. */
public final class ModMigration {
    public record Entry(String file, List<String> modIds) {
        public Entry {
            if (!safeName(file)) throw new IllegalArgumentException("Invalid disabled mod filename");
            modIds = List.copyOf(modIds);
        }
    }

    private ModMigration() {}

    private static final java.util.Set<String> RENDERER_ONLY = java.util.Set.of(
        "sodium", "sodium-extra", "reeses-sodium-options", "indium", "iris",
        "mcopt-metal", "metallum", "ciderlight", "betterblockentities", "nvidium", "voxy",
        "distanthorizons", "ixeris");

    /** Only reviewed renderer and graphics-settings modules qualify. Unknown dependents require consent. */
    public static boolean rendererOnly(java.util.Set<String> ids) {
        return !ids.isEmpty() && RENDERER_ONLY.containsAll(ids);
    }

    private static final java.util.Set<String> VOXY_BUNDLED = java.util.Set.of(
        "org_apache_commons_commons-pool2", "sodiumprovider", "redis_clients_jedis",
        "org_lwjgl_lwjgl-lmdb_natives-linux", "org_lwjgl_lwjgl-lmdb_natives-windows",
        "org_lwjgl_lwjgl-lmdb", "org_lwjgl_lwjgl-zstd_natives-linux",
        "org_lwjgl_lwjgl-zstd_natives-windows", "org_lwjgl_lwjgl-zstd",
        "org_lz4_lz4-java", "org_rocksdb_rocksdbjni", "org_tukaani_xz");

    /** A previous Keep or Undo choice is never overridden when another add-on is installed. */
    public static boolean automatic(java.util.Set<String> ids, java.util.Set<String> kept) {
        return automatic(ids, kept, Map.of());
    }

    /** Bundled libraries qualify only inside their reviewed renderer jar, never as separate files. */
    public static boolean automatic(java.util.Set<String> ids, java.util.Set<String> kept,
            Map<String, String> bundledOwners) {
        if (ids.isEmpty() || !java.util.Collections.disjoint(ids, kept)) return false;
        for (String id : ids) {
            if (RENDERER_ONLY.contains(id)) continue;
            String owner = bundledOwners.get(id);
            boolean reviewed = "voxy".equals(owner) && VOXY_BUNDLED.contains(id)
                || "distanthorizons".equals(owner) && "fabric-client-gametest-api-v1".equals(id);
            if (!reviewed || !ids.contains(owner)) return false;
        }
        return true;
    }

    private record SharedModule(String version, JsonObject requirements, String digest) {}

    /** Independent providers must keep dependency contracts and satisfy every installed version constraint. */
    public static java.util.Set<String> sharedFabricModules(Path removedJar, Path providerJar,
            java.util.Set<String> wanted, java.util.function.BiPredicate<String, String> versionAllowed) throws IOException {
        if (wanted.isEmpty()) return java.util.Set.of();
        if (wanted.stream().anyMatch(id -> !id.equals("fabric-api") && !id.startsWith("fabric-")))
            throw new IOException("Only shared Fabric modules can use this check.");
        var removed = new LinkedHashMap<String, java.util.Set<SharedModule>>();
        var provider = new LinkedHashMap<String, java.util.Set<SharedModule>>();
        scanModules(removedJar, wanted, removed);
        scanModules(providerJar, wanted, provider);
        var available = new java.util.LinkedHashSet<String>();
        for (String id : wanted) {
            var source = removed.getOrDefault(id, java.util.Set.of());
            if (source.size() != 1) continue;
            SharedModule current = source.iterator().next();
            var replacements = provider.getOrDefault(id, java.util.Set.of());
            if (replacements.size() != 1) continue;
            for (SharedModule replacement : replacements) {
                if (current.digest().equals(replacement.digest())
                        || (current.requirements().equals(replacement.requirements())
                            && versionAllowed.test(id, replacement.version()))) {
                    available.add(id);
                    break;
                }
            }
        }
        return java.util.Set.copyOf(available);
    }

    // Limits bound archive work during startup. Larger or unusual bundles use the visible manual path.
    private static final int NESTED_JAR_LIMIT = 16 * 1024 * 1024;
    private static final int BUNDLE_SCAN_LIMIT = 64 * 1024 * 1024;

    private static void scanModules(Path jar, java.util.Set<String> wanted,
            Map<String, java.util.Set<SharedModule>> hashes) throws IOException {
        if (!Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The mod provider is not a regular local jar.");
        int[] budget = {BUNDLE_SCAN_LIMIT};
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var metadata = zip.getEntry("fabric.mod.json");
            if (metadata == null) throw new IOException("The mod provider has no Fabric metadata.");
            JsonObject mod;
            try (var input = zip.getInputStream(metadata)) { mod = moduleMetadata(bounded(input, 65536, budget)); }
            if (!mod.has("jars")) return;
            for (var child : mod.getAsJsonArray("jars")) {
                var entry = zip.getEntry(child.getAsJsonObject().get("file").getAsString());
                if (entry == null) throw new IOException("A bundled mod is missing.");
                try (var input = zip.getInputStream(entry)) {
                    scanNested(bounded(input, NESTED_JAR_LIMIT, budget), wanted, hashes, budget, 0);
                }
            }
        } catch (RuntimeException invalid) {
            throw new IOException("The bundled mod metadata could not be read.", invalid);
        }
    }

    private static byte[] bounded(java.io.InputStream input, int limit, int[] budget) throws IOException {
        int available = Math.min(limit, budget[0]);
        byte[] bytes = input.readNBytes(available + 1);
        if (bytes.length > available) throw new IOException("The mod bundle exceeds the migration scan limit.");
        budget[0] -= bytes.length;
        return bytes;
    }

    private static JsonObject moduleMetadata(byte[] bytes) throws IOException {
        try { return JsonParser.parseString(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject(); }
        catch (RuntimeException invalid) { throw new IOException("The bundled mod metadata is invalid.", invalid); }
    }

    private static void scanNested(byte[] bytes, java.util.Set<String> wanted,
            Map<String, java.util.Set<SharedModule>> hashes, int[] budget, int depth) throws IOException {
        if (depth >= 8) throw new IOException("The mod bundle is nested too deeply.");
        byte[] metadata = null;
        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals("fabric.mod.json")) {
                    metadata = bounded(zip, 65536, budget);
                    break;
                }
                bounded(zip, NESTED_JAR_LIMIT, budget);
            }
        }
        if (metadata == null) return;
        JsonObject mod = moduleMetadata(metadata);
        String id = mod.get("id").getAsString();
        if (wanted.contains(id)) {
            try {
                String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
                var requirements = new JsonObject();
                for (String key : List.of("depends", "breaks", "provides", "environment"))
                    if (mod.has(key)) requirements.add(key, mod.get(key).deepCopy());
                hashes.computeIfAbsent(id, ignored -> new java.util.LinkedHashSet<>())
                    .add(new SharedModule(mod.get("version").getAsString(), requirements, digest));
            } catch (java.security.NoSuchAlgorithmException unavailable) {
                throw new IOException("SHA-256 is unavailable.", unavailable);
            }
        }
        if (!mod.has("jars")) return;
        var children = new java.util.LinkedHashSet<String>();
        for (var child : mod.getAsJsonArray("jars")) children.add(child.getAsJsonObject().get("file").getAsString());
        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (children.remove(entry.getName()))
                    scanNested(bounded(zip, NESTED_JAR_LIMIT, budget), wanted, hashes, budget, depth + 1);
                else bounded(zip, NESTED_JAR_LIMIT, budget);
            }
        }
        if (!children.isEmpty()) throw new IOException("A bundled mod is missing.");
    }

    /** Disable dependents before their providers. Every completed prefix leaves the remaining jars loadable. */
    public static Map<Path, List<String>> orderForDisable(Map<Path, List<String>> files,
            Map<String, java.util.Set<String>> dependencies) throws IOException {
        var byId = new LinkedHashMap<String, Path>();
        files.forEach((path, ids) -> ids.forEach(id -> byId.put(id, path)));
        var dependents = new LinkedHashMap<Path, java.util.Set<Path>>();
        files.keySet().forEach(path -> dependents.put(path, new java.util.LinkedHashSet<>()));
        for (var file : files.entrySet()) {
            for (String id : file.getValue()) {
                for (String dependency : dependencies.getOrDefault(id, java.util.Set.of())) {
                    Path provider = byId.get(dependency);
                    if (provider != null && !provider.equals(file.getKey())) dependents.get(provider).add(file.getKey());
                }
            }
        }
        var remaining = new java.util.LinkedHashSet<>(files.keySet());
        var ordered = new LinkedHashMap<Path, List<String>>();
        while (!remaining.isEmpty()) {
            Path next = remaining.stream().filter(path -> java.util.Collections.disjoint(dependents.get(path), remaining))
                .findFirst().orElse(null);
            if (next == null) throw new IOException("These mods have a dependency cycle. Manage them in your launcher.");
            ordered.put(next, List.copyOf(files.get(next)));
            remaining.remove(next);
        }
        return java.util.Collections.unmodifiableMap(ordered);
    }

    @FunctionalInterface private interface Change<T> { T run() throws IOException; }

    private static synchronized <T> T beforeExit(Change<T> change) throws IOException {
        var done = new java.util.concurrent.CountDownLatch(1);
        var hook = new Thread(() -> {
            try { done.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }, "Anneal mod switch finishing");
        try { Runtime.getRuntime().addShutdownHook(hook); }
        catch (IllegalStateException closing) { throw new IOException("Minecraft is closing.", closing); }
        try { return change.run(); }
        finally {
            done.countDown();
            try { Runtime.getRuntime().removeShutdownHook(hook); }
            catch (IllegalStateException closing) { /* The hook is already running. */ }
        }
    }

    public static List<Entry> disable(Path mods, Path journal, Map<Path, List<String>> plan) throws IOException {
        return beforeExit(() -> disableFiles(mods, journal, plan));
    }

    public static Restoration restore(Path mods, Path journal) throws IOException {
        return beforeExit(() -> restoreFiles(mods, journal));
    }


    /** Legacy filename arrays remain readable, but can never escape the mods directory. */
    public static List<Entry> read(Path journal) throws IOException {
        if (!Files.exists(journal)) return List.of();
        if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS) || Files.size(journal) > 65536)
            throw new IOException("The disabled-mod record is not a valid local file.");
        try {
            var json = JsonParser.parseString(Files.readString(journal));
            var out = new ArrayList<Entry>();
            if (json.isJsonArray()) {
                for (var value : json.getAsJsonArray()) out.add(new Entry(value.getAsString(), List.of()));
            } else {
                if (json.getAsJsonObject().get("format").getAsInt() != 2)
                    throw new IOException("The disabled-mod record uses an unsupported format.");
                for (var value : json.getAsJsonObject().getAsJsonArray("files")) {
                    var item = value.getAsJsonObject();
                    var ids = new ArrayList<String>();
                    for (var id : item.getAsJsonArray("mods")) ids.add(id.getAsString());
                    out.add(new Entry(item.get("name").getAsString(), ids));
                }
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            throw new IOException("The disabled-mod record could not be read.", e);
        }
    }

    /** All planned moves succeed, or completed moves are rolled back. No existing file is replaced. */
    private static List<Entry> disableFiles(Path mods, Path journal, Map<Path, List<String>> plan) throws IOException {
        Path folder = mods.toAbsolutePath().normalize();
        var previous = read(journal);
        var added = new ArrayList<Entry>();
        var paths = new LinkedHashMap<Path, Path>();
        for (var item : plan.entrySet()) {
            Path source = item.getKey().toAbsolutePath().normalize();
            if (!folder.equals(source.getParent()) || !source.getFileName().toString().endsWith(".jar")
                    || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("A conflicting mod is not a regular jar in the mods folder.");
            Path target = source.resolveSibling(source.getFileName() + ".disabled");
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("A disabled file already uses this mod's name: " + target.getFileName());
            paths.put(source, target);
            added.add(new Entry(target.getFileName().toString(), item.getValue()));
        }
        if (added.isEmpty()) return List.of();
        // An interrupted old journal may describe a file already restored by hand.
        // The new plan owns that filename now. Keep only its current dependency identities.
        var names = added.stream().map(Entry::file).collect(java.util.stream.Collectors.toSet());
        var all = new ArrayList<>(previous.stream().filter(entry -> !names.contains(entry.file())).toList());
        all.addAll(added);
        write(journal, all);
        var moved = new ArrayList<Map.Entry<Path, Path>>();
        try {
            for (var item : paths.entrySet()) {
                Files.move(item.getKey(), item.getValue());
                moved.add(item);
            }
            return List.copyOf(added);
        } catch (IOException failure) {
            boolean restored = true;
            for (var item : moved.reversed()) {
                try { Files.move(item.getValue(), item.getKey()); }
                catch (IOException rollback) { restored = false; failure.addSuppressed(rollback); }
            }
            // If a rollback fails, leave the prewritten journal so recovery still knows every owned file.
            if (restored) {
                try { write(journal, previous); }
                catch (IOException recording) { failure.addSuppressed(recording); }
            }
            throw failure;
        }
    }

    public record Restoration(List<Entry> restored, List<Entry> remaining, List<String> errors) {}

    private static Restoration restoreFiles(Path mods, Path journal) throws IOException {
        var recorded = read(journal);
        var present = new ArrayList<Entry>();
        var restored = new ArrayList<Entry>();
        var errors = new ArrayList<String>();
        for (var entry : recorded) {
            Path source = mods.resolve(entry.file());
            Path target = mods.resolve(entry.file().substring(0, entry.file().length() - ".disabled".length()));
            if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                // A manually restored provider is fine. A deleted provider must not leave its add-ons active.
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
                    errors.add(entry.file() + ": Neither the disabled file nor its restored jar is available.");
                continue;
            }
            present.add(entry);
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
                errors.add(entry.file() + ": The disabled mod is not a regular file.");
            else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                errors.add(entry.file() + ": A file already uses the restored name.");
        }
        // Refuse the whole restore before moving anything if a target is occupied or a source is unexpected.
        if (!errors.isEmpty()) return new Restoration(List.of(), List.copyOf(recorded), List.copyOf(errors));
        // The journal is in disable order. Restore providers first, and stop before any dependent after an error.
        for (var entry : present.reversed()) {
            Path source = mods.resolve(entry.file());
            Path target = mods.resolve(entry.file().substring(0, entry.file().length() - ".disabled".length()));
            try {
                Files.move(source, target);
                restored.add(entry);
            } catch (IOException failure) {
                errors.add(entry.file() + ": " + failure.getMessage());
                break;
            }
        }
        var remaining = present.stream().filter(entry -> !restored.contains(entry)).toList();
        // On a write failure the old journal remains. Missing disabled files are harmless on the next recovery.
        write(journal, remaining);
        return new Restoration(List.copyOf(restored), remaining, List.copyOf(errors));
    }

    /** Older records stored only filenames. Recover their root mod ID without loading code from the jar. */
    public static java.util.Set<String> restoreIds(Path mods, List<Entry> entries) throws IOException {
        var ids = new java.util.LinkedHashSet<String>();
        for (var entry : entries) {
            if (!entry.modIds().isEmpty()) { ids.addAll(entry.modIds()); continue; }
            Path file = mods.resolve(entry.file());
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("The disabled mod is not a regular file.");
            try (var zip = new java.util.zip.ZipFile(file.toFile())) {
                var metadata = zip.getEntry("fabric.mod.json");
                if (metadata == null) throw new IOException("The disabled jar has no Fabric mod metadata.");
                try (var input = zip.getInputStream(metadata)) {
                    byte[] bytes = input.readNBytes(65537);
                    if (bytes.length > 65536) throw new IOException("The disabled mod metadata is too large.");
                    String id = JsonParser.parseString(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                        .getAsJsonObject().get("id").getAsString();
                    if (!id.matches("[a-z][a-z0-9_-]{1,63}")) throw new IOException("The disabled mod has an invalid ID.");
                    ids.add(id);
                }
            } catch (RuntimeException failure) {
                throw new IOException("The disabled mod could not be identified.", failure);
            }
        }
        return java.util.Set.copyOf(ids);
    }

    static boolean safeName(String name) {
        return name != null && name.endsWith(".jar.disabled") && !name.contains("/") && !name.contains("\\")
            && !name.contains("\0") && !name.equals(".jar.disabled");
    }

    private static void write(Path journal, List<Entry> files) throws IOException {
        var json = new JsonObject();
        json.addProperty("format", 2);
        var array = new JsonArray();
        for (var entry : files) {
            var item = new JsonObject();
            item.addProperty("name", entry.file());
            var ids = new JsonArray();
            for (String id : entry.modIds()) ids.add(id);
            item.add("mods", ids);
            array.add(item);
        }
        json.add("files", array);
        String contents = json.toString() + "\n";
        if (contents.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65536)
            throw new IOException("The disabled-mod record is too large.");
        Files.createDirectories(journal.toAbsolutePath().getParent());
        Path temporary = Files.createTempFile(journal.toAbsolutePath().getParent(), ".disabled-mods-", ".tmp");
        try {
            Files.writeString(temporary, contents);
            try (var channel = java.nio.channels.FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            // A journal that cannot be replaced atomically must not authorize a file mutation.
            Files.move(temporary, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
}
