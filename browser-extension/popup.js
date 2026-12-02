const BRIDGE = "http://127.0.0.1:25580";

async function refresh() {
  const dot = document.getElementById("dot");
  const status = document.getElementById("status");
  const detail = document.getElementById("detail");
  try {
    const res = await fetch(`${BRIDGE}/status`);
    const data = await res.json();
    dot.classList.add("ok");
    if (data.active && data.title) {
      status.textContent = data.title;
      detail.textContent = `${data.paused ? "Paused" : "Streaming"} (${data.decodeWidth}x${data.decodeHeight})`;
    } else {
      status.textContent = "Connected to Minecraft";
      detail.textContent = "Click the PiP button on a YouTube video to play it in Minecraft.";
    }
  } catch {
    dot.classList.remove("ok");
    status.textContent = "Minecraft not detected";
    detail.textContent = "Launch Minecraft with CraftPiP installed.";
  }
}

document.getElementById("refresh").addEventListener("click", refresh);
refresh();
