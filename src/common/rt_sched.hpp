#pragma once

// StarPulse QNX — real-time priority bands and QNX 8.0 scheduling helpers.
//
// Priority bands (QNX Neutrino: 1..255, higher runs first; default thread
// priority is 10). Every band is a CLI flag on its binary; 0 = don't ask for
// real-time and stay at the default.
//
//   20  SCHED_FIFO  vehicle_rm   UDP ingest thread   (--prio)        Pixel GPS/speed, stamped on arrival
//   19  SCHED_FIFO  starlink_rm  dish poller thread  (--prio)        500 ms absolute-deadline poll
//   18  SCHED_FIFO  outage_monitor loop (main)       (--prio)        250 ms timer pulse, drop detector
//   12  SCHED_FIFO  outage_monitor io_writer         (--writer-prio) black box + capture disk writes
//   10  default     HTTP bridge threads, vehicle_rm mirror, report storage
//   --  inherited   /dev/starlink + /dev/vehicle dispatch threads: created at
//                   the default priority; QNX client-driven priority
//                   inheritance runs each read() at the caller's priority
//                   (18 for the monitor) because the dispatch channel is
//                   NOT created with _NTO_CHF_FIXED_PRIORITY.
//
// Locks shared between bands are PTHREAD_PRIO_INHERIT mutexes (init_pi_mutex),
// so a low-priority holder is boosted instead of stalling a real-time waiter.
//
// Honesty note: for StarPulse, QNX runs inside a VirtualBox VM. Windows still
// schedules the whole VM, so these bands order work *inside* QNX; they are not
// a hard real-time guarantee for the laptop as a whole.

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>

#include <pthread.h>
#include <sched.h>
#include <sys/neutrino.h>

namespace starpulse {
namespace rt {

constexpr int kPrioVehicleIngest  = 20;
constexpr int kPrioStarlinkPoller = 19;
constexpr int kPrioMonitorLoop    = 18;
constexpr int kPrioIoWriter       = 12;
constexpr int kPrioDefault        = 10;

inline const char* policy_name(int policy) {
    if (policy == SCHED_FIFO) return "SCHED_FIFO";
    if (policy == SCHED_RR) return "SCHED_RR";
    if (policy == SCHED_OTHER) return "SCHED_OTHER";
#ifdef SCHED_SPORADIC
    if (policy == SCHED_SPORADIC) return "SCHED_SPORADIC";
#endif
    return "unknown";
}

struct SchedInfo {
    int policy = -1;
    int priority = -1;      // assigned priority
    int cur_priority = -1;  // priority the kernel is using right now (inheritance included)
    bool ok() const { return policy != -1; }
};

// QNX-native query of the calling thread: SchedGet(0, 0, ...) returns the
// policy and fills sched_param (sched_curpriority = effective priority).
inline SchedInfo self_sched() {
    SchedInfo info;
    sched_param p;
    std::memset(&p, 0, sizeof(p));
    const int policy = SchedGet(0, 0, &p);
    if (policy == -1) return info;
    info.policy = policy;
    info.priority = p.sched_priority;
#ifdef __QNX__
    info.cur_priority = p.sched_curpriority;
#else
    info.cur_priority = p.sched_priority;
#endif
    return info;
}

// QNX-native change of the calling thread only: SchedSet(0, 0, ...).
// Returns EOK or the errno (EPERM when not root / no PROCMGR_AID_PRIORITY).
inline int set_self(int policy, int priority) {
    sched_param p;
    std::memset(&p, 0, sizeof(p));
    p.sched_priority = priority;
    if (SchedSet(0, 0, policy, &p) == -1) return errno;
    return EOK;
}

inline std::string describe(const SchedInfo& s) {
    if (!s.ok()) return "unknown";
    std::string o = std::string(policy_name(s.policy)) + " " + std::to_string(s.priority);
    if (s.cur_priority != s.priority && s.cur_priority >= 0) {
        o += " (running at " + std::to_string(s.cur_priority) + ")";
    }
    return o;
}

inline std::string sched_json(const char* thread, const SchedInfo& s) {
    std::string o = "{\"thread\":\"";
    o += thread;
    o += "\",\"policy\":\"";
    o += s.ok() ? policy_name(s.policy) : "unknown";
    o += "\",\"priority\":" + std::to_string(s.priority) + "}";
    return o;
}

// Mutex with explicit priority inheritance (QNX's default protocol, set
// explicitly so it is visible and portable). Call before any thread uses it.
inline int init_pi_mutex(pthread_mutex_t* m) {
    pthread_mutexattr_t a;
    pthread_mutexattr_init(&a);
    int rc = pthread_mutexattr_setprotocol(&a, PTHREAD_PRIO_INHERIT);
    if (rc == EOK) {
        rc = pthread_mutex_init(m, &a);
    }
    pthread_mutexattr_destroy(&a);
    return rc;
}

// Create a thread with PTHREAD_EXPLICIT_SCHED at policy/priority. If the
// kernel refuses (typically EPERM when not root), log and fall back to a
// default-scheduled thread instead of failing. priority <= 0 skips the
// real-time request. The new thread should log its real policy with
// self_sched() because the fallback path inherits the creator's.
inline int create_thread(pthread_t* th, const char* name, void* (*fn)(void*), void* arg,
                         int policy, int priority, bool detached, const char* who) {
    int rc = EINVAL;
    if (priority > 0) {
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        if (detached) pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_attr_setinheritsched(&attr, PTHREAD_EXPLICIT_SCHED);
        pthread_attr_setschedpolicy(&attr, policy);
        sched_param sp;
        std::memset(&sp, 0, sizeof(sp));
        sp.sched_priority = priority;
        pthread_attr_setschedparam(&attr, &sp);
        rc = pthread_create(th, &attr, fn, arg);
        pthread_attr_destroy(&attr);
        if (rc != EOK) {
            std::fprintf(stderr,
                         "%s: %s priority %d for thread %s not granted (%s); "
                         "running it at the default priority (run as root for real-time)\n",
                         who, policy_name(policy), priority, name, std::strerror(rc));
        }
    }
    if (rc != EOK) {
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        if (detached) pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        rc = pthread_create(th, &attr, fn, arg);
        pthread_attr_destroy(&attr);
    }
    if (rc == EOK && name != nullptr) {
        pthread_setname_np(*th, name);
    }
    return rc;
}

}  // namespace rt
}  // namespace starpulse
