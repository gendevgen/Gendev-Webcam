(() => {
  const invoke = window.__TAURI__?.core?.invoke;
  const grid = document.getElementById("camera-grid");
  const statusText = document.getElementById("status-text");
  const vcamStatus = document.getElementById("vcam-status");
  const regBtn = document.getElementById("btn-register");
  const manualIp = document.getElementById("manual-ip");
  const manualSlot = document.getElementById("manual-slot");

  const cards = new Map();
  let ipInitialized = false;
  let previewBase = "http://127.0.0.1:47479";

  function buildCards() {
    for (let slot = 1; slot <= 4; slot++) {
      const card = document.createElement("article");
      card.className = "card";
      card.innerHTML = `
        <div class="card-head">
          <div>
            <span class="card-title">Gendev Webcam ${slot}</span>
            <span class="card-device" data-role="device">• Waiting...</span>
          </div>
          <span class="card-status" data-role="status">Standby</span>
        </div>
        <div class="preview" data-role="preview">
          <img data-role="img" alt="Gendev Webcam ${slot} live feed" />
          <span class="preview-empty">Waiting for Android camera…</span>
          <span class="endpoint-badge" data-role="endpoint">Auto-Discovery UDP 47470</span>
        </div>
        <div class="card-foot">
          <span class="telemetry" data-role="telemetry">Waiting for phone connection</span>
          <div class="card-btns">
            <button class="btn" data-action="flip" data-slot="${slot}">Flip</button>
            <button class="btn" data-action="reconnect" data-slot="${slot}">Reconnect</button>
            <button class="btn btn-danger" data-action="disconnect" data-slot="${slot}">Disconnect</button>
          </div>
        </div>
      `;
      grid.appendChild(card);
      cards.set(slot, {
        root: card,
        device: card.querySelector('[data-role="device"]'),
        status: card.querySelector('[data-role="status"]'),
        preview: card.querySelector('[data-role="preview"]'),
        img: card.querySelector('[data-role="img"]'),
        endpoint: card.querySelector('[data-role="endpoint"]'),
        telemetry: card.querySelector('[data-role="telemetry"]'),
        streamAttached: false,
      });
    }

    grid.addEventListener("click", async (ev) => {
      const btn = ev.target.closest("button[data-action]");
      if (!btn || !invoke) return;
      const slot = Number(btn.dataset.slot);
      const action = btn.dataset.action;
      if (action === "flip") await invoke("flip_camera", { slot });
      if (action === "reconnect") await invoke("reconnect_slot", { slot });
      if (action === "disconnect") {
        const snap = await invoke("disconnect_slot", { slot });
        render(snap);
      }
    });
  }

  function render(snap) {
    if (!snap) return;
    if (snap.previewBaseUrl) previewBase = snap.previewBaseUrl;
    statusText.textContent = snap.statusText || "";
    vcamStatus.textContent = snap.vcamStatus || "";
    regBtn.textContent = snap.vcamRegistered ? "Re-Register Cams" : "Register Cams";

    if (!ipInitialized && Array.isArray(snap.localIps) && snap.localIps.length > 0) {
      manualIp.placeholder = snap.localIps[0];
      ipInitialized = true;
    }

    for (const s of snap.sessions || []) {
      const c = cards.get(s.slot);
      if (!c) continue;
      c.root.classList.toggle("live", Boolean(s.isLive));
      c.device.textContent = `• ${s.deviceName}`;
      c.status.textContent = s.status;

      const hasFrame = Boolean(s.hasFrame && s.isLive);
      c.preview.classList.toggle("has-frame", hasFrame);
      if (hasFrame && !c.streamAttached) {
        c.img.src = `${previewBase}/stream/${s.slot}?t=${Date.now()}`;
        c.streamAttached = true;
      } else if (!hasFrame && c.streamAttached) {
        c.img.removeAttribute("src");
        c.streamAttached = false;
      }

      c.endpoint.textContent = s.host
        ? `${s.host}:${s.tcpPort} → ${s.virtualCameraName}`
        : `Listening on :47471 (Auto UDP :47470)`;

      if (s.isConnected || s.isLive) {
        const bat = s.batteryPercent >= 0 ? ` • Bat ${s.batteryPercent}%` : "";
        const rtt = s.rttMs > 0 ? ` • ${s.rttMs} ms` : "";
        c.telemetry.textContent = `${s.resolution} • ${s.fps.toFixed(1)} FPS • ${s.bitrateKbps} kbps${rtt}${bat}`;
      } else {
        c.telemetry.textContent = "Waiting for Android phone connection";
      }
    }
  }

  async function poll() {
    if (!invoke) {
      statusText.textContent = "Tauri API unavailable — run inside Gendev Webcam desktop app.";
      return;
    }
    try {
      const snap = await invoke("get_snapshot");
      render(snap);
    } catch (_) {}
  }

  document.getElementById("btn-connect").addEventListener("click", async () => {
    if (!invoke) return;
    const host = manualIp.value.trim();
    const slot = Number(manualSlot.value) || 1;
    if (!host) return;
    render(await invoke("connect_manual", { host, slot }));
  });

  document.getElementById("btn-usb").addEventListener("click", async () => {
    if (!invoke) return;
    render(await invoke("usb_bridge"));
  });

  document.getElementById("btn-register").addEventListener("click", async () => {
    if (!invoke) return;
    render(await invoke("register_virtual_cams"));
  });

  document.getElementById("btn-log").addEventListener("click", async () => {
    if (!invoke) return;
    render(await invoke("open_vcam_log"));
  });

  buildCards();
  poll();
  setInterval(poll, 350);
})();
