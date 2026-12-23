use std::sync::Arc;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::broadcast::error::RecvError;

use crate::state::{AppState, PREVIEW_HTTP_PORT, SLOT_COUNT};

/// Ultra-lightweight local MJPEG HTTP server (127.0.0.1:47479) so the Tauri WebView2 UI
/// renders live 30 FPS previews via native <img src="/stream/{slot}"> with 0% IPC overhead.
pub async fn run_preview_http_server(state: Arc<AppState>) {
    let addr = format!("127.0.0.1:{PREVIEW_HTTP_PORT}");
    let listener = match TcpListener::bind(&addr).await {
        Ok(l) => l,
        Err(e) => {
            state.set_status(format!("Preview server port {PREVIEW_HTTP_PORT} busy: {e}"));
            return;
        }
    };

    loop {
        match listener.accept().await {
            Ok((socket, _)) => {
                let _ = socket.set_nodelay(true);
                let st = Arc::clone(&state);
                tokio::spawn(async move {
                    handle_client(socket, st).await;
                });
            }
            Err(_) => tokio::time::sleep(std::time::Duration::from_millis(100)).await,
        }
    }
}

async fn handle_client(mut socket: TcpStream, state: Arc<AppState>) {
    let mut buf = [0u8; 1024];
    let n = match socket.read(&mut buf).await {
        Ok(n) if n > 0 => n,
        _ => return,
    };
    let req = String::from_utf8_lossy(&buf[..n]);
    let path = req
        .lines()
        .next()
        .and_then(|line| line.split_whitespace().nth(1))
        .unwrap_or("/");

    let slot = parse_slot_from_path(path);
    let Some(slot) = slot else {
        let _ = socket
            .write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .await;
        return;
    };

    let header = concat!(
        "HTTP/1.1 200 OK\r\n",
        "Cache-Control: no-cache, no-store, must-revalidate\r\n",
        "Pragma: no-cache\r\n",
        "Access-Control-Allow-Origin: *\r\n",
        "Connection: close\r\n",
        "Content-Type: multipart/x-mixed-replace; boundary=gendevframe\r\n\r\n"
    );
    if socket.write_all(header.as_bytes()).await.is_err() {
        return;
    }

    let mut rx = state.preview_tx[slot - 1].subscribe();

    // Immediately push latest cached frame if present
    let initial = state
        .latest_jpeg
        .lock()
        .ok()
        .and_then(|arr| arr[slot - 1].clone());
    if let Some(jpeg) = initial {
        if write_mjpeg_part(&mut socket, &jpeg).await.is_err() {
            return;
        }
    }

    loop {
        match rx.recv().await {
            Ok(jpeg) => {
                if write_mjpeg_part(&mut socket, &jpeg).await.is_err() {
                    break;
                }
            }
            Err(RecvError::Lagged(_)) => continue,
            Err(RecvError::Closed) => break,
        }
    }
}

async fn write_mjpeg_part(socket: &mut TcpStream, jpeg: &[u8]) -> std::io::Result<()> {
    let head = format!(
        "--gendevframe\r\nContent-Type: image/jpeg\r\nContent-Length: {}\r\n\r\n",
        jpeg.len()
    );
    socket.write_all(head.as_bytes()).await?;
    socket.write_all(jpeg).await?;
    socket.write_all(b"\r\n").await?;
    Ok(())
}

fn parse_slot_from_path(path: &str) -> Option<usize> {
    let rest = path.strip_prefix("/stream/")?;
    let slot_str = rest.split('?').next()?;
    let slot = slot_str.parse::<usize>().ok()?;
    if (1..=SLOT_COUNT).contains(&slot) {
        Some(slot)
    } else {
        None
    }
}
