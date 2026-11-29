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
        this.durationSeconds = Math.max(0.0, durationSeconds);
        this.thumbnailUrl = thumbnailUrl == null ? "" : thumbnailUrl;
        this.live = live;
    }

    public String effectiveThumbnailUrl() {
        if (thumbnailUrl != null && !thumbnailUrl.isBlank()) {
            return thumbnailUrl;
        }
        if (videoId != null && !videoId.isBlank()) {
            return "https://i.ytimg.com/vi/" + videoId + "/mqdefault.jpg";
        }
        return "";
    }

    public String canonicalUrl() {
        if (url != null && !url.isBlank()) {
            return url;
        }
        if (videoId != null && !videoId.isBlank()) {
            return "https://www.youtube.com/watch?v=" + videoId;
        }
        return "";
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
