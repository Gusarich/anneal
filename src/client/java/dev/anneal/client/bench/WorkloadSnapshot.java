package dev.anneal.client.bench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;

/** Boundary-only workload evidence. Counts describe candidates, not submitted GPU work. */
final class WorkloadSnapshot {
    private static String digest(String text) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static JsonArray vector(Vector3fc value) {
        var out=new JsonArray();out.add(value.x());out.add(value.y());out.add(value.z());return out;
    }
    private static JsonArray matrix(Matrix4fc value) {
        var out=new JsonArray();for(float x:value.get(new float[16]))out.add(x);return out;
    }
    static JsonObject capture(Minecraft mc) {
        var out=new JsonObject();
        out.addProperty("scope","Render-thread boundary snapshot outside timed samples. Sorted candidate identities and per-layer draw metadata, not geometry-byte hashes, actual submitted draw totals, or a full scene-equivalence proof.");
        if(mc.level==null||mc.levelRenderer==null){out.addProperty("world_present",false);return out;}
        out.addProperty("world_present",true);
        out.add("benchmark_scene_controls",BenchmarkSceneControl.diagnostics());
        var readiness=SceneReadiness.observe(mc);
        out.add("visibility_readiness",new com.google.gson.Gson().toJsonTree(readiness));
        out.addProperty("observed_scene_queues_settled",readiness.settled());
        var renderer=mc.levelRenderer;var dispatcher=renderer.sectionRenderDispatcher();
        out.addProperty("dispatcher_queue_empty",renderer.hasRenderedAllSections());
        var sections=new ArrayList<SectionRenderDispatcher.RenderSection>(renderer.visibleSections());
        sections.sort(Comparator.comparingLong(SectionRenderDispatcher.RenderSection::getSectionNode));
        var rows=new JsonArray();var candidateIds=new StringBuilder();var layouts=new StringBuilder();
        long[] indexTotals=new long[ChunkSectionLayer.values().length];int[] layerSections=new int[indexTotals.length];
        int empty=0,uncompiled=0,nonempty=0,blockEntities=0;
        if(dispatcher!=null)dispatcher.lock();
        try {
            for(var section:sections){
                long node=section.getSectionNode();var mesh=section.getSectionMesh();
                String kind=mesh==CompiledSectionMesh.EMPTY?"empty":mesh==CompiledSectionMesh.UNCOMPILED?"uncompiled":"compiled";
                if(mesh==CompiledSectionMesh.EMPTY)empty++;else if(mesh==CompiledSectionMesh.UNCOMPILED)uncompiled++;
                if(mesh.hasRenderableLayers())nonempty++;
                candidateIds.append(node).append('\n');layouts.append(node).append(':').append(kind);
                var row=new JsonObject();row.addProperty("section_node",node);
                row.addProperty("x",SectionPos.x(node));row.addProperty("y",SectionPos.y(node));row.addProperty("z",SectionPos.z(node));row.addProperty("kind",kind);
                int entities=mesh.getRenderableBlockEntities().size();blockEntities+=entities;row.addProperty("block_entities",entities);
                var layers=new JsonObject();
                for(var layer:ChunkSectionLayer.values()){
                    var draw=mesh.getSectionDraw(layer);if(draw==null)continue;
                    indexTotals[layer.ordinal()]+=draw.indexCount();layerSections[layer.ordinal()]++;
                    var info=new JsonObject();info.addProperty("index_count",draw.indexCount());
                    info.addProperty("index_type",String.valueOf(draw.indexType()));info.addProperty("custom_indices",draw.hasCustomIndexBuffer());
                    if(mesh instanceof CompiledSectionMesh compiled){
                        info.addProperty("vertices_uploaded",compiled.isVertexBufferUploaded(layer));
                        info.addProperty("indices_uploaded",compiled.isIndexBufferUploaded(layer));
                    }
                    layers.add(layer.name(),info);layouts.append(':').append(layer.name()).append('=').append(info);
                }
                row.add("layers",layers);rows.add(row);layouts.append('\n');
            }
        }finally{if(dispatcher!=null)dispatcher.unlock();}
        out.addProperty("candidate_sections",sections.size());out.addProperty("empty_sections",empty);
        out.addProperty("uncompiled_sections",uncompiled);out.addProperty("nonempty_candidate_sections",nonempty);
        out.addProperty("candidate_block_entities",blockEntities);
        out.addProperty("candidate_identity_sha256",digest(candidateIds.toString()));
        out.addProperty("candidate_draw_layout_sha256",digest(layouts.toString()));
        var totals=new JsonObject();for(var layer:ChunkSectionLayer.values()){
            var sum=new JsonObject();sum.addProperty("sections",layerSections[layer.ordinal()]);sum.addProperty("indices",indexTotals[layer.ordinal()]);totals.add(layer.name(),sum);
        }
        out.add("candidate_layer_totals",totals);out.add("sections",rows);
        var game=mc.gameRenderer.gameRenderState();var state=game.levelRenderState;var camera=state.cameraRenderState;
        var view=new JsonObject();view.add("projection_column_major",matrix(camera.projectionMatrix));view.add("view_rotation_column_major",matrix(camera.viewRotationMatrix));
        view.addProperty("smart_cull",camera.smartCull);view.addProperty("world_partial_ticks",state.worldPartialTicks);
        view.addProperty("camera_entity_partial_ticks",camera.cameraEntityPartialTicks);view.addProperty("game_time",state.gameTime);
        view.addProperty("last_extracted_entity_count",state.lastEntityRenderStateCount);
        view.addProperty("remaining_entity_states",state.entityRenderStates.size());view.addProperty("remaining_block_entity_states",state.blockEntityRenderStates.size());
        view.addProperty("scope","Last mutable GameRenderState at this boundary; entity lists are consumed by submission, so remaining counts are not rendered totals. Not a per-frame GPU uniform capture.");out.add("render_state",view);
        var light=game.lightmapRenderState;var lighting=new JsonObject();
        lighting.addProperty("block_factor",light.blockFactor);lighting.addProperty("sky_factor",light.skyFactor);
        lighting.addProperty("brightness",light.brightness);lighting.addProperty("darkness_effect_scale",light.darknessEffectScale);
        lighting.addProperty("night_vision_intensity",light.nightVisionEffectIntensity);lighting.addProperty("boss_darkening",light.bossOverlayWorldDarkening);
        lighting.add("block_light_tint",vector(light.blockLightTint));lighting.add("sky_light_color",vector(light.skyLightColor));lighting.add("ambient_color",vector(light.ambientColor));
        lighting.add("night_vision_color",vector(light.nightVisionColor));out.add("lightmap_inputs",lighting);
        return out;
    }
}
