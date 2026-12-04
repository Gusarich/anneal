package dev.anneal.client.bench;

/** Benchmark-only admission policy. No game initialization or rendering APIs.
 * A settled old graph cannot stand in for a full rebuild requested after all
 * currently expected chunks arrived. The task token is compared by identity. */
final class ZeroWaitingReadiness {
    enum Action { WAIT, PREZERO_REBUILD, REBUILD, READY, FAILED }
    private enum Phase { WAIT_ZERO, WAIT_PREZERO_REBUILD, WAIT_REBUILD, STABILIZING, READY, FAILED }
    static final long STABLE_NANOS=2_000_000_000L;
    static final long PREZERO_RETRY_NANOS=5_000_000_000L;
    static final int MAX_PREZERO_REBUILDS=3;
    record Evidence(long full_rebuild_requests,long completed_post_zero_rebuilds,long readiness_restarts,
                    long zero_waiting_observations,boolean ready,long pre_zero_rebuild_requests,
                    long completed_pre_zero_rebuilds,String phase){}
    private Phase phase=Phase.WAIT_ZERO;
    private Object task;
    private long stableSince,requests,completed,restarts,zeroObservations;
    private long preZeroRequests,preZeroCompleted,preZeroCompletedAt;

    Action observe(long now,boolean dispatcherEmpty,boolean settled,boolean fullUpdateFailed,int waiting,Object fullUpdateTask){
        if(waiting<0)throw new IllegalArgumentException("negative waiting chunk count");
        if(phase==Phase.FAILED)return Action.FAILED;
        if(fullUpdateFailed){phase=Phase.FAILED;task=null;return Action.FAILED;}
        if(waiting==0)zeroObservations++;
        if(phase==Phase.WAIT_PREZERO_REBUILD){
            // Refresh a possibly over-expanded old graph using current compiled
            // visibility. Completion is not a zero-waiting certificate: another
            // distinct rebuild must still be requested after observing zero.
            if(dispatcherEmpty&&settled&&fullUpdateTask!=null&&fullUpdateTask!=task){
                preZeroCompleted++;preZeroCompletedAt=now;phase=Phase.WAIT_ZERO;task=null;
            }
            return Action.WAIT;
        }
        if(phase==Phase.WAIT_ZERO&&waiting!=0&&dispatcherEmpty&&settled
                &&preZeroRequests<MAX_PREZERO_REBUILDS){
            long elapsed=now-preZeroCompletedAt;
            if(preZeroRequests==0||elapsed>=PREZERO_RETRY_NANOS){
                task=fullUpdateTask;preZeroRequests++;phase=Phase.WAIT_PREZERO_REBUILD;
                return Action.PREZERO_REBUILD;
            }
            // A clock discontinuity restarts only the retry delay, never the
            // per-case attempt budget or the post-zero readiness obligation.
            if(elapsed<0)preZeroCompletedAt=now;
        }
        if(waiting!=0||!dispatcherEmpty){restart();return Action.WAIT;}
        if(phase==Phase.WAIT_ZERO){
            if(!settled)return Action.WAIT;
            task=fullUpdateTask;requests++;phase=Phase.WAIT_REBUILD;return Action.REBUILD;
        }
        if(phase==Phase.WAIT_REBUILD){
            // The requested graph can complete entirely between observations.
            // A changed actual task token plus settled state proves completion
            // without requiring a sampled intermediate running=true frame.
            if(fullUpdateTask!=null&&fullUpdateTask!=task&&settled){
                task=fullUpdateTask;completed++;stableSince=now;phase=Phase.STABILIZING;
            }
            return Action.WAIT;
        }
        if(!settled||task!=fullUpdateTask){restart();return Action.WAIT;}
        long elapsed=now-stableSince;
        if(elapsed<0){restart();return Action.WAIT;}
        if(elapsed<STABLE_NANOS)return Action.WAIT;
        phase=Phase.READY;return Action.READY;
    }
    private void restart(){
        if(phase!=Phase.WAIT_ZERO)restarts++;
        phase=Phase.WAIT_ZERO;task=null;stableSince=0;
    }
    Evidence evidence(){return new Evidence(requests,completed,restarts,zeroObservations,phase==Phase.READY,
            preZeroRequests,preZeroCompleted,phase.name());}
}
