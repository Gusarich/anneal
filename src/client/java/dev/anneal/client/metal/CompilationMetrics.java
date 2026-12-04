package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import java.util.concurrent.atomic.LongAdder;

/** Distinguishes required lazy waits from worker compilation and optional diagnostics. */
public final class CompilationMetrics {
    private static final LongAdder waits=new LongAdder(),unfinishedWaits=new LongAdder(),waitNanos=new LongAdder();
    private static final LongAdder nativeCompiles=new LongAdder(),nativeNanos=new LongAdder(),translations=new LongAdder(),translationNanos=new LongAdder();
    public static void waited(long nanos,boolean unfinished){waits.increment();waitNanos.add(nanos);if(unfinished)unfinishedWaits.increment();}
    static void nativeCompile(long nanos){nativeCompiles.increment();nativeNanos.add(nanos);}
    static void translated(long nanos){translations.increment();translationNanos.add(nanos);}
    public static JsonObject snapshot(){
        var out=new JsonObject();out.addProperty("lazy_join_calls",waits.sum());out.addProperty("lazy_join_unfinished_on_entry",unfinishedWaits.sum());out.addProperty("lazy_join_wall_ns",waitNanos.sum());
        out.addProperty("native_pipeline_compiles",nativeCompiles.sum());out.addProperty("native_pipeline_compile_wall_ns",nativeNanos.sum());
        out.addProperty("translation_calls",translations.sum());out.addProperty("translation_wall_ns",translationNanos.sum());
        if(dev.anneal.BuildProfile.DEVELOPMENT){out.addProperty("diagnostic_jobs_dropped",ShaderDiagnostics.dropped.sum());out.addProperty("diagnostic_write_failures",ShaderDiagnostics.failures.sum());}
        out.addProperty("arithmetic_policy",MetalMetrics.arithmeticPolicyName());out.addProperty("internal_arithmetic_policy","safe-precise-no-contract-v1");out.addProperty("scope","Process-lifetime counters; differences across capture boundaries include background compilation. Lazy join wall time is not GPU execution.");return out;
    }
}
