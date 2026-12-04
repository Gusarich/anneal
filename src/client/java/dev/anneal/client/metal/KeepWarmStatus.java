package dev.anneal.client.metal;

import java.util.function.LongConsumer;

/** Serializes desired-policy changes and rejects a stale poll's failure/recovery publication. */
final class KeepWarmStatus {
    interface Notices { void failed(Throwable cause);void recovered(); }
    private final Notices notices;
    private long generation,reportedGeneration=-1;
    private Throwable failure;
    private boolean recoveryFailed;
    private long lastPoll;
    private boolean polled;
    KeepWarmStatus(Notices notices){this.notices=notices;}
    synchronized void request(LongConsumer apply){generation++;recoveryFailed=false;apply.accept(generation);}
    synchronized long token(){return generation;}
    synchronized long pollToken(long now){
        long elapsed=now-lastPoll;
        if(polled&&elapsed>=0&&elapsed<1_000_000_000L)return -1;
        polled=true;lastPoll=now;return generation;
    }
    synchronized String failureText(){return failure==null?null:failure.toString();}
    synchronized Throwable failure(){return failure;}
    synchronized void failed(long token,Throwable cause){
        if(token!=generation||reportedGeneration==generation)return;
        failure=cause;reportedGeneration=generation;recoveryFailed=false;
        try{notices.failed(cause);}catch(Throwable reporting){if(reporting!=cause)cause.addSuppressed(reporting);}
    }
    synchronized void observe(long token,boolean requested,boolean available,boolean nativeEnabled,long errors){
        if(token!=generation||!available)return;
        if(requested&&!nativeEnabled){
            if(reportedGeneration!=generation)failed(token,new IllegalStateException("Native GPU keep-warm is disabled; errors="+errors));
            return;
        }
        if(failure==null||recoveryFailed)return;
        Throwable original=failure;
        try{
            notices.recovered();
            if(token==generation&&failure==original){failure=null;reportedGeneration=-1;}
        }catch(Throwable cleanup){
            if(cleanup!=original)original.addSuppressed(cleanup);
            if(token==generation&&failure==original)recoveryFailed=true;
        }
    }
}
