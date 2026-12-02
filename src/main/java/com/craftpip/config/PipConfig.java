package com.craftpip.config;

import com.craftpip.CraftPipMod;
import com.craftpip.media.VideoItem;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class PipConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("craftpip.json");
    private static final int MAX_HISTORY = 25;

    public static final int MIN_PIP_WIDTH = 64;
    public static final int MAX_PIP_WIDTH = 480;

    public enum FrameStyle {
        VANILLA("Vanilla"),
        SLEEK("Sleek"),
        BORDERLESS("Borderless");

        public final String label;

        FrameStyle(String label) {
            this.label = label;
        }

        public FrameStyle next() {
            FrameStyle[] vals = values();
            return vals[(ordinal() + 1) % vals.length];
        }
    }

    public enum Corner {
        TOP_RIGHT("Top Right"),
        BOTTOM_RIGHT("Bottom Right"),
        TOP_LEFT("Top Left"),
        BOTTOM_LEFT("Bottom Left"),
        CUSTOM("Custom");

        public final String label;

        Corner(String label) {
            this.label = label;
        }
    }

    public Corner corner = Corner.TOP_RIGHT;
    public float normalizedX = 0.98f;
    public float normalizedY = 0.04f;
    public int pipWidth = 176;
    public boolean visible = true;
    public boolean locked = false;

    public FrameStyle frameStyle = FrameStyle.VANILLA;
    public float idleOpacity = 0.96f;

    public int volume = 75;
    public boolean muted = false;
    public boolean syncMasterVolume = false;
    public double playbackSpeed = 1.0;
    public int maxQualityHeight = 480;
    public int targetFps = 24;

    public boolean hideInF1 = true;
    public boolean showInMenus = true;
    public boolean pauseOnGamePause = false;

    // Native HUD & playback features
    public boolean smartHudDodge = true;
    public boolean autoAspectRatio = true;
    public boolean audioOnlyBar = false;
    public boolean sponsorBlock = true;
    public boolean subtitlesEnabled = false;
    public boolean duckMinecraftMusic = true;
    public boolean loopVideo = false;
    public boolean resumeSession = true;

    public boolean autoSyncBrowser = true;
    public int bridgePort = 25580;

    // Saved session + history
    public VideoItem lastVideo = null;
    public double lastPositionSeconds = 0.0;
    public List<VideoItem> savedQueue = new ArrayList<>();
    // Copy-on-write: the menu iterates history on the render thread while playback threads record to it.
    public List<VideoItem> history = new CopyOnWriteArrayList<>();

    public static PipConfig load() {
        if (Files.exists(CONFIG_PATH)) {
            try {
                String json = Files.readString(CONFIG_PATH);
                PipConfig cfg = GSON.fromJson(json, PipConfig.class);
                if (cfg != null) {
                    cfg.sanitize();
                    return cfg;
                }
            } catch (Exception e) {
                CraftPipMod.LOGGER.warn("Failed to load CraftPiP config, using defaults", e);
            }
        }
        PipConfig cfg = new PipConfig();
        cfg.save();
        return cfg;
    }

    public synchronized void sanitize() {
        if (corner == null) corner = Corner.TOP_RIGHT;
        if (frameStyle == null) frameStyle = FrameStyle.VANILLA;
        pipWidth = Math.clamp(pipWidth, MIN_PIP_WIDTH, MAX_PIP_WIDTH);
        idleOpacity = Float.isFinite(idleOpacity) ? Math.clamp(idleOpacity, 0.35f, 1.0f) : 0.96f;
        if (!Float.isFinite(normalizedX)) normalizedX = 0.98f;
        if (!Float.isFinite(normalizedY)) normalizedY = 0.04f;
        normalizedX = Math.clamp(normalizedX, 0.0f, 1.0f);
        normalizedY = Math.clamp(normalizedY, 0.0f, 1.0f);
        volume = Math.clamp(volume, 0, 100);
        if (!(playbackSpeed >= 0.25 && playbackSpeed <= 2.5)) playbackSpeed = 1.0;
        if (maxQualityHeight != 240 && maxQualityHeight != 360 && maxQualityHeight != 480 && maxQualityHeight != 720) {
            maxQualityHeight = 480;
        }
        if (targetFps != 15 && targetFps != 24 && targetFps != 30) {
            targetFps = 24;
        }
        if (bridgePort < 1024 || bridgePort > 65535) bridgePort = 25580;
        if (!(lastPositionSeconds >= 0)) lastPositionSeconds = 0.0;
        if (lastVideo != null && lastVideo.normalize().canonicalUrl().isBlank()) lastVideo = null;
        if (savedQueue == null) savedQueue = new ArrayList<>();
        savedQueue.removeIf(v -> v == null || v.normalize().canonicalUrl().isBlank());
        if (history == null) history = new CopyOnWriteArrayList<>();
        if (!(history instanceof CopyOnWriteArrayList)) history = new CopyOnWriteArrayList<>(history);
        history.removeIf(v -> v == null || v.normalize().canonicalUrl().isBlank());
    }

    /**
     * Called from the render thread, playback threads, and the HTTP bridge. Serialized so two
     * writers never interleave, and written to a temp file first so a crash mid-write cannot
     * leave a truncated config behind.
     */
    public synchronized void save() {
        try {
            sanitize();
            Files.createDirectories(CONFIG_PATH.getParent());
            Path tmp = CONFIG_PATH.resolveSibling(CONFIG_PATH.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(this));
            try {
                Files.move(tmp, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            CraftPipMod.LOGGER.warn("Failed to save CraftPiP config", e);
        }
    }

    public double effectiveAspect(double videoAspect) {
        if (!autoAspectRatio || videoAspect <= 0.1 || Double.isNaN(videoAspect)) {
            return 16.0 / 9.0;
        }
        return Math.clamp(videoAspect, 9.0 / 16.0, 21.0 / 9.0);
    }

    public int effectiveWidth(int screenWidth, int screenHeight, double videoAspect) {
        double aspect = effectiveAspect(videoAspect);
        int baseW = Math.clamp(pipWidth, MIN_PIP_WIDTH, Math.max(MIN_PIP_WIDTH, Math.min(MAX_PIP_WIDTH, screenWidth - 24)));
        if (aspect < 0.9) {
            int maxH = Math.max(96, Math.round(screenHeight * 0.58f));
            int targetH = Math.clamp(Math.round(baseW * 0.95f), 96, maxH);
            int portraitW = Math.round((float) (targetH * aspect));
            return Math.clamp(portraitW, MIN_PIP_WIDTH, Math.max(MIN_PIP_WIDTH, screenWidth - 24));
        }
        return baseW;
    }

    public int effectiveHeight(int screenWidth, int screenHeight, double videoAspect) {
        double aspect = effectiveAspect(videoAspect);
        int w = effectiveWidth(screenWidth, screenHeight, videoAspect);
        int h = Math.round((float) (w / aspect));
        int maxH = Math.max(64, screenHeight - 36);
        return Math.clamp(h, 36, maxH);
    }

    public int effectiveWidth(int screenWidth) {
        return effectiveWidth(screenWidth, 360, 16.0 / 9.0);
    }

    public int effectiveHeight(int screenWidth) {
        return effectiveHeight(screenWidth, 360, 16.0 / 9.0);
    }

    public int computeX(int screenWidth, int w) {
        int margin = 10;
        int maxX = Math.max(margin, screenWidth - w - margin);
        return switch (corner) {
            case TOP_LEFT, BOTTOM_LEFT -> margin;
            case TOP_RIGHT, BOTTOM_RIGHT -> maxX;
            case CUSTOM -> Math.clamp(Math.round(normalizedX * (screenWidth - w)), 4, Math.max(4, screenWidth - w - 4));
        };
    }

    public int computeY(int screenHeight, int h) {
        int margin = 10;
        int bottomSafeMargin = 44;
        int maxY = Math.max(margin, screenHeight - h - bottomSafeMargin);
        return switch (corner) {
            case TOP_LEFT, TOP_RIGHT -> margin;
            case BOTTOM_LEFT, BOTTOM_RIGHT -> maxY;
            case CUSTOM -> Math.clamp(Math.round(normalizedY * (screenHeight - h)), 4, Math.max(4, screenHeight - h - 4));
        };
    }

    public void updatePositionFromDrag(int x, int y, int w, int h, int screenWidth, int screenHeight) {
        int clampedX = Math.clamp(x, 4, Math.max(4, screenWidth - w - 4));
        int clampedY = Math.clamp(y, 4, Math.max(4, screenHeight - h - 4));

        int snap = 18;
        int margin = 10;
        int bottomSafeMargin = 44;
        int rightX = Math.max(margin, screenWidth - w - margin);
        int bottomY = Math.max(margin, screenHeight - h - bottomSafeMargin);

        boolean nearLeft = Math.abs(clampedX - margin) <= snap;
        boolean nearRight = Math.abs(clampedX - rightX) <= snap;
        boolean nearTop = Math.abs(clampedY - margin) <= snap;
        boolean nearBottom = Math.abs(clampedY - bottomY) <= snap;

        if (nearLeft && nearTop) {
            corner = Corner.TOP_LEFT;
        } else if (nearRight && nearTop) {
            corner = Corner.TOP_RIGHT;
        } else if (nearLeft && nearBottom) {
            corner = Corner.BOTTOM_LEFT;
        } else if (nearRight && nearBottom) {
            corner = Corner.BOTTOM_RIGHT;
        } else {
            corner = Corner.CUSTOM;
            normalizedX = screenWidth > w ? (float) clampedX / (float) (screenWidth - w) : 0f;
            normalizedY = screenHeight > h ? (float) clampedY / (float) (screenHeight - h) : 0f;
        }
    }

    public synchronized void recordHistory(VideoItem item) {
        if (item == null || item.canonicalUrl().isBlank()) return;
        history.removeIf(existing -> existing.equals(item));
        history.addFirst(item);
        while (history.size() > MAX_HISTORY) {
            history.removeLast();
        }
        save();
    }

    public void cycleQuality() {
        maxQualityHeight = switch (maxQualityHeight) {
            case 240 -> 360;
            case 360 -> 480;
            case 480 -> 720;
            default -> 240;
        };
        save();
    }

    public void cycleTargetFps() {
        targetFps = switch (targetFps) {
            case 15 -> 24;
            case 24 -> 30;
            default -> 15;
        };
        save();
    }
}
