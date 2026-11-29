package com.craftpip.ui;

import com.craftpip.CraftPipMod;
import com.craftpip.config.PipConfig;
import com.craftpip.media.MediaInstaller;
import com.craftpip.media.PipPlayerManager;
import com.craftpip.media.ThumbnailCache;
import com.craftpip.media.VideoItem;
import com.craftpip.media.YouTubeService;
import com.craftpip.sync.BrowserSyncManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

/**
 * Native Minecraft-styled screen for standalone in-game YouTube search, URL/playlist playback,
 * 1-click cross-platform media engine installer, optional browser tab pull, queue/history, and settings.
 */
public final class PipBrowserScreen extends Screen {
    private static final Identifier SPRITE_POPUP_BG = Identifier.withDefaultNamespace("popup/background");
    private static final Identifier SPRITE_BUTTON = Identifier.withDefaultNamespace("widget/button");
    private static final Identifier SPRITE_BUTTON_HL = Identifier.withDefaultNamespace("widget/button_highlighted");
    private static final Identifier SPRITE_SCROLLER = Identifier.withDefaultNamespace("widget/scroller");
    private static final Identifier SPRITE_SCROLLER_BG = Identifier.withDefaultNamespace("widget/scroller_background");
    private static final Identifier SPRITE_SEARCH_ICON = Identifier.withDefaultNamespace("icon/search");

    private static final String[] QUICK_CHIPS = {"Minecraft", "Lofi Beats", "Hermitcraft", "Ambient Rain"};

    private enum Tab {
        SEARCH,
        QUEUE,
        SETTINGS
    }

    private final Screen parent;
    private final PipConfig config;
    private final PipPlayerManager player;
    private final BrowserSyncManager browserSync;

    private Tab activeTab;
    private int settingsPage = 0;
    private EditBox searchBox;
    private String lastQuery = "";

    private List<VideoItem> searchResults = new ArrayList<>();
    private boolean searching = false;
    private String searchStatus = "Search YouTube or paste a video / playlist URL above.";

    private int panelX, panelY, panelW, panelH;
    private int listX, listY, listW, listH;
    private double scrollOffset = 0.0;
    private boolean lastEngineReady = false;
    private boolean lastInstalling = false;

    public PipBrowserScreen(Screen parent) {
        this(parent, Tab.SEARCH);
    }

    private PipBrowserScreen(Screen parent, Tab initialTab) {
        super(Component.translatable("screen.craftpip.title"));
        this.parent = parent;
        this.activeTab = initialTab;
        this.config = CraftPipMod.getConfig();
        this.player = CraftPipMod.getPlayer();
        this.browserSync = CraftPipMod.getBrowserSync();
    }

    public static PipBrowserScreen openSettings(Screen parent) {
        return new PipBrowserScreen(parent, Tab.SETTINGS);
    }

    @Override
    protected void init() {
        clearWidgets();
        lastEngineReady = MediaInstaller.isEngineReady();
        lastInstalling = MediaInstaller.isInstalling();
        boolean pipVisible = config.visible && player.isActive() && !CraftPipMod.getHudOverlay().isTheaterMode();
        int pipW = pipVisible ? (config.audioOnlyBar ? 180 : config.effectiveWidth(this.width, this.height, player.getVideoAspect())) : 0;

        if (pipVisible && this.width >= 520) {
            int availW = this.width - pipW - 30;
            panelW = Math.clamp(availW, 320, 420);
            panelH = Math.min(314, this.height - 26);
            boolean pipOnLeft = config.corner == PipConfig.Corner.TOP_LEFT
                    || config.corner == PipConfig.Corner.BOTTOM_LEFT
                    || (config.corner == PipConfig.Corner.CUSTOM && config.normalizedX < 0.45f);
            panelX = pipOnLeft ? (this.width - panelW - 10) : 10;
            panelY = (this.height - panelH) / 2;
        } else {
            panelW = Math.min(420, this.width - 28);
            panelH = Math.min(314, this.height - 26);
            panelX = (this.width - panelW) / 2;
            panelY = (this.height - panelH) / 2;
        }

        int tabY = panelY + 24;
        int tabW = (panelW - 24) / 3;
        addRenderableWidget(Button.builder(Component.translatable("screen.craftpip.tab.search"), b -> switchTab(Tab.SEARCH))
                .bounds(panelX + 10, tabY, tabW - 2, 18).build());
        addRenderableWidget(Button.builder(Component.translatable("screen.craftpip.tab.queue"), b -> switchTab(Tab.QUEUE))
                .bounds(panelX + 10 + tabW + 1, tabY, tabW - 2, 18).build());
        addRenderableWidget(Button.builder(Component.translatable("screen.craftpip.tab.settings"), b -> switchTab(Tab.SETTINGS))
                .bounds(panelX + 10 + tabW * 2 + 2, tabY, tabW - 2, 18).build());

        if (activeTab == Tab.SEARCH) {
            initSearchTab();
        } else if (activeTab == Tab.QUEUE) {
            initQueueTab();
        } else {
            initSettingsTab();
        }

        int footerY = panelY + panelH - 25;
        addRenderableWidget(Button.builder(Component.literal(config.visible ? "PiP: Visible" : "PiP: Hidden"), b -> {
            config.visible = !config.visible;
            config.save();
            b.setMessage(Component.literal(config.visible ? "PiP: Visible" : "PiP: Hidden"));
        }).bounds(panelX + 10, footerY, 82, 18).build());

        addRenderableWidget(Button.builder(Component.literal(config.audioOnlyBar ? "Mode: Audio" : "Mode: Video"), b -> {
            player.setAudioOnlyBar(!config.audioOnlyBar);
            b.setMessage(Component.literal(config.audioOnlyBar ? "Mode: Audio" : "Mode: Video"));
        }).bounds(panelX + 96, footerY, 82, 18).build());

        addRenderableWidget(Button.builder(Component.translatable("screen.craftpip.done"), b -> onClose())
                .bounds(panelX + panelW - 76, footerY, 66, 18).build());
    }

    private boolean showTopBanner() {
        return !MediaInstaller.isEngineReady() || browserSync.getDetectedTab() != null;
    }

    private void initSearchTab() {
        int inputY = panelY + 47;
        int pasteW = 46;
        int goW = 52;
        int boxW = panelW - 20 - pasteW - goW - 8;

        searchBox = new EditBox(this.font, panelX + 10, inputY, boxW, 18, Component.literal("Search YouTube"));
        searchBox.setMaxLength(256);
        searchBox.setHint(Component.translatable("screen.craftpip.search_hint"));
        searchBox.setValue(lastQuery);
        searchBox.setResponder(v -> lastQuery = v);
        addRenderableWidget(searchBox);
        setInitialFocus(searchBox);

        addRenderableWidget(Button.builder(Component.translatable("screen.craftpip.search"), b -> submitSearchOrUrl(searchBox.getValue()))
                .bounds(panelX + 10 + boxW + 4, inputY, goW, 18).build());

        addRenderableWidget(Button.builder(Component.translatable("screen.craftpip.paste"), b -> {
            String clip = Minecraft.getInstance().keyboardHandler.getClipboard();
            if (clip != null && !clip.isBlank()) {
                String trimmed = clip.trim();
                searchBox.setValue(trimmed);
                lastQuery = trimmed;
                submitSearchOrUrl(trimmed);
            }
        }).bounds(panelX + 10 + boxW + 4 + goW + 4, inputY, pasteW, 18).build());

        // If media engine needs 1-click install on this machine, show install button inside the top banner
        if (!MediaInstaller.isEngineReady()) {
            int btnW = 104;
            int btnX = panelX + panelW - btnW - 15;
            int btnY = panelY + 77;
            Button installBtn = Button.builder(
                    Component.literal(MediaInstaller.isInstalling() ? "Installing..." : "Install Engine"),
                    b -> {
                        b.active = false;
                        b.setMessage(Component.literal("Installing..."));
                        MediaInstaller.installMissingAsync(() -> Minecraft.getInstance().execute(() -> {
                            if (Minecraft.getInstance().gui.screen() == this) init();
                        }));
                    }
            ).bounds(btnX, btnY, btnW, 18).build();
            installBtn.active = !MediaInstaller.isInstalling();
            addRenderableWidget(installBtn);
        }

        int bannerOffset = showTopBanner() ? 38 : 0;
        listX = panelX + 10;
        listY = panelY + 70 + bannerOffset;
        listW = panelW - 20;
        listH = Math.max(60, panelH - 100 - bannerOffset);
    }

    private void initQueueTab() {
        int topBtnY = panelY + 47;
        int x = panelX + 10;
        addRenderableWidget(Button.builder(Component.literal(player.isPaused() ? "Resume" : "Pause"), b -> {
            player.togglePause();
            b.setMessage(Component.literal(player.isPaused() ? "Resume" : "Pause"));
        }).bounds(x, topBtnY, 54, 18).build());
        x += 58;

        addRenderableWidget(Button.builder(Component.literal("Skip"), b -> player.playNextInQueue())
                .bounds(x, topBtnY, 40, 18).build());
        x += 44;

        addRenderableWidget(Button.builder(Component.literal("Theater"), b -> {
            CraftPipMod.getHudOverlay().toggleTheaterMode();
            init();
        }).bounds(x, topBtnY, 54, 18).build());
        x += 58;

        addRenderableWidget(Button.builder(Component.literal("Browser"), b -> browserSync.sendBackToBrowser())
                .bounds(x, topBtnY, 54, 18).build());
        x += 58;

        addRenderableWidget(Button.builder(Component.literal("Stop"), b -> {
            player.stopPlayback();
            init();
        }).bounds(x, topBtnY, 38, 18).build());

        addRenderableWidget(Button.builder(Component.literal("Clear Q"), b -> player.clearQueue())
                .bounds(panelX + panelW - 64, topBtnY, 54, 18).build());

        listX = panelX + 10;
        listY = panelY + 70;
        listW = panelW - 20;
        listH = panelH - 100;
    }

    private void initSettingsTab() {
        int colGap = 8;
        int colW = (panelW - 20 - colGap) / 2;
        int leftX = panelX + 10;
        int rightX = leftX + colW + colGap;

        int subY = panelY + 46;
        addRenderableWidget(Button.builder(
                Component.literal(settingsPage == 0 ? "[ Display & HUD ]" : "Display & HUD"),
                b -> {
                    settingsPage = 0;
                    init();
                }
        ).bounds(leftX, subY, colW, 17).build());
        addRenderableWidget(Button.builder(
                Component.literal(settingsPage == 1 ? "[ Playback & Extras ]" : "Playback & Extras"),
                b -> {
                    settingsPage = 1;
                    init();
                }
        ).bounds(rightX, subY, colW, 17).build());

        int y = panelY + 68;
        int rowStep = Math.min(22, Math.max(18, (panelH - 122) / 6));
        int btnH = Math.min(18, rowStep - 2);

        if (settingsPage == 0) {
            addRenderableWidget(Button.builder(Component.literal("Frame: " + config.frameStyle.label), b -> {
                config.frameStyle = config.frameStyle.next();
                config.save();
                b.setMessage(Component.literal("Frame: " + config.frameStyle.label));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("Corner: " + config.corner.label), b -> {
                config.corner = switch (config.corner) {
                    case TOP_RIGHT -> PipConfig.Corner.BOTTOM_RIGHT;
                    case BOTTOM_RIGHT -> PipConfig.Corner.BOTTOM_LEFT;
                    case BOTTOM_LEFT -> PipConfig.Corner.TOP_LEFT;
                    default -> PipConfig.Corner.TOP_RIGHT;
                };
                config.save();
                b.setMessage(Component.literal("Corner: " + config.corner.label));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(new SizeSlider(leftX, y, colW, btnH));
            addRenderableWidget(new OpacitySlider(rightX, y, colW, btnH));
            y += rowStep;

            addRenderableWidget(Button.builder(Component.literal("Smart HUD Dodge: " + onOff(config.smartHudDodge)), b -> {
                config.smartHudDodge = !config.smartHudDodge;
                config.save();
                b.setMessage(Component.literal("Smart HUD Dodge: " + onOff(config.smartHudDodge)));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("Auto Shorts Aspect: " + onOff(config.autoAspectRatio)), b -> {
                config.autoAspectRatio = !config.autoAspectRatio;
                config.save();
                b.setMessage(Component.literal("Auto Shorts Aspect: " + onOff(config.autoAspectRatio)));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(Button.builder(Component.literal("Audio-Only Bar: " + onOff(config.audioOnlyBar)), b -> {
                player.setAudioOnlyBar(!config.audioOnlyBar);
                b.setMessage(Component.literal("Audio-Only Bar: " + onOff(config.audioOnlyBar)));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("Hide in F1: " + onOff(config.hideInF1)), b -> {
                config.hideInF1 = !config.hideInF1;
                config.save();
                b.setMessage(Component.literal("Hide in F1: " + onOff(config.hideInF1)));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(Button.builder(Component.literal("Show in Menus: " + onOff(config.showInMenus)), b -> {
                config.showInMenus = !config.showInMenus;
                config.save();
                b.setMessage(Component.literal("Show in Menus: " + onOff(config.showInMenus)));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("Lock Position: " + onOff(config.locked)), b -> {
                config.locked = !config.locked;
                config.save();
                b.setMessage(Component.literal("Lock Position: " + onOff(config.locked)));
            }).bounds(rightX, y, colW, btnH).build());
        } else {
            addRenderableWidget(new VolumeSlider(leftX, y, colW, btnH));
            addRenderableWidget(Button.builder(Component.literal("Max Quality: " + config.maxQualityHeight + "p"), b -> {
                config.cycleQuality();
                player.onQualityChanged();
                b.setMessage(Component.literal("Max Quality: " + config.maxQualityHeight + "p"));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(Button.builder(Component.literal("Video FPS: " + config.targetFps), b -> {
                config.cycleTargetFps();
                b.setMessage(Component.literal("Video FPS: " + config.targetFps));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("SponsorBlock: " + onOff(config.sponsorBlock)), b -> {
                config.sponsorBlock = !config.sponsorBlock;
                config.save();
                b.setMessage(Component.literal("SponsorBlock: " + onOff(config.sponsorBlock)));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(Button.builder(Component.literal("Captions (CC): " + onOff(config.subtitlesEnabled)), b -> {
                player.toggleSubtitles();
                b.setMessage(Component.literal("Captions (CC): " + onOff(config.subtitlesEnabled)));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("Duck MC Music: " + onOff(config.duckMinecraftMusic)), b -> {
                config.duckMinecraftMusic = !config.duckMinecraftMusic;
                config.save();
                b.setMessage(Component.literal("Duck MC Music: " + onOff(config.duckMinecraftMusic)));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(Button.builder(Component.literal("Sync Master Vol: " + onOff(config.syncMasterVolume)), b -> {
                config.syncMasterVolume = !config.syncMasterVolume;
                config.save();
                b.setMessage(Component.literal("Sync Master Vol: " + onOff(config.syncMasterVolume)));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("Loop Video: " + onOff(config.loopVideo)), b -> {
                player.toggleLoop();
                b.setMessage(Component.literal("Loop Video: " + onOff(config.loopVideo)));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(Button.builder(Component.literal("Resume Session: " + onOff(config.resumeSession)), b -> {
                config.resumeSession = !config.resumeSession;
                config.save();
                b.setMessage(Component.literal("Resume Session: " + onOff(config.resumeSession)));
            }).bounds(leftX, y, colW, btnH).build());

            addRenderableWidget(Button.builder(Component.literal("Pause w/ Game: " + onOff(config.pauseOnGamePause)), b -> {
                config.pauseOnGamePause = !config.pauseOnGamePause;
                config.save();
                b.setMessage(Component.literal("Pause w/ Game: " + onOff(config.pauseOnGamePause)));
            }).bounds(rightX, y, colW, btnH).build());
            y += rowStep;

            addRenderableWidget(Button.builder(
                    Component.literal(MediaInstaller.isEngineReady() ? "Engine: Installed" : "Install Media Engine"),
                    b -> {
                        if (!MediaInstaller.isEngineReady() && !MediaInstaller.isInstalling()) {
                            b.active = false;
                            b.setMessage(Component.literal("Installing..."));
                            MediaInstaller.installMissingAsync(() -> Minecraft.getInstance().execute(() -> {
                            if (Minecraft.getInstance().gui.screen() == this) init();
                        }));
                        }
                    }
            ).bounds(leftX, y, colW * 2 + colGap, btnH).build());
        }
    }

    private void switchTab(Tab tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        scrollOffset = 0.0;
        init();
    }

    public void triggerExternalSearch(String query) {
        if (query == null || query.isBlank()) return;
        this.activeTab = Tab.SEARCH;
        this.lastQuery = query.trim();
        if (this.searchBox != null) {
            this.searchBox.setValue(this.lastQuery);
        }
        submitSearchOrUrl(this.lastQuery);
    }

    private void submitSearchOrUrl(String raw) {
        String input = raw == null ? "" : raw.trim();
        if (input.isEmpty()) return;

        if (YouTubeService.isYouTubeUrl(input)) {
            searching = true;
            searchStatus = "Resolving YouTube URL...";
            YouTubeService.resolveUrl(input).thenAccept(items -> Minecraft.getInstance().execute(() -> {
                searching = false;
                if (items.isEmpty()) {
                    searchStatus = "Could not load that YouTube URL.";
                } else {
                    searchResults = new ArrayList<>(items);
                    scrollOffset = 0.0;
                    player.playVideo(items.getFirst());
                    if (items.size() > 1) {
                        for (int i = 1; i < items.size(); i++) player.enqueue(items.get(i));
                        searchStatus = "Loaded playlist (" + items.size() + " videos).";
                    } else {
                        searchStatus = "Playing: " + items.getFirst().title;
                    }
                }
            }));
        } else {
            searching = true;
            searchStatus = "Searching YouTube for \"" + input + "\"...";
            YouTubeService.search(input, 10).thenAccept(items -> Minecraft.getInstance().execute(() -> {
                searching = false;
                searchResults = new ArrayList<>(items);
                scrollOffset = 0.0;
                searchStatus = items.isEmpty() ? "No videos found for \"" + input + "\"." : "";
            }));
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(g, mouseX, mouseY, partialTick);
        g.blitSprite(RenderPipelines.GUI_TEXTURED, SPRITE_POPUP_BG, panelX, panelY, panelW, panelH);
        if (activeTab == Tab.SEARCH && showTopBanner()) {
            int bx = panelX + 10;
            int by = panelY + 70;
            int bw = panelW - 20;
            int bh = 32;
            if (!MediaInstaller.isEngineReady()) {
                g.fill(bx, by, bx + bw, by + bh, 0xCC241C16);
                g.outline(bx, by, bw, bh, 0xFFE6A23C);
            } else if (browserSync.getDetectedTab() != null) {
                g.fill(bx, by, bx + bw, by + bh, 0xCC161820);
                g.outline(bx, by, bw, bh, 0xFF3A3F4E);
            }
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);

        g.blitSprite(RenderPipelines.GUI_TEXTURED, PipHudOverlay.getVideoIconSprite(), panelX + 10, panelY + 7, 12, 12);
        g.text(this.font, this.title, panelX + 26, panelY + 9, 0xFFFFFFFF, true);

        boolean ready = MediaInstaller.isEngineReady();
        String statusBadge = ready ? "Standalone Ready"
                : (MediaInstaller.isInstalling() ? "Installing Engine..." : "1-Click Setup Needed");
        int badgeColor = ready ? 0xFF66E080 : 0xFFFFCA28;
        int bw = this.font.width(statusBadge);
        g.text(this.font, statusBadge, panelX + panelW - bw - 12, panelY + 9, badgeColor, true);

        int tabW = (panelW - 24) / 3;
        int tabIdx = activeTab.ordinal();
        int underlineX = panelX + 10 + tabIdx * (tabW + 1);
        g.fill(underlineX + 2, panelY + 41, underlineX + tabW - 4, panelY + 43, 0xFFE53935);

        if (activeTab == Tab.SEARCH) {
            renderTopBanner(g, mouseX, mouseY);
            renderSearchResultsList(g, mouseX, mouseY);
        } else if (activeTab == Tab.QUEUE) {
            renderQueueAndHistory(g, mouseX, mouseY);
        } else if (activeTab == Tab.SETTINGS) {
            renderSettingsFooter(g);
        }
    }

    private void renderTopBanner(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        if (!showTopBanner()) return;
        int bx = panelX + 10;
        int by = panelY + 70;
        int bw = panelW - 20;
        int bh = 32;

        if (!MediaInstaller.isEngineReady()) {
            String title = MediaInstaller.isInstalling()
                    ? MediaInstaller.getInstallStatus()
                    : "One-time media engine download (yt-dlp + ffmpeg)";
            g.text(this.font, clip(title, bw - 120), bx + 8, by + 6, 0xFFFFE082, true);

            if (MediaInstaller.isInstalling()) {
                int barW = bw - 124;
                g.fill(bx + 8, by + 20, bx + 8 + barW, by + 25, 0xFF2A2D38);
                g.fill(bx + 8, by + 20, bx + 8 + Math.round(barW * MediaInstaller.getInstallProgress()), by + 25, 0xFF66E080);
            } else {
                g.text(this.font, clip("Installs inside config/craftpip/bin/ automatically.", bw - 120),
                        bx + 8, by + 18, 0xFFCBC4BA, false);
            }
            return;
        }

        BrowserSyncManager.BrowserTabInfo tab = browserSync.getDetectedTab();
        if (tab == null) return;

        g.fill(bx + 7, by + 7, bx + 11, by + 11, tab.playing() ? 0xFF55E078 : 0xFFFFCA28);
        String posStr = tab.live() ? "LIVE" : VideoItem.formatDuration(tab.estimatedCurrentPosition());
        g.text(this.font, "Browser Tab (" + posStr + (tab.playing() ? " - Playing)" : " - Paused)"),
                bx + 15, by + 5, 0xFFB6F2C5, false);

        int pullW = 68;
        int pullX = bx + bw - pullW - 5;
        int btnY = by + 7;
        int maxTitleW = Math.max(40, pullX - (bx + 8) - 6);
        String title = clip(tab.title() + (tab.channel().isBlank() ? "" : " - " + tab.channel()), maxTitleW);
        g.text(this.font, title, bx + 8, by + 18, 0xFFFFFFFF, true);

        drawInlineButton(g, pullX, btnY, pullW, 18, "Pull to PiP", isInside(mouseX, mouseY, pullX, btnY, pullW, 18));
    }

    private void renderSearchResultsList(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        g.fill(listX, listY, listX + listW, listY + listH, 0x99111319);
        g.outline(listX, listY, listW, listH, 0xFF343846);

        if (searchResults.isEmpty()) {
            String msg = clip(searchStatus, listW - 16);
            int mw = this.font.width(msg);
            g.text(this.font, msg, listX + Math.max(8, (listW - mw) / 2), listY + 20, 0xFFB8C0D0, false);

            if (!searching && listH >= 84) {
                g.text(this.font, "Quick picks:", listX + 12, listY + 42, 0xFF8F98A8, false);
                int cx = listX + 12;
                int cy = listY + 56;
                for (String chip : QUICK_CHIPS) {
                    int cw = this.font.width(chip) + 14;
                    if (cx + cw > listX + listW - 8) break;
                    drawInlineButton(g, cx, cy, cw, 18, chip, isInside(mouseX, mouseY, cx, cy, cw, 18));
                    cx += cw + 6;
                }
            }
            return;
        }

        int rowH = 44;
        int contentH = searchResults.size() * rowH;
        double maxScroll = Math.max(0.0, contentH - listH);
        scrollOffset = Math.clamp(scrollOffset, 0.0, maxScroll);

        g.enableScissor(listX + 1, listY + 1, listX + listW - 1, listY + listH - 1);
        int baseY = listY - (int) Math.round(scrollOffset);

        for (int i = 0; i < searchResults.size(); i++) {
            int ry = baseY + i * rowH;
            if (ry + rowH < listY || ry > listY + listH) continue;
            VideoItem item = searchResults.get(i);
            boolean rowHover = isInside(mouseX, mouseY, listX + 2, ry + 1, listW - 10, rowH - 2);
            renderVideoRow(g, item, listX + 4, ry + 2, listW - 14, rowH - 4, mouseX, mouseY, rowHover, -1, 0);
        }
        g.disableScissor();

        drawScrollbar(g, contentH, maxScroll);
    }

    private void renderQueueAndHistory(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        g.fill(listX, listY, listX + listW, listY + listH, 0x99111319);
        g.outline(listX, listY, listW, listH, 0xFF343846);

        List<QueueEntry> entries = buildQueueAndHistoryEntries();
        if (entries.isEmpty()) {
            String msg = "Nothing playing yet. Search or paste any YouTube URL!";
            int mw = this.font.width(msg);
            g.text(this.font, msg, listX + Math.max(8, (listW - mw) / 2), listY + listH / 2 - 4, 0xFF9EA6B6, false);
            return;
        }

        int queueSize = player.getQueueSnapshot().size();
        int contentH = 0;
        for (QueueEntry e : entries) contentH += e.height();
        double maxScroll = Math.max(0.0, contentH - listH);
        scrollOffset = Math.clamp(scrollOffset, 0.0, maxScroll);

        g.enableScissor(listX + 1, listY + 1, listX + listW - 1, listY + listH - 1);
        int cy = listY - (int) Math.round(scrollOffset);
        for (QueueEntry e : entries) {
            int h = e.height();
            if (cy + h >= listY && cy <= listY + listH) {
                if (e.header != null) {
                    g.text(this.font, e.header, listX + 8, cy + 5, 0xFFFFD54F, true);
                } else if (e.item != null) {
                    boolean rowHover = isInside(mouseX, mouseY, listX + 2, cy + 1, listW - 10, h - 2);
                    renderVideoRow(g, e.item, listX + 4, cy + 2, listW - 14, h - 4, mouseX, mouseY, rowHover, e.queueIndex, queueSize);
                }
            }
            cy += h;
        }
        g.disableScissor();

        drawScrollbar(g, contentH, maxScroll);
    }

    private void renderVideoRow(GuiGraphicsExtractor g, VideoItem item, int x, int y, int w, int h,
                                int mouseX, int mouseY, boolean hovered, int queueIndex, int queueSize) {
        g.fill(x, y, x + w, y + h, hovered ? 0xCC262A36 : 0x991A1D26);
        g.outline(x, y, w, h, hovered ? 0xFF5D657A : 0xFF2D313D);

        int th = h - 6;
        int tw = Math.round(th * 16.0f / 9.0f);
        int tx = x + 4;
        int ty = y + 3;
        Identifier thumb = ThumbnailCache.getOrRequest(item.effectiveThumbnailUrl());
        if (thumb != null) {
            g.blit(RenderPipelines.GUI_TEXTURED, thumb, tx, ty, 0.0f, 0.0f, tw, th, tw, th, tw, th, 0xFFFFFFFF);
        } else {
            g.fill(tx, ty, tx + tw, ty + th, 0xFF12141A);
            g.blitSprite(RenderPipelines.GUI_TEXTURED, SPRITE_SEARCH_ICON, tx + (tw - 10) / 2, ty + (th - 10) / 2, 10, 10);
        }

        String durStr = item.live ? "LIVE" : (item.durationSeconds > 0 ? VideoItem.formatDuration(item.durationSeconds) : "");
        if (!durStr.isEmpty()) {
            int dw = this.font.width(durStr);
            g.fill(tx + tw - dw - 4, ty + th - 10, tx + tw - 1, ty + th - 1, item.live ? 0xD8C62828 : 0xCC0D0E12);
            g.text(this.font, durStr, tx + tw - dw - 2, ty + th - 9, 0xFFFFFFFF, false);
        }

        boolean isQueueItem = queueIndex >= 0;
        int btnY = y + (h - 18) / 2;
        int rightCursor = x + w - 4;

        if (isQueueItem) {
            int rmW = 18;
            int rmX = rightCursor - rmW;
            rightCursor = rmX - 2;
            int downW = 16;
            int downX = rightCursor - downW;
            rightCursor = downX - 2;
            int upW = 16;
            int upX = rightCursor - upW;
            rightCursor = upX - 3;
            int playW = 34;
            int playX = rightCursor - playW;
            rightCursor = playX - 6;

            drawInlineButton(g, playX, btnY, playW, 18, "Play", isInside(mouseX, mouseY, playX, btnY, playW, 18));
            drawInlineButton(g, upX, btnY, upW, 18, "^", queueIndex > 0 && isInside(mouseX, mouseY, upX, btnY, upW, 18));
            drawInlineButton(g, downX, btnY, downW, 18, "v", queueIndex < queueSize - 1 && isInside(mouseX, mouseY, downX, btnY, downW, 18));
            drawInlineButton(g, rmX, btnY, rmW, 18, "x", isInside(mouseX, mouseY, rmX, btnY, rmW, 18));
        } else {
            int qBtnW = 46;
            int playBtnW = 36;
            int qBtnX = rightCursor - qBtnW;
            int playBtnX = qBtnX - playBtnW - 4;
            rightCursor = playBtnX - 6;

            drawInlineButton(g, playBtnX, btnY, playBtnW, 18, "Play", isInside(mouseX, mouseY, playBtnX, btnY, playBtnW, 18));
            drawInlineButton(g, qBtnX, btnY, qBtnW, 18, "+ Queue", isInside(mouseX, mouseY, qBtnX, btnY, qBtnW, 18));
        }

        int textX = tx + tw + 7;
        int maxTextW = Math.max(30, rightCursor - textX);
        g.text(this.font, clip(item.title, maxTextW), textX, y + 6, 0xFFFFFFFF, true);
        if (item.channel != null && !item.channel.isBlank()) {
            g.text(this.font, clip(item.channel, maxTextW), textX, y + 19, 0xFF9EA6B6, false);
        }
    }

    private void renderSettingsFooter(GuiGraphicsExtractor g) {
        int y = panelY + panelH - 46;
        String info = "Decode: " + player.getDecodeWidth() + "x" + player.getDecodeHeight()
                + " @ " + config.targetFps + "fps | SponsorBlock: " + onOff(config.sponsorBlock);
        g.text(this.font, clip(info, panelW - 24), panelX + 12, y, 0xFF98A4B8, false);
        g.text(this.font, clip("Keys: Y Menu, ] Play, [ Hide, \\ Pull Tab, ' Theater, ; Audio Bar", panelW - 24),
                panelX + 12, y + 10, 0xFF838C9E, false);
    }

    private void drawScrollbar(GuiGraphicsExtractor g, int contentH, double maxScroll) {
        if (maxScroll <= 0.0) return;
        int sbX = listX + listW - 6;
        int sbY = listY + 2;
        int sbH = listH - 4;
        g.blitSprite(RenderPipelines.GUI_TEXTURED, SPRITE_SCROLLER_BG, sbX, sbY, 5, sbH);
        int thumbH = Math.max(18, (int) ((double) sbH * listH / contentH));
        int thumbY = sbY + (int) ((scrollOffset / maxScroll) * (sbH - thumbH));
        g.blitSprite(RenderPipelines.GUI_TEXTURED, SPRITE_SCROLLER, sbX, thumbY, 5, thumbH);
    }

    private void drawInlineButton(GuiGraphicsExtractor g, int x, int y, int w, int h, String label, boolean hovered) {
        g.blitSprite(RenderPipelines.GUI_TEXTURED, hovered ? SPRITE_BUTTON_HL : SPRITE_BUTTON, x, y, w, h);
        int tw = this.font.width(label);
        g.text(this.font, label, x + (w - tw) / 2, y + (h - 7) / 2, hovered ? 0xFFFFFFA0 : 0xFFFFFFFF, true);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        if (event.button() != 0) return false;
        double mx = event.x();
        double my = event.y();

        if (activeTab == Tab.SEARCH) {
            if (MediaInstaller.isEngineReady()) {
                BrowserSyncManager.BrowserTabInfo tab = browserSync.getDetectedTab();
                if (tab != null) {
                    int bx = panelX + 10;
                    int by = panelY + 70;
                    int bw = panelW - 20;
                    int pullW = 68;
                    int pullX = bx + bw - pullW - 5;
                    int btnY = by + 7;
                    if (isInside(mx, my, pullX, btnY, pullW, 18)) {
                        playClick();
                        browserSync.pullTab(tab);
                        return true;
                    }
                }
            }

            if (searchResults.isEmpty() && !searching && listH >= 84) {
                int cx = listX + 12;
                int cy = listY + 56;
                for (String chip : QUICK_CHIPS) {
                    int cw = this.font.width(chip) + 14;
                    if (cx + cw > listX + listW - 8) break;
                    if (isInside(mx, my, cx, cy, cw, 18)) {
                        playClick();
                        searchBox.setValue(chip);
                        lastQuery = chip;
                        submitSearchOrUrl(chip);
                        return true;
                    }
                    cx += cw + 6;
                }
            }

            if (isInside(mx, my, listX, listY, listW, listH)) {
                int rowH = 44;
                int baseY = listY - (int) Math.round(scrollOffset);
                for (int i = 0; i < searchResults.size(); i++) {
                    int ry = baseY + i * rowH;
                    if (!isInside(mx, my, listX + 4, ry + 2, listW - 14, rowH - 4)) continue;
                    VideoItem item = searchResults.get(i);
                    int x = listX + 4;
                    int w = listW - 14;
                    int qBtnW = 46;
                    int playBtnW = 36;
                    int qBtnX = x + w - qBtnW - 4;
                    int playBtnX = qBtnX - playBtnW - 4;
                    int rBtnY = ry + 2 + (rowH - 4 - 18) / 2;

                    if (isInside(mx, my, qBtnX, rBtnY, qBtnW, 18)) {
                        playClick();
                        player.enqueue(item);
                        return true;
                    }
                    if (isInside(mx, my, playBtnX, rBtnY, playBtnW, 18) || doubleClick) {
                        playClick();
                        player.playVideo(item);
                        return true;
                    }
                }
            }
        } else if (activeTab == Tab.QUEUE && isInside(mx, my, listX, listY, listW, listH)) {
            List<QueueEntry> entries = buildQueueAndHistoryEntries();
            int queueSize = player.getQueueSnapshot().size();
            int cy = listY - (int) Math.round(scrollOffset);
            for (QueueEntry e : entries) {
                int h = e.height();
                if (e.item != null && isInside(mx, my, listX + 4, cy + 2, listW - 14, h - 4)) {
                    int x = listX + 4;
                    int w = listW - 14;
                    int rBtnY = cy + 2 + (h - 4 - 18) / 2;
                    int rightCursor = x + w - 4;

                    if (e.queueIndex >= 0) {
                        int rmX = rightCursor - 18;
                        int downX = rmX - 2 - 16;
                        int upX = downX - 2 - 16;
                        int playX = upX - 3 - 34;

                        if (isInside(mx, my, rmX, rBtnY, 18, 18)) {
                            playClick();
                            player.removeFromQueue(e.queueIndex);
                            return true;
                        }
                        if (e.queueIndex < queueSize - 1 && isInside(mx, my, downX, rBtnY, 16, 18)) {
                            playClick();
                            player.moveQueueItem(e.queueIndex, 1);
                            return true;
                        }
                        if (e.queueIndex > 0 && isInside(mx, my, upX, rBtnY, 16, 18)) {
                            playClick();
                            player.moveQueueItem(e.queueIndex, -1);
                            return true;
                        }
                        if (isInside(mx, my, playX, rBtnY, 34, 18) || doubleClick) {
                            playClick();
                            player.removeFromQueue(e.queueIndex);
                            player.playVideo(e.item);
                            return true;
                        }
                    } else {
                        int qBtnX = rightCursor - 46;
                        int playBtnX = qBtnX - 36 - 4;
                        if (isInside(mx, my, qBtnX, rBtnY, 46, 18)) {
                            playClick();
                            player.enqueue(e.item);
                            return true;
                        }
                        if (isInside(mx, my, playBtnX, rBtnY, 36, 18) || doubleClick) {
                            playClick();
                            player.playVideo(e.item, e.resumePosSeconds);
                            return true;
                        }
                    }
                }
                cy += h;
            }
        }

        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if ((activeTab == Tab.SEARCH || activeTab == Tab.QUEUE) && isInside(mouseX, mouseY, listX, listY, listW, listH)) {
            scrollOffset = Math.max(0.0, scrollOffset - verticalAmount * 26.0);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (activeTab == Tab.SEARCH && searchBox != null && searchBox.isFocused()) {
            if (event.key() == GLFW.GLFW_KEY_ENTER || event.key() == GLFW.GLFW_KEY_KP_ENTER) {
                submitSearchOrUrl(searchBox.getValue());
                return true;
            }
        }
        return super.keyPressed(event);
    }

    @Override
    public void tick() {
        super.tick();
        boolean ready = MediaInstaller.isEngineReady();
        boolean inst = MediaInstaller.isInstalling();
        if (ready != lastEngineReady || inst != lastInstalling) {
            init();
        }
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private List<QueueEntry> buildQueueAndHistoryEntries() {
        List<QueueEntry> list = new ArrayList<>();
        VideoItem current = player.getCurrentVideo();
        if (current != null) {
            list.add(new QueueEntry("Now Playing", null, -1, 0.0));
            list.add(new QueueEntry(null, current, -1, 0.0));
        } else if (config.resumeSession && config.lastVideo != null) {
            String at = VideoItem.formatDuration(config.lastPositionSeconds);
            list.add(new QueueEntry("Resume Last Session (" + at + ")", null, -1, 0.0));
            list.add(new QueueEntry(null, config.lastVideo, -1, config.lastPositionSeconds));
        }
        List<VideoItem> q = player.getQueueSnapshot();
        if (!q.isEmpty()) {
            list.add(new QueueEntry("Up Next (" + q.size() + ")", null, -1, 0.0));
            for (int i = 0; i < q.size(); i++) {
                list.add(new QueueEntry(null, q.get(i), i, 0.0));
            }
        }
        if (!config.history.isEmpty()) {
            list.add(new QueueEntry("Recently Watched", null, -1, 0.0));
            for (VideoItem h : config.history) {
                list.add(new QueueEntry(null, h, -1, 0.0));
            }
        }
        return list;
    }

    private record QueueEntry(String header, VideoItem item, int queueIndex, double resumePosSeconds) {
        int height() {
            return header != null ? 18 : 44;
        }
    }

    private void playClick() {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    private String clip(String text, int maxW) {
        if (text == null || maxW <= 6) return "";
        if (this.font.width(text) <= maxW) return text;
        int ell = this.font.width("...");
        return this.font.plainSubstrByWidth(text, Math.max(0, maxW - ell)) + "...";
    }

    private static boolean isInside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx <= x + w && my >= y && my <= y + h;
    }

    private static String onOff(boolean v) {
        return v ? "ON" : "OFF";
    }

    private final class OpacitySlider extends AbstractSliderButton {
        OpacitySlider(int x, int y, int w, int h) {
            super(x, y, w, h, Component.empty(), (config.idleOpacity - 0.35f) / 0.65f);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            int pct = Math.round(config.idleOpacity * 100.0f);
            setMessage(Component.literal("Idle Opacity: " + pct + "%"));
        }

        @Override
        protected void applyValue() {
            config.idleOpacity = 0.35f + (float) (this.value * 0.65);
            config.save();
        }
    }

    private final class VolumeSlider extends AbstractSliderButton {
        VolumeSlider(int x, int y, int w, int h) {
            super(x, y, w, h, Component.empty(), config.volume / 100.0);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal("Volume: " + config.volume + "%"));
        }

        @Override
        protected void applyValue() {
            player.setVolume((int) Math.round(this.value * 100.0));
        }
    }

    private final class SizeSlider extends AbstractSliderButton {
        SizeSlider(int x, int y, int w, int h) {
            super(x, y, w, h, Component.empty(),
                    (double) (config.pipWidth - PipConfig.MIN_PIP_WIDTH) / (PipConfig.MAX_PIP_WIDTH - PipConfig.MIN_PIP_WIDTH));
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal("PiP Size: " + config.pipWidth + "px"));
        }

        @Override
        protected void applyValue() {
            config.pipWidth = (int) Math.round(
                    PipConfig.MIN_PIP_WIDTH + this.value * (PipConfig.MAX_PIP_WIDTH - PipConfig.MIN_PIP_WIDTH));
            config.save();
        }
    }
}
