package dev.anneal.client.metal;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Depth-only twin of vanilla's SOLID terrain pipeline for the occluder pass ({@code native/anneal_occlusion.h}).
 *
 * <p>It keeps the captured vertex stage (its source normalized out of the optional ICB resource table, as
 * the other derived terrain pipelines do), the vertex descriptor, primitive topology, depth test and
 * write, culling and arithmetic policy. It drops the fragment stage and every colour target. The vertex
 * positions it rasterizes are therefore computed by the same source with the same compile options as the
 * main pass, so its depth at every pixel is a depth the main pass also writes.
 */
final class OcclusionShader {
    static final String NAME="anneal:pipeline/solid_occluder_depth_v1";

    static JsonObject generate(JsonObject original){
        TerrainShaderAbi.requireSolid(original);
        var out=original.deepCopy();
        out.addProperty("name",NAME);
        var shaders=new JsonArray();
        for(var element:original.getAsJsonArray("shaders")){
            var stage=element.getAsJsonObject();
            if(stage.get("stage").getAsInt()!=0)continue;
            var vertex=stage.deepCopy();
            vertex.addProperty("source",TerrainShaderAbi.direct(stage.get("source").getAsString()));
            vertex.remove("icb_texture_mask");vertex.remove("icb_sampler_mask");
            shaders.add(vertex);
        }
        if(shaders.size()!=1)throw new IllegalArgumentException("occluder pipeline needs exactly the SOLID vertex stage");
        if(!out.get("depth").getAsBoolean()||!out.get("writeDepth").getAsBoolean())throw new IllegalArgumentException("occluder pipeline needs SOLID depth writes");
        out.add("shaders",shaders);
        out.add("targets",new JsonArray());
        out.addProperty("occluder_depth_abi",1);
        return out;
    }

    private OcclusionShader(){}
}
