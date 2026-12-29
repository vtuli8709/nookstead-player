package com.vtuli8709.nookstead.mobile.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the active AdBlocker up to date:
 *  - bundled lightweight rules load instantly and work offline;
 *  - cached EasyList + EasyPrivacy are loaded from app storage when present;
 *  - missing or stale (> 7 days) lists are downloaded on a background thread.
 * If every download fails, blocking still works with the bundled/cached rules.
 */
public final class AdBlockManager {
    private static final String TAG = "NooksteadAds";
    private static final String CACHE_FILE = "adblock-cache.txt";
    private static final String PREFS = "nookstead_adblock";
    private static final String KEY_UPDATED_AT = "lists_updated_at";
    private static final long REFRESH_AFTER_MS = 7L * 24 * 60 * 60 * 1000;
    private static final String[] LIST_URLS = {
            "https://easylist.to/easylist/easylist.txt",
            "https://easylist.to/easylist/easyprivacy.txt"
    };
    private static final int MAX_LIST_BYTES = 8 * 1024 * 1024;

    public interface Listener { void onAdBlockState(String status, boolean updating); }

    private final Context appContext;
    private final File cacheFile;
    private final SharedPreferences prefs;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile AdBlocker blocker;
    private volatile boolean updating = false;
    private volatile String status = "Bundled ad rules";
    private volatile Listener listener;
    private boolean started = false;

    public AdBlockManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.cacheFile = new File(appContext.getFilesDir(), CACHE_FILE);
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        AdBlocker bundled = new AdBlocker();
        try (InputStream in = appContext.getAssets().open("adblock_default.txt")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            bundled.addList(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) { Log.w(TAG, "bundled rules missing: " + e.getMessage()); }
        this.blocker = bundled;
        this.status = "Bundled rules (" + bundled.networkRuleCount() + ")";
    }

    public AdBlocker getBlocker() { return blocker; }
    public String getStatus() { return status; }
    public boolean isUpdating() { return updating; }

    public void setListener(Listener l) {
        listener = l;
        if (l != null) l.onAdBlockState(status, updating);
    }

    private void publish(String newStatus, boolean isUpdating) {
        this.status = newStatus;
        this.updating = isUpdating;
        final Listener l = listener;
        if (l != null) main.post(() -> { try { l.onAdBlockState(status, updating); } catch (Exception ignored) {} });
    }

    /** Load cache (fast) and update from the network in the background when needed. */
    public synchronized void start() {
        if (started) return;
        started = true;
        executor.execute(() -> {
            boolean haveCache = false;
            if (cacheFile.exists() && cacheFile.length() > 1024) {
                try {
                    String text = readFile(cacheFile);
                    AdBlocker cached = new AdBlocker();
                    cached.addList(text);
                    if (cached.networkRuleCount() > 1000) {
                        blocker = cached; haveCache = true;
                        publish("EasyList + EasyPrivacy (" + cached.networkRuleCount() + " rules)", false);
                    }
                } catch (Exception e) { Log.w(TAG, "cache load failed: " + e.getMessage()); }
            }
            long last = prefs.getLong(KEY_UPDATED_AT, 0L);
            boolean stale = System.currentTimeMillis() - last > REFRESH_AFTER_MS;
            if (!haveCache || stale) downloadAndSwap(haveCache);
        });
    }

    /** Force a filter list refresh (menu action). */
    public void refresh() {
        if (updating) return;
        executor.execute(() -> downloadAndSwap(blocker.networkRuleCount() > 1000));
    }

    private void downloadAndSwap(boolean haveUsableRules) {
        publish("Updating ad lists…", true);
        StringBuilder combined = new StringBuilder();
        try {
            combined.append(readAsset("adblock_default.txt")).append('\n');
        } catch (Exception ignored) {}
        int downloaded = 0;
        String lastError = "";
        for (String url : LIST_URLS) {
            try {
                String text = download(url);
                if (text.length() > 10000) {
                    combined.append("\n! ").append(url).append('\n').append(text).append('\n');
                    downloaded++;
                }
            } catch (Exception e) {
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                Log.w(TAG, "download failed " + url + ": " + lastError);
            }
        }
        if (downloaded == 0) {
            publish(haveUsableRules ? blocker == null ? "Cached rules" : "Ad lists update failed (using existing rules)" : "Bundled rules (update failed)", false);
            return;
        }
        try {
            AdBlocker fresh = new AdBlocker();
            fresh.addList(combined.toString());
            if (fresh.networkRuleCount() < 100) throw new Exception("downloaded lists had too few rules");
            blocker = fresh;
            writeFile(cacheFile, combined.toString());
            prefs.edit().putLong(KEY_UPDATED_AT, System.currentTimeMillis()).apply();
            publish("EasyList + EasyPrivacy (" + fresh.networkRuleCount() + " rules)", false);
        } catch (Exception e) {
            Log.w(TAG, "compile failed: " + e.getMessage());
            publish("Ad lists update failed (using existing rules)", false);
        }
    }

    private String readAsset(String name) throws Exception {
        try (InputStream in = appContext.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String readFile(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void writeFile(File f, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(text.getBytes(StandardCharsets.UTF_8)); }
    }

    private static String download(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "NooksteadCapture/1.0 (Android)");
        try {
            int code = conn.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384]; int r; int total = 0;
                while ((r = in.read(buf)) > 0) {
                    total += r;
                    if (total > MAX_LIST_BYTES) throw new Exception("filter list too large");
                    out.write(buf, 0, r);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally { conn.disconnect(); }
    }
}
