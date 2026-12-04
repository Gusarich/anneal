package dev.anneal.client.metal;

import com.google.gson.JsonParser;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

/** Verify the terrain ABI and the shader dependency closure once per reload. */
public final class TerrainCompatibility {
    private static volatile String incompatibility;
    private static final List<VertexFormatElement> BLOCK=List.of(
        new VertexFormatElement("Position",0,GpuFormat.RGB32_FLOAT),
        new VertexFormatElement("Color",12,GpuFormat.RGBA8_UNORM),
        new VertexFormatElement("UV0",16,GpuFormat.RG32_FLOAT),
        new VertexFormatElement("UV2",24,GpuFormat.RG16_SINT));
    private TerrainCompatibility(){}
    static boolean blockFormat(VertexFormat format){
        return format!=null&&format.getVertexSize()==28&&format.getStepRate()==0
            &&format.getElements().equals(BLOCK);
    }
    public static void inspect(ResourceManager manager){
        if(!TerrainEngine.requested())return;
        String reason=null;
        try(var stream=TerrainCompatibility.class.getResourceAsStream("/anneal/terrain-shaders-26.3.json")){
            if(stream==null)throw new IllegalStateException("Terrain shader reference is missing");
            var expected=JsonParser.parseReader(new InputStreamReader(stream,StandardCharsets.UTF_8)).getAsJsonObject();
            for(var entry:expected.entrySet()){
                var id=Identifier.parse(entry.getKey());
                var resource=manager.getResource(id).orElseThrow(()->new IllegalStateException("Terrain shader resource is missing: "+id));
                byte[] bytes;
                try(var input=resource.open()){bytes=input.readAllBytes();}
                if(!matches(bytes,entry.getValue().getAsString())){
                    reason="A resource pack changes "+id+".";
                    break;
                }
            }
        }catch(Exception failure){reason="Terrain shader compatibility could not be verified.";}
        if(reason==null)for(var layer:ChunkSectionLayer.values()){
            if(!blockFormat(layer.pipeline(false).getVertexFormatBinding(0))
                ||!blockFormat(layer.pipeline(true).getVertexFormatBinding(0))){
                reason="A mod changes the terrain vertex format.";break;
            }
            var terrain=Identifier.withDefaultNamespace("core/terrain");
            if(layer.pipeline(false).getShaders().values().stream().anyMatch(id->!id.equals(terrain))
                ||layer.pipeline(true).getShaders().values().stream().anyMatch(id->!id.equals(terrain))){
                reason="A mod changes the terrain shader.";break;
            }
        }
        incompatibility=reason;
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
