package dev.anneal.client.metal;

/** Vanilla terrain pipeline names used by the mesh path. */
public enum TerrainShaderLayer {
    SOLID("solid"), CUTOUT("cutout");

    private final String name;
    TerrainShaderLayer(String name) { this.name = name; }
    public String sourcePipeline() { return "minecraft:pipeline/terrain_" + name + "_multi_draw"; }
    public boolean matches(String pipelineName) {
        if (pipelineName == null || pipelineName.contains("wireframe") || pipelineName.contains("oit_")) return false;
        return pipelineName.startsWith("minecraft:pipeline/terrain_" + name)
            || pipelineName.equals("minecraft:pipeline/" + name + "_terrain_multidraw");
    }
}
