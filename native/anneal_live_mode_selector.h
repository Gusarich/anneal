#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <mutex>
#include <vector>

// Bounded ABBA calibration using frame intervals or completed GPU durations.
// A completion owns Feedback independently of the renderer. Old generations
// never contribute to a new world or calibration.
struct AnnealLiveModeSelector {
    static constexpr uint32_t kWarmFrames=12, kSamples=48, kQuietFrames=96;
    struct Feedback {
        std::mutex mutex;
        uint64_t generation=0;
        std::array<std::vector<double>,4> ms;
        Feedback(){for(auto& values:ms)values.reserve(kSamples);}
    };
    struct Plan {
        bool hierarchy=false, sample=false;
        uint32_t stage=0;
        uint64_t generation=0;
    };
    std::shared_ptr<Feedback> feedback=std::make_shared<Feedback>();
    uint64_t epoch=UINT64_MAX, revision=UINT64_MAX, generation=0;
    uint64_t anchorQuads=0, selectedAt=0, decisions=0;
    uint32_t quietFrames=0, stage=0, stageFrames=0, assigned=0;
    bool active=false, trained=false, selected=false, throughput=false;
    bool failureLatched=false;
    bool failed() const { return failureLatched; }
    Plan previousPlan{};
    uint64_t previousSampleNanos=0, quietSince=0;
    bool stableGeometry=false;
    std::array<int32_t,3> anchorCamera{};
    std::array<float,3> anchorDirection{0,0,1};
    double lastForwardMs=0,lastHierarchyMs=0;
    const char* hierarchyLabel="two_phase";

    static bool hierarchyStage(uint32_t value){return value==1u||value==2u;}
    static void record(const std::shared_ptr<Feedback>& state,uint64_t serial,
                       uint32_t block,double milliseconds){
        std::lock_guard lock(state->mutex);
        if(serial!=state->generation||block>=4||state->ms[block].size()>=kSamples)return;
        state->ms[block].push_back(milliseconds);
    }
    void invalidate(){
        std::lock_guard lock(feedback->mutex);
        generation=++feedback->generation;
        for(auto& values:feedback->ms)values.clear();
        active=false;
    }
    static double median(std::vector<double> values){
        for(double value:values)if(!std::isfinite(value)||value<=0)return NAN;
        std::sort(values.begin(),values.end());
        return (values[(values.size()-1)/2]+values[values.size()/2])*0.5;
    }
    bool changedView(uint64_t quads,const int32_t* camera,const float* direction) const {
        double distance=0,dot=0;
        for(int a=0;a<3;a++){
            double delta=double(camera[a])-anchorCamera[a];distance+=delta*delta;
            dot+=double(direction[a])*anchorDirection[a];
        }
        uint64_t difference=quads>anchorQuads?quads-anchorQuads:anchorQuads-quads;
        return distance>128.0*128.0||dot<0.5||difference>std::max<uint64_t>(1024,anchorQuads/4);
    }
    Plan next(uint64_t nextEpoch,uint64_t nextRevision,uint64_t quads,
              const int32_t* camera,const float* direction,uint64_t now,uint64_t sampleNanos=0){
        // Failed measurements are not a usable calibration. Stay forward for
        // the session; the client tick exposes this state as a visible notice.
        if(failureLatched)return {};
        // The interval ending at this call belongs to the previous frame.
        // This measures delivered frame throughput, including GPU overlap and
        // CPU submission; a containing command-buffer span does not.
        if(throughput&&nextEpoch==epoch&&previousPlan.sample){
            double interval=sampleNanos>previousSampleNanos
                ?double(sampleNanos-previousSampleNanos)*1e-6:NAN;
            record(feedback,previousPlan.generation,previousPlan.stage,interval);
        }
        previousPlan.sample=false;
        if(nextEpoch!=epoch){
            invalidate();epoch=nextEpoch;revision=nextRevision;quietFrames=0;
            trained=false;selected=false;selectedAt=now;quietSince=now;
        }
        if(nextRevision!=revision){
            revision=nextRevision;quietFrames=0;quietSince=now;
            if(stableGeometry){
                // A calibration must compare the SAME geometry in all four
                // blocks. Even <25% growth may reverse the winning strategy.
                trained=false;
                if(active){
#if ANNEAL_DEVELOPMENT
                    fprintf(stderr,"ANNEAL_LIVE_SELECT_RETRY geometry_changed=1 generation=%llu revision=%llu\n",
                        (unsigned long long)generation,(unsigned long long)revision);
#endif
                    invalidate();
                }
            }
        }
        else if(quietFrames<kQuietFrames)++quietFrames;
        if(trained&&now>=selectedAt&&now-selectedAt>=2000&&changedView(quads,camera,direction))
            trained=false;
        bool geometryQuiet=!stableGeometry||(now>=quietSince&&now-quietSince>=2000);
        if(!trained&&!active&&quietFrames>=kQuietFrames&&geometryQuiet&&quads){
            invalidate();active=true;stage=stageFrames=assigned=0;
            anchorQuads=quads;
            for(int a=0;a<3;a++){anchorCamera[a]=camera[a];anchorDirection[a]=direction[a];}
#if ANNEAL_DEVELOPMENT
            fprintf(stderr,"ANNEAL_LIVE_SELECT_BEGIN generation=%llu quads=%llu now_ms=%llu epoch=%llu revision=%llu sample_ns=%llu\n",
                    (unsigned long long)generation,(unsigned long long)quads,(unsigned long long)now,(unsigned long long)epoch,(unsigned long long)revision,(unsigned long long)sampleNanos);
#endif
        }
        if(active&&assigned==kSamples){
            bool ready=false;
            std::array<double,4> medians{};
            {
                std::lock_guard lock(feedback->mutex);
                ready=feedback->ms[stage].size()==kSamples;
                if(ready&&stage==3)for(int i=0;i<4;i++)medians[i]=median(feedback->ms[i]);
            }
            if(ready){
                if(stage<3){++stage;stageFrames=assigned=0;}
                else{
                    lastForwardMs=(medians[0]+medians[3])*0.5;
                    lastHierarchyMs=(medians[1]+medians[2])*0.5;
                    bool valid=std::isfinite(lastForwardMs)&&std::isfinite(lastHierarchyMs);
                    selected=valid&&lastHierarchyMs<lastForwardMs*0.95;
                    trained=true;active=false;selectedAt=now;++decisions;
                    if(!valid){failureLatched=true;invalidate();}
#if !ANNEAL_DEVELOPMENT
                    if(!valid)
#endif
                    fprintf(stderr,throughput?
                            "ANNEAL_LIVE_SELECT_DONE generation=%llu selected=%s forward_interval_ms=%.6f hierarchy_interval_ms=%.6f valid=%d samples_each=%u scope=previous_frame_start_interval now_ms=%llu sample_ns=%llu\n":
                            "ANNEAL_LIVE_SELECT_DONE generation=%llu selected=%s forward_cb_ms=%.6f hierarchy_cb_ms=%.6f valid=%d samples_each=%u scope=containing_command_buffer now_ms=%llu sample_ns=%llu\n",
                            (unsigned long long)generation,selected?hierarchyLabel:"forward",
                            lastForwardMs,lastHierarchyMs,int(valid),kSamples*2,(unsigned long long)now,(unsigned long long)sampleNanos);

                }
            }else if(stageFrames>2048){
                // No waits, no unbounded pending samples; continue forwarding.
                failureLatched=true;invalidate();selected=false;trained=true;selectedAt=now;
                fprintf(stderr,"ANNEAL_LIVE_SELECT_TIMEOUT selected=forward\n");
            }
        }
        Plan plan{active?hierarchyStage(stage):selected,false,stage,generation};
        if(active){
            if(stageFrames>=kWarmFrames&&assigned<kSamples){plan.sample=true;++assigned;}
            ++stageFrames;
        }
        previousPlan=plan;previousSampleNanos=sampleNanos;
        return plan;
    }
};
