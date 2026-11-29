package com.craftpip;

import com.craftpip.config.PipConfig;
import com.craftpip.media.MediaInstaller;
import com.craftpip.media.PipPlayerManager;
import com.craftpip.media.SponsorBlockService;
import com.craftpip.media.SubtitleTrack;
import com.craftpip.media.ThumbnailCache;
import com.craftpip.media.YouTubeService;
import com.craftpip.sync.BrowserSyncManager;
import com.craftpip.ui.PipBrowserScreen;
import com.craftpip.ui.PipHudOverlay;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CraftPipMod implements ClientModInitializer {
    public static final String MOD_ID = "craftpip";
    public static final Logger LOGGER = LoggerFactory.getLogger("CraftPiP");

    private static PipConfig config;
    private static PipPlayerManager player;
    private static BrowserSyncManager browserSync;
    private static PipHudOverlay hudOverlay;

    private static KeyMapping keyOpenMenu;
    private static KeyMapping keyTogglePlay;
    private static KeyMapping keyToggleVisible;
    private static KeyMapping keyPullBrowser;
    private static KeyMapping keyToggleTheater;
    private static KeyMapping keyToggleAudioBar;

    @Override
    public void onInitializeClient() {
        config = PipConfig.load();
        player = new PipPlayerManager(config);
        browserSync = new BrowserSyncManager(config, player);
        hudOverlay = new PipHudOverlay(config, player);

        browserSync.start();
        MediaInstaller.warmUpAsync();

        registerKeybinds();
        registerHudAndScreens();
        registerCommands();

        ClientTickEvents.END_CLIENT_TICK.register(this::onEndClientTick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdownAll());

        LOGGER.info("CraftPiP initialized (pure-Java client-side YouTube PiP)");
    }

    private void registerKeybinds() {
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "general")
        );
        keyOpenMenu = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.craftpip.open_menu", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_Y, category
        ));
        keyTogglePlay = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.craftpip.toggle_play", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_BRACKET, category
        ));
        keyToggleVisible = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.craftpip.toggle_visible", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_LEFT_BRACKET, category
        ));
        keyPullBrowser = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.craftpip.pull_browser", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_BACKSLASH, category
        ));
        keyToggleTheater = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.craftpip.toggle_theater", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_APOSTROPHE, category
        ));
        keyToggleAudioBar = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.craftpip.toggle_audio_bar", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_SEMICOLON, category
        ));
    }

    private void registerHudAndScreens() {
        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath(MOD_ID, "pip_overlay"),
                (graphics, deltaTracker) -> hudOverlay.renderHud(graphics)
        );

        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof PauseScreen) {
                Screens.getWidgets(screen).add(
                        Button.builder(Component.literal("YouTube PiP"), b ->
                                client.gui.setScreen(new PipBrowserScreen(screen))
                        ).bounds(8, 8, 84, 20).build()
                );
            }
            ScreenEvents.afterExtract(screen).register((scr, graphics, mouseX, mouseY, tickDelta) ->
                    hudOverlay.renderOnScreen(scr, graphics, mouseX, mouseY)
            );
            ScreenMouseEvents.allowMouseClick(screen).register((scr, event) ->
                    !hudOverlay.onMouseClick(scr, event)
            );
            ScreenMouseEvents.allowMouseDrag(screen).register((scr, event, hDelta, vDelta) ->
                    !hudOverlay.onMouseDrag(scr, event)
            );
            ScreenMouseEvents.allowMouseRelease(screen).register((scr, event) ->
                    !hudOverlay.onMouseRelease(scr, event)
            );
            ScreenMouseEvents.allowMouseScroll(screen).register((scr, mouseX, mouseY, hAmt, vAmt) ->
                    !hudOverlay.onMouseScroll(scr, mouseX, mouseY, hAmt, vAmt)
            );
        });
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommands.literal("pip")
                        .executes(ctx -> {
                            Minecraft mc = ctx.getSource().getClient();
                            mc.execute(() -> mc.gui.setScreen(new PipBrowserScreen(mc.gui.screen())));
                            return 1;
                        })
                        .then(ClientCommands.literal("play")
                                .then(ClientCommands.argument("query", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            String q = StringArgumentType.getString(ctx, "query");
                                            player.playUrlOrSearch(q);
                                            ctx.getSource().sendFeedback(Component.literal("[CraftPiP] Loading: " + q));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("queue")
                                .then(ClientCommands.argument("query", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            String q = StringArgumentType.getString(ctx, "query");
                                            if (YouTubeService.isYouTubeUrl(q)) {
                                                YouTubeService.resolveUrl(q).thenAccept(items -> items.forEach(player::enqueue));
                                            } else {
                                                YouTubeService.search(q, 1).thenAccept(items -> {
                                                    if (!items.isEmpty()) player.enqueue(items.getFirst());
                                                });
                                            }
                                            ctx.getSource().sendFeedback(Component.literal("[CraftPiP] Queueing: " + q));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("sync")
                                .executes(ctx -> {
                                    browserSync.pullDetectedTab();
                                    ctx.getSource().sendFeedback(Component.literal("[CraftPiP] Syncing from browser YouTube tab..."));
                                    return 1;
                                }))
                        .then(ClientCommands.literal("browser")
                                .executes(ctx -> {
                                    browserSync.sendBackToBrowser();
                                    return 1;
                                }))
                        .then(ClientCommands.literal("theater")
                                .executes(ctx -> {
                                    hudOverlay.toggleTheaterMode();
                                    return 1;
                                }))
                        .then(ClientCommands.literal("audio")
                                .executes(ctx -> {
                                    player.setAudioOnlyBar(!config.audioOnlyBar);
                                    return 1;
                                }))
                        .then(ClientCommands.literal("cc")
                                .executes(ctx -> {
                                    player.toggleSubtitles();
                                    return 1;
                                }))
                        .then(ClientCommands.literal("loop")
                                .executes(ctx -> {
                                    player.toggleLoop();
                                    return 1;
                                }))
                        .then(ClientCommands.literal("chapter")
                                .then(ClientCommands.literal("next").executes(ctx -> {
                                    player.nextChapter();
                                    return 1;
                                }))
                                .then(ClientCommands.literal("prev").executes(ctx -> {
                                    player.prevChapter();
                                    return 1;
                                })))
                        .then(ClientCommands.literal("pause")
                                .executes(ctx -> {
                                    player.togglePause();
                                    return 1;
                                }))
                        .then(ClientCommands.literal("stop")
                                .executes(ctx -> {
                                    player.stopPlayback();
                                    ctx.getSource().sendFeedback(Component.literal("[CraftPiP] Stopped playback."));
                                    return 1;
                                }))
                        .then(ClientCommands.literal("hide")
                                .executes(ctx -> {
                                    config.visible = false;
                                    config.save();
                                    return 1;
                                }))
                        .then(ClientCommands.literal("show")
                                .executes(ctx -> {
                                    config.visible = true;
                                    config.save();
                                    return 1;
                                }))
                        .then(ClientCommands.literal("volume")
                                .then(ClientCommands.argument("level", IntegerArgumentType.integer(0, 100))
                                        .executes(ctx -> {
                                            int lvl = IntegerArgumentType.getInteger(ctx, "level");
                                            player.setVolume(lvl);
                                            ctx.getSource().sendFeedback(Component.literal("[CraftPiP] Volume set to " + lvl + "%"));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("seek")
                                .then(ClientCommands.argument("seconds", DoubleArgumentType.doubleArg(0.0))
                                        .executes(ctx -> {
                                            double sec = DoubleArgumentType.getDouble(ctx, "seconds");
                                            player.seekAbsolute(sec);
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("speed")
                                .then(ClientCommands.argument("rate", DoubleArgumentType.doubleArg(0.25, 2.5))
                                        .executes(ctx -> {
                                            double rate = DoubleArgumentType.getDouble(ctx, "rate");
                                            player.setSpeed(rate);
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("corner")
                                .then(ClientCommands.argument("pos", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String pos = StringArgumentType.getString(ctx, "pos").toLowerCase();
                                            config.corner = switch (pos) {
                                                case "tl", "topleft" -> PipConfig.Corner.TOP_LEFT;
                                                case "bl", "bottomleft" -> PipConfig.Corner.BOTTOM_LEFT;
                                                case "br", "bottomright" -> PipConfig.Corner.BOTTOM_RIGHT;
                                                default -> PipConfig.Corner.TOP_RIGHT;
                                            };
                                            config.save();
                                            ctx.getSource().sendFeedback(Component.literal("[CraftPiP] Corner: " + config.corner.label));
                                            return 1;
                                        })))
                )
        );
    }

    private void onEndClientTick(Minecraft mc) {
        player.onClientTick(mc);

        while (keyOpenMenu.consumeClick()) {
            mc.gui.setScreen(new PipBrowserScreen(mc.gui.screen()));
        }
        while (keyTogglePlay.consumeClick()) {
            player.togglePause();
        }
        while (keyToggleVisible.consumeClick()) {
            config.visible = !config.visible;
            config.save();
            player.showToast(config.visible ? "PiP Shown" : "PiP Hidden");
        }
        while (keyPullBrowser.consumeClick()) {
            browserSync.pullDetectedTab();
        }
        while (keyToggleTheater.consumeClick()) {
            hudOverlay.toggleTheaterMode();
        }
        while (keyToggleAudioBar.consumeClick()) {
            player.setAudioOnlyBar(!config.audioOnlyBar);
        }
    }

    private void shutdownAll() {
        if (browserSync != null) browserSync.shutdown();
        if (player != null) player.shutdown();
        YouTubeService.shutdown();
        SponsorBlockService.shutdown();
        SubtitleTrack.shutdown();
        MediaInstaller.shutdown();
        ThumbnailCache.shutdown();
    }

    public static PipConfig getConfig() {
        return config;
    }

    public static PipPlayerManager getPlayer() {
        return player;
    }

    public static BrowserSyncManager getBrowserSync() {
        return browserSync;
    }

    public static PipHudOverlay getHudOverlay() {
        return hudOverlay;
    }
}
