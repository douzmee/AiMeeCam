/* OmniCam Hub Dark-Mode Broadcast Dashboard Client */

const state = {
  full: null,
  selectedSlot: 1,
  tapFocusArmed: false,
  ws: null,
  previewSockets: {},
  previewUrls: {},
};

const AUDIO_LABELS = {
  builtin_mic: "Built-in Mic",
  bluetooth_mic: "BT Mic",
  disabled: "Video-Only",
};

function wsUrl(path) {
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  return `${proto}//${location.host}${path}`;
}

function sendAction(action, slotId = null, payload = {}) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  state.ws.send(JSON.stringify({ action, slot_id: slotId, payload }));
}

function showToast(message, level = "info") {
  const stack = document.getElementById("toastStack");
  const el = document.createElement("div");
  el.className = `toast ${level}`;
  el.textContent = message;
  stack.appendChild(el);
  setTimeout(() => el.remove(), 4800);
}

function dbToPercent(db) {
  const clamped = Math.max(-60, Math.min(0, Number(db ?? -60)));
  return Math.round(((clamped + 60) / 60) * 100);
}

/* --- Build 2x2 Camera Grid --- */
function buildCameraGrid() {
  const grid = document.getElementById("cameraGrid");
  grid.innerHTML = "";
  for (let slotId = 1; slotId <= 4; slotId++) {
    const card = document.createElement("div");
    card.className = "cam-card";
    card.id = `camCard-${slotId}`;
    card.innerHTML = `
      <div class="cam-header">
        <div class="cam-title-group">
          <span class="slot-tag">CAM ${slotId}</span>
          <span class="device-label" id="devName-${slotId}">Unassigned</span>
          <span class="platform-pill" id="devPlatform-${slotId}">—</span>
          <span class="conn-pill conn-offline" id="connPill-${slotId}">OFFLINE</span>
        </div>
        <div class="stream-metrics">
          <span id="decBadge-${slotId}">OFFLINE</span>
          <span id="fpsBadge-${slotId}">0 fps</span>
          <span id="brBadge-${slotId}">0 Mbps</span>
          <span id="latBadge-${slotId}">0 ms</span>
        </div>
      </div>

      <div class="cam-video-wrap" id="videoWrap-${slotId}">
        <img id="previewImg-${slotId}" alt="CAM ${slotId} Live Feed" />
        <div class="overlay-badges" id="overlayBadges-${slotId}"></div>
      </div>

      <div class="cam-telemetry">
        <div class="tele-items">
          <span class="tele-pill" id="batPill-${slotId}">🔋 —%</span>
          <span class="tele-pill" id="tempPill-${slotId}">🌡 —°C</span>
          <span class="tele-pill" id="audPill-${slotId}">🎙 —</span>
          <div class="mini-vu" title="Audio VU"><div class="mini-vu-bar" id="miniVu-${slotId}"></div></div>
        </div>
        <div class="quick-actions">
          <button class="icon-btn" id="qMute-${slotId}" title="Mute / Unmute">🔊</button>
          <button class="icon-btn" id="qStealth-${slotId}" title="Stealth Black Screen">🌑</button>
          <button class="icon-btn" id="qStandby-${slotId}" title="Standby / Sleep">💤</button>
        </div>
      </div>
    `;

    card.addEventListener("click", (ev) => {
      if (ev.target.closest(".quick-actions")) return;
      selectSlot(slotId);
    });

    const videoWrap = card.querySelector(`#videoWrap-${slotId}`);
    videoWrap.addEventListener("click", (ev) => {
      if (state.tapFocusArmed || ev.shiftKey) {
        ev.stopPropagation();
        const rect = videoWrap.getBoundingClientRect();
        const x = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
        const y = Math.max(0, Math.min(1, (ev.clientY - rect.top) / rect.height));
        sendAction("tap_to_focus", slotId, { x, y, meter_exposure: true, lock_after_focus: false });
        spawnReticle(videoWrap, x, y);
        if (state.tapFocusArmed) setTapFocusArmed(false);
      }
    });

    card.querySelector(`#qMute-${slotId}`).addEventListener("click", (ev) => {
      ev.stopPropagation();
      const s = getSlot(slotId);
      if (!s) return;
      sendAction("audio_config", slotId, { muted: !s.config.audio.muted });
    });

    card.querySelector(`#qStealth-${slotId}`).addEventListener("click", (ev) => {
      ev.stopPropagation();
      const s = getSlot(slotId);
      if (!s) return;
      sendAction("power_control", slotId, { stealth_black_screen: !s.config.power.stealth_black_screen });
    });

    card.querySelector(`#qStandby-${slotId}`).addEventListener("click", (ev) => {
      ev.stopPropagation();
      const s = getSlot(slotId);
      if (!s) return;
      sendAction("power_control", slotId, { standby_sleep: !s.config.power.standby_sleep });
    });

    grid.appendChild(card);
    connectPreviewStream(slotId);
  }
}

function spawnReticle(container, x, y) {
  const r = document.createElement("div");
  r.className = "focus-reticle";
  r.style.left = `${x * 100}%`;
  r.style.top = `${y * 100}%`;
  container.appendChild(r);
  setTimeout(() => r.remove(), 950);
}

function connectPreviewStream(slotId) {
  const img = document.getElementById(`previewImg-${slotId}`);
  const sock = new WebSocket(wsUrl(`/ws/preview/cam_${slotId}`));
  sock.binaryType = "blob";
  state.previewSockets[slotId] = sock;
  let decoding = false;

  sock.onmessage = (event) => {
    if (decoding) return; // Drop frame if browser is still decoding the previous JPEG
    decoding = true;
    const prevUrl = state.previewUrls[slotId];
    const nextUrl = URL.createObjectURL(event.data);
    state.previewUrls[slotId] = nextUrl;

    const releasePrev = () => {
      decoding = false;
      if (prevUrl && prevUrl !== nextUrl) {
        URL.revokeObjectURL(prevUrl);
      }
    };
    img.onload = releasePrev;
    img.onerror = releasePrev;
    img.src = nextUrl;
  };
  sock.onclose = () => {
    setTimeout(() => connectPreviewStream(slotId), 1500);
  };
}

function getSlot(slotId) {
  return state.full?.slots?.[String(slotId)] || null;
}

/* --- Renderers --- */
function renderHardwareHeader() {
  if (!state.full) return;
  const hw = state.full.hardware || {};
  const obs = state.full.obs || {};
  const gpuPill = document.getElementById("pillGpu");
  gpuPill.textContent = hw.gpu_name ? `GPU: ${hw.gpu_name}` : "GPU: Integrated / Software";
  gpuPill.className = `hw-pill ${hw.gpu_name ? "ok" : ""}`;

  const decPill = document.getElementById("pillDecoder");
  const activeDec = hw.active_decoder || "CPU";
  const chain = (hw.decoder_priority || [activeDec]).join(" → ");
  decPill.textContent = `Decoder: ${activeDec}`;
  decPill.title = `Auto-detected decoder priority: ${chain}`;
  decPill.className = `hw-pill ${activeDec !== "CPU" ? "ok" : "warn"}`;

  const spPill = document.getElementById("pillSpout");
  spPill.textContent = obs.spout2?.active ? "Spout2: LIVE" : "OBS: UDP Relay";
  spPill.className = `hw-pill ${obs.spout2?.active ? "ok" : ""}`;

  // Hub Version & Android OTA APK Update Status Badge
  const verBadge = document.getElementById("hubVersionBadge");
  if (verBadge && state.full.hub_version) {
    verBadge.textContent = `v${state.full.hub_version}`;
  }
  const appPill = document.getElementById("pillAppUpdate");
  const upd = state.full.app_update;
  if (appPill && upd) {
    if (upd.apkAvailable) {
      const sizeMb = (Number(upd.apkSize || 0) / (1024 * 1024)).toFixed(1);
      appPill.textContent = `APK v${upd.versionName} (b${upd.versionCode})`;
      appPill.className = "hw-pill ok";
      appPill.title = `Android OTA APK ready (${sizeMb} MB) — click to download or update from phone Settings.\n${upd.changelog || ""}`;
    } else {
      appPill.textContent = "APK: Not Built";
      appPill.className = "hw-pill warn";
      appPill.title = "Build mobile_android or place an APK in pc_hub/updates/ to enable LAN OTA updates.";
    }
  }
}

function renderSlotCard(slotId) {
  const slot = getSlot(slotId);
  if (!slot) return;
  const card = document.getElementById(`camCard-${slotId}`);
  const t = slot.telemetry;
  const d = slot.device;
  const cfg = slot.config;

  card.classList.toggle("selected", slotId === state.selectedSlot);
  card.classList.toggle("tally-program", slot.tally === "program");
  card.classList.toggle("tally-preview", slot.tally === "preview");
  card.classList.toggle("tap-focus-armed", state.tapFocusArmed);

  document.getElementById(`devName-${slotId}`).textContent = slot.connected ? d.device_name : `Slot ${slotId} (Waiting)`;
  document.getElementById(`devPlatform-${slotId}`).textContent = slot.connected ? d.platform : "—";

  const connPill = document.getElementById(`connPill-${slotId}`);
  const connType = slot.connected ? t.connection_type : "offline";
  connPill.textContent = connType.toUpperCase();
  connPill.className = `conn-pill conn-${connType}`;

  document.getElementById(`decBadge-${slotId}`).textContent = t.decoder_mode || "OFFLINE";
  document.getElementById(`fpsBadge-${slotId}`).textContent = `${Number(t.actual_fps || 0).toFixed(0)} fps`;
  document.getElementById(`brBadge-${slotId}`).textContent = `${Number(t.actual_bitrate_mbps || 0).toFixed(1)} Mbps`;
  document.getElementById(`latBadge-${slotId}`).textContent = `${t.latency_ms || 0} ms`;

  // Overlay status chips
  const overlay = document.getElementById(`overlayBadges-${slotId}`);
  const chips = [];
  if (slot.tally === "program") chips.push('<span class="status-chip pgm">LIVE PGM</span>');
  else if (slot.tally === "preview") chips.push('<span class="status-chip">PVW</span>');
  if (slot.fps_throttled) chips.push(`<span class="status-chip throttled">SAVER ${slot.effective_fps}fps</span>`);
  if (cfg.power.stealth_black_screen || t.stealth_active) chips.push('<span class="status-chip stealth">STEALTH</span>');
  if (cfg.power.standby_sleep || t.standby_active) chips.push('<span class="status-chip standby">STANDBY</span>');
  overlay.innerHTML = chips.join("");

  // Battery & Thermal
  const batEl = document.getElementById(`batPill-${slotId}`);
  batEl.textContent = slot.connected ? `${t.charging ? "⚡" : "🔋"} ${t.battery_pct}%` : "🔋 —%";

  const tempEl = document.getElementById(`tempPill-${slotId}`);
  const isHot = slot.connected && Number(t.thermal_c) > (state.full.thermal_threshold_c || 42.0);
  tempEl.textContent = slot.connected ? `🌡 ${Number(t.thermal_c).toFixed(1)}°C${isHot ? " !" : ""}` : "🌡 —°C";
  tempEl.classList.toggle("thermal-hot", isHot);

  // Audio source + fallback warning
  const audEl = document.getElementById(`audPill-${slotId}`);
  const srcLabel = AUDIO_LABELS[t.active_audio_source] || t.active_audio_source;
  const muted = cfg.audio.muted || t.active_audio_source === "disabled";
  audEl.textContent = muted ? `🔇 ${srcLabel}` : `🎙 ${srcLabel}`;
  audEl.classList.toggle("audio-warn", Boolean(t.audio_warning));
  audEl.title = t.audio_warning || `Audio source: ${srcLabel}`;

  // Mini VU bar
  document.getElementById(`miniVu-${slotId}`).style.width = `${muted ? 0 : dbToPercent(t.audio_level_db)}%`;

  // Quick action buttons
  const qMute = document.getElementById(`qMute-${slotId}`);
  qMute.textContent = cfg.audio.muted ? "🔇" : "🔊";
  qMute.classList.toggle("active-danger", cfg.audio.muted);

  const qStealth = document.getElementById(`qStealth-${slotId}`);
  qStealth.classList.toggle("active-info", cfg.power.stealth_black_screen);

  const qStandby = document.getElementById(`qStandby-${slotId}`);
  qStandby.classList.toggle("active-warn", cfg.power.standby_sleep);
}

function renderSwitcher() {
  if (!state.full) return;
  const sw = state.full.switcher;
  document.querySelectorAll(".pgm-btn").forEach((btn) => {
    const sid = Number(btn.dataset.slot);
    btn.classList.toggle("active-program", sid === sw.program_slot);
    btn.classList.toggle("active-preview", sid === sw.preview_slot);
  });
  document.getElementById("chkAfv").checked = Boolean(sw.audio_follows_video);
  const saverOn = Boolean(sw.notebook_saver_mode);
  document.getElementById("chkNotebookSaver").checked = saverOn;
  document.getElementById("selNotebookFps").value = String(sw.notebook_inactive_fps || 30);
  document.getElementById("saverGroup").classList.toggle("active", saverOn);
  document.getElementById("pgmStatusText").textContent = `PGM: CAM ${sw.program_slot}  •  PVW: CAM ${sw.preview_slot}`;
}

function renderInspector() {
  const slot = getSlot(state.selectedSlot);
  if (!slot) return;
  const cfg = slot.config;
  const d = slot.device;
  const t = slot.telemetry;

  document.getElementById("inspectorTitle").textContent = `CAM ${slot.slot_id} Inspector`;
  document.getElementById("inspectorSubtitle").textContent = slot.connected
    ? `${d.device_name} (${d.platform.toUpperCase()}) • ${t.connection_type.toUpperCase()}`
    : "Waiting for mobile device";

  // Lens buttons & Smooth Zoom slider
  document.querySelectorAll("#lensButtons button").forEach((b) => {
    b.classList.toggle("active", b.dataset.lens === cfg.camera.lens);
  });
  const zoomEl = document.getElementById("ctrlZoom");
  const zoomValEl = document.getElementById("valZoom");
  if (zoomEl && zoomValEl) {
    const minZ = Number(d.capabilities?.min_zoom_ratio ?? 0.5);
    const maxZ = Number(d.capabilities?.max_zoom_ratio ?? 10.0);
    const curZ = Number(cfg.camera.zoom_ratio ?? 1.0);
    zoomEl.min = String(minZ.toFixed(1));
    zoomEl.max = String(maxZ.toFixed(1));
    zoomEl.value = String(curZ.toFixed(1));
    zoomValEl.textContent = `${curZ.toFixed(1)}x`;
  }

  // Stream controls
  document.getElementById("ctrlResolution").value = cfg.stream.resolution;
  document.getElementById("ctrlFps").value = String(cfg.stream.fps);
  document.getElementById("ctrlCodec").value = cfg.stream.codec;
  document.getElementById("ctrlTransport").value = cfg.stream.transport;
  document.getElementById("ctrlBitrate").value = String(cfg.stream.bitrate_mbps);
  document.getElementById("valBitrate").textContent = `${cfg.stream.bitrate_mbps} Mbps`;

  // Transform & EIS
  document.getElementById("ctrlEis").value = cfg.camera.eis;
  document.getElementById("ctrlOrientation").value = cfg.camera.orientation;
  document.getElementById("ctrlRotate").value = String(cfg.camera.rotate);
  document.getElementById("ctrlFlipH").checked = cfg.camera.flip_h;
  document.getElementById("ctrlFlipV").checked = cfg.camera.flip_v;

  // Color grading
  document.getElementById("ctrlBrightness").value = String(cfg.color.brightness);
  document.getElementById("valBrightness").textContent = Number(cfg.color.brightness).toFixed(2);
  document.getElementById("ctrlContrast").value = String(cfg.color.contrast);
  document.getElementById("valContrast").textContent = Number(cfg.color.contrast).toFixed(2);
  document.getElementById("ctrlSaturation").value = String(cfg.color.saturation);
  document.getElementById("valSaturation").textContent = Number(cfg.color.saturation).toFixed(2);
  document.getElementById("ctrlGamma").value = String(cfg.color.gamma);
  document.getElementById("valGamma").textContent = Number(cfg.color.gamma).toFixed(2);

  // Manual Optics
  document.getElementById("btnAeLock").classList.toggle("locked", cfg.camera.locks.ae_lock);
  document.getElementById("btnAwbLock").classList.toggle("locked", cfg.camera.locks.awb_lock);
  document.getElementById("btnAfLock").classList.toggle("locked", cfg.camera.locks.af_lock);

  document.querySelectorAll("#expModeButtons button").forEach((b) =>
    b.classList.toggle("active", b.dataset.mode === cfg.camera.exposure.mode)
  );
  document.getElementById("ctrlIso").value = String(cfg.camera.exposure.iso);
  document.getElementById("valIso").textContent = String(cfg.camera.exposure.iso);
  document.getElementById("ctrlShutter").value = String(cfg.camera.exposure.shutter_us);
  document.getElementById("ctrlEv").value = String(cfg.camera.exposure.ev);
  document.getElementById("valEv").textContent = Number(cfg.camera.exposure.ev).toFixed(1);

  document.querySelectorAll("#focusModeButtons button").forEach((b) =>
    b.classList.toggle("active", b.dataset.mode === cfg.camera.focus.mode)
  );
  document.getElementById("ctrlFocus").value = String(cfg.camera.focus.distance);
  document.getElementById("valFocus").textContent = Number(cfg.camera.focus.distance).toFixed(2);

  document.querySelectorAll("#wbModeButtons button").forEach((b) =>
    b.classList.toggle("active", b.dataset.mode === cfg.camera.white_balance.mode)
  );
  document.getElementById("ctrlKelvin").value = String(cfg.camera.white_balance.kelvin);
  document.getElementById("valKelvin").textContent = `${cfg.camera.white_balance.kelvin} K`;
  document.getElementById("ctrlTint").value = String(cfg.camera.white_balance.tint);
  document.getElementById("valTint").textContent = String(cfg.camera.white_balance.tint);

  // Audio & Sync
  const warnBox = document.getElementById("audioWarningBox");
  if (t.audio_warning) {
    warnBox.classList.remove("hidden");
    document.getElementById("audioWarningText").textContent = t.audio_warning;
  } else {
    warnBox.classList.add("hidden");
  }

  const muteBtn = document.getElementById("btnAudioMute");
  muteBtn.textContent = cfg.audio.muted ? "🔇 Muted" : "🔊 Unmuted";
  muteBtn.classList.toggle("muted", cfg.audio.muted);

  document.getElementById("ctrlAudioInput").value = cfg.audio.input;
  document.getElementById("ctrlAudioFallback").value = cfg.audio.fallback_policy;
  document.getElementById("valActiveAudioSource").textContent =
    AUDIO_LABELS[t.active_audio_source] || t.active_audio_source;
  document.getElementById("ctrlSyncOffset").value = String(cfg.audio.sync_offset_ms);
  document.getElementById("valSyncOffset").textContent = `${cfg.audio.sync_offset_ms} ms`;
  document.getElementById("ctrlAudioGain").value = String(cfg.audio.gain_db);
  document.getElementById("valAudioGain").textContent = `${Number(cfg.audio.gain_db).toFixed(1)} dB`;
  renderInspectorVu(slot);

  // Power & Link
  document.getElementById("ctrlStealth").checked = cfg.power.stealth_black_screen;
  document.getElementById("ctrlStandby").checked = cfg.power.standby_sleep;
  document.getElementById("ctrlTransportPref").value = cfg.transport_preference;
  document.getElementById("valSrtPort").textContent = `UDP :${slot.srt_port}`;
  document.getElementById("valTcpPort").textContent = `TCP :${slot.tcp_port}`;
  document.getElementById("valDeviceIp").textContent = d.lan_ip || "—";
}

function renderInspectorVu(slot) {
  const muted = slot.config.audio.muted || slot.telemetry.active_audio_source === "disabled";
  const db = muted ? -60 : Number(slot.telemetry.audio_level_db ?? -60);
  document.getElementById("inspectorVuFill").style.width = `${dbToPercent(db)}%`;
  document.getElementById("inspectorVuVal").textContent = `${db.toFixed(0)} dB`;
}

function renderProfiles() {
  if (!state.full) return;
  const sel = document.getElementById("profileSelect");
  const profiles = state.full.profiles || [];
  sel.innerHTML = "";
  profiles.forEach((p) => {
    const opt = document.createElement("option");
    opt.value = p.name;
    opt.textContent = p.name;
    if (p.name === state.full.active_profile) opt.selected = true;
    sel.appendChild(opt);
  });
}

function renderEvents() {
  const events = state.full?.events || [];
  document.getElementById("eventCount").textContent = String(events.length);
  const list = document.getElementById("eventList");
  list.innerHTML = "";
  events.forEach((ev) => {
    const row = document.createElement("div");
    row.className = `event-item ${ev.level}`;
    const timeStr = new Date(ev.timestamp_ms).toLocaleTimeString();
    row.innerHTML = `<span class="ev-time">${timeStr}</span><span>${escapeHtml(ev.message)}</span>`;
    list.appendChild(row);
  });
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (m) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[m]));
}

function selectSlot(slotId) {
  state.selectedSlot = slotId;
  for (let i = 1; i <= 4; i++) renderSlotCard(i);
  renderInspector();
}

function setTapFocusArmed(armed) {
  state.tapFocusArmed = armed;
  const btn = document.getElementById("btnArmTapFocus");
  btn.classList.toggle("btn-primary", armed);
  btn.textContent = armed ? "🎯 Click Any Camera Video to Focus..." : "🎯 Arm Tap-to-Focus (or Shift+Click Video)";
  for (let i = 1; i <= 4; i++) renderSlotCard(i);
}

/* --- OBS Modal --- */
function openObsModal() {
  const obs = state.full?.obs;
  if (!obs) return;
  const body = document.getElementById("obsModalBody");

  const mkRow = (label, value) => `
    <div class="obs-row">
      <span style="width:92px">${label}</span>
      <code>${escapeHtml(value)}</code>
      <button class="btn btn-sm" onclick="navigator.clipboard?.writeText('${escapeHtml(value)}'); showToast('Copied to clipboard','success')">Copy</button>
    </div>
  `;

  const ffmpegOpts =
    obs.udp_streams?.ffmpeg_options ||
    "fflags=nobuffer flags=low_delay probesize=32 analyzeduration=0";

  const setupPills = (obs.udp_streams?.setup_notes || [
    "Input Format: mpegts",
    "Network Buffering: 0 MB",
    "Use hardware decoding: ON",
    `FFmpeg Options: ${ffmpegOpts}`,
  ])
    .map((n) => `<span class="hw-pill ok" style="font-size:10px">${escapeHtml(n)}</span>`)
    .join("");

  const udpSection = obs.udp_streams
    ? `
    <div class="obs-section">
      <h4>1. Direct UDP / MPEG-TS (Zero-Latency OBS Media Source — Best for PC &amp; Onboard-GPU Laptops)</h4>
      <p style="font-size:11px;color:var(--text-dim);margin-bottom:6px">${escapeHtml(obs.udp_streams.hint)}</p>
      <div style="display:flex;gap:6px;flex-wrap:wrap;margin-bottom:8px">${setupPills}</div>
      ${mkRow("FFmpeg Opts", ffmpegOpts)}
      ${[1, 2, 3, 4].map((i) => mkRow(`CAM ${i}`, obs.udp_streams.cams[String(i)])).join("")}
      ${mkRow("Program", obs.udp_streams.program)}
    </div>`
    : "";

  const spoutToggleBtn = obs.spout2.available
    ? `<button class="btn btn-sm" id="btnToggleSpout" style="margin-left:8px">${obs.spout2.active ? "Disable Spout2" : "Enable Spout2"}</button>`
    : "";

  body.innerHTML = `
    ${udpSection}
    <div class="obs-section">
      <h4>2. Spout2 GPU Capture (${obs.spout2.active ? "ACTIVE" : "Optional — Disabled by Default on iGPU"}) ${spoutToggleBtn}</h4>
      <p style="font-size:11px;color:var(--text-dim);margin-bottom:6px">${escapeHtml(obs.spout2.hint)}</p>
      <div style="display:flex;gap:6px;flex-wrap:wrap">${obs.spout2.senders.map((s) => `<span class="hw-pill">${s}</span>`).join("")}</div>
    </div>
    <div class="obs-section">
      <h4>3. OBS Browser Source Clean Feeds (480p15 WebSocket Preview Fallback)</h4>
      ${mkRow("Program", obs.browser_sources.program)}
      ${[1, 2, 3, 4].map((i) => mkRow(`CAM ${i}`, obs.browser_sources.cams[String(i)])).join("")}
    </div>
    <div class="obs-section">
      <h4>4. MJPEG Direct Streams (480p15 Browser / VLC)</h4>
      ${mkRow("Program", obs.mjpeg_streams.program)}
      ${[1, 2, 3, 4].map((i) => mkRow(`CAM ${i}`, obs.mjpeg_streams.cams[String(i)])).join("")}
    </div>
  `;

  const toggleBtn = document.getElementById("btnToggleSpout");
  if (toggleBtn) {
    toggleBtn.addEventListener("click", async () => {
      try {
        const res = await fetch("/api/obs/spout", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ enabled: !obs.spout2.active }),
        });
        const data = await res.json();
        if (data.obs) {
          state.full.obs = data.obs;
          openObsModal();
          showToast(data.obs.spout2.active ? "Spout2 enabled" : "Spout2 disabled (0% GPU)", "info");
        }
      } catch (err) {
        showToast("Failed to toggle Spout2", "error");
      }
    });
  }
  document.getElementById("obsModal").classList.remove("hidden");
}

/* --- WebSocket Connection --- */
function connectDashboardWs() {
  const pill = document.getElementById("pillWs");
  const ws = new WebSocket(wsUrl("/ws/dashboard"));
  state.ws = ws;

  ws.onopen = () => {
    pill.textContent = "WS: Connected";
    pill.className = "hw-pill ok";
  };

  ws.onmessage = (ev) => {
    const msg = JSON.parse(ev.data);
    if (msg.type === "full_state") {
      state.full = msg.payload;
      renderHardwareHeader();
      for (let i = 1; i <= 4; i++) renderSlotCard(i);
      renderSwitcher();
      renderInspector();
      renderProfiles();
      renderEvents();
    } else if (msg.type === "slot_update" && state.full) {
      const sid = String(msg.payload.slot_id);
      state.full.slots[sid] = msg.payload.slot;
      if (msg.payload.audio) state.full.audio = msg.payload.audio;
      renderSlotCard(Number(sid));
      if (Number(sid) === state.selectedSlot) renderInspector();
    } else if (msg.type === "telemetry_update" && state.full) {
      const sid = String(msg.payload.slot_id);
      if (state.full.slots[sid]) {
        state.full.slots[sid].telemetry = msg.payload.telemetry;
        renderSlotCard(Number(sid));
        if (Number(sid) === state.selectedSlot) renderInspectorVu(state.full.slots[sid]);
      }
    } else if (msg.type === "switcher_update" && state.full) {
      state.full.switcher = msg.payload.switcher;
      const tmap = msg.payload.tally_map || {};
      Object.entries(tmap).forEach(([sid, tally]) => {
        if (state.full.slots[sid]) state.full.slots[sid].tally = tally;
      });
      const fpsMap = msg.payload.slot_fps || {};
      Object.entries(fpsMap).forEach(([sid, info]) => {
        if (state.full.slots[sid]) {
          state.full.slots[sid].effective_fps = info.effective_fps;
          state.full.slots[sid].fps_throttled = info.fps_throttled;
        }
      });
      for (let i = 1; i <= 4; i++) renderSlotCard(i);
      renderSwitcher();
    } else if (msg.type === "profiles_update" && state.full) {
      state.full.active_profile = msg.payload.active_profile;
      state.full.profiles = msg.payload.profiles;
      renderProfiles();
    } else if (msg.type === "event" && state.full) {
      state.full.events.unshift(msg.payload);
      if (state.full.events.length > 80) state.full.events.pop();
      renderEvents();
      if (msg.payload.level === "warning" || msg.payload.level === "error" || msg.payload.category === "profile") {
        showToast(msg.payload.message, msg.payload.level);
      }
    } else if (msg.type === "error") {
      showToast(msg.payload?.message || "Hub error", "error");
    }
  };

  ws.onclose = () => {
    pill.textContent = "WS: Reconnecting...";
    pill.className = "hw-pill warn";
    setTimeout(connectDashboardWs, 1500);
  };
}

/* --- Wire Controls & Hotkeys --- */
function wireControls() {
  // Switcher bar
  document.querySelectorAll(".pgm-btn").forEach((btn) => {
    btn.addEventListener("click", () => sendAction("switch_program", Number(btn.dataset.slot)));
  });
  document.getElementById("btnCut").addEventListener("click", () => sendAction("cut"));
  document.getElementById("chkAfv").addEventListener("change", (e) =>
    sendAction("set_afv", null, { enabled: e.target.checked })
  );
  const dispatchNotebookSaver = () => {
    const enabled = document.getElementById("chkNotebookSaver").checked;
    const inactiveFps = Number(document.getElementById("selNotebookFps").value);
    sendAction("set_notebook_saver", null, { enabled, inactive_fps: inactiveFps });
  };
  document.getElementById("chkNotebookSaver").addEventListener("change", dispatchNotebookSaver);
  document.getElementById("selNotebookFps").addEventListener("change", dispatchNotebookSaver);
  document.getElementById("btnInspectorProgram").addEventListener("click", () =>
    sendAction("switch_program", state.selectedSlot)
  );

  // Hotkeys 1-4 (Program Switch) and Space (CUT)
  document.addEventListener("keydown", (ev) => {
    const tag = (ev.target.tagName || "").toLowerCase();
    if (tag === "input" || tag === "select" || tag === "textarea") return;
    if (["1", "2", "3", "4"].includes(ev.key)) {
      ev.preventDefault();
      sendAction("switch_program", Number(ev.key));
    } else if (ev.code === "Space") {
      ev.preventDefault();
      sendAction("cut");
    }
  });

  // Inspector tabs
  document.querySelectorAll("#inspectorTabs .tab-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#inspectorTabs .tab-btn").forEach((b) => b.classList.remove("active"));
      document.querySelectorAll(".tab-pane").forEach((p) => p.classList.remove("active"));
      btn.classList.add("active");
      document.getElementById(`tab-${btn.dataset.tab}`).classList.add("active");
    });
  });

  // Lens switcher & Smooth Zoom slider
  document.querySelectorAll("#lensButtons button").forEach((btn) => {
    btn.addEventListener("click", () => sendAction("camera_control", state.selectedSlot, { lens: btn.dataset.lens }));
  });
  const ctrlZoom = document.getElementById("ctrlZoom");
  if (ctrlZoom) {
    let lastZoomSend = 0;
    ctrlZoom.addEventListener("input", (e) => {
      const z = Number(e.target.value);
      document.getElementById("valZoom").textContent = `${z.toFixed(1)}x`;
      const now = Date.now();
      if (now - lastZoomSend >= 80) {
        lastZoomSend = now;
        sendAction("camera_control", state.selectedSlot, { zoom_ratio: z });
      }
    });
    ctrlZoom.addEventListener("change", (e) => {
      const z = Number(e.target.value);
      document.getElementById("valZoom").textContent = `${z.toFixed(1)}x`;
      sendAction("camera_control", state.selectedSlot, { zoom_ratio: z });
    });
  }

  // App Update header pill click -> download latest APK or notify
  const appPill = document.getElementById("pillAppUpdate");
  if (appPill) {
    appPill.addEventListener("click", () => {
      const upd = state.full?.app_update;
      if (upd?.apkAvailable) {
        showToast(`Downloading Android APK v${upd.versionName} (build ${upd.versionCode})...`, "info");
        window.open("/api/app/download", "_blank");
      } else {
        showToast("No APK available yet. Build mobile_android or place APK in pc_hub/updates/.", "warning");
      }
    });
  }

  // Stream controls
  document.getElementById("ctrlResolution").addEventListener("change", (e) =>
    sendAction("stream_config", state.selectedSlot, { resolution: e.target.value })
  );
  document.getElementById("ctrlFps").addEventListener("change", (e) =>
    sendAction("stream_config", state.selectedSlot, { fps: Number(e.target.value) })
  );
  document.getElementById("ctrlCodec").addEventListener("change", (e) =>
    sendAction("stream_config", state.selectedSlot, { codec: e.target.value })
  );
  document.getElementById("ctrlTransport").addEventListener("change", (e) =>
    sendAction("stream_config", state.selectedSlot, { transport: e.target.value })
  );
  document.getElementById("ctrlBitrate").addEventListener("input", (e) => {
    document.getElementById("valBitrate").textContent = `${e.target.value} Mbps`;
  });
  document.getElementById("ctrlBitrate").addEventListener("change", (e) =>
    sendAction("stream_config", state.selectedSlot, { bitrate_mbps: Number(e.target.value) })
  );

  // EIS & Transform
  document.getElementById("ctrlEis").addEventListener("change", (e) =>
    sendAction("camera_control", state.selectedSlot, { eis: e.target.value })
  );
  document.getElementById("ctrlOrientation").addEventListener("change", (e) =>
    sendAction("camera_control", state.selectedSlot, { orientation: e.target.value })
  );
  document.getElementById("ctrlRotate").addEventListener("change", (e) =>
    sendAction("camera_control", state.selectedSlot, { rotate: Number(e.target.value) })
  );
  document.getElementById("ctrlFlipH").addEventListener("change", (e) =>
    sendAction("camera_control", state.selectedSlot, { flip_h: e.target.checked })
  );
  document.getElementById("ctrlFlipV").addEventListener("change", (e) =>
    sendAction("camera_control", state.selectedSlot, { flip_v: e.target.checked })
  );

  // Color grading
  const wireColor = (id, valId, key) => {
    const el = document.getElementById(id);
    el.addEventListener("input", (e) => {
      document.getElementById(valId).textContent = Number(e.target.value).toFixed(2);
      sendAction("color_adjust", state.selectedSlot, { [key]: Number(e.target.value) });
    });
  };
  wireColor("ctrlBrightness", "valBrightness", "brightness");
  wireColor("ctrlContrast", "valContrast", "contrast");
  wireColor("ctrlSaturation", "valSaturation", "saturation");
  wireColor("ctrlGamma", "valGamma", "gamma");
  document.getElementById("btnResetColor").addEventListener("click", () =>
    sendAction("color_adjust", state.selectedSlot, { brightness: 1.0, contrast: 1.0, saturation: 1.0, gamma: 1.0 })
  );

  // Locks
  document.getElementById("btnAeLock").addEventListener("click", () => {
    const s = getSlot(state.selectedSlot);
    if (s) sendAction("camera_control", state.selectedSlot, { locks: { ae_lock: !s.config.camera.locks.ae_lock } });
  });
  document.getElementById("btnAwbLock").addEventListener("click", () => {
    const s = getSlot(state.selectedSlot);
    if (s) sendAction("camera_control", state.selectedSlot, { locks: { awb_lock: !s.config.camera.locks.awb_lock } });
  });
  document.getElementById("btnAfLock").addEventListener("click", () => {
    const s = getSlot(state.selectedSlot);
    if (s) sendAction("camera_control", state.selectedSlot, { locks: { af_lock: !s.config.camera.locks.af_lock } });
  });

  // Manual Exposure / Focus / WB
  document.querySelectorAll("#expModeButtons button").forEach((b) =>
    b.addEventListener("click", () =>
      sendAction("camera_control", state.selectedSlot, { exposure: { mode: b.dataset.mode } })
    )
  );
  document.getElementById("ctrlIso").addEventListener("input", (e) => {
    document.getElementById("valIso").textContent = e.target.value;
    sendAction("camera_control", state.selectedSlot, { exposure: { mode: "manual", iso: Number(e.target.value) } });
  });
  document.getElementById("ctrlShutter").addEventListener("change", (e) =>
    sendAction("camera_control", state.selectedSlot, { exposure: { mode: "manual", shutter_us: Number(e.target.value) } })
  );
  document.getElementById("ctrlEv").addEventListener("input", (e) => {
    document.getElementById("valEv").textContent = Number(e.target.value).toFixed(1);
    sendAction("camera_control", state.selectedSlot, { exposure: { ev: Number(e.target.value) } });
  });

  document.querySelectorAll("#focusModeButtons button").forEach((b) =>
    b.addEventListener("click", () =>
      sendAction("camera_control", state.selectedSlot, { focus: { mode: b.dataset.mode } })
    )
  );
  document.getElementById("ctrlFocus").addEventListener("input", (e) => {
    document.getElementById("valFocus").textContent = Number(e.target.value).toFixed(2);
    sendAction("camera_control", state.selectedSlot, { focus: { mode: "manual", distance: Number(e.target.value) } });
  });
  document.getElementById("btnArmTapFocus").addEventListener("click", () => setTapFocusArmed(!state.tapFocusArmed));

  document.querySelectorAll("#wbModeButtons button").forEach((b) =>
    b.addEventListener("click", () =>
      sendAction("camera_control", state.selectedSlot, { white_balance: { mode: b.dataset.mode } })
    )
  );
  document.getElementById("ctrlKelvin").addEventListener("input", (e) => {
    document.getElementById("valKelvin").textContent = `${e.target.value} K`;
    sendAction("camera_control", state.selectedSlot, { white_balance: { mode: "manual", kelvin: Number(e.target.value) } });
  });
  document.getElementById("ctrlTint").addEventListener("input", (e) => {
    document.getElementById("valTint").textContent = e.target.value;
    sendAction("camera_control", state.selectedSlot, { white_balance: { tint: Number(e.target.value) } });
  });

  // Audio & Sync
  document.getElementById("btnAudioMute").addEventListener("click", () => {
    const s = getSlot(state.selectedSlot);
    if (s) sendAction("audio_config", state.selectedSlot, { muted: !s.config.audio.muted });
  });
  document.getElementById("ctrlAudioInput").addEventListener("change", (e) =>
    sendAction("audio_config", state.selectedSlot, { input: e.target.value })
  );
  document.getElementById("ctrlAudioFallback").addEventListener("change", (e) =>
    sendAction("audio_config", state.selectedSlot, { fallback_policy: e.target.value })
  );
  document.getElementById("ctrlSyncOffset").addEventListener("input", (e) => {
    document.getElementById("valSyncOffset").textContent = `${e.target.value} ms`;
    sendAction("audio_config", state.selectedSlot, { sync_offset_ms: Number(e.target.value) });
  });
  document.getElementById("btnResetSync").addEventListener("click", () =>
    sendAction("audio_config", state.selectedSlot, { sync_offset_ms: 0 })
  );
  document.getElementById("ctrlAudioGain").addEventListener("input", (e) => {
    document.getElementById("valAudioGain").textContent = `${Number(e.target.value).toFixed(1)} dB`;
    sendAction("audio_config", state.selectedSlot, { gain_db: Number(e.target.value) });
  });

  // Power & Transport
  document.getElementById("ctrlStealth").addEventListener("change", (e) =>
    sendAction("power_control", state.selectedSlot, { stealth_black_screen: e.target.checked })
  );
  document.getElementById("ctrlStandby").addEventListener("change", (e) =>
    sendAction("power_control", state.selectedSlot, { standby_sleep: e.target.checked })
  );
  document.getElementById("ctrlTransportPref").addEventListener("change", (e) =>
    sendAction("transport_preference", state.selectedSlot, { transport_preference: e.target.value })
  );

  // Profiles
  document.getElementById("btnLoadProfile").addEventListener("click", () => {
    const name = document.getElementById("profileSelect").value;
    if (name) sendAction("load_profile", null, { name });
  });
  document.getElementById("btnSaveProfile").addEventListener("click", () => {
    const name = document.getElementById("profileSelect").value || "default";
    sendAction("save_profile", null, { name, description: "Saved from OmniCam Dashboard" });
  });
  document.getElementById("btnSaveAsProfile").addEventListener("click", () => {
    const name = prompt("Enter new profile name (e.g., podcast_4cam):");
    if (name && name.trim()) {
      sendAction("save_profile", null, { name: name.trim(), description: "Custom OmniCam profile" });
    }
  });

  // OBS Modal & Event Log Drawer
  document.getElementById("btnObsModal").addEventListener("click", openObsModal);
  document.getElementById("btnCloseObsModal").addEventListener("click", () =>
    document.getElementById("obsModal").classList.add("hidden")
  );
  document.getElementById("obsModal").addEventListener("click", (e) => {
    if (e.target.id === "obsModal") e.target.classList.add("hidden");
  });

  document.getElementById("btnToggleEvents").addEventListener("click", () =>
    document.getElementById("eventDrawer").classList.toggle("hidden")
  );
  document.getElementById("btnCloseEvents").addEventListener("click", () =>
    document.getElementById("eventDrawer").classList.add("hidden")
  );
}

buildCameraGrid();
wireControls();
connectDashboardWs();
