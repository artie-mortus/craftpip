package com.craftpip.media;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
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

/**
 * Queries the public SponsorBlock API asynchronously for skip segments on a YouTube video.
 */
public final class SponsorBlockService {
    public record Segment(double startSeconds, double endSeconds, String category) {
        public String displayLabel() {
            return switch (category) {
                case "sponsor" -> "sponsor";
                case "selfpromo" -> "self-promo";
                case "intro" -> "intro";
                case "interaction" -> "reminder";
                default -> category;
            };
        }

        public int markerColorRgb() {
            return switch (category) {
                case "sponsor" -> 0x00D400;
                case "selfpromo" -> 0xFFFF00;
                case "intro" -> 0x00FFFF;
                case "interaction" -> 0xCC00FF;
                default -> 0x55E078;
            };
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "CraftPiP-SponsorBlock");
        t.setDaemon(true);
        return t;
    });

    private SponsorBlockService() {
    }

    public static CompletableFuture<List<Segment>> fetchSegments(String videoId) {
        if (videoId == null || videoId.isBlank()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                String categories = URLEncoder.encode(
                        "[\"sponsor\",\"selfpromo\",\"intro\",\"interaction\"]",
                        StandardCharsets.UTF_8
                );
                String url = "https://sponsor.ajay.app/api/skipSegments?videoID="
                        + URLEncoder.encode(videoId, StandardCharsets.UTF_8)
                        + "&categories=" + categories;
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(5))
                        .header("User-Agent", "CraftPiP/1.1.1")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200 || resp.body() == null || !resp.body().startsWith("[")) {
                    return List.of();
                }
                JsonArray arr = JsonParser.parseString(resp.body()).getAsJsonArray();
                List<Segment> out = new ArrayList<>();
                for (JsonElement el : arr) {
                    if (!el.isJsonObject()) continue;
                    JsonObject obj = el.getAsJsonObject();
                    JsonArray seg = obj.getAsJsonArray("segment");
                    if (seg == null || seg.size() < 2) continue;
                    double start = seg.get(0).getAsDouble();
                    double end = seg.get(1).getAsDouble();
                    String cat = obj.has("category") ? obj.get("category").getAsString() : "sponsor";
                    if (end > start + 0.5) {
                        out.add(new Segment(start, end, cat));
                    }
                }
                out.sort(Comparator.comparingDouble(Segment::startSeconds));
                return out;
            } catch (Exception ignored) {
                return List.of();
            }
        }, EXECUTOR);
    }

    public static void shutdown() {
        EXECUTOR.shutdownNow();
    }
}
