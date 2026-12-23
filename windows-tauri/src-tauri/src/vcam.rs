use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Mutex;

pub const MAX_WIDTH: usize = 1920;
pub const MAX_HEIGHT: usize = 1080;
pub const HEADER_SIZE: usize = 32;
pub const MAP_SIZE: usize = HEADER_SIZE + MAX_WIDTH * MAX_HEIGHT * 4;

#[cfg(windows)]
mod win_impl {
    use super::*;
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use std::ptr;
    use std::sync::atomic::{fence, Ordering};

    use windows_sys::Win32::Foundation::{CloseHandle, HANDLE, INVALID_HANDLE_VALUE};
    use windows_sys::Win32::System::Memory::{
        CreateFileMappingW, MapViewOfFile, UnmapViewOfFile, FILE_MAP_ALL_ACCESS,
        MEMORY_MAPPED_VIEW_ADDRESS, PAGE_READWRITE,
    };
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegOpenKeyExW, RegQueryValueExW, HKEY, HKEY_CLASSES_ROOT, KEY_READ, REG_SZ,
    };
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_HIDE;

    const SLOT1_CLSID_SUBKEY: &str =
        r"CLSID\{7D4B63A1-9E20-4C8B-B110-474710000001}\InprocServer32";

    fn to_wide(s: &str) -> Vec<u16> {
        OsStr::new(s).encode_wide().chain(std::iter::once(0)).collect()
    }

    pub struct SlotMapping {
        handle: HANDLE,
        ptr: *mut u8,
        sequence: u64,
    }

    // Shared memory view is exclusively guarded by VirtualCameraBridge's Mutex.
    unsafe impl Send for SlotMapping {}

    impl SlotMapping {
        fn open(slot: usize) -> Option<Self> {
            let global = to_wide(&format!(r"Global\GendevWebcamFrame_{slot}"));
            let local = to_wide(&format!(r"Local\GendevWebcamFrame_{slot}"));
            unsafe {
                let mut handle = CreateFileMappingW(
                    INVALID_HANDLE_VALUE,
                    ptr::null(),
                    PAGE_READWRITE,
                    0,
                    MAP_SIZE as u32,
                    global.as_ptr(),
                );
                if handle.is_null() {
                    handle = CreateFileMappingW(
                        INVALID_HANDLE_VALUE,
                        ptr::null(),
                        PAGE_READWRITE,
                        0,
                        MAP_SIZE as u32,
                        local.as_ptr(),
                    );
                }
                if handle.is_null() {
                    return None;
                }
                let view = MapViewOfFile(handle, FILE_MAP_ALL_ACCESS, 0, 0, MAP_SIZE);
                if view.Value.is_null() {
                    CloseHandle(handle);
                    return None;
                }
                Some(Self {
                    handle,
                    ptr: view.Value as *mut u8,
                    sequence: 0,
                })
            }
        }

        fn write_frame(&mut self, bgra: &[u8], width: u32, height: u32, stride: u32, ts_us: i64) {
            let byte_len = (stride as usize).saturating_mul(height as usize);
            if byte_len == 0 || byte_len > bgra.len() || byte_len > MAP_SIZE - HEADER_SIZE {
                return;
            }
            self.sequence = self.sequence.wrapping_add(1);
            unsafe {
                // Header layout matching SharedPixelHeader in GendevVirtualCamera.cpp (32 bytes LE)
                ptr::copy_nonoverlapping(ts_us.to_le_bytes().as_ptr(), self.ptr.add(8), 8);
                ptr::copy_nonoverlapping(width.to_le_bytes().as_ptr(), self.ptr.add(16), 4);
                ptr::copy_nonoverlapping(height.to_le_bytes().as_ptr(), self.ptr.add(20), 4);
                ptr::copy_nonoverlapping(stride.to_le_bytes().as_ptr(), self.ptr.add(24), 4);
                ptr::copy_nonoverlapping(1u32.to_le_bytes().as_ptr(), self.ptr.add(28), 4);
                ptr::copy_nonoverlapping(bgra.as_ptr(), self.ptr.add(HEADER_SIZE), byte_len);
                fence(Ordering::Release);
                ptr::copy_nonoverlapping(self.sequence.to_le_bytes().as_ptr(), self.ptr, 8);
            }
        }

        fn mark_standby(&mut self) {
            self.sequence = self.sequence.wrapping_add(1);
            unsafe {
                ptr::copy_nonoverlapping(0u32.to_le_bytes().as_ptr(), self.ptr.add(28), 4);
                fence(Ordering::Release);
                ptr::copy_nonoverlapping(self.sequence.to_le_bytes().as_ptr(), self.ptr, 8);
            }
        }
    }

    impl Drop for SlotMapping {
        fn drop(&mut self) {
            self.mark_standby();
            unsafe {
                UnmapViewOfFile(MEMORY_MAPPED_VIEW_ADDRESS {
                    Value: self.ptr as *mut _,
                });
                CloseHandle(self.handle);
            }
        }
    }

    pub fn push_bgra32_safe(maps: &Mutex<HashMap<usize, SlotMapping>>, slot: usize, bgra: &[u8], width: u32, height: u32, stride: u32, ts_us: i64) {
        if !(1..=8).contains(&slot) || width == 0 || height == 0 {
            return;
        }
        if width as usize > MAX_WIDTH || height as usize > MAX_HEIGHT {
            return;
        }
        if let Ok(mut guard) = maps.lock() {
            if !guard.contains_key(&slot) {
                if let Some(m) = SlotMapping::open(slot) {
                    guard.insert(slot, m);
                } else {
                    return;
                }
            }
            if let Some(m) = guard.get_mut(&slot) {
                m.write_frame(bgra, width, height, stride, ts_us);
            }
        }
    }

    pub fn mark_standby_safe(maps: &Mutex<HashMap<usize, SlotMapping>>, slot: usize) {
        if let Ok(mut guard) = maps.lock() {
            if let Some(m) = guard.get_mut(&slot) {
                m.mark_standby();
            }
        }
    }

    pub fn are_registered() -> bool {
        let subkey = to_wide(SLOT1_CLSID_SUBKEY);
        let mut hkey: HKEY = ptr::null_mut();
        unsafe {
            if RegOpenKeyExW(HKEY_CLASSES_ROOT, subkey.as_ptr(), 0, KEY_READ, &mut hkey) != 0 {
                return false;
            }
            let mut value_type: u32 = 0;
            let mut buf = vec![0u16; 512];
            let mut byte_len: u32 = (buf.len() * 2) as u32;
            let rc = RegQueryValueExW(
                hkey,
                ptr::null(),
                ptr::null_mut(),
                &mut value_type,
                buf.as_mut_ptr() as *mut u8,
                &mut byte_len,
            );
            RegCloseKey(hkey);
            if rc != 0 || value_type != REG_SZ || byte_len < 2 {
                return false;
            }
            let u16_len = (byte_len as usize / 2).saturating_sub(1);
            let path = String::from_utf16_lossy(&buf[..u16_len]);
            !path.trim().is_empty() && PathBuf::from(path.trim()).exists()
        }
    }

    pub fn register_dlls(dll64: Option<PathBuf>, dll32: Option<PathBuf>) -> (bool, String) {
        if dll64.is_none() && dll32.is_none() {
            return (
                false,
                "GendevVirtualCamera64.dll not found. Install using Gendev Webcam Setup (.exe).".into(),
            );
        }
        let mut parts = Vec::new();
        if let Some(p) = &dll64 {
            parts.push(format!("\"%SystemRoot%\\System32\\regsvr32.exe\" /s \"{}\"", p.display()));
        }
        if let Some(p) = &dll32 {
            parts.push(format!("\"%SystemRoot%\\SysWOW64\\regsvr32.exe\" /s \"{}\"", p.display()));
        }
        let tag = if dll32.is_some() { "x64+x86" } else { "x64" };
        let args = format!("/c \"{}\"", parts.join(" && "));
        let verb = to_wide("runas");
        let file = to_wide("cmd.exe");
        let params = to_wide(&args);
        let rc = unsafe {
            ShellExecuteW(
                ptr::null_mut(),
                verb.as_ptr(),
                file.as_ptr(),
                params.as_ptr(),
                ptr::null(),
                SW_HIDE,
            )
        };
        if (rc as isize) > 32 {
            (true, format!("Requested registration for Gendev Webcam 1–4 ({tag}). Restart Zoom/Meet/OBS if open."))
        } else {
            (false, "Registration cancelled or failed to elevate (UAC).".into())
        }
    }
}

pub struct VirtualCameraBridge {
    #[cfg(windows)]
    maps: Mutex<HashMap<usize, win_impl::SlotMapping>>,
    #[cfg(not(windows))]
    _stub: Mutex<HashMap<usize, ()>>,
}

impl VirtualCameraBridge {
    pub fn new() -> Self {
        Self {
            #[cfg(windows)]
            maps: Mutex::new(HashMap::new()),
            #[cfg(not(windows))]
            _stub: Mutex::new(HashMap::new()),
        }
    }

    pub fn push_bgra32(&self, slot: usize, bgra: &[u8], width: u32, height: u32, stride: u32, ts_us: i64) {
        #[cfg(windows)]
        win_impl::push_bgra32_safe(&self.maps, slot, bgra, width, height, stride, ts_us);
        #[cfg(not(windows))]
        let _ = (slot, bgra, width, height, stride, ts_us);
    }

    pub fn mark_standby(&self, slot: usize) {
        #[cfg(windows)]
        win_impl::mark_standby_safe(&self.maps, slot);
        #[cfg(not(windows))]
        let _ = slot;
    }

    pub fn find_dll_64() -> Option<PathBuf> {
        let base = std::env::current_exe().ok()?.parent()?.to_path_buf();
        let candidates = [
            base.join("virtual-camera").join("GendevVirtualCamera64.dll"),
            base.join("virtual-camera").join("GendevVirtualCamera.dll"),
            base.join("GendevVirtualCamera64.dll"),
            base.join("GendevVirtualCamera.dll"),
        ];
        candidates.into_iter().find(|p| p.exists())
    }

    pub fn find_dll_32() -> Option<PathBuf> {
        let base = std::env::current_exe().ok()?.parent()?.to_path_buf();
        let candidates = [
            base.join("virtual-camera").join("GendevVirtualCamera32.dll"),
            base.join("GendevVirtualCamera32.dll"),
        ];
        candidates.into_iter().find(|p| p.exists())
    }

    pub fn are_virtual_cameras_registered() -> bool {
        #[cfg(windows)]
        return win_impl::are_registered();
        #[cfg(not(windows))]
        return false;
    }

    pub fn register_virtual_cameras() -> (bool, String) {
        #[cfg(windows)]
        return win_impl::register_dlls(Self::find_dll_64(), Self::find_dll_32());
        #[cfg(not(windows))]
        return (false, "Virtual camera registration is Windows-only.".into());
    }

    pub fn log_path() -> PathBuf {
        std::env::temp_dir().join("gendev_vcam.log")
    }

    pub fn open_log_file() -> (bool, String) {
        let path = Self::log_path();
        if !path.exists() {
            return (
                false,
                format!("No log yet at {} — select Gendev Webcam 1 in Zoom first.", path.display()),
            );
        }
        #[cfg(windows)]
        {
            match std::process::Command::new("notepad.exe").arg(&path).spawn() {
                Ok(_) => (true, format!("Opened {}", path.display())),
                Err(e) => (false, format!("Cannot open log: {e}")),
            }
        }
        #[cfg(not(windows))]
        (false, format!("Log path: {}", path.display()))
    }
}
