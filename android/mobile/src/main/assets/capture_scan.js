(function () {
  try {
    if (window.__nooksteadScan) window.__nooksteadScan();
    var B = window.Nookstead;
    if (!B || !B.onStream) return;
    var re = /\.(m3u8?|mpd|mp4|m4v|mov|mkv|webm)([?#]|$)/i;
    var seen = {};
    function abs(u) {
      try { return new URL(u, document.baseURI).href; } catch (e) { return String(u || ''); }
    }
    function report(u, ct, src) {
      try {
        u = abs(u);
        if (!/^https?:/i.test(u) || seen[u]) return;
        seen[u] = 1;
        B.onStream(u, ct || '', src);
      } catch (e) {}
    }
    var els = document.querySelectorAll('video, audio, source, a[href]');
    var limit = Math.min(els.length, 3000);
    for (var i = 0; i < limit; i++) {
      var el = els[i];
      var tag = el.tagName;
      var u = tag === 'A' ? el.href : (el.currentSrc || el.src || el.getAttribute('src') || '');
      if (!u) continue;
      if (tag === 'A') {
        if (re.test(u)) report(u, '', 'dom');
      } else if (re.test(u) || tag === 'SOURCE') {
        report(u, el.type || '', tag === 'SOURCE' ? 'source' : 'dom');
      }
    }
  } catch (e) {}
})();
