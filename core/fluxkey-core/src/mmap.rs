//! Zero-dependency read-only POSIX `mmap` backing for GGUF models and Android AssetFileDescriptors.
//! Supports both 4 KB and 16 KB page-size kernels (Android 15/16) via dynamic `sysconf(_SC_PAGESIZE)`
//! page alignment, validates `fstat` EOF & `isize::MAX` bounds before mapping (zero `SIGBUS` risk),
//! and falls back automatically to owned `Vec<u8>` on non-64-bit / non-Unix targets.

use std::fs::File;
use std::ops::Deref;
use std::path::Path;

/// Read-only byte buffer backed either by an OS `mmap` (`MAP_PRIVATE`, 0 heap RSS!) or owned `Vec<u8>`.
pub enum MappedBytes {
    Owned(Vec<u8>),
    #[cfg(all(unix, target_pointer_width = "64"))]
    Mmap {
        base_ptr: *mut u8,
        map_len: usize,
        offset_in_map: usize,
        len: usize,
    },
}

// SAFETY: `Mmap` regions are immutable `PROT_READ | MAP_PRIVATE` mappings owned exclusively by `Self`.
unsafe impl Send for MappedBytes {}
unsafe impl Sync for MappedBytes {}

impl Deref for MappedBytes {
    type Target = [u8];

    #[inline]
    fn deref(&self) -> &[u8] {
        match self {
            Self::Owned(v) => v.as_slice(),
            #[cfg(all(unix, target_pointer_width = "64"))]
            Self::Mmap {
                base_ptr,
                offset_in_map,
                len,
                ..
            } => {
                if *len == 0 {
                    &[]
                } else {
                    // SAFETY: `base_ptr..base_ptr + map_len` is valid for the lifetime of `Self`,
                    // `map_len <= isize::MAX`, and `offset_in_map + len <= map_len` (<= `file_len`).
                    unsafe { std::slice::from_raw_parts(base_ptr.add(*offset_in_map), *len) }
                }
            }
        }
    }
}

impl Drop for MappedBytes {
    fn drop(&mut self) {
        #[cfg(all(unix, target_pointer_width = "64"))]
        if let Self::Mmap {
            base_ptr, map_len, ..
        } = *self
        {
            if map_len > 0 && !base_ptr.is_null() {
                unsafe {
                    let _ = unix_sys::munmap(base_ptr as *mut std::ffi::c_void, map_len);
                }
            }
        }
    }
}

impl std::fmt::Debug for MappedBytes {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Owned(v) => f.debug_tuple("Owned").field(&v.len()).finish(),
            #[cfg(all(unix, target_pointer_width = "64"))]
            Self::Mmap { len, .. } => f.debug_tuple("Mmap").field(len).finish(),
        }
    }
}

impl MappedBytes {
    /// Zero-copy read-only `mmap` of a file on 64-bit Unix (Android / macOS / Linux), falling back to `fs::read`.
    pub fn map_file<P: AsRef<Path>>(path: P) -> Result<Self, String> {
        #[cfg(all(unix, target_pointer_width = "64"))]
        {
            use std::os::unix::io::AsRawFd;
            let file = File::open(path.as_ref()).map_err(|e| format!("failed to open file: {e}"))?;
            let meta = file
                .metadata()
                .map_err(|e| format!("failed to stat file: {e}"))?;
            let len = usize::try_from(meta.len()).map_err(|_| "file too large to map".to_string())?;
            if len == 0 {
                return Ok(Self::Owned(Vec::new()));
            }
            if let Ok(mapped) = Self::map_fd_range(file.as_raw_fd(), 0, len) {
                return Ok(mapped);
            }
        }
        let data = std::fs::read(path).map_err(|e| format!("failed to read file: {e}"))?;
        Ok(Self::Owned(data))
    }

    /// Zero-copy page-aligned `mmap` of a byte range `[offset .. offset + len)` from an open 64-bit Unix FD
    /// (such as Android `AssetFileDescriptor.parcelFileDescriptor.fd`).
    /// Validates `fstat` file length and `isize::MAX` slice bounds without closing or seeking `fd`.
    #[cfg(all(unix, target_pointer_width = "64"))]
    pub fn map_fd_range(fd: i32, offset: u64, len: usize) -> Result<Self, String> {
        use std::os::unix::io::FromRawFd;

        if fd < 0 {
            return Err("invalid file descriptor".into());
        }
        if len == 0 {
            return Ok(Self::Owned(Vec::new()));
        }
        if len > isize::MAX as usize {
            return Err("mmap length exceeds isize::MAX".into());
        }

        // Verify `[offset .. offset + len)` fits strictly inside the underlying file (`fstat`,
        // zero seek-offset mutation, `ManuallyDrop` ensures we never close the caller's FD!).
        let file_len = {
            let borrowed = std::mem::ManuallyDrop::new(unsafe { File::from_raw_fd(fd) });
            borrowed
                .metadata()
                .map_err(|e| format!("failed to stat fd: {e}"))?
                .len()
        };
        let end = offset
            .checked_add(len as u64)
            .ok_or_else(|| "mmap range overflow".to_string())?;
        if end > file_len {
            return Err("mmap range exceeds file length".into());
        }

        let page_size = unix_sys::page_size() as u64;
        let aligned_off = offset & !(page_size - 1);
        let delta = (offset - aligned_off) as usize;
        let map_len = len
            .checked_add(delta)
            .ok_or_else(|| "mmap length overflow".to_string())?;
        if map_len > isize::MAX as usize {
            return Err("mmap aligned length exceeds isize::MAX".into());
        }
        let off_i64 =
            i64::try_from(aligned_off).map_err(|_| "mmap offset overflow".to_string())?;

        // SAFETY: Valid `fd`, verified `[offset .. end) <= file_len`, `PROT_READ | MAP_PRIVATE`,
        // page-aligned `off_i64`, `0 < map_len <= isize::MAX`.
        let ptr = unsafe {
            unix_sys::mmap(
                std::ptr::null_mut(),
                map_len,
                unix_sys::PROT_READ,
                unix_sys::MAP_PRIVATE,
                fd,
                off_i64,
            )
        };
        if ptr == unix_sys::MAP_FAILED || ptr.is_null() {
            return Err("mmap failed".into());
        }
        Ok(Self::Mmap {
            base_ptr: ptr as *mut u8,
            map_len,
            offset_in_map: delta,
            len,
        })
    }

    #[cfg(not(all(unix, target_pointer_width = "64")))]
    pub fn map_fd_range(_fd: i32, _offset: u64, _len: usize) -> Result<Self, String> {
        Err("mmap unsupported on this platform".into())
    }
}

#[cfg(all(unix, target_pointer_width = "64"))]
mod unix_sys {
    use std::ffi::c_void;

    pub const PROT_READ: i32 = 1;
    pub const MAP_PRIVATE: i32 = 2;
    pub const MAP_FAILED: *mut c_void = !0usize as *mut c_void;

    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const SC_PAGESIZE: i32 = 29;
    #[cfg(target_os = "android")]
    const SC_PAGESIZE: i32 = 39; // Bionic <bits/sysconf.h>: #define _SC_PAGESIZE 0x0027
    #[cfg(not(any(target_os = "macos", target_os = "ios", target_os = "android")))]
    const SC_PAGESIZE: i32 = 30; // glibc Linux <bits/confname.h>

    extern "C" {
        pub fn mmap(
            addr: *mut c_void,
            length: usize,
            prot: i32,
            flags: i32,
            fd: i32,
            offset: i64,
        ) -> *mut c_void;
        pub fn munmap(addr: *mut c_void, length: usize) -> i32;
        fn sysconf(name: i32) -> isize;
    }

    pub fn page_size() -> usize {
        // SAFETY: `sysconf(_SC_PAGESIZE)` is thread-safe and side-effect-free.
        let p = unsafe { sysconf(SC_PAGESIZE) };
        if p >= 4096 && (p as usize).is_power_of_two() {
            p as usize
        } else {
            4096
        }
    }
}
