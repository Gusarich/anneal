# Changelog

## 0.1.0-preview.1 for Minecraft 26.3

First public preview of Anneal, a Fabric mod with a native Apple Metal renderer for Apple silicon Macs. Preview 1 sets up the foundations for future work: a custom Metal renderer, a new terrain engine for M3 and newer GPUs, and CPU optimizations across the frame pipeline.

### Added

- Custom Apple Metal renderer for Apple silicon Macs and CPU optimizations across the frame pipeline.
- New terrain engine for M3 and newer Macs (Apple GPU family 9+).
- Optional FPS overlay (compact and detailed modes, selectable screen corner).
- Automatic daily update checks on the main menu with Stable/Preview channel selection, Ed25519 signature verification, and one-click rollback.
- In-game diagnostic reports (`Status → Send Report`) with private-data scrubbing and full file inspection before upload.
- Reversible switching from conflicting renderer-only mods with Undo.
- Automatic fallback to vanilla safe mode after startup crashes and automatic fallback to vanilla terrain on recoverable terrain engine errors.

### Compatibility

- Requires Minecraft 26.3, Fabric Loader 0.19.5+, Fabric API 0.161.0+26.3+, macOS 15+, and native arm64 Java 25.
- M1 and M2 Macs render Minecraft terrain through Anneal's Metal backend; the new terrain engine requires M3 or newer.
- On unsupported machines, Anneal disables itself and Minecraft runs with the vanilla renderer.
- Replaces Sodium, Metallum, mcopt, and CiderLight, and cannot run alongside other renderer mods (VulkanMod, Iris, Distant Horizons, Voxy, Ixeris).
- Resource packs that replace terrain shaders or mods that alter terrain's vertex format automatically disable the custom terrain engine.
- Shader packs (Iris) are not supported yet.
