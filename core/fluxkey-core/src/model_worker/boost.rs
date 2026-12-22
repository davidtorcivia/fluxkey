//! Asks the system to treat the worker like a thread that draws. Without this, short bursts of work look like
//! little load and tend to run on a slow core at a low clock.

use std::time::Duration;

#[cfg(target_os = "android")]
use android::Session;

/// Only Android has more to offer.
#[cfg(not(target_os = "android"))]
struct Session;

#[cfg(not(target_os = "android"))]
impl Session {
    fn open() -> Option<Self> {
        None
    }
    fn report(&self, _: Duration) {}
}

/// For the thread that creates it.
pub struct Boost(Option<Session>);

impl Boost {
    pub fn new() -> Self {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        schedule();
        Self(Session::open())
    }

    /// Only for work that ran the network and was finished. Shorter times would look like a clock that is too high.
    pub fn worked(&self, time: Duration) {
        if let Some(session) = &self.0 {
            session.report(time);
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn schedule() {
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

#[cfg(target_os = "android")]
mod android {
    use std::ffi::{c_char, c_int, c_void};
    use std::time::Duration;

    /// How long a burst of work should take. The system raises the clock when it takes longer and may lower it
    /// when it takes much less. A call is one pass of a few milliseconds, so this asks for all there is: every
    /// millisecond counts between the last letter and Space, and there are only a few calls per word.
    const TARGET: Duration = Duration::from_millis(2);

    const RTLD_NOW: c_int = 2;

    extern "C" {
        fn gettid() -> i32;
        fn dlopen(name: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(library: *mut c_void, name: *const c_char) -> *mut c_void;
    }

    // android/performance_hint.h, API 33. Looked up by name because the app also runs on API 29.
    type GetManager = unsafe extern "C" fn() -> *mut c_void;
    type CreateSession = unsafe extern "C" fn(*mut c_void, *const i32, usize, i64) -> *mut c_void;
    type Report = unsafe extern "C" fn(*mut c_void, i64) -> c_int;
    type Close = unsafe extern "C" fn(*mut c_void);

    pub struct Session {
        session: *mut c_void,
        report: Report,
        close: Close,
    }

    impl Session {
        pub fn report(&self, time: Duration) {
            let nanos = i64::try_from(time.as_nanos()).unwrap_or(i64::MAX).max(1);
            // SAFETY: the session is open until `drop`.
            unsafe { (self.report)(self.session, nanos) };
        }

        pub fn open() -> Option<Self> {
            // SAFETY: the types above are those of the header, and each pointer is checked for null. The
            // library is never closed, so the functions stay valid.
            unsafe {
                let library = dlopen(c"libandroid.so".as_ptr(), RTLD_NOW);
                if library.is_null() {
                    return None;
                }
                let find = |name: &std::ffi::CStr| {
                    let f = dlsym(library, name.as_ptr());
                    (!f.is_null()).then_some(f)
                };
                let manager: GetManager = std::mem::transmute(find(c"APerformanceHint_getManager")?);
                let create: CreateSession = std::mem::transmute(find(c"APerformanceHint_createSession")?);
                let report: Report = std::mem::transmute(find(c"APerformanceHint_reportActualWorkDuration")?);
                let close: Close = std::mem::transmute(find(c"APerformanceHint_closeSession")?);
                let manager = manager();
                if manager.is_null() {
                    return None;
                }
                let session = create(manager, &gettid(), 1, TARGET.as_nanos() as i64);
                (!session.is_null()).then_some(Self { session, report, close })
            }
        }
    }

    impl Drop for Session {
        fn drop(&mut self) {
            // SAFETY: opened in `open`, closed once.
            unsafe { (self.close)(self.session) };
        }
    }
}
