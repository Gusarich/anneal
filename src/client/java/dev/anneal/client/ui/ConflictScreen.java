package dev.anneal.client.ui;

import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.support.AnnealMode;
import dev.anneal.client.support.ModCompat;
import dev.anneal.client.support.ModMigration;
import dev.anneal.client.support.Notices;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Reversible renderer migration. Unknown dependents and unreviewed bundles require a choice. */
public final class ConflictScreen {
    private ConflictScreen() {}

    static void maybeAsk(Minecraft mc, Screen title) {
        if (AnnealMode.kind() != AnnealMode.Kind.CONFLICT || !"metal".equals(AnnealSettings.get().renderer)) return;
        var conflicts = ModCompat.conflicts();
        if (conflicts.isEmpty() || conflicts.stream().allMatch(c -> AnnealSettings.get().keepMods.contains(c.id()))) return;
        var plan = plan();
        mc.execute(() -> {
            if (plan.automatic()) switchToAnneal(title, plan);
            else mc.gui.setScreen(question(title, plan));
        });
    }

    static Screen question(Screen parent) { return question(parent, plan()); }

    private static Screen question(Screen parent, Plan plan) {
        var names = ModCompat.conflicts().stream().map(ModCompat.Found::name).toList();
        String others = String.join(", ", names);
        var lines = new StringBuilder(Component.translatable("anneal.conflict.body", others).getString());
        if (!plan.files().isEmpty()) {
            lines.append("\n\n").append(Component.translatable("anneal.conflict.disables").getString());
            for (String name : plan.files().keySet()) lines.append("\n- ").append(name);
        }
        if (!plan.elsewhere().isEmpty()) {
            lines.append("\n\n").append(Component.translatable("anneal.conflict.elsewhere").getString());
            for (String name : plan.elsewhere()) lines.append("\n- ").append(name);
        }
        if (!plan.automatic()) lines.append("\n\n").append(Component.translatable("anneal.conflict.review_dependents").getString());
        return new ConfirmScreen(useAnneal -> {
            var mc = Minecraft.getInstance();
            if (useAnneal) switchToAnneal(parent, plan);
            else {
                var settings = AnnealSettings.get();
                for (var conflict : ModCompat.conflicts()) settings.keepMods.add(conflict.id());
                settings.save();
                Notices.info("conflict-kept", Component.translatable("anneal.conflict.kept").getString(),
                    Component.translatable("anneal.conflict.kept.detail").getString());
                mc.gui.setScreen(parent);
            }
        }, Component.translatable("anneal.conflict.title", others), Component.literal(lines.toString()),
            Component.translatable("anneal.conflict.use"), Component.translatable("anneal.conflict.keep", others));
    }

    private static void switchToAnneal(Screen parent, Plan plan) {
        var mc = Minecraft.getInstance();
        if (!plan.elsewhere().isEmpty() || plan.fileIds().isEmpty()) {
            Notices.warn("migration-launcher", Component.translatable("anneal.conflict.launcher").getString(),
                Component.translatable("anneal.conflict.launcher.detail").getString());
            mc.gui.setScreen(parent);
            return;
        }
        try {
            int changed = disable(plan);
            Notices.info("mods-disabled", Component.translatable(changed == 1 ? "anneal.conflict.changed.one" : "anneal.conflict.changed", changed).getString(),
                Component.translatable("anneal.conflict.changed.detail").getString());
            var details = Component.translatable(changed == 1 ? "anneal.conflict.done.body.one" : "anneal.conflict.done.body", changed);
            details.append("\n\n").append(Component.translatable("anneal.conflict.disables"));
            for (Path file : plan.fileIds().keySet()) details.append("\n- " + file.getFileName());
            mc.gui.setScreen(new ConfirmScreen(quit -> {
                if (quit) mc.stop();
                else {
                    restoreDisabled();
                    mc.gui.setScreen(parent);
                }
            }, Component.translatable("anneal.conflict.done.title"),
                details, Component.translatable("anneal.conflict.quit"), Component.translatable("anneal.conflict.undo")));
        } catch (IOException | RuntimeException failure) {
            Notices.error("migration-failed", Component.translatable("anneal.conflict.failed").getString(),
                Component.translatable("anneal.conflict.failed.detail").getString() + "\n" + failure);
            mc.gui.setScreen(parent);
        }
    }

    static int disable(Plan plan) throws IOException {
        if (!plan.elsewhere().isEmpty() || plan.fileIds().isEmpty())
            throw new IOException("These mods must be managed in the launcher.");
        return ModMigration.disable(mods(), record(), plan.fileIds()).size();
    }

    record Plan(Map<String, Path> files, List<String> elsewhere, Map<Path, List<String>> fileIds, Set<String> ids, boolean automatic) {}

    static Plan plan() {
        var loader = FabricLoader.getInstance();
        var installed = new ArrayList<>(loader.getAllMods());
        var ids = new LinkedHashSet<String>();
        for (var conflict : ModCompat.conflicts()) ids.add(conflict.id());
        var dependencies = new LinkedHashMap<String, Set<String>>();
        for (var mod : installed) {
            var required = new LinkedHashSet<String>();
            for (var dependency : mod.getMetadata().getDependencies()) {
                if (dependency.getKind() == ModDependency.Kind.DEPENDS)
                    required.add(loader.getModContainer(dependency.getModId())
                        .map(found -> found.getMetadata().getId()).orElse(dependency.getModId()));
            }
            dependencies.put(mod.getMetadata().getId(), Set.copyOf(required));
        }
        var pathById = new LinkedHashMap<String, Path>();
        var bundledOwners = new LinkedHashMap<String, String>();
        for (var mod : installed) {
            String id = mod.getMetadata().getId();
            pathById.put(id, modPath(mod));
            ModContainer root = rootMod(mod);
            if (root != null && root != mod) bundledOwners.put(id, root.getMetadata().getId());
        }
        var preserved = new LinkedHashSet<String>();
        var provider = loader.getModContainer("fabric-api");
        if (provider.isPresent() && provider.get().getContainingMod().isEmpty()) {
            Path providerPath = pathById.get("fabric-api");
            var removedPaths = new LinkedHashSet<Path>();
            for (String id : ids) if (pathById.get(id) != null) removedPaths.add(pathById.get(id));
            if (providerPath != null && !removedPaths.contains(providerPath)) {
                for (Path removed : removedPaths) {
                    var shared = new LinkedHashSet<String>();
                    for (var mod : installed) {
                        String id = mod.getMetadata().getId();
                        if ((id.equals("fabric-api") || id.startsWith("fabric-"))
                                && removed.equals(pathById.get(id)) && mod.getContainingMod().isPresent()) shared.add(id);
                    }
                    try {
                        preserved.addAll(ModMigration.sharedFabricModules(removed, providerPath, shared,
                            (id, version) -> sharedVersionAllowed(installed, id, version)));
                    }
                    catch (IOException unreadable) {
                        // The conflict screen remains the visible manual path when the provider cannot be proved.
                    }
                }
            }
        }
        // A jar can contain several mods. Include every affected mod before deciding whether automatic migration is safe.
        boolean grew;
        do {
            grew = false;
            var selected = new LinkedHashSet<Path>();
            for (String id : ids) if (pathById.get(id) != null) selected.add(pathById.get(id));
            for (var mod : installed) {
                String id = mod.getMetadata().getId();
                if (ids.contains(id) || id.equals("anneal") || preserved.contains(id)) continue;
                boolean affected = pathById.get(id) != null && selected.contains(pathById.get(id));
                affected |= !java.util.Collections.disjoint(dependencies.get(id), ids);
                if (affected) { ids.add(id); grew = true; }
            }
        } while (grew);
        var files = new LinkedHashMap<String, Path>();
        var fileIds = new LinkedHashMap<Path, List<String>>();
        var elsewhere = new ArrayList<String>();
        for (String id : preserved) {
            if (!java.util.Collections.disjoint(dependencies.getOrDefault(id, Set.of()), ids))
                elsewhere.add("A retained Fabric module needs a removed dependency: " + id);
        }
        for (String id : ids) {
            var mod = loader.getModContainer(id);
            if (mod.isEmpty()) { elsewhere.add(id); continue; }
            Path path = pathById.get(id);
            if (path == null || !mods().equals(path.getParent())
                    || !path.getFileName().toString().endsWith(".jar")
                    || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                elsewhere.add(mod.get().getMetadata().getName());
                continue;
            }
            ModContainer root = rootMod(mod.get());
            String name = root == null ? mod.get().getMetadata().getName() : root.getMetadata().getName();
            files.put(name + " (" + path.getFileName() + ")", path);
            fileIds.computeIfAbsent(path, ignored -> new ArrayList<>()).add(id);
        }
        if (fileIds.containsKey(pathById.get("anneal"))) elsewhere.add("Anneal shares a file with a conflicting mod");
        // A dependency chain can reach Fabric API through a bundled library. Never offer a switch that breaks Anneal itself.
        loader.getModContainer("anneal").ifPresent(anneal -> {
            for (var dependency : anneal.getMetadata().getDependencies()) {
                if (dependency.getKind() != ModDependency.Kind.DEPENDS) continue;
                var required = loader.getModContainer(dependency.getModId());
                String id = required.map(mod -> mod.getMetadata().getId()).orElse(dependency.getModId());
                if (ids.contains(id)) elsewhere.add("Required by Anneal: "
                    + required.map(mod -> mod.getMetadata().getName()).orElse(id));
            }
        });
        Map<Path, List<String>> orderedIds;
        try { orderedIds = ModMigration.orderForDisable(fileIds, dependencies); }
        catch (IOException cycle) {
            elsewhere.add(cycle.getMessage());
            orderedIds = Map.of();
        }
        boolean automatic = !orderedIds.isEmpty() && elsewhere.isEmpty() && ModMigration.automatic(ids, AnnealSettings.get().keepMods, bundledOwners);
        return new Plan(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(files)), List.copyOf(elsewhere),
            orderedIds, Set.copyOf(ids), automatic);
    }

    private static boolean sharedVersionAllowed(List<ModContainer> installed, String id, String version) {
        try {
            var candidate = net.fabricmc.loader.api.Version.parse(version);
            var loader = FabricLoader.getInstance();
            for (var mod : installed) {
                for (var dependency : mod.getMetadata().getDependencies()) {
                    String required = loader.getModContainer(dependency.getModId())
                        .map(provider -> provider.getMetadata().getId()).orElse(dependency.getModId());
                    if (!required.equals(id)) continue;
                    if (dependency.getKind() == ModDependency.Kind.DEPENDS && !dependency.matches(candidate)) return false;
                    if (dependency.getKind() == ModDependency.Kind.BREAKS && dependency.matches(candidate)) return false;
                }
            }
            return true;
        } catch (net.fabricmc.loader.api.VersionParsingException invalid) { return false; }
    }

    private static ModContainer rootMod(ModContainer mod) {
        for (int depth = 0; depth < 32; depth++) {
            if (mod.getContainingMod().isEmpty()) return mod;
            mod = mod.getContainingMod().get();
        }
        return null;
    }

    private static Path modPath(ModContainer mod) {
        ModContainer root = rootMod(mod);
        if (root == null) return null;
        var origin = root.getOrigin();
        if (origin.getKind() != ModOrigin.Kind.PATH || origin.getPaths().size() != 1) return null;
        return origin.getPaths().getFirst().toAbsolutePath().normalize();
    }

    private static Path mods() { return FabricLoader.getInstance().getGameDir().resolve("mods").toAbsolutePath().normalize(); }
    static Path record() { return FabricLoader.getInstance().getGameDir().resolve("anneal/disabled-mods.json"); }

    public static List<String> disabledByAnneal() {
        try {
            return ModMigration.read(record()).stream().map(ModMigration.Entry::file)
                .filter(name -> Files.isRegularFile(mods().resolve(name), LinkOption.NOFOLLOW_LINKS)).toList();
        } catch (IOException e) {
            Notices.warn("disabled-mods-record", Component.translatable("anneal.conflict.record_failed").getString(), e.toString());
            return List.of();
        }
    }

    static boolean restoreDisabled() {
        var settings = AnnealSettings.get();
        try {
            // Remember Undo before moving jars back, so the next start cannot undo the player's decision.
            settings.keepMods.addAll(ModMigration.restoreIds(mods(), ModMigration.read(record())));
            if (!settings.save()) throw new IOException("Could not save your choice to keep these mods. No files were restored.");
            var result = ModMigration.restore(mods(), record());
            if (!result.restored().isEmpty()) {
                Notices.info("mods-restored", Component.translatable(result.restored().size() == 1 ? "anneal.conflict.restored.one" : "anneal.conflict.restored", result.restored().size()).getString(),
                    Component.translatable("anneal.conflict.restored.detail").getString());
                Restart.ACTIONS.add("Mods turned back on");
            }
            if (!result.errors().isEmpty())
                Notices.warn("mods-restore-failed", Component.translatable("anneal.conflict.restore_failed").getString(),
                    String.join("\n", result.errors()));
            return result.errors().isEmpty() && result.remaining().isEmpty();
        } catch (IOException | RuntimeException e) {
            Notices.error("mods-restore-failed", Component.translatable("anneal.conflict.restore_failed").getString(), e.toString());
            return false;
        }
    }
}
