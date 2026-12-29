(function () {
  if (window.__nooksteadHooked) return;
  try { if (!window.Nookstead || !window.Nookstead.onStream) return; } catch (e) { return; }
  window.__nooksteadHooked = true;
  var B = window.Nookstead;
  var re = /\.(m3u8?|mpd|mp4|m4v|mov|mkv|webm)([?#]|$)/i;

  function abs(u) {
    try { return new URL(u, location.href).href; } catch (e) { return String(u || ''); }
  }
  var reported = {};
  var reportedCount = 0;
  function report(url, ct, source) {
    try {
      if (!url) return;
      var u = abs(url);
      if (!/^https?:/i.test(u)) return;
      var c = ct == null ? '' : String(ct);
      // Media players re-request the same manifest/fragment URL constantly;
      // report each URL+content-type once per page so the JS bridge is not
      // hammered with duplicates (CaptureSession still dedupes as a safety net).
      var sig = u + '\u0000' + c;
      if (reported[sig]) return;
      if (++reportedCount > 600) { reported = {}; reportedCount = 1; }
      reported[sig] = 1;
      B.onStream(u, c, source || '');
    } catch (e) {}
  }

  /* Popups: report (so stream popups are still captured) and refuse to open. */
  try {
    window.open = function (u) {
      try { B.onPopup(u ? abs(u) : ''); } catch (e) {}
      return null;
    };
  } catch (e) {}

  /* fetch(): read the response Content-Type to catch extensionless manifests. */
  try {
    var f = window.fetch;
    if (typeof f === 'function') {
      window.fetch = function (input, init) {
        var url = '';
        try { url = typeof input === 'string' ? input : (input && input.url) || ''; } catch (e) {}
        var p = f.apply(this, arguments);
        try {
          if (p && typeof p.then === 'function') {
            p.then(function (res) {
              try {
                var h = res && res.headers;
                var ct = h && h.get ? (h.get('content-type') || '') : '';
                report((res && res.url) || url, ct, 'fetch');
              } catch (e) {}
            }, function () {});
          }
        } catch (e) {}
        return p;
      };
    }
  } catch (e) {}

  /* XMLHttpRequest: same, for hls.js/dash.js style players. */
  try {
    var X = window.XMLHttpRequest && window.XMLHttpRequest.prototype;
    if (X && X.open && X.send) {
      var xo = X.open, xs = X.send;
      X.open = function (m, u) {
        try { this.__nkUrl = abs(u); } catch (e) {}
        return xo.apply(this, arguments);
      };
      X.send = function () {
        var xhr = this;
        try {
          xhr.addEventListener('load', function () {
            try { report(xhr.responseURL || xhr.__nkUrl, xhr.getResponseHeader('content-type') || '', 'xhr'); } catch (e) {}
          });
        } catch (e) {}
        return xs.apply(this, arguments);
      };
    }
  } catch (e) {}

  /* Media elements: native HLS or progressive video players. */
  function checkMedia(el) {
    try {
      var src = el.currentSrc || el.src || '';
      if (src) report(src, '', 'video');
      var kids = el.querySelectorAll ? el.querySelectorAll('source') : [];
      for (var i = 0; i < kids.length; i++) {
        if (kids[i].src) report(kids[i].src, kids[i].type || '', 'source');
      }
    } catch (e) {}
  }
  try {
    var P = window.HTMLMediaElement && window.HTMLMediaElement.prototype;
    if (P && P.play) {
      var play = P.play;
      P.play = function () {
        try { checkMedia(this); } catch (e) {}
        return play.apply(this, arguments);
      };
    }
  } catch (e) {}

  /* Newly inserted video/source elements. */
  try {
    var mo = new MutationObserver(function (muts) {
      for (var i = 0; i < muts.length; i++) {
        var added = muts[i].addedNodes;
        for (var j = 0; j < added.length; j++) {
          var n = added[j];
          if (!n || n.nodeType !== 1) continue;
          if (n.tagName === 'VIDEO' || n.tagName === 'AUDIO') checkMedia(n);
          if (n.querySelectorAll) {
            var vids = n.querySelectorAll('video,audio');
            for (var k = 0; k < vids.length; k++) checkMedia(vids[k]);
          }
        }
      }
    });
    mo.observe(document.documentElement || document, { childList: true, subtree: true });
  } catch (e) {}

  /* Resource Timing entries catch manifests loaded before this hook was injected. */
  function scanPerf() {
    try {
      var es = performance.getEntriesByType ? performance.getEntriesByType('resource') : [];
      for (var i = 0; i < es.length; i++) {
        var n = String(es[i].name || '');
        if (re.test(n)) report(n, '', 'perf');
      }
    } catch (e) {}
    // Also look into same-origin iframes (players are often embedded).
    try {
      var ifs = document.querySelectorAll ? document.querySelectorAll('iframe') : [];
      for (var j = 0; j < ifs.length; j++) {
        try {
          var w = ifs[j].contentWindow;
          if (!w || w === window || w.__nooksteadHooked) continue;
          w.__nooksteadHooked = true;
          var d = w.document;
          if (!d) continue;
          var vids = d.querySelectorAll ? d.querySelectorAll('video,audio,source') : [];
          for (var k = 0; k < vids.length; k++) {
            var src = vids[k].currentSrc || vids[k].src || '';
            if (src) report(src, '', 'iframe-video');
          }
          // Hook fetch/XHR inside the iframe too.
          try {
            var ff = w.fetch;
            if (typeof ff === 'function') {
              w.fetch = function (input, init) {
                var u = '';
                try { u = typeof input === 'string' ? input : (input && input.url) || ''; } catch (e) {}
                var p = ff.apply(this, arguments);
                try { if (p && typeof p.then === 'function') p.then(function (res) { try { report((res && res.url) || u, (res && res.headers && res.headers.get ? (res.headers.get('content-type') || '') : ''), 'iframe-fetch'); } catch (e) {} }, function () {}); } catch (e) {}
                return p;
              };
            }
          } catch (e) {}
          try {
            var XP = w.XMLHttpRequest && w.XMLHttpRequest.prototype;
            if (XP && XP.open && XP.send) {
              var xo = XP.open, xs = XP.send;
              XP.open = function (m, u) { try { this.__nkUrl = abs(u); } catch (e) {} return xo.apply(this, arguments); };
              XP.send = function () { var xhr = this; try { xhr.addEventListener('load', function () { try { report(xhr.responseURL || xhr.__nkUrl, xhr.getResponseHeader('content-type') || '', 'iframe-xhr'); } catch (e) {} }); } catch (e) {} return xs.apply(this, arguments); };
            }
          } catch (e) {}
        } catch (e) {}
      }
    } catch (e) {}
  }
  window.__nooksteadScan = scanPerf;
  // One delayed re-scan catches manifests loaded right after page finish.
  // No continuous polling: the old 2s interval burned CPU/battery on every
  // page and re-reported the same resources through the bridge forever.
  try { setTimeout(scanPerf, 1500); } catch (e) {}
})();
