package dev.anneal.client.metal;

/** Vanilla terrain pipeline names used by the mesh path. */
public enum TerrainShaderLayer {
    SOLID("solid"), CUTOUT("cutout");

    private final String name;
    TerrainShaderLayer(String name) { this.name = name; }
    public String sourcePipeline() { return "minecraft:pipeline/" + name + "_terrain_multidraw"; }
}
