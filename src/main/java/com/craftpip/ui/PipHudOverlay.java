package com.craftpip.ui;

import com.craftpip.CraftPipMod;
import com.craftpip.config.PipConfig;
import com.craftpip.media.Chapter;
import com.craftpip.media.MediaInstaller;
import com.craftpip.media.PipPlayerManager;
import com.craftpip.media.SponsorBlockService;
import com.craftpip.media.ThumbnailCache;
import com.craftpip.media.VideoItem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.scores.DisplaySlot;

import java.util.List;

/**
 * Native vanilla-styled Picture-in-Picture overlay with custom pixel-art icons,
 * hover tooltips, chapter & SponsorBlock scrubber markers, smart HUD dodging,
 * theater mode, auto-aspect ratio, audio-only Now Playing strip, and browser handback.
 */
public final class PipHudOverlay {
    private static final Identifier SPRITE_POPUP_BG = Identifier.withDefaultNamespace("popup/background");
    private static final Identifier SPRITE_NOW_PLAYING = Identifier.withDefaultNamespace("toast/now_playing");
    private static final Identifier SPRITE_BUTTON = Identifier.withDefaultNamespace("widget/button");
    private static final Identifier SPRITE_BUTTON_HL = Identifier.withDefaultNamespace("widget/button_highlighted");
    private static final Identifier SPRITE_VIDEO_ICON = Identifier.withDefaultNamespace("icon/video_link");

    private static final Identifier ICON_PLAY = icon("play");
    private static final Identifier ICON_PAUSE = icon("pause");
    private static final Identifier ICON_REWIND = icon("rewind");
    private static final Identifier ICON_FORWARD = icon("forward");
    private static final Identifier ICON_NEXT = icon("next");
    private static final Identifier ICON_VOL_ON = icon("volume_on");
    private static final Identifier ICON_VOL_MUTE = icon("volume_mute");
    private static final Identifier ICON_LOCK = icon("lock");
    private static final Identifier ICON_UNLOCK = icon("unlock");
    private static final Identifier ICON_MENU = icon("menu");
    private static final Identifier ICON_HIDE = icon("hide");
    private static final Identifier ICON_CLOSE = icon("close");
    private static final Identifier ICON_EXPAND = icon("expand");
    private static final Identifier ICON_SHRINK = icon("shrink");
    private static final Identifier ICON_AUDIO_BAR = icon("audio_bar");
    private static final Identifier ICON_CC = icon("cc");
    private static final Identifier ICON_LOOP = icon("loop");
    private static final Identifier ICON_BROWSER_OUT = icon("browser_out");

    private static final int AUDIO_BAR_W = 180;
    private static final int AUDIO_BAR_H = 34;

    private static Identifier icon(String name) {
        return Identifier.fromNamespaceAndPath(CraftPipMod.MOD_ID, "textures/gui/icons/" + name + ".png");
    }

    private final PipConfig config;
    private final PipPlayerManager player;

    private boolean theaterMode = false;
    private float hoverFade = 0.0f;
    private float smoothX = -1f;
    private float smoothY = -1f;
    private long lastRenderNs = System.nanoTime();

    private boolean draggingMove = false;
    private boolean draggingResize = false;
    private boolean draggingScrub = false;
    private double scrubPreviewSeconds = 0.0;
    private double dragOffsetX = 0;
    private double dragOffsetY = 0;
    private double resizeStartMouseX = 0;
    private int resizeStartWidth = 176;

    private String pendingTooltip = null;
    private int tooltipX = 0;
    private int tooltipY = 0;

    public PipHudOverlay(PipConfig config, PipPlayerManager player) {
        this.config = config;
        this.player = player;
    }

    public boolean isTheaterMode() {
        return theaterMode;
    }

    public void toggleTheaterMode() {
        if (config.audioOnlyBar) {
            player.setAudioOnlyBar(false);
        }
        theaterMode = !theaterMode;
        player.showToast(theaterMode ? "Theater Mode" : "Corner PiP");
    }

    public void setTheaterMode(boolean enabled) {
        if (enabled && config.audioOnlyBar) {
            player.setAudioOnlyBar(false);
        }
        theaterMode = enabled;
    }

    public boolean shouldRender(Minecraft mc, boolean onScreen) {
        if (!config.visible) return false;
        if (!player.isActive() && player.getErrorMessage().isEmpty()) return false;
        if (!onScreen && config.hideInF1 && mc.gui.hud.isHidden()) return false;
        if (onScreen && !config.showInMenus && !(mc.gui.screen() instanceof PipBrowserScreen)) return false;
        if (onScreen && mc.gui.screen() instanceof PipBrowserScreen && !theaterMode
                && mc.getWindow().getGuiScaledWidth() < 520) {
            return false;
        }
        return true;
    }

    public void renderHud(GuiGraphicsExtractor graphics) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gui.screen() != null) return;
        if (!shouldRender(mc, false)) return;
        renderInternal(graphics, mc, -1000, -1000, false);
    }

    public void renderOnScreen(Screen screen, GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        Minecraft mc = Minecraft.getInstance();
        if (!shouldRender(mc, true)) return;
        renderInternal(graphics, mc, mouseX, mouseY, true);
    }

    private record Rect(int x, int y, int w, int h) {
    }

    private Rect computeTargetBounds(Minecraft mc, boolean interactive) {
        int screenW = mc.getWindow().getGuiScaledWidth();
        int screenH = mc.getWindow().getGuiScaledHeight();

        if (config.audioOnlyBar) {
            int w = Math.min(AUDIO_BAR_W, screenW - 20);
            int h = AUDIO_BAR_H;
            int x = config.computeX(screenW, w);
            int y = config.computeY(screenH, h);
            return applySmartHudDodge(mc, x, y, w, h, screenW, screenH, interactive);
        }

        double aspect = config.effectiveAspect(player.getVideoAspect());
        if (theaterMode) {
            int maxW = Math.round(screenW * 0.68f);
            int maxH = Math.round(screenH * 0.68f);
            int w = maxW;
            int h = Math.round((float) (w / aspect));
            if (h > maxH) {
                h = maxH;
                w = Math.round((float) (h * aspect));
            }
            return new Rect((screenW - w) / 2, (screenH - h) / 2, w, h);
        }

        int w = config.effectiveWidth(screenW, screenH, player.getVideoAspect());
        int h = config.effectiveHeight(screenW, screenH, player.getVideoAspect());
        int x = config.computeX(screenW, w);
        int y = config.computeY(screenH, h);
        return applySmartHudDodge(mc, x, y, w, h, screenW, screenH, interactive);
    }

    private Rect applySmartHudDodge(Minecraft mc, int x, int y, int w, int h, int screenW, int screenH, boolean interactive) {
        if (!config.smartHudDodge || config.corner == PipConfig.Corner.CUSTOM || interactive || theaterMode) {
            return new Rect(x, y, w, h);
        }
        int rx = x;
        int ry = y;

        // Dodge active potion effects in top-right corner
        if (config.corner == PipConfig.Corner.TOP_RIGHT && mc.player != null && !mc.player.getActiveEffects().isEmpty()) {
            ry = Math.max(ry, 58);
        }

        // Dodge multiplayer scoreboard sidebar on right edge
        boolean hasSidebar = mc.level != null
                && mc.level.getScoreboard().getDisplayObjective(DisplaySlot.SIDEBAR) != null;
        if (hasSidebar && (config.corner == PipConfig.Corner.TOP_RIGHT || config.corner == PipConfig.Corner.BOTTOM_RIGHT)) {
            int sidebarTop = screenH / 2 - 48;
            int sidebarBottom = screenH / 2 + 56;
            boolean verticalOverlap = (ry < sidebarBottom) && (ry + h > sidebarTop);
            if (verticalOverlap) {
                if (config.corner == PipConfig.Corner.TOP_RIGHT && sidebarTop - h - 8 >= 8) {
                    ry = Math.min(ry, sidebarTop - h - 8);
                } else {
                    rx = Math.max(10, rx - 115);
                }
            }
        }

        // Dodge F3 debug overlay in top-left corner
        if (config.corner == PipConfig.Corner.TOP_LEFT && mc.getDebugOverlay().showDebugScreen()) {
            ry = Math.min(screenH - h - 46, Math.max(ry, 118));
        }

        rx = Math.clamp(rx, 4, Math.max(4, screenW - w - 4));
        ry = Math.clamp(ry, 4, Math.max(4, screenH - h - 4));
        return new Rect(rx, ry, w, h);
    }

    private void renderInternal(GuiGraphicsExtractor g, Minecraft mc, int mouseX, int mouseY, boolean interactive) {
        long nowNs = System.nanoTime();
        float dt = Math.clamp((nowNs - lastRenderNs) / 1_000_000_000.0f, 0.0f, 0.1f);
        lastRenderNs = nowNs;

        pendingTooltip = null;

        Rect target = computeTargetBounds(mc, interactive);
        if (smoothX < 0f || draggingMove || draggingResize || theaterMode) {
            smoothX = target.x;
            smoothY = target.y;
        } else {
            float lerp = Math.min(1.0f, dt * 12.0f);
            smoothX += (target.x - smoothX) * lerp;
            smoothY += (target.y - smoothY) * lerp;
        }

        int x = Math.round(smoothX);
        int y = Math.round(smoothY);
        int w = target.w;
        int h = target.h;

        boolean hovered = interactive && (draggingMove || draggingResize || draggingScrub
                || isInside(mouseX, mouseY, x - 4, y - 4, w + 8, h + 8));

        float targetFade = hovered ? 1.0f : 0.0f;
        hoverFade += (targetFade - hoverFade) * Math.min(1.0f, dt * 14.0f);
        if (hoverFade < 0.01f) hoverFade = 0.0f;

        float opacity = theaterMode ? 1.0f : (config.idleOpacity + (1.0f - config.idleOpacity) * hoverFade);
        int alphaByte = Math.clamp(Math.round(opacity * 255.0f), 40, 255);

        if (config.audioOnlyBar) {
            renderAudioOnlyBar(g, mc, x, y, w, h, mouseX, mouseY, alphaByte, hoverFade);
            drawPendingTooltip(g, mc.font, mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight());
            return;
        }

        // Feed real pixel dimensions into dynamic ffmpeg decode scaler
        double guiScale = mc.getWindow().getGuiScale();
        player.updateDesiredRenderSize((int) Math.round(w * guiScale), (int) Math.round(h * guiScale));

        if (theaterMode && interactive) {
            g.fill(0, 0, mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight(), 0x88080A0F);
        }

        int tintColor = (alphaByte << 24) | 0x00FFFFFF;

        // 1. Frame / Bezel
        drawFrame(g, x, y, w, h, alphaByte, hovered);

        // 2. Video content (or thumbnail/loading fallback)
        Identifier videoTex = player.prepareRenderTexture();
        if (videoTex != null) {
            g.blit(RenderPipelines.GUI_TEXTURED, videoTex, x, y, 0.0f, 0.0f, w, h, w, h, w, h, tintColor);
        } else {
            g.fill(x, y, x + w, y + h, (alphaByte << 24) | 0x101218);
            VideoItem cur = player.getCurrentVideo();
            if (cur != null) {
                Identifier thumb = ThumbnailCache.getOrRequest(cur.effectiveThumbnailUrl());
                if (thumb != null) {
                    int dimAlpha = Math.clamp(Math.round(opacity * 170.0f), 30, 200);
                    g.blit(RenderPipelines.GUI_TEXTURED, thumb, x, y, 0.0f, 0.0f, w, h, w, h, w, h, (dimAlpha << 24) | 0xCCCCCC);
                }
            }
            drawLoadingOrError(g, mc.font, x, y, w, h);
        }

        // 3. Persistent progress hairline when not hovered
        double dur = player.getDurationSeconds();
        double pos = player.getPositionSeconds();
        VideoItem cur = player.getCurrentVideo();
        boolean isLive = cur != null && cur.live;
        if (hoverFade < 0.5f && dur > 0.5 && !isLive) {
            float prog = (float) Math.clamp(pos / dur, 0.0, 1.0);
            int barAlpha = Math.round((1.0f - hoverFade) * 180.0f);
            g.fill(x, y + h - 2, x + w, y + h, (barAlpha << 24) | 0x101014);
            g.fill(x, y + h - 2, x + Math.round(w * prog), y + h, (barAlpha << 24) | 0xE53935);
        }

        // 4. Auto-fading "Now Playing" title banner when a new video starts
        if (hoverFade < 0.25f && player.isTitleBannerVisible() && cur != null && w >= 96) {
            int bannerH = 16;
            g.fillGradient(x, y, x + w, y + bannerH, 0xC80D0F14, 0x000D0F14);
            String titleStr = clipText(mc.font, cur.title, w - 12);
            g.text(mc.font, titleStr, x + 5, y + 4, 0xFFF2F4F8, true);
        }

        // 5. Paused indicator pill when idle and paused
        if (hoverFade < 0.25f && player.isPaused() && !player.isLoading()) {
            String pausedLbl = w < 96 ? "||" : "PAUSED";
            int tw = mc.font.width(pausedLbl);
            int px = x + (w - tw) / 2;
            int py = y + (h - 9) / 2;
            g.fill(px - 5, py - 3, px + tw + 5, py + 10, 0xB814161C);
            g.outline(px - 5, py - 3, tw + 10, 13, 0x80FFFFFF);
            g.text(mc.font, pausedLbl, px, py, 0xFFFFFFFF, true);
        }

        // 6. Native pixel-font Closed Captions (CC)
        String caption = player.getCurrentCaptionText();
        if (!caption.isEmpty() && w >= 96) {
            int maxCapW = w - 14;
            String capLine = clipText(mc.font, caption, maxCapW);
            int cw = mc.font.width(capLine);
            int cx = x + (w - cw) / 2;
            int cy = hoverFade > 0.25f ? (y + h - 38) : (y + h - 16);
            if (cy > y + 14) {
                g.fill(cx - 3, cy - 2, cx + cw + 3, cy + 9, 0xCC0A0B0F);
                g.text(mc.font, capLine, cx, cy, 0xFFFFFFFF, true);
            }
        }

        // 7. Interactive hover controls
        if (hoverFade > 0.02f) {
            drawHoverControls(g, mc.font, x, y, w, h, mouseX, mouseY, hoverFade);
        }

        // 7. Action toast pill
        String toast = player.getActiveToastMessage();
        if (!toast.isEmpty()) {
            String clippedToast = clipText(mc.font, toast, Math.max(40, w - 16));
            int tw = mc.font.width(clippedToast);
            int tx = x + (w - tw) / 2;
            int ty = y + (h / 2) - 9;
            g.fill(tx - 5, ty - 3, tx + tw + 5, ty + 10, 0xD815171E);
            g.outline(tx - 5, ty - 3, tw + 10, 13, 0x90C8CCD8);
            g.text(mc.font, clippedToast, tx, ty, 0xFFFFFFFF, true);
        }

        // 8. Vanilla hover tooltip on top of everything
        drawPendingTooltip(g, mc.font, mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight());
    }

    private void renderAudioOnlyBar(GuiGraphicsExtractor g, Minecraft mc, int x, int y, int w, int h,
                                    int mouseX, int mouseY, int alphaByte, float fade) {
        int tint = (alphaByte << 24) | 0x00FFFFFF;
        g.fill(x - 1, y - 1, x + w + 3, y + h + 3, (Math.round(alphaByte * 0.4f) << 24));
        g.blitSprite(RenderPipelines.GUI_TEXTURED, SPRITE_NOW_PLAYING, x, y, w, h, tint);

        VideoItem cur = player.getCurrentVideo();
        int thumbSize = h - 8;
        int tx = x + 4;
        int ty = y + 4;
        if (cur != null) {
            Identifier thumb = ThumbnailCache.getOrRequest(cur.effectiveThumbnailUrl());
            if (thumb != null) {
                g.blit(RenderPipelines.GUI_TEXTURED, thumb, tx, ty, 0.0f, 0.0f, thumbSize, thumbSize, thumbSize, thumbSize, thumbSize, thumbSize, tint);
            } else {
                g.fill(tx, ty, tx + thumbSize, ty + thumbSize, (alphaByte << 24) | 0x1E222E);
                drawIcon(g, ICON_AUDIO_BAR, tx + (thumbSize - 9) / 2, ty + (thumbSize - 9) / 2, tint);
            }
        }

        int btnSize = 14;
        int gap = 2;
        int closeX = x + w - btnSize - 4;
        int videoX = closeX - btnSize - gap;
        int playX = videoX - btnSize - gap;
        int btnY = y + (h - btnSize) / 2 - 1;

        int textX = tx + thumbSize + 6;
        int maxTextW = (fade > 0.1f ? playX : (x + w - 6)) - textX - 4;
        if (cur != null && maxTextW > 12) {
            g.text(mc.font, clipText(mc.font, cur.title, maxTextW), textX, y + 6, (alphaByte << 24) | 0xFFFFFF, true);
            String sub = (cur.channel != null && !cur.channel.isBlank())
                    ? cur.channel
                    : VideoItem.formatDuration(player.getPositionSeconds());
            g.text(mc.font, clipText(mc.font, sub, maxTextW), textX, y + 17, (alphaByte << 24) | 0xA8B0C0, false);
        }

        if (fade > 0.05f) {
            drawIconBtn(g, playX, btnY, btnSize, btnSize, player.isPaused() ? ICON_PLAY : ICON_PAUSE,
                    isInside(mouseX, mouseY, playX, btnY, btnSize, btnSize), fade, 0xFFFFFFFF,
                    player.isPaused() ? "Resume" : "Pause", mouseX, mouseY);
            drawIconBtn(g, videoX, btnY, btnSize, btnSize, ICON_EXPAND,
                    isInside(mouseX, mouseY, videoX, btnY, btnSize, btnSize), fade, 0xFF81D4FA,
                    "Back to Video Mode", mouseX, mouseY);
            drawIconBtn(g, closeX, btnY, btnSize, btnSize, ICON_CLOSE,
                    isInside(mouseX, mouseY, closeX, btnY, btnSize, btnSize), fade, 0xFFFF8A80,
                    "Stop Playback", mouseX, mouseY);
        }

        // Progress bar at bottom of toast
        double dur = player.getDurationSeconds();
        if (dur > 0.5 && cur != null && !cur.live) {
            float prog = (float) Math.clamp(player.getPositionSeconds() / dur, 0.0, 1.0);
            g.fill(x + 3, y + h - 3, x + w - 3, y + h - 1, (alphaByte << 24) | 0x252834);
            g.fill(x + 3, y + h - 3, x + 3 + Math.round((w - 6) * prog), y + h - 1, (alphaByte << 24) | 0xE53935);
        }
    }

    private void drawFrame(GuiGraphicsExtractor g, int x, int y, int w, int h, int alphaByte, boolean hovered) {
        int shadowA = Math.round(alphaByte * 0.45f);
        switch (config.frameStyle) {
            case VANILLA -> {
                g.fill(x - 3, y - 3, x + w + 5, y + h + 5, (shadowA << 24));
                int pad = 4;
                int tint = (alphaByte << 24) | 0x00FFFFFF;
                g.blitSprite(RenderPipelines.GUI_TEXTURED, SPRITE_POPUP_BG, x - pad, y - pad, w + pad * 2, h + pad * 2, tint);
                int borderColor = hovered ? ((alphaByte << 24) | 0x8A92A6) : ((alphaByte << 24) | 0x22242C);
                g.outline(x - 1, y - 1, w + 2, h + 2, borderColor);
            }
            case SLEEK -> {
                g.fill(x - 1, y - 1, x + w + 3, y + h + 3, (shadowA << 24));
                int border = hovered ? ((alphaByte << 24) | 0xA0A8BE) : ((alphaByte << 24) | 0x3A3E4A);
                g.fill(x - 2, y - 2, x + w + 2, y + h + 2, (alphaByte << 24) | 0x16181E);
                g.outline(x - 2, y - 2, w + 4, h + 4, border);
            }
            case BORDERLESS -> {
                g.fill(x + 1, y + 1, x + w + 3, y + h + 3, (shadowA << 24));
                if (hovered) {
                    g.outline(x - 1, y - 1, w + 2, h + 2, (alphaByte << 24) | 0xC8CCD8);
                }
            }
        }
    }

    private void drawLoadingOrError(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h) {
        String err = player.getErrorMessage();
        if (!err.isEmpty()) {
            String msg = clipText(font, err, w - 12);
            int tw = font.width(msg);
            g.text(font, msg, x + (w - tw) / 2, y + h / 2 - 4, 0xFFFF6B6B, true);
            return;
        }
        if (MediaInstaller.isInstalling()) {
            String status = MediaInstaller.getInstallStatus();
            String label = clipText(font, status.isEmpty() ? "Installing engine..." : status, Math.max(24, w - 12));
            int tw = font.width(label);
            int cx = x + (w - tw) / 2;
            int cy = y + h / 2 - 7;
            g.text(font, label, cx, cy, 0xFFFFE082, true);

            int barW = Math.min(110, Math.max(24, w - 24));
            int bx = x + (w - barW) / 2;
            int by = cy + 12;
            g.fill(bx, by, bx + barW, by + 3, 0xAA252832);
            g.fill(bx, by, bx + Math.round(barW * MediaInstaller.getInstallProgress()), by + 3, 0xFF66E080);
            return;
        }
        String label = player.isLoading() ? (w < 96 ? "Loading" : "Loading video...") : "Ready";
        int tw = font.width(label);
        int cx = x + (w - tw) / 2;
        int cy = y + h / 2 - 7;
        g.text(font, label, cx, cy, 0xFFECEFF4, true);

        if (player.isLoading()) {
            int barW = Math.min(100, Math.max(24, w - 24));
            int bx = x + (w - barW) / 2;
            int by = cy + 12;
            g.fill(bx, by, bx + barW, by + 3, 0xAA252832);
            long t = (System.currentTimeMillis() / 16L) % (barW + 28);
            int segStart = Math.max(0, (int) t - 28);
            int segEnd = Math.min(barW, (int) t);
            if (segEnd > segStart) {
                g.fill(bx + segStart, by, bx + segEnd, by + 3, 0xFFE53935);
            }
        }
    }

    private void drawHoverControls(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
                                   int mouseX, int mouseY, float fade) {
        int gradAlpha = Math.round(fade * 215.0f);
        int textAlpha = Math.clamp(Math.round(fade * 255.0f), 10, 255);
        int white = (textAlpha << 24) | 0x00FFFFFF;
        int muted = (textAlpha << 24) | 0x00C8CEDB;

        boolean ultraCompact = w < 104;
        boolean compact = w < 164;

        // Top gradient + title + action icons
        int topH = Math.min(20, h / 2);
        g.fillGradient(x, y, x + w, y + topH + 4, (gradAlpha << 24) | 0x0A0B0F, 0x000A0B0F);

        int btnSize = ultraCompact ? 11 : 13;
        int gap = 2;
        int btnY = y + 2;

        int closeX = x + w - btnSize - 2;
        int hideX = closeX - btnSize - gap;
        int menuX = hideX - btnSize - gap;
        int theaterX = menuX - btnSize - gap;
        int audioX = theaterX - btnSize - gap;
        int browserX = audioX - btnSize - gap;
        int lockX = browserX - btnSize - gap;

        drawIconBtn(g, closeX, btnY, btnSize, btnSize, ICON_CLOSE,
                isInside(mouseX, mouseY, closeX, btnY, btnSize, btnSize), fade, 0xFFFF8A80, "Close Video", mouseX, mouseY);
        drawIconBtn(g, hideX, btnY, btnSize, btnSize, ICON_HIDE,
                isInside(mouseX, mouseY, hideX, btnY, btnSize, btnSize), fade, 0xFFFFFFFF, "Hide Overlay ([)", mouseX, mouseY);
        drawIconBtn(g, menuX, btnY, btnSize, btnSize, ICON_MENU,
                isInside(mouseX, mouseY, menuX, btnY, btnSize, btnSize), fade, 0xFFFFFFFF, "YouTube PiP Menu (Y)", mouseX, mouseY);

        int leftmostTopBtn = menuX;
        if (!ultraCompact) {
            drawIconBtn(g, theaterX, btnY, btnSize, btnSize, theaterMode ? ICON_SHRINK : ICON_EXPAND,
                    isInside(mouseX, mouseY, theaterX, btnY, btnSize, btnSize), fade, theaterMode ? 0xFF81D4FA : 0xFFFFFFFF,
                    theaterMode ? "Exit Theater Mode" : "Theater Mode (')", mouseX, mouseY);
            leftmostTopBtn = theaterX;
        }
        if (!compact) {
            drawIconBtn(g, audioX, btnY, btnSize, btnSize, ICON_AUDIO_BAR,
                    isInside(mouseX, mouseY, audioX, btnY, btnSize, btnSize), fade, 0xFFFFFFFF,
                    "Audio-Only Mini Bar", mouseX, mouseY);
            drawIconBtn(g, browserX, btnY, btnSize, btnSize, ICON_BROWSER_OUT,
                    isInside(mouseX, mouseY, browserX, btnY, btnSize, btnSize), fade, 0xFFA5D6A7,
                    "Send Back to Browser", mouseX, mouseY);
            drawIconBtn(g, lockX, btnY, btnSize, btnSize, config.locked ? ICON_LOCK : ICON_UNLOCK,
                    isInside(mouseX, mouseY, lockX, btnY, btnSize, btnSize), fade, config.locked ? 0xFFFFD54F : 0xFFFFFFFF,
                    config.locked ? "Unlock Position" : "Lock Position", mouseX, mouseY);
            leftmostTopBtn = lockX;
        }

        VideoItem cur = player.getCurrentVideo();
        int maxTitleW = leftmostTopBtn - (x + 5) - 3;
        if (cur != null && maxTitleW >= 18) {
            String title = clipText(font, cur.title, maxTitleW);
            g.text(font, title, x + 4, y + 5, white, true);
        }

        // Bottom gradient + scrubber + playback controls
        int botH = Math.min(26, Math.max(18, h / 2));
        g.fillGradient(x, y + h - botH - 4, x + w, y + h, 0x000A0B0F, (gradAlpha << 24) | 0x0A0B0F);

        // Progress scrubber bar with SponsorBlock segments + Chapter ticks
        int barX = x + 4;
        int barY = y + h - (ultraCompact ? 17 : 21);
        int barW = w - 8;
        int barH = ultraCompact ? 3 : 4;
        boolean isLive = cur != null && cur.live;
        double dur = player.getDurationSeconds();
        double pos = draggingScrub ? scrubPreviewSeconds : player.getPositionSeconds();
        float progress = (!isLive && dur > 0.5) ? (float) Math.clamp(pos / dur, 0.0, 1.0) : (isLive ? 1.0f : 0.0f);

        g.fill(barX, barY, barX + barW, barY + barH, (Math.round(fade * 175.0f) << 24) | 0x4A4E5C);
        int fillW = Math.round(barW * progress);
        if (fillW > 0) {
            g.fill(barX, barY, barX + fillW, barY + barH, (textAlpha << 24) | 0xE53935);
        }

        // SponsorBlock markers
        if (config.sponsorBlock && !isLive && dur > 1.0) {
            List<SponsorBlockService.Segment> segs = player.getSponsorSegments();
            for (SponsorBlockService.Segment seg : segs) {
                int sx = barX + (int) Math.round(Math.clamp(seg.startSeconds() / dur, 0.0, 1.0) * barW);
                int ex = barX + (int) Math.round(Math.clamp(seg.endSeconds() / dur, 0.0, 1.0) * barW);
                if (ex <= sx) ex = sx + 1;
                g.fill(sx, barY, Math.min(barX + barW, ex), barY + barH, (textAlpha << 24) | seg.markerColorRgb());
            }
        }

        // Chapter tick notches
        if (!isLive && dur > 1.0) {
            for (Chapter ch : player.getChapters()) {
                if (ch.startSeconds() <= 1.0) continue;
                int cxTick = barX + (int) Math.round(Math.clamp(ch.startSeconds() / dur, 0.0, 1.0) * barW);
                g.fill(cxTick, barY, cxTick + 1, barY + barH, (textAlpha << 24) | 0x101218);
            }
        }

        if (!isLive && dur > 0.5) {
            int knobX = Math.clamp(barX + fillW - 2, barX, barX + barW - 4);
            g.fill(knobX, barY - 1, knobX + 4, barY + barH + 1, white);
        }

        // Scrubber hover timestamp + chapter tooltip
        if (!isLive && dur > 0.5 && isInside(mouseX, mouseY, barX, barY - 3, barW, barH + 6)) {
            double ratio = Math.clamp((mouseX - barX) / Math.max(1.0, barW), 0.0, 1.0);
            double hoverSec = ratio * dur;
            Chapter ch = player.getChapterAt(hoverSec);
            String tip = VideoItem.formatDuration(hoverSec) + (ch != null ? (" - " + ch.title()) : "");
            setTooltip(tip, mouseX, barY - 16);
        }

        // Bottom control row
        int ctrlH = ultraCompact ? 11 : 12;
        int ctrlW = ultraCompact ? 13 : 14;
        int rowY = y + h - ctrlH - 2;
        int cx = x + 3;

        if (!compact) {
            drawIconBtn(g, cx, rowY, ctrlW, ctrlH, ICON_REWIND,
                    isInside(mouseX, mouseY, cx, rowY, ctrlW, ctrlH), fade, 0xFFFFFFFF, "Rewind 10s", mouseX, mouseY);
            cx += ctrlW + 2;
        }

        drawIconBtn(g, cx, rowY, ctrlW, ctrlH, player.isPaused() ? ICON_PLAY : ICON_PAUSE,
                isInside(mouseX, mouseY, cx, rowY, ctrlW, ctrlH), fade, 0xFFFFFFFF,
                player.isPaused() ? "Play (])" : "Pause (])", mouseX, mouseY);
        cx += ctrlW + 2;

        if (!ultraCompact) {
            drawIconBtn(g, cx, rowY, ctrlW, ctrlH, ICON_FORWARD,
                    isInside(mouseX, mouseY, cx, rowY, ctrlW, ctrlH), fade, 0xFFFFFFFF, "Forward 10s", mouseX, mouseY);
            cx += ctrlW + 2;
        }

        if (!compact && !player.getQueueSnapshot().isEmpty()) {
            drawIconBtn(g, cx, rowY, ctrlW, ctrlH, ICON_NEXT,
                    isInside(mouseX, mouseY, cx, rowY, ctrlW, ctrlH), fade, 0xFFFFFFFF, "Next in Queue", mouseX, mouseY);
            cx += ctrlW + 2;
        }

        // Right-aligned controls: [CC] [Loop] [Vol] [Speed] [Resize]
        int resizeSize = theaterMode ? 0 : 9;
        int rightEdge = x + w - (theaterMode ? 3 : (resizeSize + 4));

        int speedW = 22;
        int speedX = rightEdge - speedW;
        int volW = ctrlW;
        int volX = (compact ? rightEdge : speedX - 2) - volW;
        int ccX = volX - ctrlW - 2;
        int loopX = ccX - ctrlW - 2;

        int leftMostRightCtrl = volX;
        if (!compact) {
            drawTextBtn(g, font, speedX, rowY, speedW, ctrlH, formatSpeed(config.playbackSpeed),
                    isInside(mouseX, mouseY, speedX, rowY, speedW, ctrlH), fade, 0xFFFFFFFF,
                    "Playback Speed", mouseX, mouseY);
        }
        if (volX >= cx + 2) {
            drawIconBtn(g, volX, rowY, volW, ctrlH, config.muted ? ICON_VOL_MUTE : ICON_VOL_ON,
                    isInside(mouseX, mouseY, volX, rowY, volW, ctrlH), fade, config.muted ? 0xFFFF8A80 : 0xFFFFFFFF,
                    config.muted ? "Unmute (scroll for vol)" : ("Mute (" + config.volume + "%, scroll to adjust)"),
                    mouseX, mouseY);
        }
        if (w >= 196) {
            drawIconBtn(g, ccX, rowY, ctrlW, ctrlH, ICON_CC,
                    isInside(mouseX, mouseY, ccX, rowY, ctrlW, ctrlH), fade,
                    config.subtitlesEnabled ? 0xFF66E080 : 0xFFD0D6E2,
                    config.subtitlesEnabled ? "Captions: ON" : "Captions: OFF", mouseX, mouseY);
            drawIconBtn(g, loopX, rowY, ctrlW, ctrlH, ICON_LOOP,
                    isInside(mouseX, mouseY, loopX, rowY, ctrlW, ctrlH), fade,
                    config.loopVideo ? 0xFF66E080 : 0xFFD0D6E2,
                    config.loopVideo ? "Loop: ON" : "Loop: OFF", mouseX, mouseY);
            leftMostRightCtrl = loopX;
        }

        // Time / Live readout if room allows
        String timeStr = isLive ? "LIVE" : (VideoItem.formatDuration(pos) + (dur > 0 ? "/" + VideoItem.formatDuration(dur) : ""));
        int timeColor = isLive ? ((textAlpha << 24) | 0xFF5252) : muted;
        if (cx + font.width(timeStr) + 4 < leftMostRightCtrl) {
            g.text(font, timeStr, cx + 2, rowY + 2, timeColor, true);
        }

        // Resize grip diagonal ticks in bottom-right corner
        if (!config.locked && !theaterMode) {
            boolean resizeHover = isInside(mouseX, mouseY, x + w - 12, rowY, 12, ctrlH + 2);
            if (resizeHover) setTooltip("Drag to Resize", mouseX, rowY - 14);
            int gripColor = resizeHover ? white : muted;
            int gx = x + w - 4;
            int gy = y + h - 4;
            g.fill(gx - 5, gy, gx, gy + 1, gripColor);
            g.fill(gx, gy - 5, gx + 1, gy + 1, gripColor);
            g.fill(gx - 2, gy - 2, gx, gy, gripColor);
        }
    }

    private void drawIconBtn(GuiGraphicsExtractor g, int x, int y, int w, int h, Identifier iconTex,
                             boolean hovered, float fade, int iconRgb, String tooltip, int mouseX, int mouseY) {
        int bgA = Math.round(fade * (hovered ? 220.0f : 150.0f));
        g.blitSprite(RenderPipelines.GUI_TEXTURED, hovered ? SPRITE_BUTTON_HL : SPRITE_BUTTON, x, y, w, h, (bgA << 24) | 0xFFFFFF);
        int iconA = Math.clamp(Math.round(fade * 255.0f), 10, 255);
        int ix = x + (w - 9) / 2;
        int iy = y + (h - 9) / 2;
        drawIcon(g, iconTex, ix, iy, (iconA << 24) | (iconRgb & 0x00FFFFFF));
        if (hovered && tooltip != null) {
            setTooltip(tooltip, mouseX, y - 15);
        }
    }

    private void drawTextBtn(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h, String label,
                             boolean hovered, float fade, int labelRgb, String tooltip, int mouseX, int mouseY) {
        int bgA = Math.round(fade * (hovered ? 220.0f : 150.0f));
        g.blitSprite(RenderPipelines.GUI_TEXTURED, hovered ? SPRITE_BUTTON_HL : SPRITE_BUTTON, x, y, w, h, (bgA << 24) | 0xFFFFFF);
        int textA = Math.clamp(Math.round(fade * 255.0f), 10, 255);
        int tw = font.width(label);
        g.text(font, label, x + (w - tw) / 2, y + (h - 7) / 2, (textA << 24) | (labelRgb & 0x00FFFFFF), true);
        if (hovered && tooltip != null) {
            setTooltip(tooltip, mouseX, y - 15);
        }
    }

    private void drawIcon(GuiGraphicsExtractor g, Identifier iconTex, int x, int y, int argb) {
        int shadowA = ((argb >>> 24) * 140) / 255;
        g.blit(RenderPipelines.GUI_TEXTURED, iconTex, x + 1, y + 1, 0f, 0f, 9, 9, 9, 9, 9, 9, shadowA << 24);
        g.blit(RenderPipelines.GUI_TEXTURED, iconTex, x, y, 0f, 0f, 9, 9, 9, 9, 9, 9, argb);
    }

    private void setTooltip(String text, int mx, int my) {
        pendingTooltip = text;
        tooltipX = mx;
        tooltipY = my;
    }

    private void drawPendingTooltip(GuiGraphicsExtractor g, Font font, int screenW, int screenH) {
        if (pendingTooltip == null || pendingTooltip.isBlank()) return;
        int tw = font.width(pendingTooltip);
        int boxW = tw + 8;
        int boxH = 13;
        int bx = Math.clamp(tooltipX - boxW / 2, 4, Math.max(4, screenW - boxW - 4));
        int by = Math.clamp(tooltipY, 4, Math.max(4, screenH - boxH - 4));
        // Classic Minecraft tooltip dark background + subtle purple/slate border
        g.fill(bx, by, bx + boxW, by + boxH, 0xEE100818);
        g.outline(bx, by, boxW, boxH, 0xDD5030A0);
        g.text(font, pendingTooltip, bx + 4, by + 3, 0xFFFFFFFF, true);
    }

    public boolean onMouseClick(Screen screen, MouseButtonEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (!shouldRender(mc, true) || event.button() != 0) return false;

        Rect bounds = computeTargetBounds(mc, true);
        int x = bounds.x, y = bounds.y, w = bounds.w, h = bounds.h;
        double mx = event.x();
        double my = event.y();

        if (!isInside(mx, my, x - 4, y - 4, w + 8, h + 8)) {
            if (theaterMode) {
                theaterMode = false;
                return true;
            }
            return false;
        }

        if (config.audioOnlyBar) {
            int btnSize = 14;
            int gap = 2;
            int closeX = x + w - btnSize - 4;
            int videoX = closeX - btnSize - gap;
            int playX = videoX - btnSize - gap;
            int btnY = y + (h - btnSize) / 2 - 1;

            if (isInside(mx, my, closeX, btnY, btnSize, btnSize)) {
                playClick(mc);
                player.stopPlayback();
                return true;
            }
            if (isInside(mx, my, videoX, btnY, btnSize, btnSize)) {
                playClick(mc);
                player.setAudioOnlyBar(false);
                return true;
            }
            if (isInside(mx, my, playX, btnY, btnSize, btnSize)) {
                playClick(mc);
                player.togglePause();
                return true;
            }
            if (!config.locked) {
                draggingMove = true;
                dragOffsetX = mx - x;
                dragOffsetY = my - y;
            }
            return true;
        }

        boolean ultraCompact = w < 104;
        boolean compact = w < 164;
        int btnSize = ultraCompact ? 11 : 13;
        int gap = 2;
        int btnY = y + 2;

        int closeX = x + w - btnSize - 2;
        int hideX = closeX - btnSize - gap;
        int menuX = hideX - btnSize - gap;
        int theaterX = menuX - btnSize - gap;
        int audioX = theaterX - btnSize - gap;
        int browserX = audioX - btnSize - gap;
        int lockX = browserX - btnSize - gap;

        if (isInside(mx, my, closeX, btnY, btnSize, btnSize)) {
            playClick(mc);
            theaterMode = false;
            player.stopPlayback();
            return true;
        }
        if (isInside(mx, my, hideX, btnY, btnSize, btnSize)) {
            playClick(mc);
            theaterMode = false;
            config.visible = false;
            config.save();
            return true;
        }
        if (isInside(mx, my, menuX, btnY, btnSize, btnSize)) {
            playClick(mc);
            if (!(mc.gui.screen() instanceof PipBrowserScreen)) {
                mc.gui.setScreen(new PipBrowserScreen(mc.gui.screen()));
            }
            return true;
        }
        if (!ultraCompact && isInside(mx, my, theaterX, btnY, btnSize, btnSize)) {
            playClick(mc);
            toggleTheaterMode();
            return true;
        }
        if (!compact && isInside(mx, my, audioX, btnY, btnSize, btnSize)) {
            playClick(mc);
            theaterMode = false;
            player.setAudioOnlyBar(true);
            return true;
        }
        if (!compact && isInside(mx, my, browserX, btnY, btnSize, btnSize)) {
            playClick(mc);
            CraftPipMod.getBrowserSync().sendBackToBrowser();
            return true;
        }
        if (!compact && isInside(mx, my, lockX, btnY, btnSize, btnSize)) {
            playClick(mc);
            config.locked = !config.locked;
            config.save();
            player.showToast(config.locked ? "Position Locked" : "Position Unlocked");
            return true;
        }

        // Scrubber bar
        int barX = x + 4;
        int barY = y + h - (ultraCompact ? 19 : 23);
        int barW = w - 8;
        VideoItem cur = player.getCurrentVideo();
        if (cur != null && !cur.live && player.getDurationSeconds() > 0.5
                && isInside(mx, my, barX, barY, barW, 8)) {
            draggingScrub = true;
            scrubTo(mx, barX, barW);
            return true;
        }

        // Bottom controls
        int ctrlH = ultraCompact ? 11 : 12;
        int ctrlW = ultraCompact ? 13 : 14;
        int rowY = y + h - ctrlH - 2;
        int cx = x + 3;

        if (!compact) {
            if (isInside(mx, my, cx, rowY, ctrlW, ctrlH)) {
                playClick(mc);
                player.seekRelative(-10.0);
                return true;
            }
            cx += ctrlW + 2;
        }
        if (isInside(mx, my, cx, rowY, ctrlW, ctrlH)) {
            playClick(mc);
            player.togglePause();
            return true;
        }
        cx += ctrlW + 2;

        if (!ultraCompact) {
            if (isInside(mx, my, cx, rowY, ctrlW, ctrlH)) {
                playClick(mc);
                player.seekRelative(10.0);
                return true;
            }
            cx += ctrlW + 2;
        }
        if (!compact && !player.getQueueSnapshot().isEmpty()) {
            if (isInside(mx, my, cx, rowY, ctrlW, ctrlH)) {
                playClick(mc);
                player.playNextInQueue();
                return true;
            }
            cx += ctrlW + 2;
        }

        int resizeSize = theaterMode ? 0 : 9;
        int rightEdge = x + w - (theaterMode ? 3 : (resizeSize + 4));
        int speedW = 22;
        int speedX = rightEdge - speedW;
        int volW = ctrlW;
        int volX = (compact ? rightEdge : speedX - 2) - volW;
        int ccX = volX - ctrlW - 2;
        int loopX = ccX - ctrlW - 2;

        if (!compact && isInside(mx, my, speedX, rowY, speedW, ctrlH)) {
            playClick(mc);
            player.cycleSpeed();
            return true;
        }
        if (volX >= cx + 2 && isInside(mx, my, volX, rowY, volW, ctrlH)) {
            playClick(mc);
            player.toggleMute();
            return true;
        }
        if (w >= 196 && isInside(mx, my, ccX, rowY, ctrlW, ctrlH)) {
            playClick(mc);
            player.toggleSubtitles();
            return true;
        }
        if (w >= 196 && isInside(mx, my, loopX, rowY, ctrlW, ctrlH)) {
            playClick(mc);
            player.toggleLoop();
            return true;
        }

        if (!config.locked && !theaterMode && isInside(mx, my, x + w - 12, rowY - 2, 14, ctrlH + 6)) {
            draggingResize = true;
            resizeStartMouseX = mx;
            resizeStartWidth = config.pipWidth;
            return true;
        }

        if (!config.locked && !theaterMode) {
            draggingMove = true;
            dragOffsetX = mx - x;
            dragOffsetY = my - y;
        }
        return true;
    }

    public boolean onMouseDrag(Screen screen, MouseButtonEvent event) {
        if (!draggingMove && !draggingResize && !draggingScrub) return false;
        Minecraft mc = Minecraft.getInstance();
        int screenW = mc.getWindow().getGuiScaledWidth();
        int screenH = mc.getWindow().getGuiScaledHeight();

        if (draggingScrub) {
            Rect bounds = computeTargetBounds(mc, true);
            scrubTo(event.x(), bounds.x + 4, bounds.w - 8);
            return true;
        }
        if (draggingResize) {
            int delta = (int) Math.round(event.x() - resizeStartMouseX);
            // Math.clamp throws when max < min, which happens on very narrow windows.
            int maxW = Math.max(PipConfig.MIN_PIP_WIDTH, Math.min(PipConfig.MAX_PIP_WIDTH, screenW - 24));
            config.pipWidth = Math.clamp(resizeStartWidth + delta, PipConfig.MIN_PIP_WIDTH, maxW);
            return true;
        }
        if (draggingMove) {
            Rect bounds = computeTargetBounds(mc, true);
            int newX = (int) Math.round(event.x() - dragOffsetX);
            int newY = (int) Math.round(event.y() - dragOffsetY);
            config.updatePositionFromDrag(newX, newY, bounds.w, bounds.h, screenW, screenH);
            return true;
        }
        return false;
    }

    public boolean onMouseRelease(Screen screen, MouseButtonEvent event) {
        if (!draggingMove && !draggingResize && !draggingScrub) return false;
        boolean changedLayout = draggingMove || draggingResize;
        boolean wasScrub = draggingScrub;
        draggingMove = false;
        draggingResize = false;
        draggingScrub = false;
        if (wasScrub) {
            player.seekAbsolute(scrubPreviewSeconds);
        }
        if (changedLayout) {
            config.save();
        }
        return true;
    }

    public boolean onMouseScroll(Screen screen, double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        Minecraft mc = Minecraft.getInstance();
        if (!shouldRender(mc, true)) return false;
        Rect bounds = computeTargetBounds(mc, true);
        if (!isInside(mouseX, mouseY, bounds.x - 4, bounds.y - 4, bounds.w + 8, bounds.h + 8)) {
            return false;
        }
        int step = verticalAmount > 0 ? 5 : -5;
        player.adjustVolume(step);
        return true;
    }

    private void scrubTo(double mouseX, int barX, int barW) {
        double ratio = Math.clamp((mouseX - barX) / Math.max(1.0, barW), 0.0, 1.0);
        scrubPreviewSeconds = ratio * player.getDurationSeconds();
    }

    private static void playClick(Minecraft mc) {
        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    private static boolean isInside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx <= x + w && my >= y && my <= y + h;
    }

    private static String clipText(Font font, String text, int maxW) {
        if (text == null || maxW <= 6) return "";
        if (font.width(text) <= maxW) return text;
        int ellW = font.width("...");
        return font.plainSubstrByWidth(text, Math.max(0, maxW - ellW)) + "...";
    }

    private static String formatSpeed(double spd) {
        if (Math.abs(spd - Math.rint(spd)) < 0.01) {
            return ((int) Math.rint(spd)) + "x";
        }
        return String.format(java.util.Locale.ROOT, "%.2gx", spd);
    }

    public static Identifier getVideoIconSprite() {
        return SPRITE_VIDEO_ICON;
    }
}
