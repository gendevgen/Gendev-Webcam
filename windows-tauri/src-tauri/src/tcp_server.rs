use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Duration;

use image::imageops::FilterType;
use image::ImageFormat;
use serde_json::Value;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, watch};

use crate::state::{now_ms, now_us, AppState, SourceKind, SLOT_COUNT, TCP_PORT};

const MAX_PACKET_BYTES: usize = 8 * 1024 * 1024;

/// Inbound TCP server listening on 0.0.0.0:47471 (iVCam-style Phone -> PC push).
pub async fn run_inbound_tcp_server(state: Arc<AppState>) {
    let listener = match TcpListener::bind(("0.0.0.0", TCP_PORT)).await {
        Ok(l) => l,
        Err(e) => {
            state.set_status(format!("TCP server port {TCP_PORT} busy: {e}"));
            return;
        }
    };

    loop {
        match listener.accept().await {
            Ok((stream, addr)) => {
                let _ = stream.set_nodelay(true);
                let st = Arc::clone(&state);
                let ip = addr.ip().to_string();
                tokio::spawn(async move {
                    handle_inbound_client(st, stream, ip).await;
                });
            }
            Err(_) => tokio::time::sleep(Duration::from_millis(120)).await,
        }
    }
}

async fn handle_inbound_client(state: Arc<AppState>, stream: TcpStream, remote_ip: String) {
    let (mut reader, mut writer) = stream.into_split();
    let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel::<Vec<u8>>();
    let writer_task = tokio::spawn(async move {
        while let Some(bytes) = cmd_rx.recv().await {
            if writer.write_all(&bytes).await.is_err() {
                break;
            }
            let _ = writer.flush().await;
        }
    });

    let mut assigned_slot: usize = 0;
    let conn_id = state.next_conn_id.fetch_add(1, Ordering::Relaxed);
    let mut header = [0u8; 13];

    loop {
        if reader.read_exact(&mut header).await.is_err() {
            break;
        }
        let pkt_type = header[0];
        let len = u32::from_be_bytes([header[9], header[10], header[11], header[12]]) as usize;
        if len == 0 || len > MAX_PACKET_BYTES {
            continue;
        }
        let mut payload = vec![0u8; len];
        if reader.read_exact(&mut payload).await.is_err() {
            break;
        }

        if pkt_type == 0x05 {
            if let Ok(root) = serde_json::from_slice::<Value>(&payload) {
                if assigned_slot == 0 {
                    let req = root
                        .get("slot")
                        .and_then(Value::as_u64)
                        .unwrap_or(1)
                        .clamp(1, SLOT_COUNT as u64) as usize;
                    assigned_slot = claim_slot_inbound(&state, req, conn_id, &remote_ip, cmd_tx.clone());
                }
                apply_telemetry_json(&state, assigned_slot, &root);
            }
        } else if pkt_type == 0x06 {
            if assigned_slot == 0 {
                let free = pick_free_slot(&state);
                assigned_slot = claim_slot_inbound(&state, free, conn_id, &remote_ip, cmd_tx.clone());
            }
            publish_jpeg_frame(&state, assigned_slot, payload, 13 + len);
        } else if pkt_type == 0x02 || pkt_type == 0x03 {
            if assigned_slot > 0 {
                add_bytes_only(&state, assigned_slot, 13 + len);
            }
        }
    }

    writer_task.abort();
    if assigned_slot > 0 {
        release_slot_if_owner(&state, assigned_slot, conn_id);
    }
}

fn pick_free_slot(state: &AppState) -> usize {
    if let Ok(c) = state.controls.lock() {
        for i in 0..SLOT_COUNT {
            if c[i].source_kind != SourceKind::Inbound {
                return i + 1;
            }
        }
    }
    1
}

fn claim_slot_inbound(
    state: &AppState,
    slot: usize,
    conn_id: u64,
    remote_ip: &str,
    cmd_tx: mpsc::UnboundedSender<Vec<u8>>,
) -> usize {
    if let Ok(mut ctrls) = state.controls.lock() {
        let ctrl = &mut ctrls[slot - 1];
        if let Some(cancel) = ctrl.outbound_cancel.take() {
            let _ = cancel.send(true);
        }
        ctrl.source_kind = SourceKind::Inbound;
        ctrl.conn_id = conn_id;
        ctrl.cmd_tx = Some(cmd_tx);
    }
    if let Ok(mut sess) = state.sessions.lock() {
        let s = &mut sess[slot - 1];
        s.host = remote_ip.to_string();
        s.tcp_port = TCP_PORT;
        s.is_connected = true;
        s.is_live = true;
        s.status = format!("Live → Gendev Webcam {slot}");
    }
    state.set_status(format!("Phone connected from {remote_ip} → Gendev Webcam {slot}"));
    slot
}

fn release_slot_if_owner(state: &AppState, slot: usize, conn_id: u64) {
    let mut released = false;
    if let Ok(mut ctrls) = state.controls.lock() {
        let ctrl = &mut ctrls[slot - 1];
        if ctrl.conn_id == conn_id {
            ctrl.source_kind = SourceKind::None;
            ctrl.cmd_tx = None;
            released = true;
        }
    }
    if released {
        state.vcam.mark_standby(slot);
        if let Ok(mut sess) = state.sessions.lock() {
            let s = &mut sess[slot - 1];
            s.is_connected = false;
            s.is_live = false;
            s.fps = 0.0;
            s.bitrate_kbps = 0;
            s.status = "Disconnected".into();
        }
    }
}

pub fn disconnect_slot(state: &AppState, slot: usize) {
    if !(1..=SLOT_COUNT).contains(&slot) {
        return;
    }
    if let Ok(mut ctrls) = state.controls.lock() {
        let ctrl = &mut ctrls[slot - 1];
        if let Some(cancel) = ctrl.outbound_cancel.take() {
            let _ = cancel.send(true);
        }
        ctrl.cmd_tx = None;
        ctrl.source_kind = SourceKind::None;
        ctrl.conn_id = 0;
    }
    state.vcam.mark_standby(slot);
    if let Ok(mut sess) = state.sessions.lock() {
        let s = &mut sess[slot - 1];
        s.is_connected = false;
        s.is_live = false;
        s.fps = 0.0;
        s.bitrate_kbps = 0;
        s.status = "Disconnected".into();
    }
}

/// Starts outbound fallback (TCP 47471 + HTTP 47472/video) when a phone hasn't pushed inbound yet.
pub fn start_outbound_receiver(
    state: Arc<AppState>,
    slot: usize,
    host: String,
    tcp_port: u16,
    http_port: u16,
) {
    if !(1..=SLOT_COUNT).contains(&slot) || host.trim().is_empty() {
        return;
    }
    let conn_id = state.next_conn_id.fetch_add(1, Ordering::Relaxed);
    let (cancel_tx, cancel_rx) = watch::channel(false);

    if let Ok(mut ctrls) = state.controls.lock() {
        let ctrl = &mut ctrls[slot - 1];
        if ctrl.source_kind == SourceKind::Inbound {
            return;
        }
        if let Some(old) = ctrl.outbound_cancel.take() {
            let _ = old.send(true);
        }
        ctrl.source_kind = SourceKind::Outbound;
        ctrl.conn_id = conn_id;
        ctrl.outbound_cancel = Some(cancel_tx);
    }

    if let Ok(mut sess) = state.sessions.lock() {
        let s = &mut sess[slot - 1];
        s.host = host.clone();
        s.tcp_port = tcp_port;
        s.http_port = http_port;
        s.status = "Connecting...".into();
    }

    // TCP control/JPEG loop
    let st_tcp = Arc::clone(&state);
    let h_tcp = host.clone();
    let mut rx_tcp = cancel_rx.clone();
    tokio::spawn(async move {
        let mut header = [0u8; 13];
        loop {
            if *rx_tcp.borrow() {
                break;
            }
            let t0 = now_ms();
            let connect = tokio::time::timeout(
                Duration::from_millis(1200),
                TcpStream::connect((h_tcp.as_str(), tcp_port)),
            )
            .await;

            let Ok(Ok(stream)) = connect else {
                if !has_recent_frame(&st_tcp, slot) {
                    if let Ok(mut sess) = st_tcp.sessions.lock() {
                        sess[slot - 1].status = format!("Connecting ({h_tcp}:{tcp_port})…");
                    }
                }
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_millis(600)) => continue,
                    _ = rx_tcp.changed() => break,
                }
            };

            let _ = stream.set_nodelay(true);
            let rtt = now_ms().saturating_sub(t0).max(1) as u32;
            let (mut reader, mut writer) = stream.into_split();
            let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel::<Vec<u8>>();
            if let Ok(mut ctrls) = st_tcp.controls.lock() {
                if ctrls[slot - 1].conn_id == conn_id {
                    ctrls[slot - 1].cmd_tx = Some(cmd_tx);
                }
            }
            if let Ok(mut sess) = st_tcp.sessions.lock() {
                let s = &mut sess[slot - 1];
                s.is_connected = true;
                s.is_live = true;
                s.rtt_ms = rtt;
                s.status = format!("Live → Gendev Webcam {slot}");
            }

            let writer_task = tokio::spawn(async move {
                while let Some(bytes) = cmd_rx.recv().await {
                    if writer.write_all(&bytes).await.is_err() {
                        break;
                    }
                    let _ = writer.flush().await;
                }
            });

            loop {
                tokio::select! {
                    _ = rx_tcp.changed() => break,
                    res = reader.read_exact(&mut header) => {
                        if res.is_err() { break; }
                        let pkt_type = header[0];
                        let len = u32::from_be_bytes([header[9], header[10], header[11], header[12]]) as usize;
                        if len == 0 || len > MAX_PACKET_BYTES { continue; }
                        let mut payload = vec![0u8; len];
                        if reader.read_exact(&mut payload).await.is_err() { break; }
                        if pkt_type == 0x05 {
                            if let Ok(root) = serde_json::from_slice::<Value>(&payload) {
                                apply_telemetry_json(&st_tcp, slot, &root);
                            }
                        } else if pkt_type == 0x06 {
                            publish_jpeg_frame(&st_tcp, slot, payload, 13 + len);
                        } else if pkt_type == 0x02 || pkt_type == 0x03 {
                            add_bytes_only(&st_tcp, slot, 13 + len);
                        }
                    }
                }
            }
            writer_task.abort();
            if *rx_tcp.borrow() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
    });

    // HTTP MJPEG fallback loop (instant video even when inbound TCP 47471 is warming up)
    let st_http = Arc::clone(&state);
    let mut rx_http = cancel_rx;
    tokio::spawn(async move {
        let mut chunk = vec![0u8; 32 * 1024];
        loop {
            if *rx_http.borrow() {
                break;
            }
            let connect = tokio::time::timeout(
                Duration::from_millis(1800),
                TcpStream::connect((host.as_str(), http_port)),
            )
            .await;

            let Ok(Ok(mut stream)) = connect else {
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_millis(600)) => continue,
                    _ = rx_http.changed() => break,
                }
            };

            let req = format!("GET /video HTTP/1.1\r\nHost: {host}:{http_port}\r\nConnection: close\r\n\r\n");
            if stream.write_all(req.as_bytes()).await.is_err() {
                continue;
            }

            let mut buf: Vec<u8> = Vec::with_capacity(128 * 1024);
            loop {
                tokio::select! {
                    _ = rx_http.changed() => break,
                    res = stream.read(&mut chunk) => {
                        let Ok(n) = res else { break; };
                        if n == 0 { break; }
                        buf.extend_from_slice(&chunk[..n]);

                        loop {
                            let Some(soi) = find_marker(&buf, 0xFF, 0xD8, 0) else {
                                if buf.len() > 2 {
                                    let drain = buf.len() - 2;
                                    buf.drain(0..drain);
                                }
                                break;
                            };
                            let Some(eoi) = find_marker(&buf, 0xFF, 0xD9, soi + 2) else {
                                break;
                            };
                            let jpeg = buf[soi..eoi + 2].to_vec();
                            buf.drain(0..eoi + 2);
                            let jlen = jpeg.len();
                            publish_jpeg_frame(&st_http, slot, jpeg, jlen);
                        }
                    }
                }
            }
            if !has_recent_frame(&st_http, slot) {
                st_http.vcam.mark_standby(slot);
            }
            if *rx_http.borrow() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(600)).await;
        }
    });
}

fn find_marker(buf: &[u8], b0: u8, b1: u8, start: usize) -> Option<usize> {
    if buf.len() < start + 2 {
        return None;
    }
    buf[start..].windows(2).position(|w| w[0] == b0 && w[1] == b1).map(|i| i + start)
}

fn has_recent_frame(state: &AppState, slot: usize) -> bool {
    state
        .controls
        .lock()
        .map(|c| {
            let last = c[slot - 1].last_frame_ms;
            last > 0 && now_ms().saturating_sub(last) < 2000
        })
        .unwrap_or(false)
}

fn add_bytes_only(state: &AppState, slot: usize, byte_len: usize) {
    if let Ok(mut ctrls) = state.controls.lock() {
        ctrls[slot - 1].bytes_win += byte_len as u64;
    }
}

fn apply_telemetry_json(state: &AppState, slot: usize, root: &Value) {
    if root.get("type").and_then(Value::as_str) == Some("pong") {
        if let Some(ts) = root.get("ts").and_then(Value::as_u64) {
            if ts > 0 {
                let rtt = now_ms().saturating_sub(ts).clamp(1, 5000) as u32;
                if let Ok(mut sess) = state.sessions.lock() {
                    sess[slot - 1].rtt_ms = rtt;
                }
            }
        }
        return;
    }
    if let Ok(mut sess) = state.sessions.lock() {
        let s = &mut sess[slot - 1];
        if let Some(dn) = root.get("deviceName").and_then(Value::as_str) {
            s.device_name = dn.to_string();
        }
        if let (Some(w), Some(h)) = (
            root.get("width").and_then(Value::as_i64),
            root.get("height").and_then(Value::as_i64),
        ) {
            s.resolution = format!("{w}×{h}");
        }
        if let Some(bat) = root.get("batteryPercent").and_then(Value::as_i64) {
            s.battery_percent = bat as i32;
        }
        if let Some(fc) = root.get("isFrontCamera").and_then(Value::as_bool) {
            s.is_front_camera = fc;
        }
        if let Some(ae) = root.get("audioEnabled").and_then(Value::as_bool) {
            s.audio_enabled = ae;
        }
        if let Some(q) = root.get("jpegQuality").and_then(Value::as_i64) {
            s.jpeg_quality = q as i32;
        }
        if let Some(ori) = root.get("orientation").and_then(Value::as_str) {
            s.orientation = ori.to_string();
        }
        if let Some(wk) = root.get("wakeActive").and_then(Value::as_bool) {
            s.wake_active = wk;
        }
    }
}

fn publish_jpeg_frame(state: &Arc<AppState>, slot: usize, jpeg: Vec<u8>, wire_bytes: usize) {
    // 1. Push raw JPEG immediately to the zero-IPC local MJPEG preview server
    if let Ok(mut latest) = state.latest_jpeg.lock() {
        latest[slot - 1] = Some(jpeg.clone());
    }
    let _ = state.preview_tx[slot - 1].send(jpeg.clone());

    // 2. Update FPS & bitrate counters
    let now = now_ms();
    let mut metrics_update = None;
    if let Ok(mut ctrls) = state.controls.lock() {
        let c = &mut ctrls[slot - 1];
        c.last_frame_ms = now;
        c.frames_win += 1;
        c.bytes_win += wire_bytes as u64;
        let elapsed = now.saturating_sub(c.window_start_ms);
        if elapsed >= 800 {
            let fps = (c.frames_win as f64) * 1000.0 / (elapsed.max(1) as f64);
            let kbps = ((c.bytes_win * 8) / elapsed.max(1)) as u32;
            c.frames_win = 0;
            c.bytes_win = 0;
            c.window_start_ms = now;
            metrics_update = Some((fps, kbps));
        }
    }

    if let Ok(mut sess) = state.sessions.lock() {
        let s = &mut sess[slot - 1];
        s.is_connected = true;
        s.is_live = true;
        s.has_frame = true;
        s.status = format!("Live → Gendev Webcam {slot}");
        if let Some((fps, kbps)) = metrics_update {
            s.fps = fps;
            s.bitrate_kbps = kbps;
        }
    }

    // 3. Decode JPEG -> BGRA32 off the async I/O thread (smart resize for 2K/4K -> 1080p VCam)
    let vcam = Arc::clone(&state.vcam);
    tokio::task::spawn_blocking(move || {
        let Ok(decoded) = image::load_from_memory_with_format(&jpeg, ImageFormat::Jpeg) else {
            return;
        };
        let img = if decoded.width() > 1920 || decoded.height() > 1080 {
            decoded.resize(1920, 1080, FilterType::Triangle)
        } else {
            decoded
        };
        let rgba = img.to_rgba8();
        let w = rgba.width().min(1920);
        let h = rgba.height().min(1080);
        let src_w = rgba.width();
        let raw = rgba.as_raw();
        let mut bgra = vec![0u8; (w * h * 4) as usize];
        for y in 0..h {
            let src_row = (y * src_w * 4) as usize;
            let dst_row = (y * w * 4) as usize;
            for x in 0..w as usize {
                let si = src_row + x * 4;
                let di = dst_row + x * 4;
                bgra[di] = raw[si + 2];     // B
                bgra[di + 1] = raw[si + 1]; // G
                bgra[di + 2] = raw[si];     // R
                bgra[di + 3] = 255;         // A
            }
        }
        vcam.push_bgra32(slot, &bgra, w, h, w * 4, now_us());
    });
}
