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
        double targetPos = tab.estimatedCurrentPosition();

        if (isLinux && tab.playerName() != null && !tab.playerName().isBlank()) {
            poller.execute(() -> runCommand(List.of("playerctl", "-p", tab.playerName(), "pause"), 2));
        }

        if ((tab.url() != null && YouTubeService.isYouTubeUrl(tab.url()))
                || (tab.videoId() != null && !tab.videoId().isBlank())) {
            String id = !tab.videoId().isBlank() ? tab.videoId() : YouTubeService.extractVideoId(tab.url());
            String canonical = !tab.url().isBlank() ? tab.url() : ("https://www.youtube.com/watch?v=" + id);
            VideoItem item = new VideoItem(id, canonical, tab.title(), tab.channel(), tab.durationSeconds(), "", tab.live());
            player.playVideo(item, tab.live() ? 0.0 : targetPos);
            pulling.set(false);
            return;
        }

        player.showToast("Matching browser tab...");
        String q = tab.title() + (tab.channel().isBlank() ? "" : (" " + tab.channel()));
        YouTubeService.search(q, 5).whenComplete((results, err) -> {
            pulling.set(false);
            if (err != null || results == null || results.isEmpty()) {
                player.showToast("Could not match browser tab");
                return;
            }
            player.playVideo(results.getFirst(), tab.live() ? 0.0 : targetPos);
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
            httpServer.createContext("/status", this::handleStatus);
            httpServer.createContext("/handoff", this::handleHandoff);
            httpServer.createContext("/queue", this::handleQueue);
            httpServer.createContext("/control", this::handleControl);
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

    private void handleStatus(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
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

    private void handleHandoff(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        if (body == null) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        String url = getString(body, "url");
        String videoId = getString(body, "videoId");
        if (videoId.isBlank()) videoId = YouTubeService.extractVideoId(url);
        if (url.isBlank() && !videoId.isBlank()) url = "https://www.youtube.com/watch?v=" + videoId;
        if (videoId.isBlank()) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        VideoItem item = new VideoItem(videoId, url, getString(body, "title"),
                getString(body, "channel"), getDouble(body, "duration"), "", getBool(body, "live"));
        player.playVideo(item, getDouble(body, "position"));
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void handleQueue(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        if (body == null) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        String url = getString(body, "url");
        String videoId = getString(body, "videoId");
        if (videoId.isBlank()) videoId = YouTubeService.extractVideoId(url);
        if (videoId.isBlank()) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        String canonical = !url.isBlank() ? url : "https://www.youtube.com/watch?v=" + videoId;
        VideoItem item = new VideoItem(videoId, canonical, getString(body, "title"),
                getString(body, "channel"), getDouble(body, "duration"), "", getBool(body, "live"));
        player.enqueue(item);
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void handleControl(HttpExchange ex) throws IOException {
        if (handleCorsPreflight(ex)) return;
        JsonObject body = readJsonBody(ex);
        if (body == null) {
            sendJson(ex, 400, "{\"ok\":false}");
            return;
        }
        String action = getString(body, "action").toLowerCase(Locale.ROOT);
        Minecraft mc = Minecraft.getInstance();
        switch (action) {
            case "pause" -> player.setPaused(true);
            case "play" -> player.setPaused(false);
            case "toggle" -> player.togglePause();
            case "stop" -> player.stopPlayback();
            case "hide" -> {
                config.visible = false;
                config.save();
            }
            case "show" -> {
                config.visible = true;
                config.save();
            }
            case "theater" -> mc.execute(() -> CraftPipMod.getHudOverlay().toggleTheaterMode());
            case "audio_bar" -> player.setAudioOnlyBar(!config.audioOnlyBar);
            case "cc" -> player.toggleSubtitles();
            case "loop" -> player.toggleLoop();
            case "browser" -> sendBackToBrowser();
            case "volume" -> player.setVolume((int) Math.round(getDouble(body, "value")));
            case "seek" -> player.seekAbsolute(getDouble(body, "value"));
            case "open_menu" -> {
                String query = getString(body, "query");
                mc.execute(() -> {
                    PipBrowserScreen screen = new PipBrowserScreen(mc.gui.screen());
                    mc.gui.setScreen(screen);
                    if (!query.isBlank()) screen.triggerExternalSearch(query);
                });
            }
            case "open_settings" -> mc.execute(() -> mc.gui.setScreen(PipBrowserScreen.openSettings(mc.gui.screen())));
            case "close_menu" -> mc.execute(() -> {
                if (mc.gui.screen() instanceof PipBrowserScreen s) s.onClose();
            });
            default -> {
                sendJson(ex, 400, "{\"ok\":false,\"error\":\"unknown_action\"}");
                return;
            }
        }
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

    private static boolean handleCorsPreflight(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return true;
        }
        return false;
    }

    private static JsonObject readJsonBody(HttpExchange ex) {
        try {
            String str = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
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
                return el.getAsDouble();
            } catch (NumberFormatException ignored) {
            }
        }
        return 0.0;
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
