package com.vtuli8709.nookstead.mobile.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Lightweight EasyList-compatible blocker for the in-app WebView.
 *
 * Supports the subset that matters for network filtering in a browser:
 * domain/prefix/suffix anchors, wildcards, separator (^), exceptions (@@),
 * resource-type options, third-party/first-party, $domain=, $important and
 * basic element-hiding selectors (##). Extended/procedural/scriptlet syntax
 * and unsupported options are skipped rather than guessed at.
 *
 * Pure Java (no Android imports) so it can be tested on a desktop JVM.
 */
public final class AdBlocker {
    public static final int T_SCRIPT = 1;
    public static final int T_IMAGE = 1 << 1;
    public static final int T_STYLESHEET = 1 << 2;
    public static final int T_XHR = 1 << 3;
    public static final int T_MEDIA = 1 << 4;
    public static final int T_SUBDOC = 1 << 5;
    public static final int T_DOC = 1 << 6;
    public static final int T_FONT = 1 << 7;
    public static final int T_OTHER = 1 << 8;
    public static final int T_WEBSOCKET = 1 << 9;
    public static final int T_PING = 1 << 10;
    public static final int T_POPUP = 1 << 11;
    public static final int T_ALL = (1 << 12) - 1;

    private static final int MAX_GENERIC_COSMETIC = 12000;
    private static final int MAX_CSS_CHARS = 350000;

    private static final class NetworkRule {
        final String pattern;
        final boolean exception;
        final boolean thirdPartyOnly;   // request must be third-party to page
        final boolean firstPartyOnly;   // request must be same-party as page
        final boolean important;
        final boolean matchCase;
        final int allowedTypes;
        final Set<String> includeDomains; // null = any page
        final Set<String> excludeDomains;
        volatile Pattern regex;

        NetworkRule(String pattern, boolean exception, boolean thirdPartyOnly, boolean firstPartyOnly,
                    boolean important, boolean matchCase, int allowedTypes,
                    Set<String> includeDomains, Set<String> excludeDomains) {
            this.pattern = pattern;
            this.exception = exception;
            this.thirdPartyOnly = thirdPartyOnly;
            this.firstPartyOnly = firstPartyOnly;
            this.important = important;
            this.matchCase = matchCase;
            this.allowedTypes = allowedTypes;
            this.includeDomains = includeDomains;
            this.excludeDomains = excludeDomains;
        }
    }

    private static final class CosmeticRule {
        final String selector;
        final Set<String> includeDomains; // null = generic
        final Set<String> excludeDomains;
        CosmeticRule(String selector, Set<String> includeDomains, Set<String> excludeDomains) {
            this.selector = selector;
            this.includeDomains = includeDomains;
            this.excludeDomains = excludeDomains;
        }
    }

    private final Map<String, List<NetworkRule>> domainRules = new HashMap<>();
    private final Map<String, List<NetworkRule>> gramRules = new HashMap<>();
    private final List<NetworkRule> fallbackRules = new ArrayList<>();
    private final Map<String, List<CosmeticRule>> cosmeticByDomain = new HashMap<>();
    private final List<CosmeticRule> genericCosmetic = new ArrayList<>();
    private final Map<String, String> cssCache = Collections.synchronizedMap(new HashMap<>());
    private int networkCount = 0;
    private int exceptionCount = 0;
    private int cosmeticCount = 0;
    private int skippedCount = 0;

    public int networkRuleCount() { return networkCount; }
    public int exceptionCount() { return exceptionCount; }
    public int cosmeticCount() { return cosmeticCount; }
    public int skippedCount() { return skippedCount; }

    public void addList(String text) {
        if (text == null || text.isEmpty()) return;
        if (text.charAt(0) == '\uFEFF') text = text.substring(1);
        int start = 0;
        int n = text.length();
        while (start < n) {
            int end = text.indexOf('\n', start);
            if (end < 0) end = n;
            int lineEnd = end > start && text.charAt(end - 1) == '\r' ? end - 1 : end;
            if (lineEnd > start) parseLine(text.substring(start, lineEnd));
            start = end + 1;
        }
    }

    public static AdBlocker fromLists(String... lists) {
        AdBlocker b = new AdBlocker();
        if (lists != null) for (String l : lists) b.addList(l);
        return b;
    }

    private void parseLine(String rawLine) {
        String line = rawLine.trim();
        if (line.isEmpty()) return;
        char first = line.charAt(0);
        if (first == '!' || first == '[' || line.startsWith("%include%")) return;

        // ---- cosmetic / element hiding rules (also start with '#') ----
        int cosmeticSep = cosmeticSeparator(line);
        if (cosmeticSep >= 0) { parseCosmetic(line, cosmeticSep); return; }
        if (first == '#') return;

        // ---- regex-style URL rules: supported only trivially via regex ----
        boolean exception = false;
        if (line.startsWith("@@")) { exception = true; line = line.substring(2); }
        if (line.startsWith("/") && line.length() > 2 && line.endsWith("/")) { skippedCount++; return; }
        if (line.startsWith("|") || line.startsWith("/")) { /* keep */ } else if (line.startsWith(".")) { /* keep */ }

        String options = "";
        int dollar = findOptionsStart(line);
        if (dollar >= 0) { options = line.substring(dollar + 1); line = line.substring(0, dollar); }
        if (line.isEmpty()) { skippedCount++; return; }

        boolean thirdPartyOnly = false;
        boolean firstPartyOnly = false;
        boolean important = false;
        boolean matchCase = false;
        int allowedTypes = T_ALL;
        Set<String> includeDomains = null;
        Set<String> excludeDomains = null;
        boolean sawPositiveType = false;

        if (!options.isEmpty()) {
            for (String optRaw : options.split(",")) {
                String opt = optRaw.trim();
                if (opt.isEmpty()) continue;
                String lo = opt.toLowerCase(Locale.ROOT);
                boolean neg = lo.startsWith("~");
                String name = neg ? lo.substring(1) : lo;
                if (name.equals("third-party") || name.equals("3p")) {
                    if (neg) firstPartyOnly = true; else thirdPartyOnly = true;
                    continue;
                }
                if (name.equals("first-party") || name.equals("1p")) {
                    if (neg) thirdPartyOnly = true; else firstPartyOnly = true;
                    continue;
                }
                if (name.equals("important") && !neg) { important = true; continue; }
                if (name.equals("match-case") && !neg) { matchCase = true; continue; }
                if (name.equals("all") && !neg) { continue; }
                if (name.equals("domain") || name.startsWith("domain=")) {
                    int eq = opt.indexOf('=');
                    if (neg || eq < 0) { skippedCount++; return; }
                    String val = opt.substring(eq + 1);
                    Set<String> inc = new HashSet<>();
                    Set<String> exc = new HashSet<>();
                    for (String dRaw : val.split("\\|")) {
                        String d = dRaw.trim().toLowerCase(Locale.ROOT);
                        if (d.isEmpty()) continue;
                        if (d.startsWith("~")) { d = d.substring(1); if (!d.isEmpty()) exc.add(d); }
                        else inc.add(d);
                    }
                    if (!inc.isEmpty()) includeDomains = inc;
                    if (!exc.isEmpty()) excludeDomains = exc;
                    continue;
                }
                int type = typeOption(name);
                if (type != 0) {
                    if (neg) {
                        allowedTypes &= ~type;
                    } else {
                        if (!sawPositiveType) { allowedTypes = 0; sawPositiveType = true; }
                        allowedTypes |= type;
                    }
                    continue;
                }
                // Unknown option (csp=, redirect=, removeparam=, badfilter, elemhide,
                // generichide, denyallow=, to=, method=, ...) -> do not guess.
                skippedCount++;
                return;
            }
        }
        if (allowedTypes == 0) { skippedCount++; return; }

        NetworkRule rule = new NetworkRule(line, exception, thirdPartyOnly, firstPartyOnly, important, matchCase,
                allowedTypes, includeDomains, excludeDomains);

        if (exception) exceptionCount++; else networkCount++;

        // Domain-anchored rules with a literal hostname go into a hostname index.
        if (line.startsWith("||")) {
            String rest = line.substring(2);
            int cut = rest.length();
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (c == '/' || c == '^' || c == '*' || c == '?' || c == '|') { cut = i; break; }
            }
            String host = rest.substring(0, cut).toLowerCase(Locale.ROOT);
            if (host.indexOf('.') > 0 && isHostLiteral(host)) {
                List<NetworkRule> list = domainRules.get(host);
                if (list == null) { list = new ArrayList<>(); domainRules.put(host, list); }
                list.add(rule);
                return;
            }
        }
        String key = indexKey(line);
        if (key != null) {
            List<NetworkRule> list = gramRules.get(key);
            if (list == null) { list = new ArrayList<>(); gramRules.put(key, list); }
            list.add(rule);
        } else {
            fallbackRules.add(rule);
        }
    }

    private static boolean isHostLiteral(String h) {
        if (h.isEmpty()) return false;
        boolean lastDot = false;
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c == '.') { if (i == 0 || i == h.length() - 1 || lastDot) return false; lastDot = true; continue; }
            lastDot = false;
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) return false;
        }
        return true;
    }

    private static int cosmeticSeparator(String line) {
        int best = -1;
        String[] seps = {"#@#", "##", "#?#", "#$#", "#%#", "#@?#", "#@$#", "#@%#"};
        for (String s : seps) {
            int i = line.indexOf(s);
            if (i >= 0 && (best < 0 || i < best)) best = i + s.length();
        }
        // Return the index just after the separator; caller needs the separator kind too.
        return best;
    }

    private void parseCosmetic(String line, int sepEnd) {
        // Recover separator string from the slice to know whether it is an exception/extended rule.
        int sepStart = -1;
        String sep = "";
        String[] seps = {"#@?#", "#@$#", "#@%#", "#@#", "#?#", "#$#", "#%#", "##"};
        for (String s : seps) {
            int i = line.indexOf(s);
            if (i >= 0 && (sepStart < 0 || i < sepStart)) { sepStart = i; sep = s; }
        }
        if (sepStart < 0) { skippedCount++; return; }
        // Only plain element hiding (##) is supported. Exceptions and extended syntax are skipped.
        if (!sep.equals("##")) { skippedCount++; return; }
        String domainsPart = line.substring(0, sepStart).trim();
        String selector = line.substring(sepStart + 2).trim();
        if (selector.isEmpty() || selector.length() > 500) { skippedCount++; return; }
        if (selector.startsWith("+js(") || selector.contains(":has(") || selector.contains(":xpath(")
                || selector.contains(":upward(") || selector.contains(":remove(") || selector.contains(":style(")
                || selector.contains(":has-text(") || selector.contains(":matches-css") || selector.startsWith("^")) {
            skippedCount++; return;
        }
        Set<String> inc = null; Set<String> exc = null;
        if (!domainsPart.isEmpty()) {
            inc = new HashSet<>(); exc = new HashSet<>();
            for (String dRaw : domainsPart.split(",")) {
                String d = dRaw.trim().toLowerCase(Locale.ROOT);
                if (d.isEmpty()) continue;
                if (d.startsWith("~")) { d = d.substring(1); if (!d.isEmpty()) exc.add(d); }
                else inc.add(d);
            }
            if (inc.isEmpty()) inc = null;
            if (exc.isEmpty()) exc = null;
        }
        CosmeticRule rule = new CosmeticRule(selector, inc, exc);
        cosmeticCount++;
        if (inc == null) {
            if (genericCosmetic.size() < MAX_GENERIC_COSMETIC) genericCosmetic.add(rule);
            else skippedCount++;
        } else {
            for (String d : inc) {
                List<CosmeticRule> list = cosmeticByDomain.get(d);
                if (list == null) { list = new ArrayList<>(); cosmeticByDomain.put(d, list); }
                list.add(rule);
            }
        }
    }

    private static int findOptionsStart(String line) {
        // Options follow the last '$' outside a regex literal. Patterns in EasyList do not
        // normally contain '$'; treat an unescaped '$' as the options separator.
        int i = line.lastIndexOf('$');
        if (i <= 0) return -1;
        if (i > 0 && line.charAt(i - 1) == '\\') return -1;
        return i;
    }

    private static int typeOption(String name) {
        switch (name) {
            case "script": return T_SCRIPT;
            case "image": return T_IMAGE;
            case "stylesheet": case "css": return T_STYLESHEET;
            case "xmlhttprequest": case "xhr": return T_XHR;
            case "media": return T_MEDIA;
            case "subdocument": case "frame": return T_SUBDOC;
            case "document": case "doc": return T_DOC;
            case "font": return T_FONT;
            case "object": case "other": return T_OTHER;
            case "popup": return T_POPUP;
            case "websocket": return T_WEBSOCKET;
            case "ping": case "beacon": return T_PING;
            default: return 0;
        }
    }

    private static String indexKey(String pattern) {
        // Pick the first 4 alphanumeric characters of the longest literal run.
        String best = null;
        int runStart = -1;
        for (int i = 0; i <= pattern.length(); i++) {
            boolean alnum = i < pattern.length() && isAlnum(pattern.charAt(i));
            if (alnum) { if (runStart < 0) runStart = i; }
            else if (runStart >= 0) {
                if (i - runStart >= 4) {
                    if (best == null || (i - runStart) > best.length()) {
                        String lowerRun = pattern.substring(runStart, i).toLowerCase(Locale.ROOT);
                        best = lowerRun;
                    }
                }
                runStart = -1;
            }
        }
        if (best == null) return null;
        return best.substring(0, 4);
    }

    private static boolean isAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /* ----------------------------- matching ------------------------------ */

    /** @param resourceType one of T_* constants. */
    public boolean shouldBlock(String url, String pageUrl, int resourceType) {
        return shouldBlock(url, pageUrl, resourceType, false);
    }

    public synchronized boolean shouldBlock(String url, String pageUrl, int resourceType, boolean debugBlockAllAds) {
        if (url == null || url.isEmpty()) return false;
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) return false;
        String reqHost = hostOf(lowerUrl);
        String pageHost = pageUrl == null ? "" : hostOf(pageUrl.toLowerCase(Locale.ROOT));

        List<NetworkRule> candidates = new ArrayList<>(8);
        if (!reqHost.isEmpty()) {
            String h = reqHost;
            while (h != null && !h.isEmpty()) {
                List<NetworkRule> list = domainRules.get(h);
                if (list != null) candidates.addAll(list);
                int dot = h.indexOf('.');
                h = dot >= 0 ? h.substring(dot + 1) : null;
            }
        }
        // 4-gram lookup over the URL's alphanumeric runs.
        Set<String> seenGrams = null;
        for (int i = 0; i + 4 <= lowerUrl.length(); i++) {
            if (!isAlnum(lowerUrl.charAt(i)) || !isAlnum(lowerUrl.charAt(i + 1))
                    || !isAlnum(lowerUrl.charAt(i + 2)) || !isAlnum(lowerUrl.charAt(i + 3))) continue;
            String gram = lowerUrl.substring(i, i + 4);
            if (seenGrams == null) seenGrams = new HashSet<>();
            if (!seenGrams.add(gram)) continue;
            List<NetworkRule> list = gramRules.get(gram);
            if (list != null) candidates.addAll(list);
        }
        if (!fallbackRules.isEmpty()) candidates.addAll(fallbackRules);

        boolean exceptionMatched = false;
        boolean importantMatched = false;
        boolean normalMatched = false;
        for (NetworkRule rule : candidates) {
            if (rule.regex == null) rule.regex = compile(rule.pattern, rule.matchCase);
            if (!rule.regex.matcher(url).find()) continue;
            if ((rule.allowedTypes & resourceType) == 0) continue;
            if (!domainsAllow(rule, pageHost)) continue;
            if (rule.thirdPartyOnly && !isThirdParty(reqHost, pageHost)) continue;
            if (rule.firstPartyOnly && isThirdParty(reqHost, pageHost)) continue;
            if (rule.exception) { exceptionMatched = true; continue; }
            if (rule.important) importantMatched = true;
            else normalMatched = true;
        }
        if (importantMatched) return true;
        if (exceptionMatched) return false;
        return normalMatched;
    }

    private static String hostOf(String lowerUrl) {
        int scheme = lowerUrl.indexOf("://");
        if (scheme < 0) return "";
        int start = scheme + 3;
        int end = lowerUrl.length();
        for (int i = start; i < lowerUrl.length(); i++) {
            char c = lowerUrl.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        String authority = lowerUrl.substring(start, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.startsWith("[")) { // IPv6 literal
            int close = authority.indexOf(']');
            return close > 0 ? authority.substring(0, close + 1) : authority;
        }
        int colon = authority.indexOf(':');
        if (colon >= 0) authority = authority.substring(0, colon);
        return authority;
    }

    private static boolean isThirdParty(String reqHost, String pageHost) {
        if (reqHost.isEmpty() || pageHost.isEmpty()) return false;
        if (reqHost.equals(pageHost)) return false;
        return !(reqHost.endsWith("." + pageHost) || pageHost.endsWith("." + reqHost));
    }

    private static boolean domainsAllow(NetworkRule rule, String pageHost) {
        if (rule.includeDomains != null && !matchesAnyDomain(pageHost, rule.includeDomains)) return false;
        if (rule.excludeDomains != null && matchesAnyDomain(pageHost, rule.excludeDomains)) return false;
        return true;
    }

    private static boolean matchesAnyDomain(String host, Set<String> domains) {
        if (host == null || host.isEmpty()) return false;
        for (String d : domains) if (hostMatches(host, d)) return true;
        return false;
    }

    private static boolean hostMatches(String host, String domain) {
        if (host.equals(domain)) return true;
        return host.endsWith("." + domain);
    }

    private static Pattern compile(String pattern, boolean matchCase) {
        String p = pattern;
        boolean domainAnchor = p.startsWith("||");
        boolean startAnchor = !domainAnchor && p.startsWith("|");
        boolean endAnchor = p.endsWith("|") && !p.endsWith("||");
        if (domainAnchor) p = p.substring(2);
        else if (startAnchor) p = p.substring(1);
        if (endAnchor) p = p.substring(0, p.length() - 1);

        StringBuilder sb = new StringBuilder(p.length() * 2 + 40);
        if (domainAnchor) sb.append("^[a-z][a-z0-9+.-]*://(?:[^/?#]*\\.)?");
        else if (startAnchor) sb.append('^');
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '*') sb.append(".*");
            else if (c == '^') sb.append("(?:[^a-z0-9_\\-.%]|$)");
            else {
                if ("\\\\.+?()[]{}|$".indexOf(c) >= 0) sb.append('\\');
                sb.append(c);
            }
        }
        if (endAnchor) sb.append('$');
        int flags = matchCase ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        try { return Pattern.compile(sb.toString(), flags); }
        catch (Exception e) { return Pattern.compile("(?!)"); } // never matches on bad regex
    }

    /* --------------------------- cosmetic CSS ---------------------------- */

    public String cosmeticCssFor(String pageUrl) {
        String pageHost = pageUrl == null ? "" : hostOf(pageUrl.toLowerCase(Locale.ROOT));
        String cached = cssCache.get(pageHost);
        if (cached != null) return cached;
        StringBuilder css = new StringBuilder(4096);
        Set<String> added = new HashSet<>();
        // Domain-specific rules first (from most specific to least specific).
        if (!pageHost.isEmpty()) {
            String h = pageHost;
            while (h != null && !h.isEmpty()) {
                List<CosmeticRule> list = cosmeticByDomain.get(h);
                if (list != null) {
                    for (CosmeticRule r : list) {
                        if (r.excludeDomains != null && matchesAnyDomain(pageHost, r.excludeDomains)) continue;
                        appendSelector(css, added, r.selector);
                        if (css.length() > MAX_CSS_CHARS) break;
                    }
                }
                int dot = h.indexOf('.');
                h = dot >= 0 ? h.substring(dot + 1) : null;
            }
        }
        for (CosmeticRule r : genericCosmetic) {
            if (r.excludeDomains != null && matchesAnyDomain(pageHost, r.excludeDomains)) continue;
            appendSelector(css, added, r.selector);
            if (css.length() > MAX_CSS_CHARS) break;
        }
        String out = css.toString();
        if (cssCache.size() > 24) cssCache.clear();
        cssCache.put(pageHost, out);
        return out;
    }

    private static void appendSelector(StringBuilder css, Set<String> added, String selector) {
        String sel = selector.trim();
        if (sel.isEmpty() || !added.add(sel)) return;
        // Drop pseudo-element rules for video controls etc. that would hide content unexpectedly.
        if (sel.contains("{") || sel.contains("}")) return;
        css.append(sel).append("{display:none !important}\n");
    }
}
