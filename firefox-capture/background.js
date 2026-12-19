'use strict';

/* Watches the browser's network requests for media streams and hands them to
 * Nookstead Player on this phone through its localhost bridge
 * (http://127.0.0.1:47615, the same protocol the desktop app uses).
 *
 * Nothing leaves the phone: the bridge is loopback-only. */

const BRIDGE = 'http://127.0.0.1:47615';
const MEDIA_URL_RE = /\.(m3u8|mpd|mp4|m4v|webm|ogg|mp3|aac)(\?|#|$)/i;
const SEGMENT_URL_RE = /\.(ts|m4s|m4v|m4a|aac|key)(\?|#|$)/i;

const pending = new Map();   // url -> payload waiting to be sent
const sent = new Set();      // urls already accepted by the app
let flushTimer = null;
let flushing = false;

function classify(url) {
  const clean = url.split('?')[0].split('#')[0].toLowerCase();
  if (clean.endsWith('.m3u8')) return 'HLS';
  if (clean.endsWith('.mpd')) return 'DASH';
  if (clean.endsWith('.mp4') || clean.endsWith('.m4v') || clean.endsWith('.webm')) return 'VIDEO';
  return 'OTHER';
}

function originOf(url) {
  try { return new URL(url).origin; } catch (_) { return ''; }
}

function looksLikeStream(url, type) {
  if (!url || url.startsWith('data:') || url.startsWith('blob:')) return false;
  if (SEGMENT_URL_RE.test(url)) return false;
  if (type === 'media') return true;
  return MEDIA_URL_RE.test(url);
}

async function flush() {
  flushTimer = null;
  if (flushing || pending.size === 0) return;
  flushing = true;
  const batch = Array.from(pending.values());
  pending.clear();
  try {
    const response = await fetch(BRIDGE + '/streams', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ streams: batch })
    });
    if (response.ok) {
      for (const item of batch) sent.add(item.url);
    }
  } catch (_) {
    // App not running (or bridge off): keep nothing queued forever - the
    // same URLs will be captured again on the next request.
  } finally {
    flushing = false;
    if (pending.size > 0) schedule();
  }
}

function schedule() {
  if (flushTimer) return;
  flushTimer = setTimeout(flush, 1000);
}

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    if (details.tabId < 0) return;
    const url = details.url;
    if (sent.has(url) || pending.has(url)) return;
    if (!looksLikeStream(url, details.type)) return;
    const pageUrl = details.originUrl || details.documentUrl || '';
    pending.set(url, {
      url,
      type: classify(url),
      channelName: '',
      pageTitle: '',
      pageUrl,
      origin: originOf(url),
      referer: pageUrl
    });
    schedule();
  },
  { urls: ['<all_urls>'] }
);

// Drop remembered URLs once in a while so long sessions stay small.
setInterval(() => {
  if (sent.size > 2000) sent.clear();
}, 10 * 60 * 1000);
