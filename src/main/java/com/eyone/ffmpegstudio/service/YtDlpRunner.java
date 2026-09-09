package com.eyone.ffmpegstudio.service;

import com.eyone.ffmpegstudio.model.Job;
import com.eyone.ffmpegstudio.model.Preset;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lance yt-dlp pour télécharger une vidéo YouTube (watch, Shorts, live, youtu.be).
 *
 * yt-dlp extrait les URLs signées YouTube et fusionne piste vidéo + audio avec FFmpeg.
 * Commande construite en {@code List<String>} (jamais concaténée).
 */
public class YtDlpRunner {

    private static final Pattern PERCENT = Pattern.compile("\\[download\\]\\s+(\\d+(?:\\.\\d+)?)%");
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private String ytDlpPath;
    private String ffmpegPath;

    public YtDlpRunner(String ytDlpPath, String ffmpegPath) {
        this.ytDlpPath = ytDlpPath;
        this.ffmpegPath = ffmpegPath;
    }

    public String getYtDlpPath() {
        return ytDlpPath;
    }

    public void setYtDlpPath(String ytDlpPath) {
        this.ytDlpPath = ytDlpPath;
    }

    public void setFfmpegPath(String ffmpegPath) {
        this.ffmpegPath = ffmpegPath;
    }

    public boolean isAvailable() {
        return isWorking(ytDlpPath);
    }

    /**
     * Télécharge une vidéo YouTube. {@code progressCallback} reçoit (fraction 0..1, message).
     * Retourne le code de sortie de yt-dlp (0 = succès).
     */
    public int run(Job job, BiConsumer<Double, String> progressCallback)
            throws IOException, InterruptedException {
        ensureAvailable(progressCallback);

        List<String> cmd = buildArgs(
                job.getSource(), job.getOutput(), job.getPreset(),
                job.getResolution(), job.getExtraArgs());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.environment().put("PYTHONUTF8", "1");
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        Process process = pb.start();
        job.setProcess(process);

        String lastError = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                System.err.println("[yt-dlp] " + line);
                Matcher m = PERCENT.matcher(line);
                if (m.find()) {
                    try {
                        double pct = Double.parseDouble(m.group(1));
                        double frac = Math.min(Math.max(pct / 100.0, 0), 1.0);
                        progressCallback.accept(frac, String.format(Locale.ROOT, "%.0f%%", frac * 100));
                    } catch (NumberFormatException ignore) {
                        // ignore
                    }
                } else if (line.contains("[Merger]") || line.contains("[ExtractAudio]")
                        || line.contains("[VideoRemuxer]")) {
                    progressCallback.accept(0.97, "Fusion des pistes…");
                } else if (line.startsWith("ERROR:") || line.startsWith("ERROR ")) {
                    lastError = line;
                    progressCallback.accept(0.0, shorten(line, 120));
                }
            }
        }

        int code = process.waitFor();
        if (code == 0) {
            progressCallback.accept(1.0, "100%");
        } else if (lastError != null) {
            progressCallback.accept(0.0, shorten(lastError, 180));
        }
        return code;
    }

    /**
     * Récupère le titre de la vidéo sans la télécharger.
     */
    public String fetchTitle(String url) throws IOException, InterruptedException {
        ensureAvailable(null);
        List<String> cmd = new ArrayList<>();
        cmd.add(ytDlpPath);
        cmd.add("--no-playlist");
        cmd.add("--skip-download");
        cmd.add("--quiet");
        cmd.add("--no-warnings");
        cmd.add("--encoding");
        cmd.add("utf-8");
        cmd.add("--print");
        cmd.add("%(title)s");
        cmd.add("--");
        cmd.add(url);
        return firstLine(cmd);
    }

    /**
     * URLs de lecture directe (1 = muxé, 2 = vidéo puis audio) pour VLC.
     */
    public List<String> getPlaybackUrls(String url) throws IOException, InterruptedException {
        ensureAvailable(null);
        List<String> cmd = new ArrayList<>();
        cmd.add(ytDlpPath);
        cmd.add("--no-playlist");
        cmd.add("-g");
        cmd.add("-f");
        cmd.add("b/bv*+ba/b");
        cmd.add("--quiet");
        cmd.add("--no-warnings");
        cmd.add("--encoding");
        cmd.add("utf-8");
        cmd.add("--");
        cmd.add(url);

        List<String> urls = new ArrayList<>();
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        pb.environment().put("PYTHONUTF8", "1");
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        Process process = pb.start();
        Thread drainer = new Thread(() -> drainQuietly(process.getErrorStream()), "yt-dlp-stderr");
        drainer.setDaemon(true);
        drainer.start();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("http://") || line.startsWith("https://")) {
                    urls.add(line);
                }
            }
        }
        int code = process.waitFor();
        if (code != 0 || urls.isEmpty()) {
            throw new IOException("Impossible d'obtenir le flux YouTube (yt-dlp code " + code + ").");
        }
        return urls;
    }

    public List<String> buildArgs(String source, File output, Preset preset,
                                  String resolution, String extraArgs) {
        List<String> cmd = new ArrayList<>();
        cmd.add(ytDlpPath);
        cmd.add("--no-playlist");
        cmd.add("--force-overwrites");
        cmd.add("--newline");
        cmd.add("--progress");
        cmd.add("--no-mtime");
        cmd.add("--encoding");
        cmd.add("utf-8");
        cmd.add("-N");
        cmd.add("4");

        if (ffmpegPath != null && !ffmpegPath.isBlank()) {
            cmd.add("--ffmpeg-location");
            cmd.add(ffmpegPath);
        }

        boolean audioOnly = preset == Preset.EXTRACT_AUDIO_MP3;
        if (audioOnly) {
            cmd.add("-x");
            cmd.add("--audio-format");
            cmd.add("mp3");
            cmd.add("--audio-quality");
            cmd.add("0");
        } else {
            cmd.add("--merge-output-format");
            cmd.add("mp4");
            cmd.add("--remux-video");
            cmd.add("mp4");
            cmd.add("-f");
            cmd.add(formatSelector(resolution));
        }

        cmd.add("-o");
        cmd.add(output.getAbsolutePath());

        if (extraArgs != null && !extraArgs.isBlank()) {
            for (String token : extraArgs.trim().split("\\s+")) {
                if (!token.isBlank()) {
                    cmd.add(token);
                }
            }
        }

        cmd.add("--");
        cmd.add(source);
        return cmd;
    }

    /**
     * Télécharge yt-dlp depuis GitHub si aucun binaire n'est utilisable.
     */
    public synchronized void ensureAvailable(BiConsumer<Double, String> progressCallback)
            throws IOException, InterruptedException {
        if (isWorking(ytDlpPath)) {
            return;
        }

        File local = defaultInstallFile();
        if (local.isFile() && isWorking(local.getAbsolutePath())) {
            ytDlpPath = local.getAbsolutePath();
            return;
        }

        if (progressCallback != null) {
            progressCallback.accept(0.0, "Téléchargement de yt-dlp…");
        }
        System.err.println("[yt-dlp] Binaire introuvable, téléchargement depuis GitHub…");

        File parent = local.getParentFile();
        if (parent != null) {
            Files.createDirectories(parent.toPath());
        }
        File tmp = new File(parent, local.getName() + ".tmp");
        downloadOfficialBinary(tmp.toPath());

        if (!isWindows()) {
            tmp.setExecutable(true, false);
        }
        try {
            Files.move(tmp.toPath(), local.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFail) {
            Files.move(tmp.toPath(), local.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        if (!isWindows()) {
            local.setExecutable(true, false);
            clearMacQuarantine(local);
        }
        if (!isWorking(local.getAbsolutePath())) {
            throw new IOException("yt-dlp a été téléchargé mais n'a pas pu démarrer : " + local.getAbsolutePath());
        }
        ytDlpPath = local.getAbsolutePath();
        System.err.println("[yt-dlp] Installé dans " + ytDlpPath);
        if (progressCallback != null) {
            progressCallback.accept(0.0, "yt-dlp prêt");
        }
    }

    static String formatSelector(String resolution) {
        int height = heightOf(resolution);
        if (height <= 0) {
            return "bv*+ba/b";
        }
        return "bv*[height<=" + height + "]+ba/b[height<=" + height + "]/bv*+ba/b";
    }

    private static int heightOf(String resolution) {
        if (resolution == null || resolution.equalsIgnoreCase("Auto")) {
            return 0;
        }
        if (resolution.contains("1080")) return 1080;
        if (resolution.contains("720")) return 720;
        if (resolution.contains("480")) return 480;
        if (resolution.contains("360")) return 360;
        return 0;
    }

    private String firstLine(List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.environment().put("PYTHONUTF8", "1");
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        Process process = pb.start();
        String first = null;
        String lastError = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("ERROR:") || line.startsWith("ERROR ")) {
                    lastError = line;
                    continue;
                }
                if (first == null && !line.isBlank() && !line.startsWith("WARNING")) {
                    first = line.trim();
                }
            }
        }
        int code = process.waitFor();
        if (code != 0 || first == null) {
            throw new IOException(lastError != null ? lastError : "yt-dlp n'a pas renvoyé de titre (code " + code + ")");
        }
        return first;
    }

    private static boolean isWorking(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(path, "--version");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getOutputStream().close();
            try (InputStream is = p.getInputStream()) {
                byte[] buf = new byte[1024];
                while (is.read(buf) != -1) {
                    // drain
                }
            }
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void downloadOfficialBinary(Path target) throws IOException, InterruptedException {
        String url = officialDownloadUrl();
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(3))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
        HttpResponse<Path> response = client.send(request, HttpResponse.BodyHandlers.ofFile(target));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Téléchargement yt-dlp échoué (HTTP " + response.statusCode() + ")");
        }
        if (!Files.isRegularFile(target) || Files.size(target) < 1_000_000) {
            throw new IOException("Le fichier yt-dlp téléchargé est invalide ou trop petit.");
        }
    }

    static String officialDownloadUrl() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe";
        }
        if (os.contains("mac")) {
            return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_macos";
        }
        return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp";
    }

    public static File defaultInstallFile() {
        boolean win = isWindows();
        String name = win ? "yt-dlp.exe" : "yt-dlp";
        return new File(appDataDir(), name);
    }

    static File appDataDir() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        File dir;
        if (os.contains("win")) {
            String local = System.getenv("LOCALAPPDATA");
            dir = new File(local != null ? local : System.getProperty("user.home"), "FFmpegStudio");
        } else if (os.contains("mac")) {
            dir = new File(System.getProperty("user.home") + "/Library/Application Support/FFmpegStudio");
        } else {
            String xdg = System.getenv("XDG_DATA_HOME");
            dir = xdg != null
                    ? new File(xdg, "FFmpegStudio")
                    : new File(System.getProperty("user.home"), ".local/share/FFmpegStudio");
        }
        return dir;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    }

    private static void clearMacQuarantine(File binary) {
        if (!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac")) {
            return;
        }
        try {
            new ProcessBuilder("xattr", "-d", "com.apple.quarantine", binary.getAbsolutePath())
                    .redirectErrorStream(true)
                    .start()
                    .waitFor();
        } catch (Exception ignore) {
            // best-effort
        }
    }

    private static void drainQuietly(InputStream stream) {
        try {
            byte[] buf = new byte[4096];
            while (stream.read(buf) != -1) { /* jette */ }
        } catch (IOException ignore) { }
    }

    private static String shorten(String text, int max) {
        if (text == null) {
            return "";
        }
        String t = text.trim();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }
}
