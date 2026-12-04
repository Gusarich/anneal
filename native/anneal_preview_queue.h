#pragma once
#include <cstdint>
#include <mutex>

// Current-epoch accounting only: a watchdog reset does not prove physical drawable completion.
template<class Mutex=std::mutex> class AnnealPreviewQueue {
public:
    struct Ticket {
        std::uint64_t generation=0,sequence=0;
        int slot=-1;
        explicit operator bool() const noexcept{return slot>=0;}
    };
    Ticket issue(double now){
        std::lock_guard<Mutex> lock(mutex);
        if(closed)return {};
        for(int index=0;index<2;++index)if(!slots[index].active){
            auto& slot=slots[index];slot.active=true;++slot.sequence;++queued;lastIssue=now;
            return {generation,slot.sequence,index};
        }
        return {};
    }
    bool complete(Ticket ticket){
        std::lock_guard<Mutex> lock(mutex);
        if(closed||ticket.generation!=generation||ticket.slot<0||ticket.slot>=2)return false;
        auto& slot=slots[ticket.slot];
        if(!slot.active||ticket.sequence!=slot.sequence)return false;
        slot.active=false;--queued;return true;
    }
    void reset(bool close=false){std::lock_guard<Mutex> lock(mutex);resetLocked(close);}
    bool watchdog(double now){
        std::lock_guard<Mutex> lock(mutex);
        if(closed||queued<2||now-lastIssue<=0.1)return false;
        resetLocked(false);return true;
    }
    int count(){std::lock_guard<Mutex> lock(mutex);return queued;}
private:
    struct Slot {bool active=false;std::uint64_t sequence=0;};
    Mutex mutex;
    Slot slots[2];
    std::uint64_t generation=1;
    int queued=0;
    double lastIssue=0;
    bool closed=false;
    void resetLocked(bool close) noexcept{
        ++generation;queued=0;lastIssue=0;closed=close;
        for(auto& slot:slots)slot.active=false;
    }
};
