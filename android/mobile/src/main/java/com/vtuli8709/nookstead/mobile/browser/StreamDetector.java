package com.vtuli8709.nookstead.mobile.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure helpers shared by the capture browser, the player and the library.
 * Mirrors desktop-player/src/capture.js classification so phone and desktop agree.
 */
public final class StreamDetector {
    public static final String HLS = "HLS";
    public static final String DASH = "DASH";
    public static final String VIDEO = "VIDEO";
    public static final String SEGMENT = "SEGMENT";
    public static final String OTHER = "OTHER";

    private static final Pattern URL_RE = Pattern.compile("https?://[^\\s<>\"'`]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern SCHEME_RE = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://");
    private static final Pattern STREAM_EXT_RE = Pattern.compile("\\.(m3u8?|mpd|mp4|m4v|mov|mkv|webm)(?:[?#]|$)", Pattern.CASE_INSENSITIVE);

    private StreamDetector() {}

    public static boolean isHttp(String url) {
        if (url == null) return false;
        String s = url.trim().toLowerCase(Locale.ROOT);
        return s.startsWith("http://") || s.startsWith("https://");
    }

    public static boolean isPlayable(String type) {
        return HLS.equals(type) || DASH.equals(type) || VIDEO.equals(type);
    }

    public static int typeRank(String type) {
        if (HLS.equals(type)) return 3;
        if (DASH.equals(type)) return 2;
        if (VIDEO.equals(type)) return 1;
        return 0;
    }

    private static String stripQueryFragment(String s) {
        int cut = s.length();
        int q = s.indexOf('?');
        if (q >= 0 && q < cut) cut = q;
        int h = s.indexOf('#');
        if (h >= 0 && h < cut) cut = h;
        return s.substring(0, cut);
    }

    /** classify(url, contentType) -> HLS | DASH | SEGMENT | VIDEO | OTHER */
    public static String classify(String url, String contentType) {
        String raw = url == null ? "" : url.trim();
        String path = stripQueryFragment(raw.toLowerCase(Locale.ROOT));
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return HLS;
        if (path.endsWith(".mpd")) return DASH;
        if (path.endsWith(".ts") || path.endsWith(".m4s")) return SEGMENT;
        if (path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".mov")
                || path.endsWith(".mkv") || path.endsWith(".webm")) return VIDEO;
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("mpegurl")) return HLS;
        if (ct.contains("dash+xml")) return DASH;
        if (ct.contains("mp2t") || ct.contains("mpeg-video") || ct.contains("mp4") || ct.contains("webm") || ct.contains("ogg")) return VIDEO;
        return OTHER;
    }

    /** True when the URL itself (ignoring query) looks like a directly playable media stream. */
    public static boolean looksLikeDirectMedia(String url) {
        if (!isHttp(url)) return false;
        return isPlayable(classify(url, ""));
    }

    /**
     * Identity of the manifest ignoring its query string (tokens/expiry).
     * Signed URLs for the same stream keep the same origin and path while
     * `md5`/`expires`/`token` change on every refresh.
     */
    public static String refreshKey(String url) {
        if (!isHttp(url)) return "";
        String origin = originOf(url);
        if (origin.isEmpty()) return "";
        return origin + pathOf(url);
    }

    /**
     * True when two saved URLs refer to the same stream. HLS/DASH manifests
     * match by origin + path (so a fresh signature replaces an expired one);
     * direct media keeps the full URL because queries may select a rendition.
     */
    public static boolean sameStream(String urlA, String typeA, String urlB, String typeB) {
        if (urlA == null || urlB == null) return false;
        String a = urlA.trim();
        String b = urlB.trim();
        if (a.isEmpty() || b.isEmpty()) return false;
        String ta = typeA == null ? "" : typeA.trim().toUpperCase(Locale.ROOT);
        String tb = typeB == null ? "" : typeB.trim().toUpperCase(Locale.ROOT);
        if ((HLS.equals(ta) || DASH.equals(ta)) && ta.equals(tb)) {
            String ka = refreshKey(a);
            String kb = refreshKey(b);
            return !ka.isEmpty() && ka.equals(kb);
        }
        return a.equals(b);
    }

    /**
     * True when two manifest URLs have the same path (ignoring host, scheme and
     * query). Mirror hosts such as mz01.example.com and mz02.example.com serve
     * the same stream at the same path, and a page may hand out either one.
     */
    public static boolean sameManifestPath(String urlA, String urlB) {
        if (!isHttp(urlA) || !isHttp(urlB)) return false;
        String pa = pathOf(urlA).toLowerCase(Locale.ROOT);
        String pb = pathOf(urlB).toLowerCase(Locale.ROOT);
        if (pa.isEmpty() || !pa.equals(pb)) return false;
        return !pa.equals("/");
    }

    /**
     * True when [candidateUrl] can be saved as the fresh link for [targetUrl].
     * HLS/DASH manifests may move between mirror hosts, so they match on path
     * and stream kind; direct media keeps the full URL because queries select
     * the rendition.
     */
    public static boolean sameRefreshTarget(String candidateUrl, String targetUrl, String type) {
        if (!isHttp(candidateUrl) || !isHttp(targetUrl)) return false;
        String t = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        if (HLS.equals(t) || DASH.equals(t)) {
            String ct = classify(candidateUrl, "");
            if (HLS.equals(t) && !(HLS.equals(ct) || OTHER.equals(ct))) return false;
            if (DASH.equals(t) && !(DASH.equals(ct) || OTHER.equals(ct))) return false;
            return sameManifestPath(candidateUrl, targetUrl);
        }
        return candidateUrl.trim().equals(targetUrl.trim());
    }

    public static String canonicalKey(String url, String type) {
        if (HLS.equals(type) || DASH.equals(type)) {
            return type + ":" + refreshKey(url);
        }
        return type + ":" + url;
    }

    /** scheme://host[:port] lower-cased, or "" when not parseable. */
    public static String originOf(String url) {
        if (url == null) return "";
        String raw = url.trim();
        int scheme = raw.indexOf("://");
        if (scheme < 0) return "";
        int start = scheme + 3;
        int end = raw.length();
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        String authority = raw.substring(start, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.isEmpty()) return "";
        return (raw.substring(0, scheme) + "://" + authority).toLowerCase(Locale.ROOT);
    }

    /** Lower-case hostname (no userinfo/port), or "" when not parseable. */
    public static String hostOf(String url) {
        if (url == null) return "";
        String raw = url.trim();
        int scheme = raw.indexOf("://");
        if (scheme < 0) return "";
        int start = scheme + 3;
        int end = raw.length();
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        String authority = raw.substring(start, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            return close > 0 ? authority.substring(0, close + 1).toLowerCase(Locale.ROOT) : authority.toLowerCase(Locale.ROOT);
        }
        int colon = authority.indexOf(':');
        if (colon >= 0) authority = authority.substring(0, colon);
        return authority.toLowerCase(Locale.ROOT);
    }

    public static String stripFragment(String url) {
        if (url == null) return "";
        String raw = url.trim();
        int hash = raw.indexOf('#');
        return hash >= 0 ? raw.substring(0, hash) : raw;
    }

    public static String pathOf(String url) {
        if (url == null) return "";
        String raw = stripQueryFragment(url.trim());
        int scheme = raw.indexOf("://");
        if (scheme < 0) return raw;
        int slash = raw.indexOf('/', scheme + 3);
        return slash >= 0 ? raw.substring(slash) : "/";
    }

    /** A readable fallback name for a stream URL (last path segment, else host). */
    public static String defaultTitleFor(String url, String type) {
        String path = pathOf(url);
        String name = path;
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.trim();
        String host = hostOf(url);
        if (name.isEmpty() || name.equals("/")) name = host;
        if (type != null && !type.isEmpty() && isPlayable(type)) return name + " (" + type + ")";
        return name;
    }

    /**
     * Find the best http(s) URL in shared text. Prefers a stream-looking URL over other links.
     */
    public static String extractShareUrl(String text) {
        if (text == null) return null;
        Matcher m = URL_RE.matcher(text);
        List<String> urls = new ArrayList<>();
        String firstStream = null;
        while (m.find()) {
            String u = cleanTrailing(m.group());
            if (!isHttp(u)) continue;
            urls.add(u);
            if (firstStream == null && looksLikeDirectMedia(u)) firstStream = u;
        }
        if (urls.isEmpty()) return null;
        return firstStream != null ? firstStream : urls.get(0);
    }

    private static String cleanTrailing(String raw) {
        String s = raw;
        while (s.length() > 0) {
            char c = s.charAt(s.length() - 1);
            if (c == '.' || c == ',' || c == ';' || c == ':' || c == '!' || c == '?' || c == ')'
                    || c == ']' || c == '}' || c == '"' || c == '\'' || c == '>' || c == '，' || c == '。') {
                s = s.substring(0, s.length() - 1);
            } else break;
        }
        return s;
    }

    /**
     * Normalize whats typed in the address bar. Returns null for empty text or unsupported schemes.
     * Bare hosts get https:// prepended; http/https are kept; custom schemes (intent:, market:) are refused.
     */
    public static String normalizeAddressInput(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) return s;
        if (SCHEME_RE.matcher(s).find()) return null;
        // Reject javascript:/about:/file: pseudo-schemes without "://" as well.
        int colon = s.indexOf(':');
        int slash = s.indexOf('/');
        if (colon > 0 && (slash < 0 || colon < slash)) {
            String scheme = lower.substring(0, colon);
            if (!scheme.matches("[a-z][a-z0-9+.-]*") || !(scheme.equals("localhost") || scheme.matches("[a-z0-9.-]+"))) return null;
            // "example.com:8080/path" is host:port, "javascript:alert(1)" is refused above.
        }
        if (s.indexOf(' ') >= 0 || s.indexOf('\n') >= 0) return null;
        if (!s.matches("[A-Za-z0-9.\\-:\\[\\]/?#@!$&'()*+,;=%~_]+")) return null;
        return "https://" + s;
    }

    /**
     * Best-effort resource type for EasyList option matching ($script, $image, $xhr, ...).
     * WebView does not expose ResourceType directly, so this uses Sec-Fetch-Dest, extension
     * and Accept header heuristics.
     */
    public static int resourceTypeFor(String url, String accept, String dest, String xhrHeader, boolean mainFrame) {
        if (mainFrame) return AdBlocker.T_DOC;
        String d = dest == null ? "" : dest.trim().toLowerCase(Locale.ROOT);
        if (!d.isEmpty()) {
            switch (d) {
                case "iframe": case "frame": case "fencedframe": return AdBlocker.T_SUBDOC;
                case "script": case "worker": case "sharedworker": case "serviceworker": return AdBlocker.T_SCRIPT;
                case "style": return AdBlocker.T_STYLESHEET;
                case "img": case "image": return AdBlocker.T_IMAGE;
                case "video": case "audio": case "track": return AdBlocker.T_MEDIA;
                case "font": return AdBlocker.T_FONT;
                case "empty": return AdBlocker.T_XHR;
                case "document": return AdBlocker.T_DOC;
                case "embed": case "object": return AdBlocker.T_OTHER;
                default: break;
            }
        }
        String path = stripQueryFragment((url == null ? "" : url).toLowerCase(Locale.ROOT));
        if (path.endsWith(".css")) return AdBlocker.T_STYLESHEET;
        if (path.endsWith(".js") || path.endsWith(".mjs")) return AdBlocker.T_SCRIPT;
        if (endsWithAny(path, ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp", ".avif")) return AdBlocker.T_IMAGE;
        if (endsWithAny(path, ".woff", ".woff2", ".ttf", ".otf", ".eot")) return AdBlocker.T_FONT;
        if (endsWithAny(path, ".m3u8", ".m3u", ".mpd", ".ts", ".m4s", ".mp4", ".m4v", ".mov", ".mkv", ".webm",
                ".mp3", ".aac", ".ogg", ".oga", ".opus", ".flac", ".wav", ".vtt", ".srt")) return AdBlocker.T_MEDIA;
        if (path.endsWith(".html") || path.endsWith(".htm")) return AdBlocker.T_SUBDOC;

        String a = accept == null ? "" : accept.toLowerCase(Locale.ROOT);
        if (a.contains("text/css")) return AdBlocker.T_STYLESHEET;
        if (a.contains("javascript")) return AdBlocker.T_SCRIPT;
        if (a.contains("image/")) return AdBlocker.T_IMAGE;
        if (a.contains("font/")) return AdBlocker.T_FONT;
        String p = stripQueryFragment((url == null ? "" : url).toLowerCase(Locale.ROOT));
        if (a.contains("text/html") || a.contains("application/xhtml")) return AdBlocker.T_SUBDOC;
        if (a.contains("video/") || a.contains("audio/") || a.contains("mpegurl") || a.contains("dash+xml") || a.contains("octet-stream")) return AdBlocker.T_MEDIA;
        if (a.contains("json") || a.contains("xml") || a.contains("text/plain") || a.contains("*/*")) {
            // fetch()/XHR default Accept; scripts and styles usually carry their own type/extension.
            return AdBlocker.T_XHR;
        }
        if (xhrHeader != null && !xhrHeader.isEmpty()) return AdBlocker.T_XHR;
        if (STREAM_EXT_RE.matcher(p).find()) return AdBlocker.T_MEDIA;
        return AdBlocker.T_OTHER;
    }

    private static boolean endsWithAny(String s, String... suffixes) {
        for (String suffix : suffixes) if (s.endsWith(suffix)) return true;
        return false;
    }
}
