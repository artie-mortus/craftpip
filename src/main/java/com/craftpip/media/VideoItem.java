package com.craftpip.media;

import java.util.Objects;

public class VideoItem {
    public String videoId;
    public String url;
    public String title;
    public String channel;
    public double durationSeconds;
    public String thumbnailUrl;
    public boolean live;

    public VideoItem() {
    }

    public VideoItem(String videoId, String url, String title, String channel,
                     double durationSeconds, String thumbnailUrl, boolean live) {
        this.videoId = videoId == null ? "" : videoId;
        this.url = url == null ? "" : url;
        this.title = (title == null || title.isBlank()) ? "YouTube Video" : title;
        this.channel = channel == null ? "" : channel;
        this.durationSeconds = Double.isFinite(durationSeconds) ? Math.max(0.0, durationSeconds) : 0.0;
        this.thumbnailUrl = thumbnailUrl == null ? "" : thumbnailUrl;
        this.live = live;
    }

    public String effectiveThumbnailUrl() {
        if (thumbnailUrl != null && !thumbnailUrl.isBlank()) {
            return thumbnailUrl;
        }
        if (YouTubeService.isValidVideoId(videoId)) {
            return "https://i.ytimg.com/vi/" + videoId + "/mqdefault.jpg";
        }
        return "";
    }

    /**
     * Returns a YouTube URL safe to hand to yt-dlp or the system browser. A stored URL that is not
     * a YouTube URL (from an edited config file or a bridge request) is ignored in favor of the video ID.
     */
    public String canonicalUrl() {
        if (url != null && !url.isBlank() && YouTubeService.isYouTubeUrl(url)) {
            return url.trim();
        }
        if (YouTubeService.isValidVideoId(videoId)) {
            return "https://www.youtube.com/watch?v=" + videoId;
        }
        return "";
    }

    /**
     * Fills null fields left by Gson (which skips constructors) with safe defaults.
     */
    public VideoItem normalize() {
        if (videoId == null) videoId = "";
        if (url == null) url = "";
        if (title == null || title.isBlank()) title = "YouTube Video";
        if (channel == null) channel = "";
        if (thumbnailUrl == null) thumbnailUrl = "";
        if (!Double.isFinite(durationSeconds) || durationSeconds < 0) durationSeconds = 0.0;
        return this;
    }

    public static String formatDuration(double seconds) {
        if (Double.isNaN(seconds) || Double.isInfinite(seconds) || seconds < 0) {
            return "0:00";
        }
        long total = (long) Math.floor(seconds);
        long hrs = total / 3600;
        long mins = (total % 3600) / 60;
        long secs = total % 60;
        if (hrs > 0) {
            return String.format("%d:%02d:%02d", hrs, mins, secs);
        }
        return String.format("%d:%02d", mins, secs);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VideoItem that)) return false;
        if (videoId != null && !videoId.isBlank() && Objects.equals(videoId, that.videoId)) {
            return true;
        }
        return Objects.equals(canonicalUrl(), that.canonicalUrl());
    }

    @Override
    public int hashCode() {
        return Objects.hash(videoId != null && !videoId.isBlank() ? videoId : canonicalUrl());
    }
}
