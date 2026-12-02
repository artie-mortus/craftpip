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
import java.util.concurrent.atomic.AtomicInteger;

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
    // URL -> time before which a failed fetch is not retried. getOrRequest runs every frame, so
    // without this a dead URL (or no network) would be refetched continuously.
    private static final Map<String, Long> FAILED_UNTIL = new ConcurrentHashMap<>();
    private static final long RETRY_DELAY_MS = 60_000L;
    private static final AtomicInteger NEXT_ID = new AtomicInteger();

    private ThumbnailCache() {
    }

    public static Identifier getOrRequest(String url) {
        if (url == null || url.isBlank()) return null;
        Identifier existing = READY.get(url);
        if (existing != null) return existing;
        if (!isAllowedThumbnailUrl(url)) return null;
        Long failedUntil = FAILED_UNTIL.get(url);
        if (failedUntil != null && System.currentTimeMillis() < failedUntil) return null;

        if (IN_FLIGHT.add(url)) {
            LOADER.submit(() -> fetchAndRegister(url));
        }
        return null;
    }

    /**
     * Thumbnails come from search results, oEmbed, and the saved config. Only YouTube image hosts are
     * fetched so an edited config or bridge request cannot point the client at arbitrary servers.
     */
    private static boolean isAllowedThumbnailUrl(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null) return false;
            host = host.toLowerCase(java.util.Locale.ROOT);
            return host.equals("i.ytimg.com") || host.endsWith(".ytimg.com")
                    || host.endsWith(".ggpht.com") || host.endsWith(".googleusercontent.com");
        } catch (Exception e) {
            return false;
        }
    }

    private static void fetchAndRegister(String url) {
        boolean handedOff = false;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "Mozilla/5.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().length == 0
                    || resp.body().length > 4 * 1024 * 1024) {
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

            // A counter, not url.hashCode(): two URLs with the same hash would share one texture
            // and evicting one would release the other's image.
            String suffix = Integer.toString(NEXT_ID.incrementAndGet());
            Identifier id = Identifier.fromNamespaceAndPath("craftpip", "thumb_" + suffix);
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                try {
                    DynamicTexture tex = new DynamicTexture(() -> "craftpip_thumb_" + suffix, nativeImg);
                    mc.getTextureManager().register(id, tex);
                    synchronized (READY) {
                        READY.put(url, id);
                        evictIfNeeded(mc);
                    }
                    FAILED_UNTIL.remove(url);
                } catch (Exception e) {
                    nativeImg.close();
                    FAILED_UNTIL.put(url, System.currentTimeMillis() + RETRY_DELAY_MS);
                } finally {
                    // Cleared only once the texture is registered, so the render loop cannot start
                    // a duplicate fetch in the gap between download and registration.
                    IN_FLIGHT.remove(url);
                }
            });
            handedOff = true;
        } catch (Exception ignored) {
        } finally {
            if (!handedOff) {
                FAILED_UNTIL.put(url, System.currentTimeMillis() + RETRY_DELAY_MS);
                IN_FLIGHT.remove(url);
            }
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
