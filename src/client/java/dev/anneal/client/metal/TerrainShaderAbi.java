package dev.anneal.client.metal;

import com.google.gson.*;
import java.util.*;
import java.util.regex.Pattern;

/** Captured SOLID terrain layout and direct resource bindings. */
public final class TerrainShaderAbi {
    private record Entry(String stage,String output,String name,List<String> args,int start,int body){}

    public static void requireSolid(JsonObject original){
        Objects.requireNonNull(original);
        try{requireSolidChecked(original);}
        catch(NullPointerException|IllegalStateException|ClassCastException error){throw new IllegalArgumentException("incomplete ordered terrain pipeline descriptor",error);}
    }
    private static void requireSolidChecked(JsonObject original){
        if(!original.get("name").getAsString().equals("minecraft:pipeline/solid_terrain_multidraw")
                ||original.get("topology").getAsInt()!=7)throw new IllegalArgumentException("ordered terrain requires the selected vanilla SOLID BLOCK quads");
        if(original.has("arithmetic_policy")&&!original.get("arithmetic_policy").getAsString().equals("safe-precise-no-contract-v1"))
            throw new IllegalArgumentException("ordered terrain arithmetic policy");
        if(original.getAsJsonArray("buffers").size()!=2||original.getAsJsonArray("attributes").size()!=6)
            throw new IllegalArgumentException("ordered terrain vertex ABI");
        int[] strides={28,16},formats={46,6,45,27,37,44},offsets={0,12,16,24,0,12};
        for(int i=0;i<2;i++){var b=original.getAsJsonArray("buffers").get(i).getAsJsonObject();
            if(b.get("stride").getAsInt()!=strides[i]||b.get("slot").getAsInt()!=16+i||b.get("step").getAsInt()!=i)
                throw new IllegalArgumentException("ordered terrain buffer ABI");}
        for(int i=0;i<6;i++){var a=original.getAsJsonArray("attributes").get(i).getAsJsonObject();
            if(a.get("location").getAsInt()!=i||a.get("format").getAsInt()!=formats[i]||a.get("slot").getAsInt()!=(i<4?16:17)||a.get("offset").getAsInt()!=offsets[i])
                throw new IllegalArgumentException("ordered terrain attribute ABI");}
        int stages=0;
        for(var item:original.getAsJsonArray("shaders")){
            var shader=item.getAsJsonObject();int stage=shader.get("stage").getAsInt();
            if(stage!=0&&stage!=4||(stages&(stage==0?1:2))!=0)throw new IllegalArgumentException("ordered terrain stage inventory");
            stages|=stage==0?1:2;
            String source=direct(shader.get("source").getAsString());Entry entry=strictEntry(source);
            if(!entry.stage.equals(stage==0?"vertex":"fragment")||!entry.name.equals(shader.get("entry").getAsString()))
                throw new IllegalArgumentException("ordered terrain entry identity");
            validateBindings(source,entry,stage==0);
            // Validate the names passed to the captured vertex function.
            if(stage==0)for(String arg:entry.args.subList(1,entry.args.size()))name(arg);
        }
        if(stages!=3)throw new IllegalArgumentException("ordered terrain needs vertex and fragment");
    }
    private static void validateBindings(String source,Entry entry,boolean vertex){
        if(entry.args.size()!=6||!entry.args.getFirst().contains("[[stage_in]]"))throw new IllegalArgumentException("ordered terrain stage arguments");
        binding(entry,"Globals",0);binding(entry,"TerrainUniform",2);
        structure(source,"Globals","packed_int3 CameraBlockPos; float GlintAlpha; packed_float3 CameraOffset; float GameTime; float2 ScreenSize; int MenuBlurRadius; int UseRgss;");
        structure(source,"TerrainUniform","float4x4 ModelViewMat; int2 TextureSize;");
        if(vertex){
            binding(entry,"Projection",1);structure(source,"Projection","float4x4 ProjMat;");
            require(String.join(", ",entry.args),"texture2d<float> Sampler2 [[texture(4)]]","sampler Sampler2Smplr [[sampler(4)]]");
            structure(source,type(entry.args.getFirst()),"float3 Position [[attribute(0)]]; float4 Color [[attribute(1)]]; float2 UV0 [[attribute(2)]]; int2 UV2 [[attribute(3)]]; int3 ChunkPosition [[attribute(4)]]; float ChunkVisibility [[attribute(5)]];");
            structure(source,entry.output,"float sphericalVertexDistance [[user(locn0)]]; float cylindricalVertexDistance [[user(locn1)]]; float4 vertexColor [[user(locn2)]]; float2 texCoord0 [[user(locn3)]]; float chunkVisibility [[user(locn4)]]; float4 gl_Position [[position]];");
        }else{
            binding(entry,"Fog",3);structure(source,"Fog","float4 FogColor; float FogEnvironmentalStart; float FogEnvironmentalEnd; float FogRenderDistanceStart; float FogRenderDistanceEnd; float FogSkyEnd; float FogCloudsEnd;");
            require(String.join(", ",entry.args),"texture2d<float> Sampler0 [[texture(5)]]","sampler Sampler0Smplr [[sampler(5)]]");
            structure(source,type(entry.args.getFirst()),"float sphericalVertexDistance [[user(locn0)]]; float cylindricalVertexDistance [[user(locn1)]]; float4 vertexColor [[user(locn2)]]; float2 texCoord0 [[user(locn3)]]; float chunkVisibility [[user(locn4)]];");
        }
    }
    /** Recover the direct bindings from Anneal's own argument-table transform;
     * generated vanilla shader text is never copied into version control. */
    public static String direct(String source) {
        if(!source.contains("struct AnnealResourceTable"))return source;
        var entry=entry(source);int table=source.indexOf("struct AnnealResourceTable");
        var helper=Pattern.compile("static inline (\\w+) anneal_resource_main\\(").matcher(source);
        if(!helper.find()||table<helper.start()||table>entry.start)throw new IllegalArgumentException("unsupported texture argument wrapper");
        int close=closing(source,helper.end()-1,'(',')');var plain=split(source.substring(helper.end(),close));
        var annotated=new HashMap<String,String>();
        for(var arg:entry.args)if(!arg.contains("AnnealResourceTable"))annotated.put(name(arg),arg);
        var fields=Pattern.compile("(texture2d<float>|sampler)\\s+(\\w+)\\s+\\[\\[id\\((\\d+)\\)]];").matcher(source.substring(table,entry.start));
        while(fields.find()){int id=Integer.parseInt(fields.group(3));boolean texture=fields.group(1).startsWith("texture");
            if((id&1)!=(texture?0:1))throw new IllegalArgumentException("resource-table binding parity");
            annotated.put(fields.group(2),fields.group(1)+" "+fields.group(2)+" [["+(texture?"texture":"sampler")+"("+(id/2)+")]]");}
        var args=new ArrayList<String>();for(var arg:plain){String declaration=annotated.get(name(arg));if(declaration==null)throw new IllegalArgumentException("unresolved direct resource binding");args.add(declaration);}
        return source.substring(0,helper.start())+entry.stage+" "+helper.group(1)+" "+entry.name+"("+String.join(", ",args)+")"+source.substring(close+1,table);
    }
    private static void structure(String source,String name,String fields){
        var matcher=Pattern.compile("\\bstruct\\s+"+Pattern.quote(name)+"\\s*\\{").matcher(source);
        if(!matcher.find())throw new IllegalArgumentException("ordered terrain missing struct "+name);
        int end=closing(source,matcher.end()-1,'{','}');String body=source.substring(matcher.end(),end).replaceAll("\\s+"," ").trim();
        if(!body.equals(fields))throw new IllegalArgumentException("ordered terrain struct ABI "+name);
    }
    private static void binding(Entry entry,String type,int index){
        var pattern=Pattern.compile("constant\\s+"+type+"&\\s+\\w+\\s+\\[\\[buffer\\("+index+"\\)]]");
        if(entry.args.stream().filter(a->pattern.matcher(a).matches()).count()!=1)throw new IllegalArgumentException("ordered terrain uniform ABI "+type);
    }
    private static void require(String source,String... parts){for(String part:parts)if(!source.contains(part))throw new IllegalArgumentException("ordered terrain shader ABI "+part);}
    private static Entry strictEntry(String source){
        var m=Pattern.compile("\\b(vertex|fragment)\\s+(\\w+)\\s+(\\w+)\\(").matcher(source);
        if(!m.find())throw new IllegalArgumentException("ordered terrain shader entry");
        int end=closing(source,m.end()-1,'(',')'),body=source.indexOf('{',end);
        if(body<0)throw new IllegalArgumentException("ordered terrain entry body");
        Entry result=new Entry(m.group(1),m.group(2),m.group(3),split(source.substring(m.end(),end)),m.start(),body);
        if(m.find())throw new IllegalArgumentException("ordered terrain ambiguous entry");return result;
    }
    private static Entry entry(String source) {
        var m=Pattern.compile("\\b(vertex|fragment)\\s+(\\w+)\\s+(\\w+)\\(").matcher(source);if(!m.find())throw new IllegalArgumentException("shader entry");
        int close=closing(source,m.end()-1,'(',')'),body=source.indexOf('{',close);
        if(body<0)throw new IllegalArgumentException("shader entry body");
        return new Entry(m.group(1),m.group(2),m.group(3),split(source.substring(m.end(),close)),m.start(),body);
    }
    private static int closing(String source,int at,char open,char close){int depth=0;for(int i=at;i<source.length();i++){if(source.charAt(i)==open)depth++;if(source.charAt(i)==close&&--depth==0)return i;}throw new IllegalArgumentException("unclosed shader declaration");}
    private static List<String> split(String parameters) {
        var out=new ArrayList<String>();int from=0,angle=0,square=0,paren=0;
        for(int i=0;i<parameters.length();i++){char c=parameters.charAt(i);if(c=='<')angle++;else if(c=='>')angle--;else if(c=='[')square++;else if(c==']')square--;else if(c=='(')paren++;else if(c==')')paren--;else if(c==','&&angle==0&&square==0&&paren==0){out.add(parameters.substring(from,i).trim());from=i+1;}}
        if(angle!=0||square!=0||paren!=0)throw new IllegalArgumentException("shader parameter balance");out.add(parameters.substring(from).trim());return out;
    }
    private static String strip(String arg){return arg.replaceAll("\\s*\\[\\[.*?]]","").trim();}
    private static String name(String arg){var m=Pattern.compile("(\\w+)$").matcher(strip(arg));if(!m.find())throw new IllegalArgumentException("shader parameter name");return m.group(1);}
    private static String type(String arg){return strip(arg).replaceFirst("\\s+\\w+$","");}
    private TerrainShaderAbi(){}
}
