'use strict';

/* LAN sync server (Phase A).
 *
 * A deliberately small HTTP server that only exists while a sync session is
 * open. It is not a general-purpose API: every request must come from a
 * private network address, carry a Host header that is an IP literal (blocks
 * DNS rebinding), and must not carry an Origin header (blocks a web page in a
 * browser from talking to it). Pairing needs a 6-digit code inside a short
 * window; afterwards a per-device bearer token is required.
 *
 * Nothing leaves the machine: the payload is the user's own channel library.
 */

const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');
const schema = require('./schema');

const DEFAULT_PORT = 47616;
const PAIR_WINDOW_MS = 120 * 1000;
const MAX_PAIR_ATTEMPTS = 5;
const IDLE_TIMEOUT_MS = 10 * 60 * 1000;
const MAX_BODY = 8 * 1024 * 1024;
const LAST_SEEN_PERSIST_MS = 30 * 1000;

function hashToken(token) {
  return crypto.createHash('sha256').update(String(token)).digest('hex');
}

function safeEqualHex(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false;
  return crypto.timingSafeEqual(Buffer.from(a, 'hex'), Buffer.from(b, 'hex'));
}

function sameCode(input, expected) {
  const a = Buffer.from(String(input).padEnd(6, ' ').slice(0, 6));
  const b = Buffer.from(String(expected).padEnd(6, ' ').slice(0, 6));
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

function cleanName(value, fallback = 'Device') {
  const s = String(value == null ? '' : value).replace(/[\u0000-\u001f\u007f]/g, '').trim().slice(0, 60);
  return s || fallback;
}

/* IPv4 CIDR check without pulling in a dependency. */
function isPrivateIp(raw) {
  let ip = String(raw || '').replace(/^::ffff:/i, '');
  if (ip === '::1') return true;
  const v4 = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(ip);
  if (v4) {
    const [a, b] = [Number(v4[1]), Number(v4[2])];
    if (a === 127 || a === 10) return true;
    if (a === 192 && b === 168) return true;
    if (a === 172 && b >= 16 && b <= 31) return true;
    if (a === 169 && b === 254) return true;
    return false;
  }
  // IPv6 unique-local / link-local
  return /^f[cd][0-9a-f]{2}:/i.test(ip) || /^fe80:/i.test(ip);
}

/* A Host header must be an IP literal or localhost. A domain here means a
 * browser is being used as a proxy for DNS rebinding. */
function isPlainHost(hostHeader) {
  const host = String(hostHeader || '').toLowerCase();
  return /^(localhost|\d{1,3}(\.\d{1,3}){3}|\[[0-9a-f:]+\])(:\d+)?$/.test(host);
}

function lanAddresses() {
  const out = [];
  const nets = os.networkInterfaces();
  for (const name of Object.keys(nets)) {
    for (const net of nets[name] || []) {
      if (net && net.family === 'IPv4' && !net.internal && isPrivateIp(net.address)) out.push(net.address);
    }
  }
  return [...new Set(out)];
}

function send(res, status, body, extra = {}) {
  const payload = JSON.stringify(body);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(payload),
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    ...extra
  });
  res.end(payload);
}

function readJson(req) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY) {
        reject(Object.assign(new Error('payload too large'), { status: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      const type = String(req.headers['content-type'] || '').toLowerCase();
      if (!type.startsWith('application/json')) {
        reject(Object.assign(new Error('expected application/json'), { status: 415 }));
        return;
      }
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}'));
      } catch (_) {
        reject(Object.assign(new Error('invalid json'), { status: 400 }));
      }
    });
    req.on('error', reject);
  });
}

/**
 * @param {object} options
 * @param {() => object} options.getLibrary        current library (schema shape)
 * @param {(lib: object) => void} options.saveLibrary persist a merged library
 * @param {string} options.devicesFile             paired-devices.json path
 * @param {string} [options.appVersion]
 * @param {(status: object) => void} [options.onStatus]
 * @param {number} [options.port]                  0 = ephemeral (tests)
 * @param {number} [options.idleMs]
 */
function createSyncServer(options = {}) {
  const {
    getLibrary,
    saveLibrary,
    devicesFile,
    appVersion = '',
    onStatus = () => {},
    port = DEFAULT_PORT,
    idleMs = IDLE_TIMEOUT_MS,
    stayOpen = false,
    updatesDir = ''
  } = options;

  let server = null;
  let listeningPort = 0;
  let code = '';
  let expiresAt = 0;
  let attempts = 0;
  let pairTimer = null;
  let idleTimer = null;
  let lastRequestAt = 0;
  let lastSeenPersistAt = 0;
  let devices = loadDevices();

  function loadDevices() {
    try {
      const raw = JSON.parse(fs.readFileSync(devicesFile, 'utf8'));
      const list = Array.isArray(raw) ? raw.filter((d) => d && d.id && d.tokenHash) : [];
      // Older builds kept every token from repeated pairings of the same
      // device; keep only the most recently seen entry per name+platform.
      const byKey = new Map();
      for (const device of list) {
        const key = `${device.name || ''}|${device.platform || ''}`;
        const prev = byKey.get(key);
        const seen = (d) => Date.parse(d.lastSeenAt || d.pairedAt || '') || 0;
        if (!prev || seen(device) >= seen(prev)) byKey.set(key, device);
      }
      return Array.from(byKey.values());
    } catch (_) { return []; }
  }

  function persistDevices() {
    try {
      fs.mkdirSync(path.dirname(devicesFile), { recursive: true });
      fs.writeFileSync(devicesFile, JSON.stringify(devices, null, 2));
    } catch (e) { /* a failed write must not kill the server */ }
  }

  function publicStatus() {
    return {
      running: !!server,
      port: listeningPort,
      addresses: lanAddresses(),
      pairing: !!code && Date.now() < expiresAt,
      code: code && Date.now() < expiresAt ? code : '',
      expiresAt: code && Date.now() < expiresAt ? expiresAt : 0,
      devices: devices.map((d) => ({
        id: d.id,
        name: d.name,
        platform: d.platform || '',
        pairedAt: d.pairedAt || '',
        lastSeenAt: d.lastSeenAt || ''
      }))
    };
  }

  function notify() {
    try { onStatus(publicStatus()); } catch (_) {}
  }

  function clearPairing() {
    code = '';
    expiresAt = 0;
    attempts = 0;
    if (pairTimer) { clearTimeout(pairTimer); pairTimer = null; }
  }

  function openPairing() {
    clearPairing();
    code = String(crypto.randomInt(0, 1000000)).padStart(6, '0');
    expiresAt = Date.now() + PAIR_WINDOW_MS;
    attempts = 0;
    pairTimer = setTimeout(() => { clearPairing(); notify(); }, PAIR_WINDOW_MS);
    if (pairTimer.unref) pairTimer.unref();
    notify();
    return publicStatus();
  }

  function scheduleIdle() {
    // stayOpen: the listener lives as long as the app does (paired devices can
    // sync any time); only pairing windows come and go.
    if (stayOpen) return;
    if (idleTimer) clearTimeout(idleTimer);
    idleTimer = setTimeout(() => {
      if (!server) return;
      if (Date.now() - lastRequestAt < idleMs) { scheduleIdle(); return; }
      if (code && Date.now() < expiresAt) { scheduleIdle(); return; } // never cut a live pairing
      stop('idle');
    }, Math.min(idleMs, 60 * 1000));
    if (idleTimer.unref) idleTimer.unref();
  }

  function findDevice(req) {
    const header = String(req.headers.authorization || '');
    const match = /^Bearer\s+([a-f0-9]{64})$/i.exec(header.trim());
    if (!match) return null;
    const hash = hashToken(match[1]);
    const device = devices.find((d) => safeEqualHex(d.tokenHash, hash));
    if (!device) return null;
    device.lastSeenAt = new Date().toISOString();
    if (Date.now() - lastSeenPersistAt > LAST_SEEN_PERSIST_MS) {
      lastSeenPersistAt = Date.now();
      persistDevices();
    }
    return device;
  }

  function libraryPayload() {
    return schema.toExport(getLibrary(), { name: os.hostname(), app: 'Nookstead Player', version: appVersion }, {
      includeTombstones: true
    });
  }

  async function handlePair(req, res) {
    if (!code || Date.now() >= expiresAt) {
      return send(res, 403, { error: 'pairing window is closed' });
    }
    let body;
    try { body = await readJson(req); }
    catch (e) { return send(res, e.status || 400, { error: e.message }); }

    const given = String(body.code == null ? '' : body.code).trim();
    if (!/^\d{6}$/.test(given) || !sameCode(given, code)) {
      attempts += 1;
      const left = Math.max(0, MAX_PAIR_ATTEMPTS - attempts);
      if (left === 0) { clearPairing(); notify(); }
      return send(res, 401, { error: 'invalid code', attemptsLeft: left, pairing: left > 0 });
    }

    const token = crypto.randomBytes(32).toString('hex');
    const device = {
      id: `dev-${crypto.randomBytes(4).toString('hex')}`,
      name: cleanName(body.deviceName, 'Device'),
      platform: cleanName(body.platform, 'unknown'),
      tokenHash: hashToken(token),
      pairedAt: new Date().toISOString(),
      lastSeenAt: new Date().toISOString()
    };
    // Re-pairing the same device replaces its old token instead of adding
    // a duplicate entry to the device list.
    devices = devices.filter(
      (d) => !(d.name === device.name && (d.platform || '') === (device.platform || ''))
    );
    devices.push(device);
    persistDevices();
    clearPairing();
    notify();

    return send(res, 200, {
      ok: true,
      token,
      deviceId: device.id,
      schemaVersion: schema.SCHEMA_VERSION,
      library: libraryPayload()
    });
  }

  async function handle(req, res) {
    lastRequestAt = Date.now();

    if (!isPrivateIp(req.socket.remoteAddress)) {
      return send(res, 403, { error: 'only local network clients may connect' });
    }
    if (req.headers.origin) {
      return send(res, 403, { error: 'browser origins are not allowed' });
    }
    if (!isPlainHost(req.headers.host)) {
      return send(res, 400, { error: 'invalid host' });
    }

    const url = new URL(req.url, 'http://localhost');
    const route = `${req.method} ${url.pathname}`;

    if (route === 'GET /pair/info') {
      return send(res, 200, {
        app: 'Nookstead Player',
        version: appVersion,
        schemaVersion: schema.SCHEMA_VERSION,
        name: os.hostname(),
        port: listeningPort,
        pairing: !!code && Date.now() < expiresAt,
        expiresAt: code && Date.now() < expiresAt ? expiresAt : 0
      });
    }

    if (route === 'POST /pair') return handlePair(req, res);

    /* Update feeds are public on the LAN: an APK is not a secret, and the
     * device checking for an update may not have a token yet. `android.json`
     * is the path the phone client asks for at the source root; the other
     * names keep direct/static-folder URLs working too. */
    if (route === 'GET /android.json' || route === 'GET /update/android' || route === 'GET /update/android.json') {
      // {version, apk, notes} dropped in the updates folder by the user.
      try {
        if (!updatesDir) throw new Error('no updates folder');
        const raw = JSON.parse(fs.readFileSync(path.join(updatesDir, 'android.json'), 'utf8'));
        return send(res, 200, raw);
      } catch (_) {
        return send(res, 404, { error: 'no android update published' });
      }
    }

    if (route === 'GET /android.apk' || route === 'GET /update/android.apk') {
      try {
        if (!updatesDir) throw new Error('no updates folder');
        const bytes = fs.readFileSync(path.join(updatesDir, 'nookstead-mobile.apk'));
        res.writeHead(200, {
          'Content-Type': 'application/vnd.android.package-archive',
          'Content-Length': bytes.length,
          'X-Content-Type-Options': 'nosniff'
        });
        return res.end(bytes);
      } catch (_) {
        return send(res, 404, { error: 'no android apk published' });
      }
    }

    const device = findDevice(req);
    if (!device) return send(res, 401, { error: 'unauthorized' });

    if (route === 'GET /library') {
      return send(res, 200, { ok: true, device: { id: device.id, name: device.name }, library: libraryPayload() });
    }

    if (route === 'POST /library') {
      let body;
      try { body = await readJson(req); }
      catch (e) { return send(res, e.status || 400, { error: e.message }); }
      const incoming = schema.migrate(body && body.library ? body.library : body);
      const { library, stats } = schema.mergeLibraries(getLibrary(), incoming);
      saveLibrary(library);
      return send(res, 200, { ok: true, stats, library: libraryPayload() });
    }

    return send(res, 404, { error: 'not found' });
  }

  function start() {
    return new Promise((resolve) => {
      if (server) return resolve({ ok: true, ...publicStatus() });

      const srv = http.createServer((req, res) => {
        Promise.resolve(handle(req, res)).catch((e) => {
          try { send(res, 500, { error: 'internal error' }); } catch (_) {}
        });
      });
      srv.keepAliveTimeout = 5000;
      srv.headersTimeout = 10000;
      srv.requestTimeout = 15000;

      srv.once('error', (err) => {
        server = null;
        listeningPort = 0;
        clearPairing();
        const message = err && err.code === 'EADDRINUSE'
          ? `Port ${port} is already in use. Close the other Nookstead window and try again.`
          : (err && err.message ? err.message : 'could not start sync');
        resolve({ ok: false, error: message, ...publicStatus() });
      });

      srv.listen(port, '0.0.0.0', () => {
        server = srv;
        const addr = srv.address();
        listeningPort = addr && typeof addr === 'object' ? addr.port : port;
        lastRequestAt = Date.now();
        scheduleIdle();
        if (!stayOpen) openPairing();
        resolve({ ok: true, ...publicStatus() });
      });
    });
  }

  function stop(reason = 'manual') {
    clearPairing();
    if (idleTimer) { clearTimeout(idleTimer); idleTimer = null; }
    if (server) {
      try { if (server.closeAllConnections) server.closeAllConnections(); } catch (_) {}
      try { server.close(); } catch (_) {}
    }
    server = null;
    listeningPort = 0;
    notify();
    return { ok: true, reason, ...publicStatus() };
  }

  function revoke(deviceId) {
    const before = devices.length;
    devices = devices.filter((d) => d.id !== deviceId);
    if (devices.length !== before) persistDevices();
    notify();
    return { ok: devices.length !== before, ...publicStatus() };
  }

  return {
    start,
    stop,
    revoke,
    openPairing,
    status: () => publicStatus(),
    get port() { return listeningPort; }
  };
}

module.exports = { createSyncServer, DEFAULT_PORT, PAIR_WINDOW_MS, MAX_PAIR_ATTEMPTS, isPrivateIp, isPlainHost };
