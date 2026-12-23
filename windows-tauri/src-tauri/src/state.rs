use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};
use std::net::{IpAddr, SocketAddr};

use serde::Serialize;
use tokio::sync::{broadcast, mpsc, watch};

use crate::vcam::VirtualCameraBridge;

pub const SLOT_COUNT: usize = 4;
pub const TCP_PORT: u16 = 47471;
pub const HTTP_PORT: u16 = 47472;
pub const UDP_DISCOVERY_PORT: u16 = 47470;
pub const PREVIEW_HTTP_PORT: u16 = 47479;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceSession {
    pub slot: usize,
    pub virtual_camera_name: String,
    pub device_name: String,
    pub host: String,
    pub tcp_port: u16,
    pub http_port: u16,
    pub is_connected: bool,
    pub is_live: bool,
    pub status: String,
    pub resolution: String,
    pub fps: f64,
    pub bitrate_kbps: u32,
    pub rtt_ms: u32,
    pub battery_percent: i32,
    pub is_front_camera: bool,
    pub audio_enabled: bool,
    pub has_frame: bool,
    pub jpeg_quality: i32,
    pub orientation: String,
    pub wake_active: bool,
}

impl DeviceSession {
    pub fn new(slot: usize) -> Self {
        Self {
            slot,
            virtual_camera_name: format!("Gendev Webcam {slot}"),
            device_name: "Waiting...".into(),
            host: String::new(),
            tcp_port: TCP_PORT,
            http_port: HTTP_PORT,
            is_connected: false,
            is_live: false,
            status: "Standby".into(),
            resolution: "1280×720".into(),
            fps: 0.0,
            bitrate_kbps: 0,
            rtt_ms: 0,
            battery_percent: -1,
            is_front_camera: false,
            audio_enabled: false,
            has_frame: false,
            jpeg_quality: 78,
            orientation: "AUTO".into(),
            wake_active: false,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SourceKind {
    None,
    Inbound,
    Outbound,
}

pub struct SlotControl {
    pub source_kind: SourceKind,
    pub conn_id: u64,
    pub cmd_tx: Option<mpsc::UnboundedSender<Vec<u8>>>,
    pub outbound_cancel: Option<watch::Sender<bool>>,
    pub last_frame_ms: u64,
    pub frames_win: u64,
    pub bytes_win: u64,
    pub window_start_ms: u64,
}

impl Default for SlotControl {
    fn default() -> Self {
        Self {
            source_kind: SourceKind::None,
            conn_id: 0,
            cmd_tx: None,
            outbound_cancel: None,
            last_frame_ms: 0,
            frames_win: 0,
            bytes_win: 0,
            window_start_ms: now_ms(),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UiSnapshot {
    pub status_text: String,
    pub local_ips: Vec<String>,
    pub vcam_registered: bool,
    pub vcam_dll_found: bool,
    pub vcam_status: String,
    pub preview_base_url: String,
    pub sessions: Vec<DeviceSession>,
}

pub struct AppState {
    pub sessions: Mutex<[DeviceSession; SLOT_COUNT]>,
    pub controls: Mutex<[SlotControl; SLOT_COUNT]>,
    pub preview_tx: [broadcast::Sender<Vec<u8>>; SLOT_COUNT],
    pub latest_jpeg: Mutex<[Option<Vec<u8>>; SLOT_COUNT]>,
    pub status_text: Mutex<String>,
    pub vcam: Arc<VirtualCameraBridge>,
    pub next_conn_id: std::sync::atomic::AtomicU64,
}

impl AppState {
    pub fn new() -> Arc<Self> {
        let ips = local_ipv4_addresses().join(" / ");
        let (tx1, _) = broadcast::channel(4);
        let (tx2, _) = broadcast::channel(4);
        let (tx3, _) = broadcast::channel(4);
        let (tx4, _) = broadcast::channel(4);

        Arc::new(Self {
            sessions: Mutex::new([
                DeviceSession::new(1),
                DeviceSession::new(2),
                DeviceSession::new(3),
                DeviceSession::new(4),
            ]),
            controls: Mutex::new([
                SlotControl::default(),
                SlotControl::default(),
                SlotControl::default(),
                SlotControl::default(),
            ]),
            preview_tx: [tx1, tx2, tx3, tx4],
            latest_jpeg: Mutex::new([None, None, None, None]),
            status_text: Mutex::new(format!(
                "PC Ready — Open APK on Wi-Fi for instant auto-connect ({ips}:{TCP_PORT})"
            )),
            vcam: Arc::new(VirtualCameraBridge::new()),
            next_conn_id: std::sync::atomic::AtomicU64::new(1),
        })
    }

    pub fn set_status(&self, msg: impl Into<String>) {
        if let Ok(mut s) = self.status_text.lock() {
            *s = msg.into();
        }
    }

    pub fn active_inbound_count(&self) -> usize {
        self.controls
            .lock()
            .map(|c| c.iter().filter(|x| x.source_kind == SourceKind::Inbound).count())
            .unwrap_or(0)
    }

    pub fn has_inbound_slot(&self, slot: usize) -> bool {
        if !(1..=SLOT_COUNT).contains(&slot) {
            return false;
        }
        self.controls
            .lock()
            .map(|c| c[slot - 1].source_kind == SourceKind::Inbound)
            .unwrap_or(false)
    }

    pub fn is_slot_connected_to(&self, slot: usize, host: &str) -> bool {
        if !(1..=SLOT_COUNT).contains(&slot) {
            return false;
        }
        if self.has_inbound_slot(slot) {
            return true;
        }
        self.sessions
            .lock()
            .map(|s| s[slot - 1].is_connected && s[slot - 1].host == host)
            .unwrap_or(false)
    }

    pub fn send_command(&self, slot: usize, json_line: &str) {
        if !(1..=SLOT_COUNT).contains(&slot) {
            return;
        }
        if let Ok(c) = self.controls.lock() {
            if let Some(tx) = &c[slot - 1].cmd_tx {
                let mut bytes = json_line.as_bytes().to_vec();
                if !bytes.ends_with(b"\n") {
                    bytes.push(b'\n');
                }
                let _ = tx.send(bytes);
            }
        }
    }

    pub fn snapshot(&self) -> UiSnapshot {
        let sessions = self
            .sessions
            .lock()
            .map(|s| s.to_vec())
            .unwrap_or_default();
        let status_text = self
            .status_text
            .lock()
            .map(|s| s.clone())
            .unwrap_or_default();
        let vcam_registered = VirtualCameraBridge::are_virtual_cameras_registered();
        let vcam_dll_found = VirtualCameraBridge::find_dll_64().is_some();
        let vcam_status = if vcam_registered {
            "Gendev Webcam 1–4 registered (ready for Zoom / Meet / OBS)".to_string()
        } else if vcam_dll_found {
            "DLL bundled — click Register Cams once".to_string()
        } else {
            "DLL not found — install using GendevWebcam Setup (.exe)".to_string()
        };

        UiSnapshot {
            status_text,
            local_ips: local_ipv4_addresses(),
            vcam_registered,
            vcam_dll_found,
            vcam_status,
            preview_base_url: format!("http://127.0.0.1:{PREVIEW_HTTP_PORT}"),
            sessions,
        }
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn now_us() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros() as i64)
        .unwrap_or(0)
}

pub fn local_ipv4_addresses() -> Vec<String> {
    let mut ips = Vec::new();
    if let Ok(ifaces) = if_addrs::get_if_addrs() {
        for iface in ifaces {
            if iface.is_loopback() {
                continue;
            }
            if let IpAddr::V4(v4) = iface.ip() {
                let s = v4.to_string();
                if !s.starts_with("169.254.") {
                    ips.push(s);
                }
            }
        }
    }
    if ips.is_empty() {
        ips.push("127.0.0.1".into());
    }
    ips
}

pub fn broadcast_targets() -> Vec<SocketAddr> {
    let mut targets = vec![SocketAddr::from(([255, 255, 255, 255], UDP_DISCOVERY_PORT))];
    if let Ok(ifaces) = if_addrs::get_if_addrs() {
        for iface in ifaces {
            if iface.is_loopback() {
                continue;
            }
            if let if_addrs::IfAddr::V4(v4) = iface.addr {
                if let Some(bcast) = v4.broadcast {
                    let addr = SocketAddr::from((bcast, UDP_DISCOVERY_PORT));
                    if !targets.contains(&addr) {
                        targets.push(addr);
                    }
                }
            }
        }
    }
    targets
}
