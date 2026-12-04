#pragma once
#include <cstddef>
#include <mutex>
#include <type_traits>
#include <utility>

// Prepare a new stream without discarding its current owner's samples. The caller's
// submit can complete old work; only the final locked commit changes stream identity.
template<class Values,class Mutex,class Submit,class Commit>
void annealBeginMetricCapture(Values& commands,Values& cpu,Values& presentations,
                             bool withPresentations,std::size_t cpuStride,Mutex& mutex,
                             Submit&& submit,Commit&& commit,std::size_t initialRows=100000) {
    static_assert(noexcept(std::declval<Values&>().swap(std::declval<Values&>())));
    static_assert(std::is_nothrow_destructible_v<Values>);
    static_assert(std::is_nothrow_invocable_v<Commit&>);
    Values nextCommands,nextCpu,nextPresentations;
    nextCommands.reserve(6*initialRows);
    nextCpu.reserve(cpuStride*initialRows);
    if(withPresentations)nextPresentations.reserve(14*initialRows);
    submit();
    {
        std::lock_guard<Mutex> guard(mutex);
        commands.swap(nextCommands);
        cpu.swap(nextCpu);
        presentations.swap(nextPresentations);
        commit();
    }
}
