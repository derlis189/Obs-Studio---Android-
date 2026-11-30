// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <atomic>
#include <shared_mutex>
#include <mutex>

// Process-lifetime gate: Android producers can outlive Qt's event loop. Closing
// waits for in-flight deliveries before OBS starts destroying its mutexes.
struct AndroidSessionGate {
    std::shared_mutex mutex;
    std::atomic<bool> open{true};

    bool close() {
        const bool was_open = open.exchange(false, std::memory_order_acq_rel);
        std::unique_lock<std::shared_mutex> drain(mutex);
        return was_open;
    }
    bool try_close() {
        const bool was_open = open.exchange(false, std::memory_order_acq_rel);
        if (!was_open) return false;
        std::unique_lock<std::shared_mutex> drain(mutex, std::try_to_lock);
        if (drain.owns_lock()) return true;
        open.store(true, std::memory_order_release);
        return false;
    }
    void reopen() {
        std::unique_lock<std::shared_mutex> drain(mutex);
        open.store(true, std::memory_order_release);
    }
};
inline AndroidSessionGate &android_session_gate()
{
    static auto *gate = new AndroidSessionGate;
    return *gate;
}
struct AndroidCallbackScope {
    std::shared_lock<std::shared_mutex> lock;
    bool accepted{};
    AndroidCallbackScope() : AndroidCallbackScope(android_session_gate()) {}
    explicit AndroidCallbackScope(AndroidSessionGate &gate) : lock(gate.mutex, std::defer_lock) {
        if (!gate.open.load(std::memory_order_acquire)) return;
        lock.lock();
        accepted = gate.open.load(std::memory_order_acquire);
    }
    explicit operator bool() const { return accepted; }
};
inline bool android_session_close()
{
    // Reject new entrants before waiting for callbacks already holding a lock.
    return android_session_gate().close();
}
inline void android_session_reopen()
{
    android_session_gate().reopen();
}
