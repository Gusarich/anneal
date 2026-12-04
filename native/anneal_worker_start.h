#pragma once
#include <atomic>
#include <cstdint>
#include <exception>
#include <mutex>
#include <pthread.h>
#include <type_traits>

struct AnnealDetachedThreadResult { bool created=false;int error=0,cleanupError=0; };
struct AnnealDetachedThreadOps {
    decltype(&pthread_attr_init) init=&pthread_attr_init;
    decltype(&pthread_attr_setdetachstate) detach=&pthread_attr_setdetachstate;
    decltype(&pthread_create) create=&pthread_create;
    decltype(&pthread_attr_destroy) destroy=&pthread_attr_destroy;
};
inline AnnealDetachedThreadResult annealCreateDetachedThread(void*(*entry)(void*),void* argument,
        const AnnealDetachedThreadOps& ops={}) noexcept {
    AnnealDetachedThreadResult result;pthread_attr_t attributes;
    result.error=ops.init(&attributes);
    if(result.error)return result;
    result.error=ops.detach(&attributes,PTHREAD_CREATE_DETACHED);
    if(!result.error){
        pthread_t worker;
        result.error=ops.create(&worker,&attributes,entry,argument);
        result.created=result.error==0;
    }
    result.cleanupError=ops.destroy(&attributes);
    // A cleanup error cannot revoke ownership of a thread that was actually created.
    return result;
}

// The persistent worker and its configure/note-present callers share this actual publication boundary.
struct AnnealWorkerStart {
    enum Failure { None=0,Build=1,Thread=2,Exception=3 };
    std::mutex mutex;
    std::atomic<bool> enabled{false},ready{false},automatic{false};
    std::atomic<int> failure{None},systemError{0};
    std::atomic<std::int64_t> failures{0},cleanupFailures{0};
    std::exception_ptr firstCause,cleanupCause; // mutex-owned; retained until the next successful startup
    struct Snapshot {bool enabled,ready,automatic;int failure,systemError;std::int64_t failures,cleanupFailures;};
    Snapshot snapshot(){
        std::lock_guard<std::mutex> lock(mutex);
        return {enabled.load(),ready.load(),automatic.load(),failure.load(),systemError.load(),failures.load(),cleanupFailures.load()};
    }

    template<class BuildResource,class Launch,class Clear,class Report>
    int configure(bool on,bool autoMode,bool device,BuildResource&& build,Launch&& launch,Clear&& clear,Report&& report){
        std::lock_guard<std::mutex> lock(mutex);
        automatic.store(autoMode);enabled.store(on);
        return startLocked(device,build,launch,clear,report);
    }
    template<class BuildResource,class Launch,class Clear,class Report>
    int ensure(bool device,BuildResource&& build,Launch&& launch,Clear&& clear,Report&& report){
        std::lock_guard<std::mutex> lock(mutex);
        return startLocked(device,build,launch,clear,report);
    }
private:
    template<class Clear,class Report>
    int failed(Failure kind,int code,std::exception_ptr cause,Clear& clear,Report& report){
        static_assert(std::is_nothrow_invocable_v<Report&,int,int>);
        enabled.store(false);ready.store(false,std::memory_order_release);
        failure.store(kind);systemError.store(code);failures.fetch_add(1);
        firstCause=cause;cleanupCause=nullptr;
        try{clear();}catch(...){cleanupCause=std::current_exception();cleanupFailures.fetch_add(1);}
        report(kind,code);
        return 0;
    }
    template<class BuildResource,class Launch,class Clear,class Report>
    int startLocked(bool device,BuildResource& build,Launch& launch,Clear& clear,Report& report){
        if(!enabled.load()||ready.load(std::memory_order_acquire)||!device)return 1;
        try {
            if(!build())return failed(Build,0,nullptr,clear,report);
            int code=launch();
            if(code)return failed(Thread,code,nullptr,clear,report);
            firstCause=nullptr;cleanupCause=nullptr;failure.store(None);systemError.store(0);
            ready.store(true,std::memory_order_release);
            return 1;
        } catch(...) {
            auto original=std::current_exception();
            failed(Exception,0,original,clear,report);
            std::rethrow_exception(original);
        }
    }
};
