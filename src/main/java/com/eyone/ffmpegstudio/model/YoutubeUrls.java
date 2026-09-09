package com.eyone.ffmpegstudio.model;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reconnaissance des URLs YouTube (watch, Shorts, youtu.be, live, embed).
 * YouTube ne sert pas un fichier média direct : le téléchargement passe par yt-dlp.
 */
public final class YoutubeUrls {

    private static final Pattern WATCH_V = Pattern.compile("[?&]v=([A-Za-z0-9_-]{11})");
    private static final Pattern PATH_ID = Pattern.compile(
            "^/(?:shorts|live|embed|v|e)/([A-Za-z0-9_-]{11})");

    private YoutubeUrls() {}

    public static boolean isYoutubeUrl(String url) {
        String host = hostOf(url);
        if (host == null) {
            return false;
        }
        return host.equals("youtube.com")
                || host.equals("m.youtube.com")
                || host.equals("music.youtube.com")
                || host.equals("youtube-nocookie.com")
                || host.equals("youtu.be");
    }

    /**
     * Extrait l'identifiant vidéo (11 caractères) si possible.
     */
    public static String videoId(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(url.trim());
            String host = normalizeHost(uri.getHost());
            String path = uri.getPath() == null ? "" : uri.getPath();
            String query = uri.getQuery();

            if ("youtu.be".equals(host)) {
                String id = stripSlash(path);
                return isVideoId(id) ? id : null;
            }

            Matcher pathMatcher = PATH_ID.matcher(path);
            if (pathMatcher.find()) {
                return pathMatcher.group(1);
            }

            if (query != null) {
                Matcher vMatcher = WATCH_V.matcher("?" + query);
                if (vMatcher.find()) {
                    return vMatcher.group(1);
                }
            }
        } catch (Exception ignore) {
            // URL mal formée
        }
        return null;
    }

    /** Nom de fichier par défaut (id YouTube, sinon "youtube"). */
    public static String suggestBasename(String url) {
        String id = videoId(url);
        return id != null ? id : "youtube";
    }

    public static String sanitizeFilename(String title) {
        if (title == null) {
            return "youtube";
        }
        String cleaned = title.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        cleaned = cleaned.replaceAll("\\s+", " ");
        if (cleaned.isEmpty()) {
            return "youtube";
        }
        if (cleaned.length() > 80) {
            cleaned = cleaned.substring(0, 80).trim();
        }
        return cleaned;
    }

    private static String hostOf(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            String trimmed = url.trim();
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                return null;
            }
            return normalizeHost(URI.create(trimmed).getHost());
        } catch (Exception e) {
            return null;
        }
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return null;
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) {
            host = host.substring(4);
        }
        return host;
    }

    private static String stripSlash(String path) {
        if (path == null) {
            return "";
        }
        int start = 0;
        while (start < path.length() && path.charAt(start) == '/') {
            start++;
        }
        int end = path.indexOf('/', start);
        return end < 0 ? path.substring(start) : path.substring(start, end);
    }

    private static boolean isVideoId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{11}");
    }
}
