//! Asks the system to treat the worker like a thread that draws. Without this, short bursts of work look like
//! little load and tend to run on a slow core at a low clock.
//!
//! No `APerformanceHint` session on purpose: some phones refuse one, and what little it
//! may give is not worth a second way to end the process.

/// For the thread that calls it.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn schedule() {}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn schedule() {
    use std::ffi::c_int;

    /// `Process.THREAD_PRIORITY_DISPLAY`.
    const NICE: c_int = -4;
    const PRIO_PROCESS: c_int = 0;
    /// Like the normal policy, but the thread does not push another one off its core when it is woken. With
    /// all cores busy that other thread is often the one that woke it, in the middle of a tap.
    const SCHED_BATCH: c_int = 3;

    #[repr(C)]
    struct SchedParam {
        priority: c_int,
    }

    extern "C" {
        fn setpriority(which: c_int, who: u32, priority: c_int) -> c_int;
        fn sched_setscheduler(pid: c_int, policy: c_int, param: *const SchedParam) -> c_int;
    }

    // SAFETY: plain system calls, and 0 is the calling thread. If one is refused, that is only less good.
    unsafe {
        sched_setscheduler(0, SCHED_BATCH, &SchedParam { priority: 0 });
        setpriority(PRIO_PROCESS, 0, NICE);
    }
}
