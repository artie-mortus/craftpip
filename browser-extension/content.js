(() => {
  const BRIDGE = "http://127.0.0.1:25580";
  const BTN_ID = "craftpip-yt-button";

  let needFrames = true;
  let targetW = 426;
  let targetH = 240;
  let targetFps = 24;
  let minecraftConnected = false;
  let frameInFlight = false;
  let lastFrameSentAt = 0;
  let lastSyncSentAt = 0;

  const canvas = document.createElement("canvas");
  const ctx = canvas.getContext("2d", { alpha: false, willReadFrequently: false });

  function getVideo() {
    return document.querySelector("video.html5-main-video") || document.querySelector("video");
  }

  function getVideoId() {
    const params = new URLSearchParams(window.location.search);
    let id = params.get("v") || "";
    if (!id && window.location.pathname.startsWith("/shorts/")) {
      id = window.location.pathname.split("/")[2] || "";
    }
    if (!id && window.location.pathname.startsWith("/live/")) {
      id = window.location.pathname.split("/")[2] || "";
    }
    return id;
  }

  function parseTimeLabel(text) {
    if (!text) return 0;
    const parts = text.trim().split(":").map(Number);
    if (parts.some(Number.isNaN)) return 0;
    if (parts.length === 2) return parts[0] * 60 + parts[1];
    if (parts.length === 3) return parts[0] * 3600 + parts[1] * 60 + parts[2];
    return 0;
  }

  function extractChapters(duration) {
    const items = document.querySelectorAll("ytd-macro-markers-list-item-renderer");
    if (!items || items.length === 0) return [];
    const list = [];
    items.forEach((el) => {
      const titleEl = el.querySelector("h4.macro-markers") || el.querySelector("#details h4");
      const timeEl = el.querySelector("#time");
      const title = titleEl ? titleEl.textContent.trim() : "";
      const start = timeEl ? parseTimeLabel(timeEl.textContent) : -1;
      if (title && start >= 0) {
        list.push({ start, end: duration || 0, title });
      }
    });
    for (let i = 0; i < list.length - 1; i++) {
      list[i].end = list[i + 1].start;
    }
    return list;
  }

  function extractVideoInfo() {
    const video = getVideo();
    const videoId = getVideoId();
    if (!videoId || !video) return null;

    const titleEl =
      document.querySelector("h1.ytd-watch-metadata yt-formatted-string") ||
      document.querySelector("h1.title") ||
      document.querySelector("meta[name='title']");
    const title = titleEl
      ? (titleEl.textContent || titleEl.getAttribute("content") || "").trim()
      : document.title.replace(/\s*-\s*YouTube$/, "").trim();

    const channelEl =
      document.querySelector("ytd-channel-name #text a") ||
      document.querySelector("#owner-name a") ||
      document.querySelector("link[itemprop='name']");
    const channel = channelEl
      ? (channelEl.textContent || channelEl.getAttribute("content") || "").trim()
      : "";

    const liveBadge = document.querySelector(".ytp-live-badge");
    const live = !!(liveBadge && liveBadge.offsetParent !== null);
    const dur = Number.isFinite(video.duration) ? Number(video.duration) : 0;
    const aspect = video.videoWidth > 0 && video.videoHeight > 0
      ? video.videoWidth / video.videoHeight
      : 16 / 9;

    const ccBtn = document.querySelector(".ytp-subtitles-button");
    const captions = ccBtn ? ccBtn.getAttribute("aria-pressed") === "true" : false;

    return {
      videoId,
      url: `https://www.youtube.com/watch?v=${videoId}`,
      title,
      channel,
      position: Number(video.currentTime || 0),
      duration: dur,
      playing: !video.paused && !video.ended,
      ended: !!video.ended,
      live,
      aspect,
      captions,
      loop: !!video.loop,
      chapters: extractChapters(dur)
    };
  }

  function applyDirectives(resp) {
    if (!resp || !resp.ok) return;
    minecraftConnected = true;
    needFrames = resp.needFrames !== false;
    if (typeof resp.targetW === "number" && resp.targetW >= 120) targetW = resp.targetW;
    if (typeof resp.targetH === "number" && resp.targetH >= 80) targetH = resp.targetH;
    if (typeof resp.fps === "number" && resp.fps >= 10) targetFps = resp.fps;

    if (Array.isArray(resp.commands)) {
      for (const cmd of resp.commands) {
        executeCommand(cmd);
      }
    }
  }

  function executeCommand(cmd) {
    const video = getVideo();
    if (!cmd || !cmd.type) return;
    switch (cmd.type) {
      case "play":
        if (video) video.play().catch(() => {});
        break;
      case "pause":
        if (video) video.pause();
        break;
      case "seek":
        if (video && typeof cmd.value === "number") {
          video.currentTime = Math.max(0, cmd.value);
        }
        break;
      case "volume":
        if (video && typeof cmd.value === "number") {
          video.volume = Math.max(0, Math.min(1, cmd.value));
        }
        break;
      case "mute":
        if (video) video.muted = cmd.value >= 0.5;
        break;
      case "speed":
        if (video && typeof cmd.value === "number") {
          video.playbackRate = Math.max(0.25, Math.min(2.5, cmd.value));
        }
        break;
      case "loop":
        if (video) video.loop = cmd.value >= 0.5;
        break;
      case "cc": {
        const ccBtn = document.querySelector(".ytp-subtitles-button");
        if (ccBtn) {
          const wantOn = cmd.value >= 0.5;
          const isOn = ccBtn.getAttribute("aria-pressed") === "true";
          if (wantOn !== isOn) ccBtn.click();
        }
        break;
      }
      case "load": {
        const nextId = cmd.str;
        if (nextId && nextId !== getVideoId()) {
          const start = Math.round(cmd.value || 0);
          const url = `https://www.youtube.com/watch?v=${nextId}${start > 1 ? `&t=${start}s` : ""}`;
          window.location.href = url;
        } else if (video && typeof cmd.value === "number" && cmd.value > 0.5) {
          video.currentTime = cmd.value;
          video.play().catch(() => {});
        }
        break;
      }
    }
  }

  async function sendTelemetry(endpoint = "/sync") {
    const info = extractVideoInfo();
    if (!info) return;
    try {
      const res = await fetch(`${BRIDGE}${endpoint}`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(info)
      });
      if (res.ok) {
        applyDirectives(await res.json());
      } else {
        minecraftConnected = false;
      }
    } catch {
      minecraftConnected = false;
    }
  }

  async function captureAndSendFrame() {
    if (!minecraftConnected || !needFrames || frameInFlight) return;
    const video = getVideo();
    if (!video || video.readyState < 2 || video.videoWidth <= 0 || video.videoHeight <= 0) return;

    // Fit video aspect inside targetW x targetH
    const aspect = video.videoWidth / video.videoHeight;
    let cw = targetW;
    let ch = Math.round(cw / aspect);
    if (ch > targetH) {
      ch = targetH;
      cw = Math.round(ch * aspect);
    }
    cw = Math.max(120, cw & ~1);
    ch = Math.max(68, ch & ~1);

    if (canvas.width !== cw || canvas.height !== ch) {
      canvas.width = cw;
      canvas.height = ch;
    }

    frameInFlight = true;
    try {
      ctx.drawImage(video, 0, 0, cw, ch);
      const blob = await new Promise((resolve) => canvas.toBlob(resolve, "image/jpeg", 0.78));
      if (!blob) return;
      const res = await fetch(`${BRIDGE}/frame`, {
        method: "POST",
        headers: { "Content-Type": "image/jpeg" },
        body: blob
      });
      if (res.ok) {
        applyDirectives(await res.json());
      } else {
        minecraftConnected = false;
      }
    } catch {
      minecraftConnected = false;
    } finally {
      frameInFlight = false;
    }
  }

  function injectButton() {
    if (document.getElementById(BTN_ID)) return;
    const controls = document.querySelector(".ytp-right-controls");
    if (!controls) return;

    const btn = document.createElement("button");
    btn.id = BTN_ID;
    btn.className = "ytp-button";
    btn.title = "Watch in Minecraft PiP (CraftPiP)";
    btn.style.display = "inline-flex";
    btn.style.alignItems = "center";
    btn.style.justifyContent = "center";
    btn.innerHTML = `
      <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="2">
        <rect x="2" y="4" width="20" height="16" rx="2" stroke-opacity="0.85"/>
        <rect x="11" y="11" width="9" height="7" rx="1" fill="currentColor"/>
      </svg>
    `;
    btn.addEventListener("click", (e) => {
      e.preventDefault();
      e.stopPropagation();
      sendTelemetry("/handoff");
    });

    controls.insertBefore(btn, controls.firstChild);
  }

  // Inline Web Worker timer prevents Chromium/Firefox from throttling frame capture in background tabs
  function startTickLoop() {
    const tick = () => {
      const now = performance.now();
      if (now - lastSyncSentAt >= (minecraftConnected ? 450 : 1500)) {
        lastSyncSentAt = now;
        injectButton();
        sendTelemetry("/sync");
      }
      const frameInterval = 1000 / Math.max(10, targetFps);
      if (minecraftConnected && needFrames && now - lastFrameSentAt >= frameInterval) {
        lastFrameSentAt = now;
        captureAndSendFrame();
      }
    };

    try {
      const workerBlob = new Blob(["setInterval(() => postMessage(0), 25);"], { type: "application/javascript" });
      const worker = new Worker(URL.createObjectURL(workerBlob));
      worker.onmessage = tick;
    } catch {
      setInterval(tick, 33);
    }
  }

  startTickLoop();
})();
