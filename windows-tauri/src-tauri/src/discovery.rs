use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use serde_json::{json, Value};
use tokio::net::UdpSocket;

use crate::state::{
    broadcast_targets, AppState, HTTP_PORT, SLOT_COUNT, TCP_PORT, UDP_DISCOVERY_PORT,
};
use crate::tcp_server::start_outbound_receiver;

/// Fast iVCam-speed UDP 47470 LAN discovery:
/// - Broadcasts PC presence to ALL subnet broadcast addresses every 500ms while waiting
/// - Immediately replies via unicast UDP whenever a phone beacon arrives (< 50ms pairing)
/// - Starts outbound fallback receiver only if that slot does not already have an inbound socket
pub async fn run_discovery_service(state: Arc<AppState>) {
    let socket = match UdpSocket::bind(("0.0.0.0", UDP_DISCOVERY_PORT)).await {
        Ok(s) => {
            let _ = s.set_broadcast(true);
            Arc::new(s)
        }
        Err(e) => {
            state.set_status(format!("UDP discovery port {UDP_DISCOVERY_PORT} busy: {e}"));
            return;
        }
    };

    let pc_name = format!(
        "{}-PC",
        std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Gendev".into())
    );

    // Beacon task
    let beacon_sock = Arc::clone(&socket);
    let beacon_state = Arc::clone(&state);
    let beacon_name = pc_name.clone();
    tokio::spawn(async move {
        loop {
            let active = beacon_state.active_inbound_count();
            let payload = json!({
                "app": "gendev-webcam",
                "role": "pc",
                "name": beacon_name,
                "tcpPort": TCP_PORT,
                "httpPort": HTTP_PORT,
                "activeSlots": active,
                "maxSlots": 8,
                "requiresPassword": false
            })
            .to_string();
            let bytes = payload.as_bytes();
            for ep in broadcast_targets() {
                let _ = beacon_sock.send_to(bytes, ep).await;
            }
            let wait_ms = if active == 0 { 500 } else { 2000 };
            tokio::time::sleep(Duration::from_millis(wait_ms)).await;
        }
    });

    // Listener task
    let mut buf = [0u8; 2048];
    loop {
        let Ok((len, remote)) = socket.recv_from(&mut buf).await else {
            tokio::time::sleep(Duration::from_millis(120)).await;
            continue;
        };
        let Ok(root) = serde_json::from_slice::<Value>(&buf[..len]) else {
            continue;
        };
        if root.get("app").and_then(Value::as_str) != Some("gendev-webcam")
            || root.get("role").and_then(Value::as_str) != Some("phone")
        {
            continue;
        }

        let name = root
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or("Android Phone")
            .to_string();
        let slot = root
            .get("slot")
            .and_then(Value::as_u64)
            .unwrap_or(1)
            .clamp(1, SLOT_COUNT as u64) as usize;
        let tcp_port = root
            .get("tcpPort")
            .and_then(Value::as_u64)
            .unwrap_or(TCP_PORT as u64) as u16;
        let http_port = root
            .get("httpPort")
            .and_then(Value::as_u64)
            .unwrap_or(HTTP_PORT as u64) as u16;
        let host = remote.ip().to_string();

        // Instant unicast reply so Android auto-connects in < 50ms
        let reply = json!({
            "app": "gendev-webcam",
            "role": "pc",
            "name": pc_name,
            "tcpPort": TCP_PORT,
            "httpPort": HTTP_PORT,
            "activeSlots": state.active_inbound_count(),
            "maxSlots": 8,
            "requiresPassword": false
        })
        .to_string();
        let reply_ep = SocketAddr::new(remote.ip(), UDP_DISCOVERY_PORT);
        let _ = socket.send_to(reply.as_bytes(), reply_ep).await;

        if state.is_slot_connected_to(slot, &host) {
            continue;
        }

        let host_changed = state
            .sessions
            .lock()
            .map(|mut s| {
                let sess = &mut s[slot - 1];
                let changed = sess.host != host || sess.tcp_port != tcp_port;
                sess.device_name = name.clone();
                sess.host = host.clone();
                sess.tcp_port = tcp_port;
                sess.http_port = http_port;
                changed
            })
            .unwrap_or(false);

        if host_changed || !state.sessions.lock().map(|s| s[slot - 1].is_connected).unwrap_or(false) {
            state.set_status(format!(
                "Discovered {name} → Gendev Webcam {slot} ({host}:{tcp_port})"
            ));
            start_outbound_receiver(Arc::clone(&state), slot, host, tcp_port, http_port);
        }
    }
}

/// Broadcasts a UDP Wake-Up packet on port 47470 so sleeping/standby phones start streaming immediately.
pub async fn send_wake_udp(slot: usize) {
    let Ok(socket) = UdpSocket::bind(("0.0.0.0", 0)).await else {
        return;
    };
    let _ = socket.set_broadcast(true);
    let pc_name = format!(
        "{}-PC",
        std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Gendev".into())
    );
    let payload = json!({
        "app": "gendev-webcam",
        "cmd": "wake",
        "role": "pc",
        "slot": slot,
        "name": pc_name,
        "tcpPort": TCP_PORT,
        "httpPort": HTTP_PORT
    })
    .to_string();
    let bytes = payload.as_bytes();
    for ep in broadcast_targets() {
        let _ = socket.send_to(bytes, ep).await;
    }
}
