package dev.anneal.client.play;

import com.google.gson.JsonObject;
import com.sun.management.HotSpotDiagnosticMXBean;

import java.lang.management.ManagementFactory;

/**
 * Reads effective HotSpot options, their origins, the collector and the heap limit.
 * The developer recorder stores them once per session. Values reflect the running JVM,
 * including defaults and environment options. Nothing in gameplay reads these diagnostics.
 */
public final class JvmFlags {
    /** HotSpot option names, as -XX:+PrintFlagsFinal prints them (all exist in JDK 25). */
    static final String[] OPTIONS={"ZProactive","UseCompactObjectHeaders","ZAllocationSpikeTolerance","SoftMaxHeapSize",
        "UseZGC","MaxHeapSize"};

    private JvmFlags(){}

    /**
     * {name: {"value": text, "origin": DEFAULT | VM_CREATION | ENVIRON_VAR | ...}} for each option of OPTIONS this JVM has
     * (an unknown one is left out), or {"error": text} without the HotSpot diagnostic bean.
     */
    static JsonObject effective(){
        var out=new JsonObject();
        try{
            var bean=ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            for(String name:OPTIONS){
                try{
                    var option=bean.getVMOption(name);
                    var entry=new JsonObject();
                    entry.addProperty("value",option.getValue());
                    entry.addProperty("origin",option.getOrigin().name());
                    out.add(name,entry);
                }catch(IllegalArgumentException unknown){
                    // Not an option of this JVM: left out, so the report shows it as unknown.
                }
            }
        }catch(RuntimeException|LinkageError error){
            out=new JsonObject();
            out.addProperty("error",String.valueOf(error));
        }
        return out;
    }
}
