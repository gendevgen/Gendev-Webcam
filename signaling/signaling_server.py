#!/usr/bin/env python3
"""
Gendev Webcam — Zero-dependency LAN Discovery & H.264 Stream Diagnostic Receiver.
Works on Windows, macOS, and Linux with Python 3.8+ standard library only.

Usage:
    python signaling/signaling_server.py
"""
import json
import socket
import struct
import threading
import time

UDP_PORT = 47470
TCP_PORT = 47471
PC_NAME = socket.gethostname()


def udp_discovery_loop():
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.bind(("", UDP_PORT))
    sock.settimeout(3.0)
    print(f"[DISCOVERY] Listening on UDP {UDP_PORT} as '{PC_NAME}'...")

    beacon = json.dumps({
        "app": "gendev-webcam",
        "role": "pc",
        "name": f"{PC_NAME}-Desktop",
        "tcpPort": TCP_PORT,
        "httpPort": 47472,
        "activeSlots": 0,
        "maxSlots": 8,
        "requiresPassword": False,
    }).encode("utf-8")

    while True:
        try:
            sock.sendto(beacon, ("255.255.255.255", UDP_PORT))
            data, addr = sock.recvfrom(2048)
            msg = json.loads(data.decode("utf-8"))
            if msg.get("app") == "gendev-webcam" and msg.get("role") == "phone":
                print(
                    f"[PHONE] {msg.get('name')} -> CAM {msg.get('slot')} "
                    f"@ {addr[0]}:{msg.get('tcpPort', TCP_PORT)} "
                    f"(MJPEG: http://{addr[0]}:{msg.get('httpPort', 47472)}/video)"
                )
        except socket.timeout:
            continue
        except Exception as exc:
            print(f"[DISCOVERY] {exc}")
            time.sleep(1)


def handle_stream_client(conn: socket.socket, addr):
    print(f"[STREAM] Connected: {addr[0]}:{addr[1]}")
    frames = 0
    bytes_total = 0
    t0 = time.monotonic()
    try:
        while True:
            hdr = b""
            while len(hdr) < 13:
                chunk = conn.recv(13 - len(hdr))
                if not chunk:
                    return
                hdr += chunk
            pkt_type, pts_us, size = struct.unpack(">BqI", hdr)
            payload = b""
            while len(payload) < size:
                chunk = conn.recv(min(65536, size - len(payload)))
                if not chunk:
                    return
                payload += chunk
            bytes_total += 13 + size
            if pkt_type in (2, 3):
                frames += 1
            elif pkt_type == 5:
                print(f"[CTRL] {addr[0]}: {payload.decode('utf-8', errors='ignore')}")
            dt = time.monotonic() - t0
            if dt >= 2.0:
                print(f"[STATS] {addr[0]} -> {frames/dt:.1f} FPS | {(bytes_total*8/1000)/dt:.0f} kbps")
                frames = 0
                bytes_total = 0
                t0 = time.monotonic()
    finally:
        conn.close()
        print(f"[STREAM] Disconnected: {addr[0]}")


def tcp_server_loop():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("", TCP_PORT))
    srv.listen(8)
    print(f"[STREAM] Accepting H.264/PCM clients on TCP {TCP_PORT}...")
    while True:
        conn, addr = srv.accept()
        threading.Thread(target=handle_stream_client, args=(conn, addr), daemon=True).start()


if __name__ == "__main__":
    threading.Thread(target=udp_discovery_loop, daemon=True).start()
    tcp_server_loop()
