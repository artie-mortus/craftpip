package com.craftpip.media;

import com.craftpip.CraftPipMod;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java YouTube search & oEmbed resolver, plus standalone stream/chapter/caption resolver
 * backed by yt-dlp (auto-installable in-game via MediaInstaller).
 */
public final class YouTubeService {
    public record ResolvedStream(
            String videoId,
            String title,
            String channel,
            String videoStreamUrl,
            String audioStreamUrl,
            String userAgent,
            int sourceWidth,
            int sourceHeight,
            double durationSeconds,
            boolean live,
            List<Chapter> chapters,
            String captionVttUrl
    ) {
        public double aspect() {
            if (sourceWidth > 0 && sourceHeight > 0) {
                return (double) sourceWidth / sourceHeight;
            }
            return 16.0 / 9.0;
        }
    }

    private static final Pattern YT_VIDEO_ID = Pattern.compile(
            "(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|shorts/|live/|embed/)|youtu\\.be/)([A-Za-z0-9_-]{11})"
    );
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern YT_URL = Pattern.compile(
            "^https?://(?:www\\.|m\\.|music\\.)?(?:youtube\\.com|youtu\\.be)/.+",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern INITIAL_DATA_PATTERN = Pattern.compile(
            "var ytInitialData\\s*=\\s*(\\{.*?\\});</script>",
            Pattern.DOTALL
    );

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "CraftPiP-YouTube");
        t.setDaemon(true);
        return t;
    });

    private YouTubeService() {
    }

    public static boolean isYouTubeUrl(String input) {
        if (input == null) return false;
        String trimmed = input.trim();
        // Reject whitespace and control characters so a URL can never smuggle extra arguments or headers.
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) <= ' ') return false;
        }
        return YT_URL.matcher(trimmed).matches();
    }

    public static boolean isValidVideoId(String id) {
        return id != null && VIDEO_ID.matcher(id).matches();
    }

    /**
     * Kills a child process that is still running after the timeout. Reading a process's stdout
     * blocks until it exits, so a waitFor() placed after the read loop can never enforce a timeout.
     */
    static void killAfter(Process proc, long timeoutSec) {
        Thread.ofVirtual().start(() -> {
            try {
                if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                proc.destroyForcibly();
            }
        });
    }

    public static String extractVideoId(String url) {
        if (url == null) return "";
        Matcher m = YT_VIDEO_ID.matcher(url.trim());
        return m.find() ? m.group(1) : "";
    }

    /**
     * Pure-Java YouTube search (works even before installing the media engine).
     */
    public static CompletableFuture<List<VideoItem>> search(String query, int maxResults) {
        String clean = query == null ? "" : query.trim();
        if (clean.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        int limit = Math.clamp(maxResults, 1, 16);
        return CompletableFuture.supplyAsync(() -> {
            try {
                String url = "https://www.youtube.com/results?search_query="
                        + URLEncoder.encode(clean, StandardCharsets.UTF_8);
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("User-Agent", USER_AGENT)
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200 || resp.body() == null) {
                    return List.of();
                }

                Matcher m = INITIAL_DATA_PATTERN.matcher(resp.body());
                if (!m.find()) {
                    return List.of();
                }
                JsonElement root = JsonParser.parseString(m.group(1));
                List<VideoItem> out = new ArrayList<>();
                Set<String> seenIds = new LinkedHashSet<>();
                collectVideoRenderers(root, out, seenIds, limit);
                return out;
            } catch (Exception e) {
                CraftPipMod.LOGGER.warn("YouTube search failed: {}", e.getMessage());
                return List.of();
            }
        }, EXECUTOR);
    }

    public static CompletableFuture<List<VideoItem>> resolveUrl(String rawUrl) {
        String clean = rawUrl == null ? "" : rawUrl.trim();
        return CompletableFuture.supplyAsync(() -> {
            // If it is a playlist URL and yt-dlp is ready, expand playlist entries
            if (!isYouTubeUrl(clean)) return List.of();
            if (clean.contains("list=") && MediaInstaller.isYtDlpReady()) {
                List<VideoItem> playlist = resolvePlaylistViaYtDlp(clean);
                if (!playlist.isEmpty()) return playlist;
            }

            String videoId = extractVideoId(clean);
            if (videoId.isEmpty()) return List.of();
            String canonical = "https://www.youtube.com/watch?v=" + videoId;
            try {
                String oembedUrl = "https://www.youtube.com/oembed?url="
                        + URLEncoder.encode(canonical, StandardCharsets.UTF_8)
                        + "&format=json";
                HttpRequest req = HttpRequest.newBuilder(URI.create(oembedUrl))
                        .timeout(Duration.ofSeconds(8))
                        .header("User-Agent", USER_AGENT)
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200 && resp.body() != null && resp.body().startsWith("{")) {
                    JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                    String title = getString(obj, "title");
                    String author = getString(obj, "author_name");
                    String thumb = getString(obj, "thumbnail_url");
                    return List.of(new VideoItem(videoId, canonical,
                            title.isBlank() ? ("YouTube Video (" + videoId + ")") : title,
                            author, 0.0, thumb, false));
                }
            } catch (Exception ignored) {
            }
            return List.of(new VideoItem(videoId, canonical, "YouTube Video (" + videoId + ")", "", 0.0, "", false));
        }, EXECUTOR);
    }

    /**
     * Resolves direct video + audio stream URLs, chapters, aspect ratio, and English WebVTT caption URL
     * in a single yt-dlp invocation.
     */
    public static CompletableFuture<ResolvedStream> resolvePlaybackStream(String url, int maxQualityHeight) {
        if (!isYouTubeUrl(url)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Not a YouTube URL"));
        }
        return CompletableFuture.supplyAsync(() -> {
            String format = "bestvideo[height<=" + maxQualityHeight + "][vcodec!^=av01]+bestaudio/best[height<=" + maxQualityHeight + "]/best";
            List<String> cmd = List.of(
                    MediaInstaller.findYtDlp(),
                    "--no-playlist",
                    "--no-warnings",
                    "-f", format,
                    "-J",
                    "--",
                    url.trim()
            );
            Process proc = null;
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(false);
                proc = pb.start();
                killAfter(proc, 25);
                final InputStream errStream = proc.getErrorStream();
                final StringBuilder errBuf = new StringBuilder();
                Thread errDrainer = Thread.ofVirtual().start(() -> {
                    try (BufferedReader ebr = new BufferedReader(new InputStreamReader(errStream, StandardCharsets.UTF_8))) {
                        String el;
                        while ((el = ebr.readLine()) != null) {
                            if (errBuf.length() < 1024) {
                                if (!errBuf.isEmpty()) errBuf.append(' ');
                                errBuf.append(el.trim());
                            }
                        }
                    } catch (Exception ignored) {
                    }
                });

                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
                if (!proc.waitFor(25, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    throw new RuntimeException("yt-dlp timed out");
                }
                errDrainer.join(500);
                String raw = sb.toString().trim();
                if (!raw.startsWith("{")) {
                    String errMsg = errBuf.toString().trim();
                    throw new RuntimeException(errMsg.isEmpty() ? "yt-dlp returned no stream info" : errMsg);
                }
                JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                return parseResolvedStream(obj, url);
            } catch (Exception e) {
                if (proc != null) proc.destroyForcibly();
                throw new RuntimeException(e.getMessage() != null ? e.getMessage() : "Stream resolution failed", e);
            }
        }, EXECUTOR);
    }

    private static ResolvedStream parseResolvedStream(JsonObject obj, String fallbackUrl) {
        String id = getString(obj, "id");
        if (id.isBlank()) id = extractVideoId(fallbackUrl);
        String title = getString(obj, "title");
        String channel = getString(obj, "channel");
        if (channel.isBlank()) channel = getString(obj, "uploader");
        double duration = getDouble(obj, "duration");
        boolean live = getBool(obj, "is_live") || "is_live".equals(getString(obj, "live_status"));

        String videoUrl = "";
        String audioUrl = "";
        String ua = USER_AGENT;
        int srcW = (int) getDouble(obj, "width");
        int srcH = (int) getDouble(obj, "height");

        if (obj.has("requested_formats") && obj.get("requested_formats").isJsonArray()) {
            JsonArray rf = obj.getAsJsonArray("requested_formats");
            for (JsonElement el : rf) {
                if (!el.isJsonObject()) continue;
                JsonObject f = el.getAsJsonObject();
                String vcodec = getString(f, "vcodec");
                String acodec = getString(f, "acodec");
                String u = httpOnly(getString(f, "url"));
                if (u.isBlank()) continue;

                if (f.has("http_headers") && f.get("http_headers").isJsonObject()) {
                    String hdrUa = getString(f.getAsJsonObject("http_headers"), "User-Agent");
                    if (!hdrUa.isBlank()) ua = hdrUa;
                }
                if (!vcodec.isBlank() && !"none".equalsIgnoreCase(vcodec) && videoUrl.isBlank()) {
                    videoUrl = u;
                    int fw = (int) getDouble(f, "width");
                    int fh = (int) getDouble(f, "height");
                    if (fw > 0 && fh > 0) {
                        srcW = fw;
                        srcH = fh;
                    }
                }
                if (!acodec.isBlank() && !"none".equalsIgnoreCase(acodec) && audioUrl.isBlank()) {
                    audioUrl = u;
                }
            }
        }

        if (videoUrl.isBlank() || audioUrl.isBlank()) {
            String direct = httpOnly(getString(obj, "url"));
            if (videoUrl.isBlank()) videoUrl = direct;
            if (audioUrl.isBlank()) audioUrl = direct;
            if (obj.has("http_headers") && obj.get("http_headers").isJsonObject()) {
                String hdrUa = getString(obj.getAsJsonObject("http_headers"), "User-Agent");
                if (!hdrUa.isBlank()) ua = hdrUa;
            }
        }
        if (videoUrl.isBlank() && audioUrl.isBlank()) {
            throw new RuntimeException("No playable stream URL found");
        }

        // Chapters
        List<Chapter> chapters = new ArrayList<>();
        if (obj.has("chapters") && obj.get("chapters").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("chapters")) {
                if (!el.isJsonObject()) continue;
                JsonObject c = el.getAsJsonObject();
                String ct = getString(c, "title");
                double cs = getDouble(c, "start_time");
                double ce = getDouble(c, "end_time");
                if (!ct.isBlank()) chapters.add(new Chapter(cs, ce, ct));
            }
            chapters.sort(Comparator.comparingDouble(Chapter::startSeconds));
        }

        // English WebVTT captions (manual first, then automatic)
        String vttUrl = findEnglishVttUrl(obj.get("subtitles"));
        if (vttUrl.isBlank()) {
            vttUrl = findEnglishVttUrl(obj.get("automatic_captions"));
        }

        return new ResolvedStream(id, title, channel, videoUrl, audioUrl, ua, srcW, srcH, duration, live, chapters, vttUrl);
    }

    /**
     * ffmpeg accepts local files and exotic protocols as inputs, so only plain web URLs are passed on.
     */
    private static String httpOnly(String u) {
        if (u == null) return "";
        String lower = u.toLowerCase(java.util.Locale.ROOT);
        return (lower.startsWith("https://") || lower.startsWith("http://")) ? u : "";
    }

    private static String findEnglishVttUrl(JsonElement subsEl) {
        if (subsEl == null || !subsEl.isJsonObject()) return "";
        JsonObject map = subsEl.getAsJsonObject();
        String[] langs = {"en", "en-US", "en-GB", "en-orig"};
        for (String lang : langs) {
            if (!map.has(lang) || !map.get(lang).isJsonArray()) continue;
            for (JsonElement el : map.getAsJsonArray(lang)) {
                if (!el.isJsonObject()) continue;
                JsonObject fmt = el.getAsJsonObject();
                if ("vtt".equalsIgnoreCase(getString(fmt, "ext"))) {
                    String u = httpOnly(getString(fmt, "url"));
                    if (!u.isBlank()) return u;
                }
            }
        }
        return "";
    }

    private static List<VideoItem> resolvePlaylistViaYtDlp(String url) {
        List<VideoItem> out = new ArrayList<>();
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    MediaInstaller.findYtDlp(), "--flat-playlist", "--dump-json", "--no-warnings", "--playlist-end", "25",
                    "--", url
            );
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            proc = pb.start();
            killAfter(proc, 20);
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.startsWith("{")) continue;
                    JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
                    String id = getString(obj, "id");
                    String title = getString(obj, "title");
                    String channel = getString(obj, "channel");
                    if (channel.isBlank()) channel = getString(obj, "uploader");
                    double dur = getDouble(obj, "duration");
                    if (isValidVideoId(id)) {
                        out.add(new VideoItem(id, "https://www.youtube.com/watch?v=" + id,
                                title.isBlank() ? id : title, channel, dur, "", false));
                    }
                }
            }
            proc.waitFor(15, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            if (proc != null) proc.destroyForcibly();
        }
        return out;
    }

    private static void collectVideoRenderers(JsonElement el, List<VideoItem> out, Set<String> seenIds, int limit) {
        if (out.size() >= limit || el == null || el.isJsonNull()) return;
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            if (obj.has("videoRenderer") && obj.get("videoRenderer").isJsonObject()) {
                VideoItem item = parseVideoRenderer(obj.getAsJsonObject("videoRenderer"));
                if (item != null && !item.videoId.isBlank() && seenIds.add(item.videoId)) {
                    out.add(item);
                    if (out.size() >= limit) return;
                }
            }
            for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                collectVideoRenderers(entry.getValue(), out, seenIds, limit);
                if (out.size() >= limit) return;
            }
        } else if (el.isJsonArray()) {
            for (JsonElement child : el.getAsJsonArray()) {
                collectVideoRenderers(child, out, seenIds, limit);
                if (out.size() >= limit) return;
            }
        }
    }

    private static VideoItem parseVideoRenderer(JsonObject vr) {
        String id = getString(vr, "videoId");
        if (!isValidVideoId(id)) return null;
        String title = readRunsOrSimple(vr.get("title"));
        if (title.isBlank()) return null;
        String channel = readRunsOrSimple(vr.get("ownerText"));
        if (channel.isBlank()) channel = readRunsOrSimple(vr.get("longBylineText"));
        String lengthStr = readRunsOrSimple(vr.get("lengthText"));
        boolean live = lengthStr.isBlank();
        double duration = live ? 0.0 : parseDurationText(lengthStr);
        return new VideoItem(id, "https://www.youtube.com/watch?v=" + id, title, channel, duration,
                "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg", live);
    }

    private static String readRunsOrSimple(JsonElement el) {
        if (el == null || !el.isJsonObject()) return "";
        JsonObject obj = el.getAsJsonObject();
        if (obj.has("simpleText") && obj.get("simpleText").isJsonPrimitive()) {
            return obj.get("simpleText").getAsString().trim();
        }
        if (obj.has("runs") && obj.get("runs").isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement r : obj.getAsJsonArray("runs")) {
                if (r.isJsonObject() && r.getAsJsonObject().has("text")) {
                    sb.append(r.getAsJsonObject().get("text").getAsString());
                }
            }
            return sb.toString().trim();
        }
        return "";
    }

    private static double parseDurationText(String text) {
        if (text == null || text.isBlank()) return 0.0;
        String[] parts = text.trim().split(":");
        try {
            if (parts.length == 2) return Integer.parseInt(parts[0]) * 60.0 + Integer.parseInt(parts[1]);
            if (parts.length == 3) {
                return Integer.parseInt(parts[0]) * 3600.0 + Integer.parseInt(parts[1]) * 60.0 + Integer.parseInt(parts[2]);
            }
        } catch (NumberFormatException ignored) {
        }
        return 0.0;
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

    public static void shutdown() {
        EXECUTOR.shutdownNow();
    }
}
