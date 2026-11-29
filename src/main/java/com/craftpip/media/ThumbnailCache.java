package com.craftpip.media;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Asynchronously fetches YouTube video thumbnails and registers them as Minecraft DynamicTextures.
 */
public final class ThumbnailCache {
    private static final int MAX_ENTRIES = 64;
    private static final int THUMB_W = 160;
    private static final int THUMB_H = 90;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final ExecutorService LOADER = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "CraftPiP-Thumbs");
        t.setDaemon(true);
        return t;
    });

    private static final Map<String, Identifier> READY = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_ENTRIES, 0.75f, true)
    );
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();

    private ThumbnailCache() {
    }

    public static Identifier getOrRequest(String url) {
        if (url == null || url.isBlank()) return null;
        Identifier existing = READY.get(url);
        if (existing != null) return existing;

        if (IN_FLIGHT.add(url)) {
            LOADER.submit(() -> fetchAndRegister(url));
        }
        return null;
    }

    private static void fetchAndRegister(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "Mozilla/5.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().length == 0) {
                return;
            }
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(resp.body()));
            if (src == null) return;

            BufferedImage scaled = new BufferedImage(THUMB_W, THUMB_H, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            // Center-crop to 16:9
            double srcAspect = (double) src.getWidth() / Math.max(1, src.getHeight());
            double dstAspect = (double) THUMB_W / THUMB_H;
            int sx = 0, sy = 0, sw = src.getWidth(), sh = src.getHeight();
            if (srcAspect > dstAspect) {
                sw = (int) Math.round(sh * dstAspect);
                sx = (src.getWidth() - sw) / 2;
            } else {
                sh = (int) Math.round(sw / dstAspect);
                sy = (src.getHeight() - sh) / 2;
            }
            g.drawImage(src, 0, 0, THUMB_W, THUMB_H, sx, sy, sx + sw, sy + sh, null);
            g.dispose();

            NativeImage nativeImg = new NativeImage(THUMB_W, THUMB_H, false);
            for (int y = 0; y < THUMB_H; y++) {
                for (int x = 0; x < THUMB_W; x++) {
                    int argb = scaled.getRGB(x, y);
                    nativeImg.setPixel(x, y, argb | 0xFF000000);
                }
            }

            String hash = Integer.toHexString(url.hashCode());
            Identifier id = Identifier.fromNamespaceAndPath("craftpip", "thumb_" + hash);
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                try {
                    DynamicTexture tex = new DynamicTexture(() -> "craftpip_thumb_" + hash, nativeImg);
                    mc.getTextureManager().register(id, tex);
                    synchronized (READY) {
                        READY.put(url, id);
                        evictIfNeeded(mc);
                    }
                } catch (Exception e) {
                    nativeImg.close();
                }
            });
        } catch (Exception ignored) {
        } finally {
            IN_FLIGHT.remove(url);
        }
    }

    private static void evictIfNeeded(Minecraft mc) {
        if (READY.size() <= MAX_ENTRIES) return;
        List<Map.Entry<String, Identifier>> toRemove = new ArrayList<>();
        int excess = READY.size() - MAX_ENTRIES;
        for (Map.Entry<String, Identifier> entry : READY.entrySet()) {
            if (toRemove.size() >= excess) break;
            toRemove.add(entry);
        }
        for (Map.Entry<String, Identifier> entry : toRemove) {
            READY.remove(entry.getKey());
            try {
                mc.getTextureManager().release(entry.getValue());
            } catch (Exception ignored) {
            }
        }
    }

    public static void shutdown() {
        LOADER.shutdownNow();
    }
}
