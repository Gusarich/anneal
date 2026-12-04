package dev.anneal.client.bench;

import dev.anneal.client.mixin.*;
import net.minecraft.client.Minecraft;

/** Observed work queues only: this is not proof that every required world chunk arrived. */
final class SceneReadiness {
    record State(boolean dispatcherEmpty,boolean fullUpdateRequested,boolean fullUpdateRunning,boolean fullUpdateFailed,
                 boolean frustumUpdatePending,int pendingPropagation,int waitingForChunks,boolean graphPresent){
        boolean settled(){return graphPresent&&dispatcherEmpty&&!fullUpdateRequested&&!fullUpdateRunning&&!fullUpdateFailed&&!frustumUpdatePending&&pendingPropagation==0;}
    }
    static State observe(Minecraft mc){
        var graph=mc.levelRenderer.sectionOcclusionGraph();var access=(OcclusionGraphAccessor)graph;
        var task=access.anneal$fullUpdateTask();Object state=access.anneal$currentGraph().get();
        int pending=state==null?0:((OcclusionStateAccessor)state).anneal$sectionsToPropagateFrom().size();
        return new State(mc.levelRenderer.hasRenderedAllSections(),access.anneal$needsFullUpdate(),task!=null&&!task.isDone(),
                task instanceof java.util.concurrent.CompletableFuture<?> future&&future.isCompletedExceptionally(),
                access.anneal$needsFrustumUpdate().get(),pending,graph.expectedChunks().size(),state!=null);
    }
    private SceneReadiness(){}
}
