package com.craftpip.media;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java WebVTT caption parser for rendering sharp pixel-font captions directly in the PiP overlay.
 */
public final class SubtitleTrack {
    public record Cue(double startSeconds, double endSeconds, String text) {
    }

    private static final Pattern TIME_RANGE = Pattern.compile(
            "(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[.,](\\d{3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[.,](\\d{3})"
    );
    private static final Pattern TAG_STRIP = Pattern.compile("<[^>]+>");

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CraftPiP-Subtitles");
        t.setDaemon(true);
        return t;
    });

    private final List<Cue> cues;

    public SubtitleTrack(List<Cue> cues) {
        this.cues = cues == null ? List.of() : cues;
    }

    public static SubtitleTrack empty() {
        return new SubtitleTrack(List.of());
    }

    public boolean isEmpty() {
        return cues.isEmpty();
    }

    public String getTextAt(double seconds) {
        if (cues.isEmpty()) return "";
        String active = "";
        for (Cue cue : cues) {
            if (seconds >= cue.startSeconds() && seconds <= cue.endSeconds()) {
                active = cue.text();
            } else if (cue.startSeconds() > seconds) {
                break;
            }
        }
        return active;
    }

    public static CompletableFuture<SubtitleTrack> downloadVttAsync(String vttUrl) {
        return downloadVttAsync(vttUrl, "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
    }

    public static CompletableFuture<SubtitleTrack> downloadVttAsync(String vttUrl, String userAgent) {
        if (vttUrl == null || vttUrl.isBlank()) {
            return CompletableFuture.completedFuture(empty());
        }
        String ua = (userAgent == null || userAgent.isBlank())
                ? "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                : userAgent;
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(vttUrl))
                        .timeout(Duration.ofSeconds(8))
                        .header("User-Agent", ua)
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200 || resp.body() == null) return empty();
                return parseVtt(resp.body());
            } catch (Exception ignored) {
                return empty();
            }
        }, EXEC);
    }

    public static SubtitleTrack parseVtt(String raw) {
        if (raw == null || raw.isBlank()) return empty();
        List<Cue> out = new ArrayList<>();
        String[] lines = raw.split("\\R");
        int i = 0;
        while (i < lines.length) {
            Matcher m = TIME_RANGE.matcher(lines[i]);
            if (m.find()) {
                double start = parseTs(m.group(1), m.group(2), m.group(3), m.group(4));
                double end = parseTs(m.group(5), m.group(6), m.group(7), m.group(8));
                StringBuilder text = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].isBlank()) {
                    String cleaned = TAG_STRIP.matcher(lines[i]).replaceAll("")
                            .replace("&amp;", "&")
                            .replace("&lt;", "<")
                            .replace("&gt;", ">")
                            .replace("&nbsp;", " ")
                            .replace("&#39;", "'")
                            .replace("&quot;", "\"")
                            .trim();
                    if (!cleaned.isEmpty()) {
                        if (!text.isEmpty()) text.append(' ');
                        text.append(cleaned);
                    }
                    i++;
                }
                String lineStr = text.toString().trim();
                if (!lineStr.isEmpty() && end > start) {
                    out.add(new Cue(start, end, lineStr));
                }
            } else {
                i++;
            }
        }
        out.sort(Comparator.comparingDouble(Cue::startSeconds));
        return new SubtitleTrack(out);
    }

    private static double parseTs(String h, String m, String s, String ms) {
        int hrs = (h == null || h.isEmpty()) ? 0 : Integer.parseInt(h);
        int mins = Integer.parseInt(m);
        int secs = Integer.parseInt(s);
        int millis = Integer.parseInt(ms);
        return hrs * 3600.0 + mins * 60.0 + secs + millis / 1000.0;
    }

    public static void shutdown() {
        EXEC.shutdownNow();
    }
}
