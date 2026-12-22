//! Asks Android to treat the worker like a thread that draws. Without this, short bursts of work look like
//! little load and tend to run on a slow core at a low clock.

#[cfg(target_os = "android")]
pub use android::Boost;

#[cfg(not(target_os = "android"))]
pub struct Boost;

#[cfg(not(target_os = "android"))]
impl Boost {
    pub fn new() -> Self {
        Self
    }
    pub fn worked(&self, _: std::time::Duration) {}
}

#[cfg(target_os = "android")]
mod android {
    use std::ffi::{c_char, c_int, c_void};
    use std::time::Duration;

    /// `Process.THREAD_PRIORITY_DISPLAY`.
    const NICE: c_int = -4;
    /// How long a burst of work should take: more than one that is reported makes the system speed up.
    const TARGET: Duration = Duration::from_millis(20);

    const PRIO_PROCESS: c_int = 0;
    const RTLD_NOW: c_int = 2;

    extern "C" {
        fn setpriority(which: c_int, who: u32, priority: c_int) -> c_int;
        fn gettid() -> i32;
        fn dlopen(name: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(library: *mut c_void, name: *const c_char) -> *mut c_void;
    }

    // android/performance_hint.h, API 33. Looked up by name because the app also runs on API 29.
    type GetManager = unsafe extern "C" fn() -> *mut c_void;
    type CreateSession = unsafe extern "C" fn(*mut c_void, *const i32, usize, i64) -> *mut c_void;
    type Report = unsafe extern "C" fn(*mut c_void, i64) -> c_int;
    type Close = unsafe extern "C" fn(*mut c_void);

    struct Session {
        session: *mut c_void,
        report: Report,
        close: Close,
    }

    /// For the thread that creates it.
    pub struct Boost(Option<Session>);

    impl Boost {
        pub fn new() -> Self {
            // SAFETY: plain system calls. On Linux, `who` 0 is the calling thread. If it is refused, the
            // thread is only slower.
            unsafe { setpriority(PRIO_PROCESS, 0, NICE) };
            Self(Session::open())
        }

        pub fn worked(&self, time: Duration) {
            if let Some(s) = &self.0 {
                let nanos = i64::try_from(time.as_nanos()).unwrap_or(i64::MAX).max(1);
                // SAFETY: the session is open until `drop`.
                unsafe { (s.report)(s.session, nanos) };
            }
        }
    }

    impl Session {
        fn open() -> Option<Self> {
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
