package com.craftpip.media;

import com.craftpip.CraftPipMod;
import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Cross-platform (Windows x64/ARM64, macOS Apple Silicon/Intel, Linux x64/ARM64) detector and
 * 1-click in-game installer for yt-dlp and ffmpeg into <gameDir>/config/craftpip/bin/.
 * Uses system-installed binaries automatically if already present.
 */
public final class MediaInstaller {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final ExecutorService INSTALLER_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CraftPiP-Installer");
        t.setDaemon(true);
        return t;
    });

    // SHA-256 digests for the pinned ffmpeg-static b6.1.1 assets, taken from the GitHub release API.
    private static final Map<String, String> PINNED_SHA256 = Map.of(
            "https://github.com/eugeneware/ffmpeg-static/releases/download/b6.1.1/ffmpeg-win32-x64.gz",
            "8883a3dffbd0a16cf4ef95206ea05283f78908dbfb118f73c83f4951dcc06d77",
            "https://github.com/eugeneware/ffmpeg-static/releases/download/b6.1.1/ffmpeg-darwin-arm64.gz",
            "8923876afa8db5585022d7860ec7e589af192f441c56793971276d450ed3bbfa",
            "https://github.com/eugeneware/ffmpeg-static/releases/download/b6.1.1/ffmpeg-darwin-x64.gz",
            "929b375c1182d956c51f7ac25e0b2b0411fb01f6f407aa15c9758efeb4242106"
    );
    private static final String YT_DLP_SUMS_URL = "https://github.com/yt-dlp/yt-dlp/releases/latest/download/SHA2-256SUMS";
    private static final String BTBN_SUMS_URL = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/checksums.sha256";

    private static final Object INSTALL_LOCK = new Object();
    private static final AtomicBoolean installing = new AtomicBoolean(false);
    private static final CopyOnWriteArrayList<Runnable> pendingCallbacks = new CopyOnWriteArrayList<>();
    private static volatile CompletableFuture<Boolean> activeInstallFuture = null;
    private static volatile float installProgress = 0.0f;
    private static volatile String installStatus = "";

    private static volatile String cachedYtDlpPath;
    private static volatile Boolean cachedYtDlpReady;
    private static volatile String cachedFfmpegPath;
    private static volatile Boolean cachedFfmpegReady;

    private MediaInstaller() {
    }

    public static Path getBinDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("craftpip").resolve("bin");
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static boolean isMac() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    public static boolean isArm64() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return arch.contains("aarch64") || arch.contains("arm64");
    }

    public static boolean isInstalling() {
        return installing.get();
    }

    public static float getInstallProgress() {
        return installProgress;
    }

    public static String getInstallStatus() {
        return installStatus;
    }

    /**
     * Probes binary availability off the render thread during mod initialization.
     */
    public static void warmUpAsync() {
        INSTALLER_EXEC.execute(() -> {
            try {
                isEngineReady();
            } catch (Exception ignored) {
            }
        });
    }

    public static void invalidateCache() {
        cachedYtDlpPath = null;
        cachedYtDlpReady = null;
        cachedFfmpegPath = null;
        cachedFfmpegReady = null;
    }

    public static boolean isEngineReady() {
        return isYtDlpReady() && isFfmpegReady();
    }

    public static boolean isYtDlpReady() {
        Boolean ready = cachedYtDlpReady;
        if (ready != null) return ready;
        String path = findYtDlp();
        boolean ok = probeExecutable(path, "--version");
        cachedYtDlpReady = ok;
        return ok;
    }

    public static boolean isFfmpegReady() {
        Boolean ready = cachedFfmpegReady;
        if (ready != null) return ready;
        String path = findFfmpeg();
        boolean ok = probeExecutable(path, "-version");
        cachedFfmpegReady = ok;
        return ok;
    }

    public static String findYtDlp() {
        if (cachedYtDlpPath != null) return cachedYtDlpPath;
        String home = System.getProperty("user.home", "");
        Path binDir = getBinDir();
        List<String> candidates = new ArrayList<>();

        if (isWindows()) {
            candidates.add(binDir.resolve("yt-dlp.exe").toString());
            String localApp = System.getenv("LOCALAPPDATA");
            if (localApp != null) {
                candidates.add(localApp + "\\Microsoft\\WinGet\\Links\\yt-dlp.exe");
                candidates.add(localApp + "\\Programs\\yt-dlp\\yt-dlp.exe");
            }
            candidates.add(home + "\\scoop\\shims\\yt-dlp.exe");
        } else {
            candidates.add(binDir.resolve("yt-dlp").toString());
            candidates.add(home + "/.local/bin/yt-dlp");
            candidates.add("/usr/bin/yt-dlp");
            candidates.add("/usr/local/bin/yt-dlp");
            candidates.add("/opt/homebrew/bin/yt-dlp");
        }

        for (String c : candidates) {
            Path p = Path.of(c);
            if (isUsableFile(p)) {
                cachedYtDlpPath = p.toAbsolutePath().toString();
                return cachedYtDlpPath;
            }
        }
        cachedYtDlpPath = isWindows() ? "yt-dlp.exe" : "yt-dlp";
        return cachedYtDlpPath;
    }

    public static String findFfmpeg() {
        if (cachedFfmpegPath != null) return cachedFfmpegPath;
        String home = System.getProperty("user.home", "");
        Path binDir = getBinDir();
        List<String> candidates = new ArrayList<>();

        if (isWindows()) {
            candidates.add(binDir.resolve("ffmpeg.exe").toString());
            String localApp = System.getenv("LOCALAPPDATA");
            if (localApp != null) {
                candidates.add(localApp + "\\Microsoft\\WinGet\\Links\\ffmpeg.exe");
            }
            candidates.add(home + "\\scoop\\shims\\ffmpeg.exe");
        } else {
            candidates.add(binDir.resolve("ffmpeg").toString());
            candidates.add("/usr/bin/ffmpeg");
            candidates.add("/usr/local/bin/ffmpeg");
            candidates.add("/opt/homebrew/bin/ffmpeg");
            candidates.add(home + "/.local/bin/ffmpeg");
        }

        for (String c : candidates) {
            Path p = Path.of(c);
            if (isUsableFile(p)) {
                cachedFfmpegPath = p.toAbsolutePath().toString();
                return cachedFfmpegPath;
            }
        }
        cachedFfmpegPath = isWindows() ? "ffmpeg.exe" : "ffmpeg";
        return cachedFfmpegPath;
    }

    private static boolean isUsableFile(Path p) {
        try {
            return Files.isRegularFile(p) && Files.size(p) > 1024 && (isWindows() || Files.isExecutable(p));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Installs any missing media engine components (yt-dlp and/or ffmpeg) in-game
     * into config/craftpip/bin/ across Windows, macOS, and Linux.
     * If an install is already running, attaches onFinished to the active install instead of dropping it.
     */
    public static CompletableFuture<Boolean> installMissingAsync(Runnable onFinished) {
        // The lock pairs with the one in the finally block below, so a callback is either drained by
        // the running install or starts a new one. Without it a callback added while the previous
        // install was finishing could sit in the list forever.
        synchronized (INSTALL_LOCK) {
            if (onFinished != null) {
                pendingCallbacks.add(onFinished);
            }
            if (!installing.compareAndSet(false, true)) {
                CompletableFuture<Boolean> current = activeInstallFuture;
                return current != null ? current : CompletableFuture.completedFuture(false);
            }
        }
        installProgress = 0.0f;
        installStatus = "Preparing media engine download...";
        CompletableFuture<Boolean> fut = CompletableFuture.supplyAsync(() -> {
            try {
                Path binDir = getBinDir();
                Files.createDirectories(binDir);

                invalidateCache();
                boolean needYt = !isYtDlpReady();
                boolean needFf = !isFfmpegReady();
                int steps = (needYt ? 1 : 0) + (needFf ? 1 : 0);
                if (steps == 0) {
                    installProgress = 1.0f;
                    installStatus = "Media engine already ready!";
                    return true;
                }

                float stepWeight = 1.0f / steps;
                float baseProgress = 0.0f;

                if (needYt) {
                    String ytUrl = ytDlpDownloadUrl();
                    String ytName = isWindows() ? "yt-dlp.exe" : "yt-dlp";
                    Path dst = binDir.resolve(ytName);
                    Path tmp = binDir.resolve(ytName + ".part");
                    installStatus = "Downloading yt-dlp...";
                    String expected = expectedSha256(ytUrl);
                    downloadWithProgress(ytUrl, tmp, baseProgress, stepWeight, expected);
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                    prepareExecutable(dst);
                    baseProgress += stepWeight;
                }

                if (needFf) {
                    String ffUrl = ffmpegDownloadUrl();
                    String expected = expectedSha256(ffUrl);
                    String targetName = isWindows() ? "ffmpeg.exe" : "ffmpeg";
                    Path dst = binDir.resolve(targetName);
                    installStatus = "Downloading ffmpeg...";

                    if (ffUrl.endsWith(".gz")) {
                        Path gzTmp = binDir.resolve("ffmpeg-download.gz");
                        downloadWithProgress(ffUrl, gzTmp, baseProgress, stepWeight * 0.82f, expected);
                        installStatus = "Extracting ffmpeg...";
                        extractGzip(gzTmp, dst);
                        Files.deleteIfExists(gzTmp);
                    } else if (ffUrl.endsWith(".tar.xz")) {
                        Path txzTmp = binDir.resolve("ffmpeg-download.tar.xz");
                        downloadWithProgress(ffUrl, txzTmp, baseProgress, stepWeight * 0.80f, expected);
                        installStatus = "Extracting ffmpeg...";
                        extractBinaryFromTarXz(txzTmp, targetName, dst);
                        Files.deleteIfExists(txzTmp);
                    } else {
                        Path zipTmp = binDir.resolve("ffmpeg-download.zip");
                        downloadWithProgress(ffUrl, zipTmp, baseProgress, stepWeight * 0.82f, expected);
                        installStatus = "Extracting ffmpeg...";
                        extractSingleBinaryFromZip(zipTmp, targetName, dst);
                        Files.deleteIfExists(zipTmp);
                    }

                    prepareExecutable(dst);
                    installProgress = 0.96f;
                }

                installStatus = "Verifying media engine...";
                invalidateCache();
                boolean ok = isEngineReady();
                installProgress = ok ? 1.0f : 0.0f;
                installStatus = ok ? "Media engine installed!" : "Install finished, verify permissions";
                CraftPipMod.LOGGER.info("CraftPiP in-game media engine install finished (ready={}, ytdlp={}, ffmpeg={})",
                        ok, cachedYtDlpPath, cachedFfmpegPath);
                return ok;
            } catch (Exception e) {
                CraftPipMod.LOGGER.error("CraftPiP media engine install failed", e);
                installStatus = "Install failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                return false;
            } finally {
                List<Runnable> cbs;
                synchronized (INSTALL_LOCK) {
                    installing.set(false);
                    activeInstallFuture = null;
                    cbs = new ArrayList<>(pendingCallbacks);
                    pendingCallbacks.clear();
                }
                for (Runnable cb : cbs) {
                    try {
                        cb.run();
                    } catch (Exception ignored) {
                    }
                }
            }
        }, INSTALLER_EXEC);
        activeInstallFuture = fut;
        return fut;
    }

    private static void prepareExecutable(Path dst) {
        if (!isWindows()) {
            dst.toFile().setExecutable(true, false);
        }
        if (isMac()) {
            try {
                Process p = new ProcessBuilder("xattr", "-d", "com.apple.quarantine", dst.toAbsolutePath().toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                p.waitFor(3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
    }

    private static String ytDlpDownloadUrl() {
        if (isWindows()) {
            if (isArm64()) {
                return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_arm64.exe";
            }
            return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe";
        }
        if (isMac()) {
            return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_macos";
        }
        if (isArm64()) {
            return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux_aarch64";
        }
        return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux";
    }

    private static String ffmpegDownloadUrl() {
        if (isWindows()) {
            if (isArm64()) {
                return "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-winarm64-lgpl.zip";
            }
            return "https://github.com/eugeneware/ffmpeg-static/releases/download/b6.1.1/ffmpeg-win32-x64.gz";
        }
        if (isMac()) {
            if (isArm64()) {
                return "https://github.com/eugeneware/ffmpeg-static/releases/download/b6.1.1/ffmpeg-darwin-arm64.gz";
            }
            return "https://github.com/eugeneware/ffmpeg-static/releases/download/b6.1.1/ffmpeg-darwin-x64.gz";
        }
        // Linux: use BtbN LGPL builds (dynamically linked against system glibc so DNS/HTTPS never segfaults)
        if (isArm64()) {
            return "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linuxarm64-lgpl.tar.xz";
        }
        return "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linux64-lgpl.tar.xz";
    }

    /**
     * Looks up the published SHA-256 for a release asset: pinned values for fixed releases, or the
     * checksum file that yt-dlp and BtbN publish next to their rolling "latest" builds.
     */
    private static String expectedSha256(String assetUrl) throws IOException, InterruptedException {
        String pinned = PINNED_SHA256.get(assetUrl);
        if (pinned != null) return pinned;
        String sumsUrl;
        if (assetUrl.startsWith("https://github.com/yt-dlp/")) {
            sumsUrl = YT_DLP_SUMS_URL;
        } else if (assetUrl.startsWith("https://github.com/BtbN/")) {
            sumsUrl = BTBN_SUMS_URL;
        } else {
            throw new IOException("No checksum source for " + assetUrl);
        }
        String fileName = assetUrl.substring(assetUrl.lastIndexOf('/') + 1);
        HttpRequest req = HttpRequest.newBuilder(URI.create(sumsUrl))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "CraftPiP/1.1.1")
                .GET()
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200 || resp.body() == null) {
            throw new IOException("HTTP " + resp.statusCode() + " fetching checksums");
        }
        for (String line : resp.body().split("\\R")) {
            String[] parts = line.trim().split("\\s+", 2);
            if (parts.length == 2 && parts[1].replaceFirst("^\\*", "").equals(fileName)
                    && parts[0].matches("[0-9a-fA-F]{64}")) {
                return parts[0].toLowerCase(Locale.ROOT);
            }
        }
        throw new IOException("No published checksum for " + fileName);
    }

    private static void downloadWithProgress(String url, Path dst, float baseProgress, float weight, String expectedSha256)
            throws IOException, InterruptedException {
        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(3))
                .header("User-Agent", "CraftPiP/1.1.1")
                .GET()
                .build();
        HttpResponse<InputStream> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            throw new IOException("HTTP " + resp.statusCode() + " from " + url);
        }
        long total = resp.headers().firstValueAsLong("content-length").orElse(-1L);
        long readTotal = 0L;
        byte[] buf = new byte[65536];
        try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                sha256.update(buf, 0, n);
                readTotal += n;
                if (total > 0) {
                    installProgress = Math.clamp(baseProgress + weight * ((float) readTotal / total), 0.0f, 0.95f);
                }
            }
        }
        if (total > 0 && readTotal != total) {
            Files.deleteIfExists(dst);
            throw new IOException("Download incomplete (" + readTotal + " of " + total + " bytes)");
        }
        String actual = HexFormat.of().formatHex(sha256.digest());
        if (!actual.equalsIgnoreCase(expectedSha256)) {
            Files.deleteIfExists(dst);
            throw new IOException("Checksum mismatch for " + url.substring(url.lastIndexOf('/') + 1));
        }
    }

    private static void extractGzip(Path gzFile, Path dst) throws IOException {
        Path tmp = dst.resolveSibling(dst.getFileName().toString() + ".part");
        try (GZIPInputStream gis = new GZIPInputStream(Files.newInputStream(gzFile), 65536);
             OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = gis.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }
        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void extractSingleBinaryFromZip(Path zipFile, String expectedName, Path dst) throws IOException {
        boolean found = false;
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
                String base = slash >= 0 ? name.substring(slash + 1) : name;
                if (base.equalsIgnoreCase(expectedName)) {
                    Path tmp = dst.resolveSibling(expectedName + ".part");
                    Files.copy(zis, tmp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                    found = true;
                    break;
                }
            }
        }
        if (!found) {
            throw new IOException("Could not find " + expectedName + " in archive");
        }
    }

    private static void extractBinaryFromTarXz(Path tarXzFile, String expectedName, Path dst) throws IOException, InterruptedException {
        // Locate the exact archive entry ending with /expectedName (works across GNU/BSD/BusyBox tar)
        String memberPath = null;
        Process listProc = new ProcessBuilder("tar", "-tJf", tarXzFile.toAbsolutePath().toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        YouTubeService.killAfter(listProc, 60);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(listProc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (memberPath == null) {
                    String trimmed = line.trim();
                    boolean safe = !trimmed.startsWith("/") && !trimmed.startsWith("-")
                            && !("/" + trimmed + "/").contains("/../");
                    if (safe && (trimmed.equals(expectedName) || trimmed.endsWith("/" + expectedName))) {
                        memberPath = trimmed;
                    }
                }
            }
        }
        if (!listProc.waitFor(30, TimeUnit.SECONDS) || listProc.exitValue() != 0 || memberPath == null) {
            listProc.destroyForcibly();
            throw new IOException("Could not locate " + expectedName + " inside tar.xz archive");
        }

        Path extractDir = Files.createTempDirectory(dst.getParent(), "ffmpeg-extract-");
        try {
            Process extProc = new ProcessBuilder(
                    "tar", "-xJf", tarXzFile.toAbsolutePath().toString(),
                    "-C", extractDir.toAbsolutePath().toString(),
                    memberPath
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD)
             .redirectError(ProcessBuilder.Redirect.DISCARD)
             .start();
            if (!extProc.waitFor(90, TimeUnit.SECONDS) || extProc.exitValue() != 0) {
                extProc.destroyForcibly();
                throw new IOException("Failed to extract " + expectedName + " (tar exit " + (extProc.isAlive() ? "timeout" : extProc.exitValue()) + ")");
            }
            Path extracted = extractDir.resolve(memberPath).normalize();
            if (!extracted.startsWith(extractDir) || !Files.isRegularFile(extracted)) {
                throw new IOException("Extracted binary missing: " + memberPath);
            }
            Path tmp = dst.resolveSibling(expectedName + ".part");
            Files.move(extracted, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            deleteQuietly(extractDir);
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static boolean probeExecutable(String exe, String arg) {
        Process p = null;
        try {
            p = new ProcessBuilder(exe, arg)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean finished = p.waitFor(12, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return false;
        }
    }

    public static void shutdown() {
        INSTALLER_EXEC.shutdownNow();
    }
}
