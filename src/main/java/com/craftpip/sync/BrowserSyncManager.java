package com.craftpip.sync;

import com.craftpip.CraftPipMod;
import com.craftpip.config.PipConfig;
import com.craftpip.media.PipPlayerManager;
import com.craftpip.media.VideoItem;
import com.craftpip.media.YouTubeService;
import com.craftpip.ui.PipBrowserScreen;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Util;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional browser sync & local HTTP control bridge (127.0.0.1:25580).
 * Nothing from the browser is ever required for CraftPiP to work standalone inside Minecraft.
 */
public final class BrowserSyncManager {
    public record BrowserTabInfo(
            String playerName,
            String videoId,
            String url,
            String title,
            String channel,
            double positionSeconds,
            double durationSeconds,
            boolean playing,
            boolean live,
            long updatedAtMs
    ) {
        public boolean isFresh() {
            return (System.currentTimeMillis() - updatedAtMs) < 12_000L;
        }

        public double estimatedCurrentPosition() {
            if (!playing) return positionSeconds;
            double elapsed = (System.currentTimeMillis() - updatedAtMs) / 1000.0;
            double est = positionSeconds + Math.max(0.0, elapsed);
            return durationSeconds > 0 ? Math.min(durationSeconds, est) : est;
        }
    }

    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final Set<String> ALLOWED_WEB_ORIGINS = Set.of(
            "https://www.youtube.com", "https://m.youtube.com", "https://music.youtube.com"
    );

    private static final List<String> BROWSER_PLAYERS = List.of(
            "chromium", "chrome", "firefox", "brave", "vivaldi", "edge", "zen", "librewolf", "opera", "ardia", "floorp"
    );

    private final PipConfig config;
    private final PipPlayerManager player;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "CraftPiP-BrowserSync");
        t.setDaemon(true);
        return t;
    });

    private HttpServer httpServer;
    private volatile BrowserTabInfo latestTab;
    private final AtomicBoolean pulling = new AtomicBoolean(false);
    private final boolean isLinux = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");

    public BrowserSyncManager(PipConfig config, PipPlayerManager player) {
        this.config = config;
        this.player = player;
    }

    public void start() {
        startHttpBridge();
        if (isLinux) {
            poller.scheduleWithFixedDelay(this::pollMpris, 2, 3, TimeUnit.SECONDS);
        }
    }

    public void shutdown() {
        poller.shutdownNow();
        if (httpServer != null) {
            try {
                httpServer.stop(0);
            } catch (Exception ignored) {
            }
            httpServer = null;
        }
    }

    public BrowserTabInfo getDetectedTab() {
        BrowserTabInfo info = latestTab;
        return (info != null && info.isFresh()) ? info : null;
    }

    public void pullDetectedTab() {
        BrowserTabInfo tab = getDetectedTab();
        if (tab == null) {
            player.showToast("No browser YouTube tab detected");
            return;
        }
        pullTab(tab);
    }

    public void pullTab(BrowserTabInfo tab) {
        if (tab == null || !pulling.compareAndSet(false, true)) return;
        boolean asyncSearch = false;
        try {
            double targetPos = tab.estimatedCurrentPosition();
            String tabUrl = tab.url() == null ? "" : tab.url();
            String tabTitle = tab.title() == null ? "" : tab.title();
            String tabChannel = tab.channel() == null ? "" : tab.channel();

            if (isLinux && tab.playerName() != null && !tab.playerName().isBlank()) {
                poller.execute(() -> runCommand(List.of("playerctl", "-p", tab.playerName(), "pause"), 2));
            }

            String id = YouTubeService.isValidVideoId(tab.videoId()) ? tab.videoId() : YouTubeService.extractVideoId(tabUrl);
            if (YouTubeService.isValidVideoId(id)) {
                String canonical = YouTubeService.isYouTubeUrl(tabUrl) ? tabUrl : ("https://www.youtube.com/watch?v=" + id);
                VideoItem item = new VideoItem(id, canonical, tabTitle, tabChannel, tab.durationSeconds(), "", tab.live());
                player.playVideo(item, tab.live() ? 0.0 : targetPos);
                return;
            }
            if (tabTitle.isBlank()) {
                player.showToast("Could not match browser tab");
                return;
            }

            player.showToast("Matching browser tab...");
            String q = tabTitle + (tabChannel.isBlank() ? "" : (" " + tabChannel));
            asyncSearch = true;
            searchAndPlay(q, tab.live() ? 0.0 : targetPos);
        } finally {
            if (!asyncSearch) pulling.set(false);
        }
    }

    private void searchAndPlay(String q, double targetPos) {
        YouTubeService.search(q, 5).whenComplete((results, err) -> {
            pulling.set(false);
            if (err != null || results == null || results.isEmpty()) {
                player.showToast("Could not match browser tab");
                return;
            }
            player.playVideo(results.getFirst(), targetPos);
        });
    }

    public void sendBackToBrowser() {
        VideoItem cur = player.getCurrentVideo();
        if (cur == null) {
            player.showToast("No active video");
            return;
        }
        double pos = Math.max(0.0, player.getPositionSeconds());
        String vidId = (cur.videoId != null && !cur.videoId.isBlank())
                ? cur.videoId
                : YouTubeService.extractVideoId(cur.canonicalUrl());
        String baseUrl = !vidId.isBlank()
                ? ("https://www.youtube.com/watch?v=" + vidId)
                : cur.canonicalUrl();
        long sec = Math.round(pos);
        String timedUrl = (!cur.live && sec > 1 && baseUrl.contains("watch?v="))
                ? (baseUrl + "&t=" + sec + "s")
                : baseUrl;

        player.setPaused(true);
        try {
            Util.getPlatform().openUri(timedUrl);
            player.showToast("Opened in browser @ " + VideoItem.formatDuration(pos));
        } catch (Exception e) {
            CraftPipMod.LOGGER.warn("Failed to open browser URL", e);
        }
    }

    private void startHttpBridge() {
        try {
            httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", config.bridgePort), 0);
            httpServer.createContext("/status", guarded(this::handleStatus, false));
            httpServer.createContext("/sync", guarded(this::handleSync, true));
            httpServer.createContext("/handoff", guarded(this::handleHandoff, true));
            httpServer.createContext("/queue", guarded(this::handleQueue, true));
            httpServer.createContext("/control", guarded(this::handleControl, true));
            httpServer.setExecutor(Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "CraftPiP-BridgeHttp");
                t.setDaemon(true);
                return t;
            }));
            httpServer.start();
        } catch (IOException e) {
            CraftPipMod.LOGGER.debug("Optional local bridge port {} busy: {}", config.bridgePort, e.getMessage());
        }
    }

    private interface ExchangeHandler {
        void handle(HttpExchange ex) throws IOException;
    }

    /**
     * Every request passes through here. The bridge listens on loopback, but any web page the user
     * visits can still send requests to it, so requests are only served when:
     * the Host header names loopback (blocks DNS rebinding), the Origin is absent, YouTube, or a
     * browser extension (blocks cross-site requests), and state-changing endpoints are called with POST.
     */
    private com.sun.net.httpserver.HttpHandler guarded(ExchangeHandler handler, boolean mutating) {
        return ex -> {
            try {
                if (!isLoopbackHost(ex.getRequestHeaders().getFirst("Host"))) {
                    sendJson(ex, 403, "{\"ok\":false,\"error\":\"forbidden_host\"}");
                    return;
                }
                String origin = ex.getRequestHeaders().getFirst("Origin");
                if (!isAllowedOrigin(origin)) {
                    sendJson(ex, 403, "{\"ok\":false,\"error\":\"forbidden_origin\"}");
                    return;
                }
                if (origin != null) {
                    ex.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
                    ex.getResponseHeaders().set("Vary", "Origin");
                }
                String method = ex.getRequestMethod();
                if ("OPTIONS".equalsIgnoreCase(method)) {
                    ex.getResponseHeaders().set("Access-Control-Allow-Methods", mutating ? "POST, OPTIONS" : "GET, OPTIONS");
                    ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
                    ex.getResponseHeaders().set("Access-Control-Allow-Private-Network", "true");
                    ex.sendResponseHeaders(204, -1);
                    ex.close();
                    return;
                }
                if (mutating ? !"POST".equalsIgnoreCase(method) : !"GET".equalsIgnoreCase(method)) {
                    sendJson(ex, 405, "{\"ok\":false,\"error\":\"method_not_allowed\"}");
                    return;
                }
                handler.handle(ex);
            } catch (Exception e) {
                CraftPipMod.LOGGER.debug("Bridge request failed: {}", e.getMessage());
                try {
                    sendJson(ex, 500, "{\"ok\":false}");
                } catch (Exception ignored) {
                    ex.close();
                }
            }
        };
    }

    private boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        String port = ":" + config.bridgePort;
        return h.equals("127.0.0.1" + port) || h.equals("localhost" + port)
                || h.equals("127.0.0.1") || h.equals("localhost");
    }

    private static boolean isAllowedOrigin(String origin) {
        if (origin == null) return true; // Non-browser clients (curl, scripts) send no Origin.
        String o = origin.trim().toLowerCase(Locale.ROOT);
        return ALLOWED_WEB_ORIGINS.contains(o)
                || o.startsWith("chrome-extension://")
                || o.startsWith("moz-extension://")
                || o.startsWith("safari-web-extension://");
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        JsonObject resp = new JsonObject();
        resp.addProperty("app", "CraftPiP");
        resp.addProperty("engineReady", com.craftpip.media.MediaInstaller.isEngineReady());
        resp.addProperty("installing", com.craftpip.media.MediaInstaller.isInstalling());
        resp.addProperty("installProgress", com.craftpip.media.MediaInstaller.getInstallProgress());
        resp.addProperty("installStatus", com.craftpip.media.MediaInstaller.getInstallStatus());
        resp.addProperty("active", player.isActive());
        resp.addProperty("hasVideoFrame", player.hasVideoFrame());
        resp.addProperty("loading", player.isLoading());
        resp.addProperty("error", player.getErrorMessage());
        resp.addProperty("paused", player.isPaused());
        resp.addProperty("position", player.getPositionSeconds());
        resp.addProperty("duration", player.getDurationSeconds());
        resp.addProperty("decodeWidth", player.getDecodeWidth());
        resp.addProperty("decodeHeight", player.getDecodeHeight());
        resp.addProperty("videoAspect", player.getVideoAspect());
        resp.addProperty("audioOnlyBar", config.audioOnlyBar);
        resp.addProperty("theaterMode", CraftPipMod.getHudOverlay() != null && CraftPipMod.getHudOverlay().isTheaterMode());
        VideoItem cur = player.getCurrentVideo();
        if (cur != null) {
            resp.addProperty("videoId", cur.videoId);
            resp.addProperty("title", cur.title);
            resp.addProperty("channel", cur.channel);
            resp.addProperty("url", cur.canonicalUrl());
        }
        sendJson(ex, 200, resp.toString());
    }

    /**
     * Builds a VideoItem from a bridge request body, or returns null when it names no valid YouTube video.
     * The stored URL is always rebuilt from the video ID so request data never reaches yt-dlp directly.
     */
    private static VideoItem videoFromBody(JsonObject body) {
        String videoId = getString(body, "videoId");
        if (!YouTubeService.isValidVideoId(videoId)) videoId = YouTubeService.extractVideoId(getString(body, "url"));
        if (!YouTubeService.isValidVideoId(videoId)) return null;
        return new VideoItem(videoId, "https://www.youtube.com/watch?v=" + videoId,
                limit(getString(body, "title"), 300), limit(getString(body, "channel"), 120),
                getDouble(body, "duration"), "", getBool(body, "live"));
    }

    /**
     * Telemetry from the companion extension. Records the open YouTube tab so the pull key and
     * the in-game banner work on every OS, not only Linux with MPRIS.
     */
    private void handleSync(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        VideoItem item = body == null ? null : videoFromBody(body);
        if (item == null) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        latestTab = new BrowserTabInfo("", item.videoId, item.url, item.title, item.channel,
                getDouble(body, "position"), item.durationSeconds, getBool(body, "playing"), item.live,
                System.currentTimeMillis());
        sendJson(ex, 200, "{\"ok\":true,\"needFrames\":false}");
    }

    private void handleHandoff(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        VideoItem item = body == null ? null : videoFromBody(body);
        if (item == null) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        double position = item.live ? 0.0 : getDouble(body, "position");
        player.playVideo(item, position);
        sendJson(ex, 200, "{\"ok\":true,\"needFrames\":false}");
    }

    private void handleQueue(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        VideoItem item = body == null ? null : videoFromBody(body);
        if (item == null) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        player.enqueue(item);
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void handleControl(HttpExchange ex) throws IOException {
        JsonObject body = readJsonBody(ex);
        if (body == null) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        String action = getString(body, "action").toLowerCase(Locale.ROOT);
        double value = getDouble(body, "value");
        Minecraft mc = Minecraft.getInstance();
        // All actions run on the client thread, like keybinds and commands, so config and screens
        // are never touched from the HTTP worker threads.
        Runnable task = switch (action) {
            case "pause" -> () -> player.setPaused(true);
            case "play" -> () -> player.setPaused(false);
            case "toggle" -> player::togglePause;
            case "stop" -> player::stopPlayback;
            case "hide" -> () -> {
                config.visible = false;
                config.save();
            };
            case "show" -> () -> {
                config.visible = true;
                config.save();
            };
            case "theater" -> () -> {
                if (CraftPipMod.getHudOverlay() != null) CraftPipMod.getHudOverlay().toggleTheaterMode();
            };
            case "audio_bar" -> () -> player.setAudioOnlyBar(!config.audioOnlyBar);
            case "cc" -> player::toggleSubtitles;
            case "loop" -> player::toggleLoop;
            case "browser" -> this::sendBackToBrowser;
            case "volume" -> () -> player.setVolume((int) Math.round(value));
            case "seek" -> () -> player.seekAbsolute(value);
            case "open_menu" -> {
                String query = limit(getString(body, "query"), 200);
                yield () -> {
                    PipBrowserScreen screen = new PipBrowserScreen(mc.gui.screen());
                    mc.gui.setScreen(screen);
                    if (!query.isBlank()) screen.triggerExternalSearch(query);
                };
            }
            case "open_settings" -> () -> mc.gui.setScreen(PipBrowserScreen.openSettings(mc.gui.screen()));
            case "close_menu" -> () -> {
                if (mc.gui.screen() instanceof PipBrowserScreen s) s.onClose();
            };
            default -> null;
        };
        if (task == null) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"unknown_action\"}");
            return;
        }
        mc.execute(task);
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void pollMpris() {
        String listOut = runCommand(List.of("playerctl", "-l"), 2);
        if (listOut == null || listOut.isBlank()) return;

        BrowserTabInfo best = null;
        for (String line : listOut.split("\\R")) {
            String name = line.trim();
            if (name.isEmpty() || !isBrowserPlayer(name)) continue;
            String meta = runCommand(List.of(
                    "playerctl", "-p", name, "metadata",
                    "--format", "{{status}}\t{{xesam:title}}\t{{xesam:artist}}\t{{mpris:length}}\t{{position}}\t{{xesam:url}}"
            ), 2);
            if (meta == null || meta.isBlank()) continue;
            String[] parts = meta.split("\t", -1);
            if (parts.length < 5) continue;
            String status = parts[0].trim();
            String title = parts[1].trim();
            String artist = parts[2].trim();
            double lengthSec = parseMicros(parts[3]);
            double posSec = parseMicros(parts[4]);
            String url = parts.length >= 6 ? parts[5].trim() : "";
            if (title.isEmpty()) continue;
            if (!url.isEmpty() && !YouTubeService.isYouTubeUrl(url)) continue;

            boolean playing = "Playing".equalsIgnoreCase(status);
            String videoId = YouTubeService.extractVideoId(url);
            BrowserTabInfo candidate = new BrowserTabInfo(
                    name, videoId, url, title, artist, posSec, lengthSec, playing, lengthSec <= 0, System.currentTimeMillis()
            );
            if (best == null || (candidate.playing() && !best.playing())) best = candidate;
        }
        if (best != null) latestTab = best;
    }

    private static boolean isBrowserPlayer(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String p : BROWSER_PLAYERS) {
            if (lower.startsWith(p)) return true;
        }
        return false;
    }

    private static double parseMicros(String raw) {
        if (raw == null || raw.isBlank()) return 0.0;
        try {
            return Long.parseLong(raw.trim()) / 1_000_000.0;
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static String runCommand(List<String> cmd, int timeoutSec) {
        Process proc = null;
        try {
            proc = new ProcessBuilder(cmd)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            Process running = proc;
            Thread.ofVirtual().start(() -> {
                try {
                    if (!running.waitFor(timeoutSec, TimeUnit.SECONDS)) running.destroyForcibly();
                } catch (InterruptedException ignored) {
                    running.destroyForcibly();
                }
            });
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!sb.isEmpty()) sb.append('\n');
                    sb.append(line);
                }
            }
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return null;
            }
            return proc.exitValue() == 0 ? sb.toString() : null;
        } catch (Exception e) {
            if (proc != null) proc.destroyForcibly();
            return null;
        }
    }

    private static JsonObject readJsonBody(HttpExchange ex) {
        try {
            byte[] raw = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
            if (raw.length > MAX_BODY_BYTES) return null;
            String str = new String(raw, StandardCharsets.UTF_8);
            JsonElement el = JsonParser.parseString(str);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        } finally {
            ex.close();
        }
    }

    private static String getString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && !el.isJsonNull() && el.isJsonPrimitive()) ? el.getAsString() : "";
    }

    private static double getDouble(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && !el.isJsonNull() && el.isJsonPrimitive()) {
            try {
                double d = el.getAsDouble();
                return Double.isFinite(d) ? d : 0.0;
            } catch (NumberFormatException ignored) {
            }
        }
        return 0.0;
    }

    private static String limit(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean getBool(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && !el.isJsonNull() && el.isJsonPrimitive()) {
            try {
                return el.getAsBoolean();
            } catch (Exception ignored) {
            }
        }
        return false;
    }
}
