package com.vtuli8709.nookstead.mobile.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Streams found on the current browser page. Segment (.ts/.m4s) and non-media URLs are
 * filtered out; duplicate signed manifests collapse to one canonical candidate.
 */
public final class CaptureSession {
    public static final class Candidate {
        public final String key;
        public final String url;
        public String type;
        public String contentType;
        public String source;
        public String pageUrl;
        public String pageTitle;
        public long firstSeen;
        public long lastSeen;
        public boolean saved;

        Candidate(String key, String url, String type, String contentType, String source, String pageUrl, String pageTitle, long now) {
            this.key = key; this.url = url; this.type = type; this.contentType = contentType;
            this.source = source; this.pageUrl = pageUrl; this.pageTitle = pageTitle;
            this.firstSeen = now; this.lastSeen = now;
        }

        /** Auto-play only makes sense for manifests, or for media files the page itself requested. */
        public boolean autoPlayEligible() {
            if (StreamDetector.HLS.equals(type) || StreamDetector.DASH.equals(type)) return true;
            if (!StreamDetector.VIDEO.equals(type)) return false;
            return "network".equals(source) || "fetch".equals(source) || "xhr".equals(source)
                    || "download".equals(source) || "navigation".equals(source);
        }
    }

    public static final class AddResult {
        public final boolean isNew;
        public final boolean changed;
        public final Candidate candidate;
        AddResult(boolean isNew, boolean changed, Candidate candidate) { this.isNew = isNew; this.changed = changed; this.candidate = candidate; }
    }

    private static final AddResult NONE = new AddResult(false, false, null);
    private final Map<String, Candidate> byKey = new LinkedHashMap<>();
    private String pageUrl = "";
    private String pageTitle = "";

    public void setPage(String pageUrl, String pageTitle) {
        this.pageUrl = pageUrl == null ? "" : pageUrl;
        this.pageTitle = pageTitle == null ? "" : pageTitle;
        for (Candidate c : byKey.values()) {
            if (!this.pageTitle.isEmpty()) c.pageTitle = this.pageTitle;
        }
    }

    public void updatePageTitle(String title) {
        if (title == null || title.trim().isEmpty()) return;
        this.pageTitle = title.trim();
        for (Candidate c : byKey.values()) {
            if (c.pageUrl.equals(pageUrl) || c.pageTitle.isEmpty()) c.pageTitle = this.pageTitle;
        }
    }

    public void clear() {
        byKey.clear();
    }

    public int size() { return byKey.size(); }
    public boolean isEmpty() { return byKey.isEmpty(); }

    public Candidate get(String key) { return byKey.get(key); }

    /**
     * Add a stream URL discovered by the network sniffer, JS hook, DOM scan or popup.
     * Non-http URLs, segments and unknown types are ignored.
     */
    public AddResult add(String rawUrl, String contentType, String source) {
        if (!StreamDetector.isHttp(rawUrl)) return NONE;
        String url = rawUrl.trim();
        String ct = contentType == null ? "" : contentType.trim();
        String type = StreamDetector.classify(url, ct);
        if (!StreamDetector.isPlayable(type)) return NONE;
        String key = StreamDetector.canonicalKey(url, type);
        long now = System.currentTimeMillis();
        Candidate prev = byKey.get(key);
        if (prev == null) {
            Candidate c = new Candidate(key, url, type, ct, source == null ? "" : source, pageUrl, pageTitle, now);
            byKey.put(key, c);
            return new AddResult(true, true, c);
        }
        boolean changed = false;
        // Prefer the most specific content type and keep newer URL variants (e.g. refreshed tokens).
        if (!ct.isEmpty() && !ct.equalsIgnoreCase(prev.contentType)) { prev.contentType = ct; changed = true; }
        if (!url.equals(prev.url)) {
            // Same canonical manifest but a newer signed URL: replace so playback uses fresh tokens.
            Candidate replacement = new Candidate(key, url, type, ct.isEmpty() ? prev.contentType : ct,
                    source == null || source.isEmpty() ? prev.source : source,
                    pageUrl, pageTitle.isEmpty() ? prev.pageTitle : pageTitle, prev.firstSeen);
            replacement.lastSeen = now;
            replacement.saved = prev.saved;
            byKey.put(key, replacement);
            return new AddResult(false, true, replacement);
        }
        prev.lastSeen = now;
        if (source != null && "navigation".equals(source) && !"navigation".equals(prev.source)) { prev.source = source; changed = true; }
        if (!pageTitle.isEmpty() && !pageTitle.equals(prev.pageTitle)) { prev.pageTitle = pageTitle; changed = true; }
        return new AddResult(false, changed, prev);
    }

    /** Newest/highest-quality first: HLS > DASH > VIDEO, then most recently seen. */
    public List<Candidate> ranked() {
        List<Candidate> list = new ArrayList<>(byKey.values());
        Collections.sort(list, (a, b) -> {
            int r = Integer.compare(StreamDetector.typeRank(b.type), StreamDetector.typeRank(a.type));
            if (r != 0) return r;
            int t = Long.compare(b.lastSeen, a.lastSeen);
            if (t != 0) return t;
            return a.url.compareTo(b.url);
        });
        return list;
    }
}
