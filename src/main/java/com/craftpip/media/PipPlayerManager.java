package com.craftpip.media;

import com.craftpip.CraftPipMod;
import com.craftpip.config.PipConfig;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone cross-platform YouTube player backed by ffmpeg (video + audio PCM pipes)
 * and Java's built-in javax.sound.sampled.SourceDataLine.
 * Requires zero browser extensions and zero native JNI/FFM bindings; yt-dlp + ffmpeg install in 1 click in-game.
 */
public final class PipPlayerManager {
    public static final Identifier VIDEO_TEXTURE_ID = Identifier.fromNamespaceAndPath("craftpip", "video_frame");
    private static final double[] SPEEDS = {0.75, 1.0, 1.25, 1.5, 2.0};
    private static final int SAMPLE_RATE = 48000;

    private final PipConfig config;
    private final Object frameLock = new Object();
    private final Object pauseMonitor = new Object();
    private final AtomicInteger playbackGen = new AtomicInteger(0);
    private final AtomicInteger videoPipeGen = new AtomicInteger(0);
    private final AtomicBoolean frameDirty = new AtomicBoolean(false);

    // Double-buffered raw RGBA bytes for DynamicTexture
    private byte[] readyRgba;
    private int frameWidth = 0;
    private int frameHeight = 0;
    private volatile int desiredVideoW = 426;
    private volatile int desiredVideoH = 240;

    private DynamicTexture videoTexture;
    private boolean textureRegistered = false;

    private volatile Process audioProcess;
    private volatile Process videoProcess;
    private volatile YouTubeService.ResolvedStream activeStream;

    private volatile VideoItem currentVideo;
    private final CopyOnWriteArrayList<VideoItem> queue = new CopyOnWriteArrayList<>();
    private volatile List<SponsorBlockService.Segment> sponsorSegments = List.of();
    private final Set<Double> skippedSegmentStarts = Collections.synchronizedSet(new HashSet<>());
    private volatile List<Chapter> chapters = List.of();
    private volatile SubtitleTrack subtitleTrack = SubtitleTrack.empty();

    private volatile boolean paused = false;
    private volatile boolean loading = false;
    private volatile boolean hasVideoFrame = false;
    private volatile double positionSeconds = 0.0;
    private volatile double durationSeconds = 0.0;
    private volatile double videoAspect = 16.0 / 9.0;
    private volatile String statusMessage = "";
    private volatile String errorMessage = "";
    private volatile long statusToastUntilMs = 0L;
    private volatile long titleBannerUntilMs = 0L;
    private volatile boolean pausedByGameMenu = false;

    private boolean musicCurrentlyDucked = false;
    private long lastSessionSaveMs = 0L;
    private long lastResizeRestartMs = 0L;

    public PipPlayerManager(PipConfig config) {
        this.config = config;
        if (config.savedQueue != null && !config.savedQueue.isEmpty()) {
            queue.addAll(config.savedQueue);
        }
    }

    public void playVideo(VideoItem item) {
        playVideo(item, 0.0);
    }

    public void playVideo(VideoItem item, double startSeconds) {
        if (item == null || item.canonicalUrl().isBlank()) return;

        // If media engine isn't installed yet, trigger 1-click install automatically and play right after
        if (!MediaInstaller.isEngineReady()) {
            currentVideo = item;
            loading = true;
            config.visible = true;
            showToast("Installing media engine...");
            MediaInstaller.installMissingAsync(() -> {
                // The user may have stopped or picked another video while the engine downloaded.
                if (currentVideo != item) return;
                if (MediaInstaller.isEngineReady()) {
                    playVideo(item, startSeconds);
                } else {
                    loading = false;
                    errorMessage = MediaInstaller.getInstallStatus();
                }
            });
            return;
        }

        int gen = playbackGen.incrementAndGet();
        stopProcesses();

        currentVideo = item;
        activeStream = null;
        loading = true;
        hasVideoFrame = false;
        errorMessage = "";
        paused = false;
        pausedByGameMenu = false;
        positionSeconds = Double.isFinite(startSeconds) ? Math.max(0.0, startSeconds) : 0.0;
        durationSeconds = item.durationSeconds;
        videoAspect = 16.0 / 9.0;
        sponsorSegments = List.of();
        skippedSegmentStarts.clear();
        chapters = List.of();
        subtitleTrack = SubtitleTrack.empty();
        config.visible = true;
        config.recordHistory(item);
        titleBannerUntilMs = System.currentTimeMillis() + 5000L;
        showToast("Loading: " + truncate(item.title, 32));

        String vidId = (item.videoId != null && !item.videoId.isBlank())
                ? item.videoId
                : YouTubeService.extractVideoId(item.canonicalUrl());
        if (!vidId.isBlank()) {
            SponsorBlockService.fetchSegments(vidId).thenAccept(segs -> {
                if (playbackGen.get() == gen) {
                    sponsorSegments = segs;
                }
            });
        }

        YouTubeService.resolvePlaybackStream(item.canonicalUrl(), config.maxQualityHeight)
                .whenComplete((stream, err) -> {
                    if (playbackGen.get() != gen) return;
                    if (err != null || stream == null) {
                        loading = false;
                        String rawErr = err != null && err.getMessage() != null ? err.getMessage() : "";
                        errorMessage = rawErr.contains("ERROR:")
                                ? truncate(rawErr.substring(rawErr.indexOf("ERROR:") + 6).trim(), 48)
                                : "Could not load stream";
                        showToast("Failed to load video");
                        CraftPipMod.LOGGER.warn("Stream resolve failed", err);
                        return;
                    }
                    activeStream = stream;
                    if (stream.title() != null && !stream.title().isBlank()) {
                        item.title = stream.title();
                    }
                    if (stream.channel() != null && !stream.channel().isBlank()) {
                        item.channel = stream.channel();
                    }
                    item.live = stream.live();
                    if (stream.durationSeconds() > 0) {
                        item.durationSeconds = stream.durationSeconds();
                        durationSeconds = stream.durationSeconds();
                    }
                    videoAspect = stream.aspect();
                    chapters = stream.chapters();
                    if (!stream.captionVttUrl().isBlank()) {
                        SubtitleTrack.downloadVttAsync(stream.captionVttUrl(), stream.userAgent()).thenAccept(track -> {
                            if (playbackGen.get() == gen) subtitleTrack = track;
                        });
                    }
                    startDualStreams(gen, stream, stream.live() ? 0.0 : positionSecondsAtStart(startSeconds));
                });
        persistSessionSnapshot();
    }

    private static double positionSecondsAtStart(double startSeconds) {
        return Double.isFinite(startSeconds) ? Math.max(0.0, startSeconds) : 0.0;
    }

    private void startDualStreams(int gen, YouTubeService.ResolvedStream stream, double startSec) {
        positionSeconds = startSec;
        startAudioStream(gen, stream, startSec);
        if (!config.audioOnlyBar) {
            startVideoStream(gen, stream, startSec);
        } else {
            loading = false;
        }
    }

    private void startAudioStream(int gen, YouTubeService.ResolvedStream stream, double startSec) {
        Thread t = new Thread(() -> runAudioLoop(gen, stream, startSec), "CraftPiP-Audio-" + gen);
        t.setDaemon(true);
        t.start();
    }

    private void startVideoStream(int gen, YouTubeService.ResolvedStream stream, double startSec) {
        stopVideoProcess();
        int vGen = videoPipeGen.incrementAndGet();
        Thread t = new Thread(() -> runVideoLoop(gen, vGen, stream, startSec), "CraftPiP-Video-" + gen + "-" + vGen);
        t.setDaemon(true);
        t.start();
    }

    private void runAudioLoop(int gen, YouTubeService.ResolvedStream stream, double startSec) {
        boolean nullAudio = "1".equals(System.getenv("CRAFTPIP_AUDIO_NULL"));
        double speed = config.playbackSpeed;
        List<String> cmd = new ArrayList<>();
        cmd.add(MediaInstaller.findFfmpeg());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-reconnect");
        cmd.add("1");
        cmd.add("-reconnect_streamed");
        cmd.add("1");
        cmd.add("-reconnect_delay_max");
        cmd.add("3");
        cmd.add("-user_agent");
        cmd.add(stream.userAgent());
        if (startSec > 0.25 && !stream.live()) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.2f", startSec));
        }
        cmd.add("-i");
        cmd.add(stream.audioStreamUrl());
        cmd.add("-vn");
        if (Math.abs(speed - 1.0) > 0.02) {
            cmd.add("-filter:a");
            cmd.add(buildAtempoFilter(speed));
        }
        cmd.add("-f");
        cmd.add("s16le");
        cmd.add("-ac");
        cmd.add("2");
        cmd.add("-ar");
        cmd.add(String.valueOf(SAMPLE_RATE));
        cmd.add("pipe:1");

        Process proc = null;
        SourceDataLine line = null;
        final StringBuilder errBuf = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            proc = pb.start();
            audioProcess = proc;
            drainErrorStream(proc.getErrorStream(), errBuf);

            if (!nullAudio) {
                try {
                    AudioFormat fmt = new AudioFormat(SAMPLE_RATE, 16, 2, true, false);
                    DataLine.Info info = new DataLine.Info(SourceDataLine.class, fmt);
                    if (AudioSystem.isLineSupported(info)) {
                        line = (SourceDataLine) AudioSystem.getLine(info);
                        line.open(fmt, SAMPLE_RATE / 4 * 4);
                        line.start();
                    }
                } catch (Exception audioEx) {
                    CraftPipMod.LOGGER.warn("Audio output unavailable ({}), continuing with silent clock", audioEx.getMessage());
                    if (line != null) {
                        try {
                            line.close();
                        } catch (Exception ignored) {
                        }
                        line = null;
                    }
                }
            }

            InputStream in = proc.getInputStream();
            byte[] buf = new byte[4096]; // ~21ms stereo 48kHz PCM
            long framesPlayed = 0L;
            long wallStartNs = System.nanoTime();
            long pausedAccumNs = 0L;
            boolean eofClean = false;

            while (playbackGen.get() == gen) {
                if (paused) {
                    if (line != null && line.isRunning()) line.stop();
                    long pStart = System.nanoTime();
                    synchronized (pauseMonitor) {
                        while (paused && playbackGen.get() == gen) {
                            pauseMonitor.wait(50L);
                        }
                    }
                    pausedAccumNs += (System.nanoTime() - pStart);
                    if (playbackGen.get() != gen) break;
                    if (line != null && !line.isRunning()) line.start();
                }

                int read = readChunk(in, buf);
                if (read <= 0) {
                    eofClean = true;
                    break;
                }

                // Apply live volume & master volume gain in software
                float gain = computeEffectiveGain();
                if (gain <= 0.0001f) {
                    java.util.Arrays.fill(buf, 0, read, (byte) 0);
                } else if (Math.abs(gain - 1.0f) > 0.005f) {
                    for (int i = 0; i + 1 < read; i += 2) {
                        short sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                        int scaled = Math.clamp(Math.round(sample * gain), Short.MIN_VALUE, Short.MAX_VALUE);
                        buf[i] = (byte) (scaled & 0xFF);
                        buf[i + 1] = (byte) ((scaled >> 8) & 0xFF);
                    }
                }

                if (line != null) {
                    line.write(buf, 0, read);
                } else {
                    // Pace cleanly in headless or audio-unavailable mode
                    double targetWallSec = (framesPlayed + (read / 4.0)) / SAMPLE_RATE;
                    long elapsedNs = System.nanoTime() - wallStartNs - pausedAccumNs;
                    long sleepMs = (long) (targetWallSec * 1000.0) - (elapsedNs / 1_000_000L);
                    if (sleepMs > 2) {
                        Thread.sleep(Math.min(50L, sleepMs));
                    }
                }

                framesPlayed += (read / 4L);
                double pos = startSec + ((double) framesPlayed / SAMPLE_RATE) * speed;
                positionSeconds = pos;
                loading = false;

                if (checkSponsorBlockSkip(pos)) {
                    return; // seek restarted streams with new gen
                }
            }

            if (eofClean && playbackGen.get() == gen) {
                if (framesPlayed == 0L) {
                    int exitCode = proc.waitFor(2, TimeUnit.SECONDS) ? proc.exitValue() : -1;
                    CraftPipMod.LOGGER.warn("Audio ffmpeg exited with no PCM (code={}): {}", exitCode, errBuf.toString().trim());
                    if (config.audioOnlyBar || !hasVideoFrame) {
                        loading = false;
                        if (errorMessage.isEmpty()) {
                            errorMessage = "Audio decode failed (exit " + exitCode + ")";
                        }
                    }
                } else {
                    if (line != null) line.drain();
                    if (config.loopVideo && activeStream != null) {
                        seekAbsolute(0.0);
                    } else if (!queue.isEmpty()) {
                        playNextInQueue();
                    }
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            if (playbackGen.get() == gen) {
                CraftPipMod.LOGGER.warn("Audio pipe error: {}", e.getMessage());
            }
        } finally {
            if (line != null) {
                try {
                    line.stop();
                    line.flush();
                    line.close();
                } catch (Exception ignored) {
                }
            }
            if (proc != null) proc.destroyForcibly();
        }
    }

    private void runVideoLoop(int gen, int vGen, YouTubeService.ResolvedStream stream, double startSec) {
        double speed = config.playbackSpeed;
        int fps = config.targetFps;
        double aspect = stream.aspect();

        int targetW = desiredVideoW;
        int targetH = (int) Math.round(targetW / aspect);
        if (targetH > desiredVideoH) {
            targetH = desiredVideoH;
            targetW = (int) Math.round(targetH * aspect);
        }
        targetW = Math.max(128, targetW & ~1);
        targetH = Math.max(72, targetH & ~1);

        List<String> cmd = new ArrayList<>();
        cmd.add(MediaInstaller.findFfmpeg());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-reconnect");
        cmd.add("1");
        cmd.add("-reconnect_streamed");
        cmd.add("1");
        cmd.add("-reconnect_delay_max");
        cmd.add("3");
        cmd.add("-user_agent");
        cmd.add(stream.userAgent());
        if (startSec > 0.25 && !stream.live()) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.2f", startSec));
        }
        cmd.add("-i");
        cmd.add(stream.videoStreamUrl());
        cmd.add("-an");
        String vf = (Math.abs(speed - 1.0) > 0.02
                ? String.format(Locale.ROOT, "setpts=PTS/%.3f,", speed) : "")
                + "scale=" + targetW + ":" + targetH;
        cmd.add("-vf");
        cmd.add(vf);
        cmd.add("-r");
        cmd.add(String.valueOf(fps));
        cmd.add("-f");
        cmd.add("rawvideo");
        cmd.add("-pix_fmt");
        cmd.add("rgba");
        cmd.add("pipe:1");

        Process proc = null;
        final StringBuilder errBuf = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            proc = pb.start();
            videoProcess = proc;
            drainErrorStream(proc.getErrorStream(), errBuf);

            InputStream in = proc.getInputStream();
            int frameBytes = targetW * targetH * 4;
            byte[] buf = new byte[frameBytes];
            long frameIdx = 0L;

            while (playbackGen.get() == gen && videoPipeGen.get() == vGen && !config.audioOnlyBar) {
                if (paused) {
                    synchronized (pauseMonitor) {
                        while (paused && playbackGen.get() == gen && videoPipeGen.get() == vGen) {
                            pauseMonitor.wait(50L);
                        }
                    }
                    if (playbackGen.get() != gen || videoPipeGen.get() != vGen) break;
                }

                if (!readExact(in, buf)) {
                    break;
                }
                double framePts = startSec + ((double) frameIdx / fps) * speed;
                frameIdx++;

                // Sync cleanly to audio clock
                double delta = framePts - positionSeconds;
                if (delta < -0.18 && frameIdx > 2) {
                    // Drop behind frame to catch up smoothly
                    continue;
                }
                while (delta > 0.012 && playbackGen.get() == gen && videoPipeGen.get() == vGen && !paused) {
                    Thread.sleep(Math.min(25L, (long) (delta * 1000.0)));
                    delta = framePts - positionSeconds;
                }
                if (playbackGen.get() != gen || videoPipeGen.get() != vGen) break;

                synchronized (frameLock) {
                    if (readyRgba == null || readyRgba.length != frameBytes) {
                        readyRgba = new byte[frameBytes];
                    }
                    System.arraycopy(buf, 0, readyRgba, 0, frameBytes);
                    frameWidth = targetW;
                    frameHeight = targetH;
                    frameDirty.set(true);
                }
                hasVideoFrame = true;
                loading = false;
            }
            if (frameIdx == 0L && playbackGen.get() == gen && videoPipeGen.get() == vGen && !config.audioOnlyBar) {
                int exitCode = proc.waitFor(2, TimeUnit.SECONDS) ? proc.exitValue() : -1;
                CraftPipMod.LOGGER.warn("Video ffmpeg exited with no frames (code={}): {}", exitCode, errBuf.toString().trim());
                loading = false;
                if (errorMessage.isEmpty()) {
                    errorMessage = "Video decode failed (exit " + exitCode + ")";
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            if (playbackGen.get() == gen && videoPipeGen.get() == vGen) {
                CraftPipMod.LOGGER.warn("Video pipe error: {}", e.getMessage());
            }
        } finally {
            if (proc != null) proc.destroyForcibly();
        }
    }

    private static void drainErrorStream(InputStream errStream, StringBuilder target) {
        Thread.ofVirtual().start(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(errStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (target) {
                        if (target.length() < 512) {
                            if (!target.isEmpty()) target.append(" | ");
                            target.append(line.trim());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    private static int readChunk(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) return off;
            off += n;
        }
        return off;
    }

    private static boolean readExact(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static String buildAtempoFilter(double speed) {
        if (speed >= 0.5 && speed <= 2.0) {
            return String.format(Locale.ROOT, "atempo=%.3f", speed);
        }
        if (speed > 2.0) {
            return String.format(Locale.ROOT, "atempo=2.0,atempo=%.3f", speed / 2.0);
        }
        return String.format(Locale.ROOT, "atempo=0.5,atempo=%.3f", speed / 0.5);
    }

    private float computeEffectiveGain() {
        if (config.muted || config.volume <= 0) return 0.0f;
        float g = config.volume / 100.0f;
        if (config.syncMasterVolume) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                g *= mc.options.getSoundSourceVolume(SoundSource.MASTER);
            }
        }
        return Math.clamp(g, 0.0f, 1.0f);
    }

    /**
     * Pure-Java render-thread upload of latest RGBA frame into Minecraft's DynamicTexture.
     */
    public Identifier prepareRenderTexture() {
        if (!hasVideoFrame || config.audioOnlyBar) return null;

        int w;
        int h;
        byte[] rgba = null;
        boolean upload = frameDirty.compareAndSet(true, false);

        synchronized (frameLock) {
            w = frameWidth;
            h = frameHeight;
            if (upload && readyRgba != null && readyRgba.length == w * h * 4) {
                rgba = readyRgba.clone();
            }
        }
        if (w <= 0 || h <= 0) return textureRegistered ? VIDEO_TEXTURE_ID : null;

        Minecraft mc = Minecraft.getInstance();
        if (videoTexture == null || videoTexture.getPixels() == null
                || videoTexture.getPixels().getWidth() != w
                || videoTexture.getPixels().getHeight() != h) {
            if (videoTexture != null) {
                mc.getTextureManager().release(VIDEO_TEXTURE_ID);
                videoTexture.close();
            }
            videoTexture = new DynamicTexture(() -> "craftpip_video", w, h, false);
            mc.getTextureManager().register(VIDEO_TEXTURE_ID, videoTexture);
            textureRegistered = true;
        }

        if (rgba != null) {
            NativeImage img = videoTexture.getPixels();
            if (img != null && img.getWidth() == w && img.getHeight() == h) {
                int idx = 0;
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        int r = rgba[idx++] & 0xFF;
                        int g = rgba[idx++] & 0xFF;
                        int b = rgba[idx++] & 0xFF;
                        idx++; // force full opaque alpha
                        img.setPixelABGR(x, y, (0xFF << 24) | (b << 16) | (g << 8) | r);
                    }
                }
                videoTexture.upload();
            }
        }
        return textureRegistered ? VIDEO_TEXTURE_ID : null;
    }

    /**
     * Dynamically adjusts ffmpeg video decode resolution when PiP size or Theater Mode changes,
     * restarting ONLY the video pipe with zero audio interruption.
     */
    public void updateDesiredRenderSize(int onScreenPixelW, int onScreenPixelH) {
        if (config.audioOnlyBar || onScreenPixelW <= 0 || onScreenPixelH <= 0) return;

        int capH = config.maxQualityHeight;
        double aspect = (double) onScreenPixelW / Math.max(1.0, onScreenPixelH);
        int targetH = Math.clamp(onScreenPixelH, 144, capH);
        int targetW = (int) Math.round(targetH * aspect);
        targetW = Math.clamp(targetW, 160, Math.min(1280, Math.round(capH * 2.4f))) & ~1;
        targetH = Math.clamp((int) Math.round(targetW / aspect), 90, capH) & ~1;

        boolean bigChange = Math.abs(targetW - desiredVideoW) >= 96 || Math.abs(targetH - desiredVideoH) >= 54;
        if (bigChange) {
            desiredVideoW = targetW;
            desiredVideoH = targetH;
            long now = System.currentTimeMillis();
            YouTubeService.ResolvedStream stream = activeStream;
            if (stream != null && !config.audioOnlyBar && now - lastResizeRestartMs > 900L) {
                lastResizeRestartMs = now;
                startVideoStream(playbackGen.get(), stream, positionSeconds);
            }
        }
    }

    private boolean checkSponsorBlockSkip(double pos) {
        if (!config.sponsorBlock || paused) return false;
        List<SponsorBlockService.Segment> segs = sponsorSegments;
        if (segs.isEmpty()) return false;
        for (SponsorBlockService.Segment seg : segs) {
            if (pos >= seg.startSeconds() && pos < seg.endSeconds() - 0.6) {
                if (skippedSegmentStarts.add(seg.startSeconds())) {
                    showToast("Skipped " + seg.displayLabel());
                    seekAbsolute(seg.endSeconds());
                    return true;
                }
                break;
            }
        }
        return false;
    }

    public void onClientTick(Minecraft mc) {
        updateMusicDucking(mc);

        if (currentVideo == null) return;
        if (config.pauseOnGamePause) {
            boolean gamePaused = mc.isPaused();
            if (gamePaused && !paused && !pausedByGameMenu) {
                pausedByGameMenu = true;
                setPaused(true);
            } else if (!gamePaused && pausedByGameMenu) {
                pausedByGameMenu = false;
                setPaused(false);
            }
        } else if (pausedByGameMenu) {
            pausedByGameMenu = false;
        }

        long now = System.currentTimeMillis();
        if (config.resumeSession && now - lastSessionSaveMs >= 15_000L) {
            lastSessionSaveMs = now;
            persistSessionSnapshot();
        }
    }

    private void updateMusicDucking(Minecraft mc) {
        boolean shouldDuck = config.duckMinecraftMusic
                && currentVideo != null
                && !paused
                && !config.muted
                && config.volume > 0;
        if (shouldDuck && !musicCurrentlyDucked) {
            musicCurrentlyDucked = true;
            try {
                float userMusic = mc.options.getSoundSourceVolume(SoundSource.MUSIC);
                mc.getSoundManager().updateCategoryVolume(SoundSource.MUSIC, userMusic * 0.08f);
            } catch (Exception ignored) {
            }
        } else if (!shouldDuck && musicCurrentlyDucked) {
            musicCurrentlyDucked = false;
            try {
                mc.getSoundManager().refreshCategoryVolume(SoundSource.MUSIC);
            } catch (Exception ignored) {
            }
        }
    }

    public void playUrlOrSearch(String input) {
        if (input == null || input.isBlank()) return;
        String trimmed = input.trim();
        if (YouTubeService.isYouTubeUrl(trimmed)) {
            showToast("Resolving YouTube URL...");
            YouTubeService.resolveUrl(trimmed).thenAccept(items -> {
                if (items.isEmpty()) {
                    showToast("Could not resolve URL");
                    return;
                }
                playVideo(items.getFirst());
                if (items.size() > 1) {
                    for (int i = 1; i < items.size(); i++) queue.add(items.get(i));
                    persistSessionSnapshot();
                }
            });
        } else {
            showToast("Searching: " + truncate(trimmed, 28));
            YouTubeService.search(trimmed, 1).thenAccept(items -> {
                if (!items.isEmpty()) playVideo(items.getFirst());
                else showToast("No YouTube results found");
            });
        }
    }

    public void enqueue(VideoItem item) {
        if (item == null) return;
        if (currentVideo == null) {
            playVideo(item);
            return;
        }
        queue.add(item);
        persistSessionSnapshot();
        showToast("Queued: " + truncate(item.title, 32));
    }

    public void playNextInQueue() {
        if (queue.isEmpty()) return;
        VideoItem next = queue.removeFirst();
        if (next != null) playVideo(next);
    }

    public void removeFromQueue(int index) {
        if (index >= 0 && index < queue.size()) {
            queue.remove(index);
            persistSessionSnapshot();
        }
    }

    public void moveQueueItem(int index, int delta) {
        int target = index + delta;
        if (index < 0 || index >= queue.size() || target < 0 || target >= queue.size()) return;
        VideoItem item = queue.remove(index);
        queue.add(target, item);
        persistSessionSnapshot();
    }

    public void clearQueue() {
        queue.clear();
        persistSessionSnapshot();
    }

    public List<VideoItem> getQueueSnapshot() {
        return Collections.unmodifiableList(new ArrayList<>(queue));
    }

    public void stopPlayback() {
        playbackGen.incrementAndGet();
        stopProcesses();
        currentVideo = null;
        activeStream = null;
        loading = false;
        hasVideoFrame = false;
        paused = false;
        positionSeconds = 0.0;
        durationSeconds = 0.0;
        sponsorSegments = List.of();
        chapters = List.of();
        subtitleTrack = SubtitleTrack.empty();
        persistSessionSnapshot();
    }

    public void togglePause() {
        if (currentVideo == null) return;
        setPaused(!paused);
    }

    public void setPaused(boolean shouldPause) {
        paused = shouldPause;
        synchronized (pauseMonitor) {
            pauseMonitor.notifyAll();
        }
        showToast(shouldPause ? "Paused" : "Playing");
    }

    public void toggleLoop() {
        config.loopVideo = !config.loopVideo;
        config.save();
        showToast(config.loopVideo ? "Loop: ON" : "Loop: OFF");
    }

    public void toggleSubtitles() {
        config.subtitlesEnabled = !config.subtitlesEnabled;
        config.save();
        showToast(config.subtitlesEnabled ? "Captions: ON" : "Captions: OFF");
    }

    public void setAudioOnlyBar(boolean audioOnly) {
        config.audioOnlyBar = audioOnly;
        config.save();
        if (audioOnly) {
            stopVideoProcess();
        } else if (activeStream != null) {
            startVideoStream(playbackGen.get(), activeStream, positionSeconds);
        }
        showToast(audioOnly ? "Audio-Only Bar" : "Video Mode");
    }

    public void onQualityChanged() {
        VideoItem cur = currentVideo;
        if (cur != null) {
            playVideo(cur, positionSeconds);
            showToast("Quality: " + config.maxQualityHeight + "p");
        }
    }

    public void nextChapter() {
        List<Chapter> list = chapters;
        if (list.isEmpty()) {
            seekRelative(30.0);
            return;
        }
        double pos = positionSeconds + 1.5;
        for (Chapter ch : list) {
            if (ch.startSeconds() > pos) {
                seekAbsolute(ch.startSeconds());
                showToast("Chapter: " + truncate(ch.title(), 28));
                return;
            }
        }
    }

    public void prevChapter() {
        List<Chapter> list = chapters;
        if (list.isEmpty()) {
            seekRelative(-30.0);
            return;
        }
        double pos = Math.max(0.0, positionSeconds - 3.0);
        Chapter target = list.getFirst();
        for (Chapter ch : list) {
            if (ch.startSeconds() < pos) target = ch;
            else break;
        }
        seekAbsolute(target.startSeconds());
        showToast("Chapter: " + truncate(target.title(), 28));
    }

    public Chapter getChapterAt(double sec) {
        List<Chapter> list = chapters;
        if (list.isEmpty()) return null;
        Chapter match = null;
        for (Chapter ch : list) {
            if (sec >= ch.startSeconds()) match = ch;
            else break;
        }
        return match;
    }

    public String getCurrentCaptionText() {
        if (!config.subtitlesEnabled || subtitleTrack.isEmpty()) return "";
        return subtitleTrack.getTextAt(positionSeconds);
    }

    public void seekRelative(double deltaSeconds) {
        if (currentVideo == null) return;
        double target = Math.max(0.0, positionSeconds + deltaSeconds);
        seekAbsolute(target);
        showToast((deltaSeconds >= 0 ? "+" : "") + (int) deltaSeconds + "s");
    }

    public void seekAbsolute(double targetSeconds) {
        YouTubeService.ResolvedStream stream = activeStream;
        if (currentVideo == null || stream == null || stream.live() || !Double.isFinite(targetSeconds)) return;
        double clamped = Math.max(0.0, durationSeconds > 0 ? Math.min(durationSeconds - 0.5, targetSeconds) : targetSeconds);
        int gen = playbackGen.incrementAndGet();
        stopProcesses();
        startDualStreams(gen, stream, clamped);
    }

    public void adjustVolume(int delta) {
        setVolume(config.volume + delta);
    }

    public void setVolume(int vol) {
        config.volume = Math.clamp(vol, 0, 100);
        if (config.volume > 0 && config.muted) config.muted = false;
        config.save();
        showToast(config.muted ? "Muted" : ("Volume: " + config.volume + "%"));
    }

    public void toggleMute() {
        config.muted = !config.muted;
        config.save();
        showToast(config.muted ? "Muted" : ("Volume: " + config.volume + "%"));
    }

    public void applyAudioSettings(boolean force) {
        // Software gain is evaluated live on every audio buffer chunk
    }

    public void cycleSpeed() {
        int nextIdx = 0;
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - config.playbackSpeed) < 0.05) {
                nextIdx = (i + 1) % SPEEDS.length;
                break;
            }
        }
        setSpeed(SPEEDS[nextIdx]);
    }

    public void setSpeed(double speed) {
        config.playbackSpeed = Math.clamp(speed, 0.25, 2.5);
        config.save();
        YouTubeService.ResolvedStream stream = activeStream;
        if (stream != null && !stream.live()) {
            int gen = playbackGen.incrementAndGet();
            stopProcesses();
            startDualStreams(gen, stream, positionSeconds);
        }
        showToast(String.format(Locale.ROOT, "Speed: %.2gx", config.playbackSpeed));
    }

    public void showToast(String message) {
        statusMessage = message == null ? "" : message;
        statusToastUntilMs = System.currentTimeMillis() + 2600L;
    }

    public void persistSessionSnapshot() {
        if (!config.resumeSession) return;
        config.lastVideo = currentVideo;
        config.lastPositionSeconds = currentVideo != null ? positionSeconds : 0.0;
        config.savedQueue = new ArrayList<>(queue);
        config.save();
    }

    private void stopProcesses() {
        stopVideoProcess();
        Process a = audioProcess;
        audioProcess = null;
        if (a != null) a.destroyForcibly();
        synchronized (pauseMonitor) {
            pauseMonitor.notifyAll();
        }
    }

    private void stopVideoProcess() {
        videoPipeGen.incrementAndGet();
        Process v = videoProcess;
        videoProcess = null;
        if (v != null) v.destroyForcibly();
    }

    public VideoItem getCurrentVideo() {
        return currentVideo;
    }

    public List<SponsorBlockService.Segment> getSponsorSegments() {
        return sponsorSegments;
    }

    public List<Chapter> getChapters() {
        return chapters;
    }

    public double getVideoAspect() {
        return videoAspect;
    }

    public int getDecodeWidth() {
        return frameWidth > 0 ? frameWidth : desiredVideoW;
    }

    public int getDecodeHeight() {
        return frameHeight > 0 ? frameHeight : desiredVideoH;
    }

    public boolean isActive() {
        return currentVideo != null;
    }

    public boolean isPaused() {
        return paused;
    }

    public boolean isLoading() {
        return loading;
    }

    public boolean hasVideoFrame() {
        return hasVideoFrame;
    }

    public double getPositionSeconds() {
        return positionSeconds;
    }

    public double getDurationSeconds() {
        return durationSeconds;
    }

    public String getActiveToastMessage() {
        return System.currentTimeMillis() < statusToastUntilMs ? statusMessage : "";
    }

    public boolean isTitleBannerVisible() {
        return System.currentTimeMillis() < titleBannerUntilMs;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void shutdown() {
        persistSessionSnapshot();
        playbackGen.incrementAndGet();
        stopProcesses();
        Minecraft mc = Minecraft.getInstance();
        if (musicCurrentlyDucked && mc != null) {
            musicCurrentlyDucked = false;
            try {
                mc.getSoundManager().refreshCategoryVolume(SoundSource.MUSIC);
            } catch (Exception ignored) {
            }
        }
        if (mc != null && videoTexture != null) {
            DynamicTexture tex = videoTexture;
            videoTexture = null;
            textureRegistered = false;
            mc.execute(() -> {
                try {
                    mc.getTextureManager().release(VIDEO_TEXTURE_ID);
                    tex.close();
                } catch (Exception ignored) {
                }
            });
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
