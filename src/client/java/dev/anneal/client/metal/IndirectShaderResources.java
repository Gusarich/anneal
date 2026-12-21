package dev.anneal.client.metal;

import java.util.ArrayList;
import java.util.regex.Pattern;

/** Rebind texture/sampler handles through a buffer for Metal indirect commands.
 * The generated shader's original body remains an unchanged inline function. */
final class IndirectShaderResources {
    record Translation(String source,int textureMask,int samplerMask) {}
    static Translation translate(String source,String entry) {
        var start=Pattern.compile("(vertex|fragment)\\s+(\\w+)\\s+"+Pattern.quote(entry)+"\\(").matcher(source);
        if(!start.find())throw new IllegalStateException("Indirect shader entry missing");
        int open=start.end()-1,body=source.indexOf("\n{",open),close=source.lastIndexOf(')',body);
        if(body<0||close<open)throw new IllegalStateException("Indirect shader signature missing");
        var plain=new ArrayList<String>();var wrapper=new ArrayList<String>();var calls=new ArrayList<String>();var fields=new java.util.TreeMap<Integer,String>();
        int textures=0,samplers=0;
        for(String argument:split(source.substring(open+1,close))) {
            String unadorned=argument.replaceAll("\\s*\\[\\[.*?]]","").trim();
            var name=Pattern.compile("(\\w+)$").matcher(unadorned);
            if(!name.find())throw new IllegalStateException("Unsupported indirect shader parameter: "+argument);
            String variable=name.group(1);
            plain.add(unadorned);
            var resource=Pattern.compile("\\[\\[(texture|sampler)\\((\\d+)\\)]]").matcher(argument);
            if(resource.find()) {
                int slot=Integer.parseInt(resource.group(2));boolean texture=resource.group(1).equals("texture");
                if(texture?slot>=32:slot>=16)throw new IllegalStateException("Indirect resource slot exceeds binding table: "+slot);
                if(texture)textures|=1<<slot;else samplers|=1<<slot;
                int id=2*slot+(texture?0:1);fields.put(id,"    "+unadorned+" [[id("+id+")]];");
                calls.add("annealResources."+variable);
            }else{
                wrapper.add(argument);calls.add(variable);
            }
        }
        if(fields.isEmpty())return new Translation(source,0,0);
        wrapper.add("constant AnnealResourceTable& annealResources [[buffer(29)]]");
        String helper=source.substring(0,start.start())+"static inline "+start.group(2)+" anneal_resource_main("
            +String.join(", ",plain)+")"+source.substring(body);
        String result=helper+"\nstruct AnnealResourceTable {\n"+String.join("\n",fields.values())+"\n};\n"
            +start.group(1)+" "+start.group(2)+" "+entry+"("+String.join(", ",wrapper)+")\n{\n"
            +"    return anneal_resource_main("+String.join(", ",calls)+");\n}\n";
        return new Translation(result,textures,samplers);
    }
    private static ArrayList<String> split(String parameters) {
        var result=new ArrayList<String>();int begin=0,angle=0,square=0,parentheses=0;
        for(int i=0;i<parameters.length();i++){
            char c=parameters.charAt(i);
            if(c=='<')angle++;else if(c=='>')angle--;
            else if(c=='[')square++;else if(c==']')square--;
            else if(c=='(')parentheses++;else if(c==')')parentheses--;
            else if(c==','&&angle==0&&square==0&&parentheses==0){result.add(parameters.substring(begin,i).trim());begin=i+1;}
        }
        if(angle!=0||square!=0||parentheses!=0)throw new IllegalStateException("Unbalanced shader parameters");
        result.add(parameters.substring(begin).trim());return result;
    }
}
