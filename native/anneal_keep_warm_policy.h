#pragma once
#include <cstdint>

/** Power polling and battery parking shared with the native worker's CPU-only contracts. */
struct AnnealKeepWarmPowerPolicy {
    static constexpr int64_t checkPeriodNs = 2'000'000'000;
    static bool pollDue(int64_t now, int64_t lastCheck) {
        return lastCheck == 0 || now < lastCheck || now - lastCheck >= checkPeriodNs;
    }
    static int64_t batteryWaitNs(bool automatic, bool onAc, int64_t now, int64_t lastCheck) {
        if (!automatic || onAc) return 0;
        int64_t elapsed = now > lastCheck ? now - lastCheck : 0;
        return elapsed >= checkPeriodNs ? 0 : checkPeriodNs - elapsed;
    }
    static bool waitCancelled(bool enabled, bool automatic) { return !enabled || !automatic; }
};
