package dev.anneal.client.bench;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.play.VerifyPins;
import net.minecraft.server.MinecraftServer;
import net.minecraft.client.renderer.blockentity.state.EnchantTableRenderState;
import java.util.LinkedHashMap;

/** Explicit fixture controls. Disabled outside an armed local benchmark. */
public final class BenchmarkSceneControl {
    private static volatile boolean initialFreezeRequested;
    private static volatile int frozenBeforeTick=-1;
    private static volatile float fixedEndCrystalAge=Float.NaN;
    private static float diagnosticAtmosphericFogEnd=Float.NaN;
    private static float originalFogStart,originalFogEnd;
    private static long diagnosticFogApplications,diagnosticFogSkipped;
    private static long pinnedCrystalExtractions;
    private static boolean recordEnchantingBook, fixedEnchantingBook, bookObservationOverflow;
    private static long pinnedBookExtractions;
    private static final LinkedHashMap<Long, BookInput> bookInputs=new LinkedHashMap<>();
    private static final class BookInput {
        final float[] original=new float[4];
        final float[] effective=new float[4];
        long extractions, changes;
        void observe(EnchantTableRenderState state){
            boolean changed=update(0,state.time)|update(1,state.yRot)|update(2,state.flip)|update(3,state.open);
            if(extractions>0&&changed)changes++;
            extractions++;
        }
        boolean update(int index,float value){
            boolean changed=Float.floatToRawIntBits(original[index])!=Float.floatToRawIntBits(value);
            original[index]=value;return changed;
        }
        JsonObject json(long position){
            var out=new JsonObject();out.addProperty("block_position",position);
            out.addProperty("extractions",extractions);out.addProperty("original_state_changes",changes);
            var before=new JsonObject();var after=new JsonObject();
            String[] names={"time","y_rotation","flip","open"};
            for(int i=0;i<names.length;i++){
                before.addProperty(names[i],original[i]);
                after.addProperty(names[i],effective[i]);
            }
            out.add("original",before);out.add("effective",after);return out;
        }
    }
    static void arm(boolean initialFreeze){clear();initialFreezeRequested=initialFreeze;frozenBeforeTick=-1;}
    static void configure(boolean lightFlicker,float endCrystalAge,boolean atlasAnimation){VerifyPins.configure(lightFlicker,atlasAnimation);fixedEndCrystalAge=endCrystalAge;pinnedCrystalExtractions=0;}
    static void configureBook(boolean record,boolean fixed){
        recordEnchantingBook=record||fixed;fixedEnchantingBook=fixed;
        bookInputs.clear();pinnedBookExtractions=0;bookObservationOverflow=false;
    }
    /** Explicit visibility diagnostic, never a vanilla visual-parity control. */
    static void configureDiagnosticFog(float end){
        if(!Float.isNaN(end)&&(!Float.isFinite(end)||end<1024f||end>1048576f))
            throw new IllegalArgumentException("diagnostic_atmospheric_fog_end_blocks must be finite and in [1024,1048576]");
        diagnosticAtmosphericFogEnd=end;diagnosticFogApplications=diagnosticFogSkipped=0;
    }
    public static void applyDiagnosticFog(net.minecraft.client.renderer.state.level.CameraRenderState state){
        if(!Float.isFinite(diagnosticAtmosphericFogEnd))return;
        var fog=state.fogData;
        originalFogStart=fog.environmentalStart;originalFogEnd=fog.environmentalEnd;
        var type=state.fogType;
        if((type!=net.minecraft.world.level.material.FogType.NONE&&type!=net.minecraft.world.level.material.FogType.ATMOSPHERIC)
                ||fog.environmentalEnd<1024f){diagnosticFogSkipped++;return;}
        fog.environmentalEnd=Math.max(fog.environmentalEnd,diagnosticAtmosphericFogEnd);
        fog.environmentalStart=fog.environmentalEnd-64f;
        diagnosticFogApplications++;
    }
    /** Captures real inputs before optional benchmark-only constructor-phase replacement. */
    public static void observeBook(long position,EnchantTableRenderState state){
        if(!recordEnchantingBook)return;
        var sample=bookInputs.get(position);
        if(sample==null){
            if(bookInputs.size()<64){sample=new BookInput();bookInputs.put(position,sample);}
            else bookObservationOverflow=true;
        }
        if(sample!=null)sample.observe(state);
        if(fixedEnchantingBook){
            state.time=state.yRot=state.flip=state.open=0.0f;
            pinnedBookExtractions++;
        }
        if(sample!=null){sample.effective[0]=state.time;sample.effective[1]=state.yRot;sample.effective[2]=state.flip;sample.effective[3]=state.open;}
    }
    static void resetAtlases(net.minecraft.client.Minecraft mc){VerifyPins.resetAtlases(mc);}

    public static void pinCrystal(net.minecraft.client.renderer.entity.state.EndCrystalRenderState state){
        float age=fixedEndCrystalAge;
        if(Float.isFinite(age)){state.ageInTicks=age;pinnedCrystalExtractions++;}
    }
    /** The player list and levels exist here; freezing during server construction is unsafe. */
    public static void beforeServerTick(MinecraftServer server){
        if(!initialFreezeRequested||server.isDedicatedServer())return;
        initialFreezeRequested=false;
        server.tickRateManager().setFrozen(true);
        frozenBeforeTick=server.getTickCount();
        AnnealClient.LOGGER.info("ANNEAL_INITIAL_SERVER_FREEZE tick_count_before_increment={}",frozenBeforeTick);
    }
    public static JsonObject diagnostics(){
        var out=new JsonObject();out.addProperty("initial_freeze_pending",initialFreezeRequested);
        out.addProperty("frozen_before_server_tick_increment",frozenBeforeTick);
        VerifyPins.addDiagnostics(out);
        if(Float.isFinite(diagnosticAtmosphericFogEnd)){
            out.addProperty("diagnostic_atmospheric_fog_end_blocks",diagnosticAtmosphericFogEnd);
            out.addProperty("diagnostic_fog_original_start",originalFogStart);out.addProperty("diagnostic_fog_original_end",originalFogEnd);
            out.addProperty("diagnostic_fog_applications",diagnosticFogApplications);out.addProperty("diagnostic_fog_skipped",diagnosticFogSkipped);
            out.addProperty("diagnostic_fog_scope","Explicit clear-air visibility diagnostic; changes vanilla atmospheric fog and is not near-visual-parity evidence.");
        }
        if(Float.isFinite(fixedEndCrystalAge))out.addProperty("fixed_end_crystal_age",fixedEndCrystalAge);
        out.addProperty("pinned_crystal_extractions",pinnedCrystalExtractions);
        out.addProperty("record_enchanting_book",recordEnchantingBook);out.addProperty("fixed_enchanting_book",fixedEnchantingBook);
        out.addProperty("pinned_book_extractions",pinnedBookExtractions);out.addProperty("book_observation_overflow",bookObservationOverflow);
        var books=new JsonArray();bookInputs.entrySet().stream().sorted(java.util.Map.Entry.comparingByKey()).forEach(e->books.add(e.getValue().json(e.getKey())));
        out.add("enchanting_books",books);return out;
    }
    static void clear(){initialFreezeRequested=false;VerifyPins.clear();fixedEndCrystalAge=Float.NaN;configureBook(false,false);configureDiagnosticFog(Float.NaN);}
    private BenchmarkSceneControl(){}
}
