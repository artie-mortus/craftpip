(() => {
  const BRIDGE = "http://127.0.0.1:25580";
  const BTN_ID = "craftpip-yt-button";

  let minecraftConnected = false;
  let lastSyncSentAt = 0;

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
    minecraftConnected = !!(resp && resp.ok);
  }

  async function sendTelemetry(endpoint = "/sync") {
    const info = extractVideoInfo();
    if (!info) return false;
    try {
      const res = await fetch(`${BRIDGE}${endpoint}`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(info)
      });
      if (res.ok) {
        applyDirectives(await res.json());
        return minecraftConnected;
      }
      minecraftConnected = false;
    } catch {
      minecraftConnected = false;
    }
    return false;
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
    // Built with DOM calls instead of innerHTML, which YouTube's Trusted Types policy can block.
    const SVG_NS = "http://www.w3.org/2000/svg";
    const svg = document.createElementNS(SVG_NS, "svg");
    for (const [k, v] of Object.entries({ viewBox: "0 0 24 24", width: "22", height: "22", fill: "none", stroke: "currentColor", "stroke-width": "2" })) {
      svg.setAttribute(k, v);
    }
    const outer = document.createElementNS(SVG_NS, "rect");
    for (const [k, v] of Object.entries({ x: "2", y: "4", width: "20", height: "16", rx: "2", "stroke-opacity": "0.85" })) {
      outer.setAttribute(k, v);
    }
    const inner = document.createElementNS(SVG_NS, "rect");
    for (const [k, v] of Object.entries({ x: "11", y: "11", width: "9", height: "7", rx: "1", fill: "currentColor" })) {
      inner.setAttribute(k, v);
    }
    svg.append(outer, inner);
    btn.append(svg);
    btn.addEventListener("click", async (e) => {
      e.preventDefault();
      e.stopPropagation();
      if (await sendTelemetry("/handoff")) {
        const video = getVideo();
        if (video) video.pause();
      }
    });

    controls.insertBefore(btn, controls.firstChild);
  }

  // Inline Web Worker timer keeps telemetry fresh in background tabs, where page timers get throttled
  function startTickLoop() {
    const tick = () => {
      const now = performance.now();
      if (now - lastSyncSentAt >= (minecraftConnected ? 2000 : 5000)) {
        lastSyncSentAt = now;
        injectButton();
        sendTelemetry("/sync");
      }
    };

    try {
      const workerBlob = new Blob(["setInterval(() => postMessage(0), 250);"], { type: "application/javascript" });
      const worker = new Worker(URL.createObjectURL(workerBlob));
      worker.onmessage = tick;
    } catch {
      setInterval(tick, 500);
    }
  }

  startTickLoop();
})();
