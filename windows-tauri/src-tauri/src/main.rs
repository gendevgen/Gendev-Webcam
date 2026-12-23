#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod discovery;
mod preview_http;
mod state;
mod tcp_server;
mod vcam;

use std::process::Command;
use std::sync::Arc;

use state::{AppState, UiSnapshot, HTTP_PORT, TCP_PORT};
use tauri::State;
use vcam::VirtualCameraBridge;

#[tauri::command]
fn get_snapshot(state: State<'_, Arc<AppState>>) -> UiSnapshot {
    state.snapshot()
}

#[tauri::command]
fn connect_manual(state: State<'_, Arc<AppState>>, host: String, slot: usize) -> UiSnapshot {
    let clean = host.trim().to_string();
    if !clean.is_empty() {
        tcp_server::start_outbound_receiver(
            Arc::clone(state.inner()),
            slot.clamp(1, 4),
            clean.clone(),
            TCP_PORT,
            HTTP_PORT,
        );
        state.set_status(format!(
            "Connecting Gendev Webcam {} to {clean}:{TCP_PORT}…",
            slot.clamp(1, 4)
        ));
    }
    state.snapshot()
}

#[tauri::command]
fn usb_bridge(state: State<'_, Arc<AppState>>) -> UiSnapshot {
    let mut ok = true;
    for port in [TCP_PORT, HTTP_PORT] {
        let mut cmd = Command::new("adb");
        cmd.args(["forward", &format!("tcp:{port}"), &format!("tcp:{port}")]);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let res = cmd.output();
        if res.is_err() {
            ok = false;
        }
    }
    if ok {
        tcp_server::start_outbound_receiver(
            Arc::clone(state.inner()),
            1,
            "127.0.0.1".into(),
            TCP_PORT,
            HTTP_PORT,
        );
        state.set_status("USB ADB bridge forwarded (47471 + 47472 → Gendev Webcam 1)");
    } else {
        state.set_status("ADB not found in PATH — install Android Platform Tools for USB mode.");
    }
    state.snapshot()
}

#[tauri::command]
fn flip_camera(state: State<'_, Arc<AppState>>, slot: usize) {
    state.send_command(slot, r#"{"cmd":"switch_camera"}"#);
}

#[tauri::command]
fn reconnect_slot(state: State<'_, Arc<AppState>>, slot: usize) {
    let target = state
        .sessions
        .lock()
        .ok()
        .and_then(|s| {
            let sess = &s[slot.saturating_sub(1).min(3)];
            if sess.host.is_empty() {
                None
            } else {
                Some((sess.host.clone(), sess.tcp_port, sess.http_port))
            }
        });
    if let Some((host, tcp_port, http_port)) = target {
        tcp_server::start_outbound_receiver(Arc::clone(state.inner()), slot, host, tcp_port, http_port);
    }
}

#[tauri::command]
fn disconnect_slot(state: State<'_, Arc<AppState>>, slot: usize) -> UiSnapshot {
    tcp_server::disconnect_slot(state.inner(), slot);
    state.snapshot()
}

#[tauri::command]
fn register_virtual_cams(state: State<'_, Arc<AppState>>) -> UiSnapshot {
    let (_, msg) = VirtualCameraBridge::register_virtual_cameras();
    state.set_status(msg);
    state.snapshot()
}

#[tauri::command]
fn open_vcam_log(state: State<'_, Arc<AppState>>) -> UiSnapshot {
    let (_, msg) = VirtualCameraBridge::open_log_file();
    state.set_status(msg);
    state.snapshot()
}

fn main() {
    let app_state = AppState::new();

    let st_preview = Arc::clone(&app_state);
    let st_tcp = Arc::clone(&app_state);
    let st_disc = Arc::clone(&app_state);

    tauri::Builder::default()
        .manage(app_state)
        .setup(move |_| {
            tauri::async_runtime::spawn(preview_http::run_preview_http_server(st_preview));
            tauri::async_runtime::spawn(tcp_server::run_inbound_tcp_server(st_tcp));
            tauri::async_runtime::spawn(discovery::run_discovery_service(st_disc));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_snapshot,
            connect_manual,
            usb_bridge,
            flip_camera,
            reconnect_slot,
            disconnect_slot,
            register_virtual_cams,
            open_vcam_log
        ])
        .run(tauri::generate_context!())
        .expect("error while running Gendev Webcam Tauri application");
}
