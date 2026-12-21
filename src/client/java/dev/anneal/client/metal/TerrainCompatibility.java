package dev.anneal.client.metal;

import com.google.gson.JsonParser;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.renderpearl.api.GpuFormat;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

/** Verify the terrain ABI and the shader dependency closure once per reload. */
public final class TerrainCompatibility {
    private static volatile String incompatibility;
    private static volatile boolean extendedVertexColors;
    private static final List<VertexFormatElement> CHUNK_DATA=List.of(
        new VertexFormatElement("ChunkPosition",0,GpuFormat.RGB32_SINT),
        new VertexFormatElement("ChunkVisibility",12,GpuFormat.R32_FLOAT),
        new VertexFormatElement("BufferStartOffsets",16,GpuFormat.RG32_SINT));
    private TerrainCompatibility(){}

    static boolean instancedFormat(VertexFormat format){
        return format!=null&&format.getVertexSize()==24&&format.getStepRate()==1
            &&format.getElements().equals(CHUNK_DATA);
    }

    static boolean sectionLayerFormat(ChunkSectionLayer layer){
        return layer!=null&&layer.vertexBufferFaceSize()==32&&layer.vertexBufferBakedFaceSize()==128
            &&BindGroupLayouts.TERRAIN_VERTEX_TEXEL_FORMAT==GpuFormat.RGBA32_UINT;
    }

    public static void inspect(ResourceManager manager){
        if(!TerrainEngine.requested())return;
        String reason=null;
        int terrainVshVariant=-1;
        try(var stream=TerrainCompatibility.class.getResourceAsStream("/anneal/terrain-shaders-26.4.1.json")){
            if(stream==null)throw new IllegalStateException("Terrain shader reference is missing");
            var expected=JsonParser.parseReader(new InputStreamReader(stream,StandardCharsets.UTF_8)).getAsJsonObject();
            for(var entry:expected.entrySet()){
                var id=Identifier.parse(entry.getKey());
                var resource=manager.getResource(id).orElseThrow(()->new IllegalStateException("Terrain shader resource is missing: "+id));
                byte[] bytes;
                    try(var input=resource.open()){bytes=input.readAllBytes();}
                int idx=matchIndex(bytes,entry.getValue());
                if(idx<0){
                    reason="A resource pack changes "+id+".";
                    break;
                }
                if("minecraft:shaders/core/terrain.vsh".equals(entry.getKey())){
                    terrainVshVariant=idx;
                }
            }
        }catch(Exception failure){reason="Terrain shader compatibility could not be verified.";}
        boolean anyExtended=false,allExtended=true;
        if(reason==null){
            var terrain=Identifier.withDefaultNamespace("core/terrain");
            outer:
            for(var layer:ChunkSectionLayer.values()){
                if(!sectionLayerFormat(layer)){
                    reason="A mod changes the terrain vertex buffer layout.";break;
                }
                for(boolean multiDraw:new boolean[]{false,true}){
                    for(int fogMode=0;fogMode<3;fogMode++){
                        boolean improved=fogMode>=1,clouds=fogMode>=2;
                        var pipeline=layer.pipeline(multiDraw,improved,clouds,false,null,false);
                        if(multiDraw&&(pipeline.getVertexFormatBindings().isEmpty()||!instancedFormat(pipeline.getVertexFormatBinding(0)))){
                            reason="A mod changes the terrain instanced format.";break outer;
                        }
                        if(pipeline.getShaders().values().stream().anyMatch(id->!id.equals(terrain))){
                            reason="A mod changes the terrain shader.";break outer;
                        }
                        if(multiDraw&&layer!=ChunkSectionLayer.TRANSLUCENT){
                            boolean hasExtended=pipeline.getShaderDefines().flags().contains("C_EXTENDED_TERRAIN_VERTEX_COLORS");
                            anyExtended|=hasExtended;
                            allExtended&=hasExtended;
                        }
                    }
                }
            }
            if(reason==null){
                reason=checkExtendedColorConsistency(terrainVshVariant,anyExtended,allExtended);
            }
        }
        extendedVertexColors=reason==null&&anyExtended;
        incompatibility=reason;
    }
    static String checkExtendedColorConsistency(int terrainVshVariant,boolean anyExtended,boolean allExtended){
        if(anyExtended!=allExtended){
            return "A mod uses mixed terrain vertex color modes.";
        }
        if(anyExtended&&terrainVshVariant!=1){
            return "A resource pack replaces minecraft:shaders/core/terrain.vsh while extended terrain vertex colors are enabled.";
        }
        return null;
    }
    static boolean extendedVertexColors(){return extendedVertexColors;}
    static int matchIndex(byte[] bytes,com.google.gson.JsonElement expected) throws java.security.NoSuchAlgorithmException {
        if(expected.isJsonArray()){
            var arr=expected.getAsJsonArray();
            for(int i=0;i<arr.size();i++)if(matches(bytes,arr.get(i).getAsString()))return i;
            return -1;
        }
        return matches(bytes,expected.getAsString())?0:-1;
    }
    static boolean matchesAny(byte[] bytes,com.google.gson.JsonElement expected) throws java.security.NoSuchAlgorithmException {
        return matchIndex(bytes,expected)>=0;
    }
    static boolean matches(byte[] bytes,String expected) throws java.security.NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(expected);
    }
    /** Render-thread handoff; reload workers never touch Metal state. */
    static boolean accept(){
        String reason=incompatibility;
        if(reason!=null){TerrainEngine.incompatible(reason);return false;}
        return true;
    }
}
