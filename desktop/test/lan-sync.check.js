'use strict';

/* M0.3 verification for src/lan-sync.js. Runs the real server on an ephemeral
 * port and drives it like a device would. No Electron, no network access
 * beyond loopback.
 *
 *   node test/lan-sync.check.js
 */

const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const schema = require('../src/schema');
const { createSyncServer, isPrivateIp, isPlainHost } = require('../src/lan-sync');

let pass = 0;
const failures = [];
async function test(name, fn) {
  try { await fn(); pass += 1; }
  catch (e) { failures.push({ name, error: e }); }
}
const now = () => new Date().toISOString();

function channel(over = {}) {
  return {
    id: 'ch-a',
    url: 'https://cdn.example.com/live.m3u8',
    type: 'HLS',
    title: 'News One',
    channelName: 'News One',
    category: 'News',
    savedAt: now(),
    updatedAt: now(),
    ...over
  };
}

function rawRequest(port, { method = 'GET', route = '/pair/info', headers = {}, body } = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port, method, path: route, headers }, (res) => {
      let data = '';
      res.on('data', (c) => { data += c; });
      res.on('end', () => resolve({ status: res.statusCode, body: data }));
    });
    req.on('error', reject);
    if (body) req.write(body);
    req.end();
  });
}

async function main() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nookstead-lan-'));
  const devicesFile = path.join(dir, 'paired-devices.json');
  const updatesDir = path.join(dir, 'updates');
  fs.mkdirSync(updatesDir, { recursive: true });
  fs.writeFileSync(path.join(updatesDir, 'android.json'), JSON.stringify({ version: '0.2.0', apk: 'update/android.apk' }));
  fs.writeFileSync(path.join(updatesDir, 'nookstead-mobile.apk'), Buffer.from('fake-apk'));
  let library = schema.migrate([channel(), channel({ id: 'ch-b', url: 'https://cdn.example.com/second.m3u8', title: 'Second' })]);
  let statusEvents = 0;

  const server = createSyncServer({
    getLibrary: () => library,
    saveLibrary: (lib) => { library = lib; },
    devicesFile,
    updatesDir: updatesDir,
    appVersion: '1.0.0',
    port: 0,
    onStatus: () => { statusEvents += 1; }
  });

  const started = await server.start();
  assert.equal(started.ok, true);
  const base = `http://127.0.0.1:${started.port}`;

  try {
    await test('pairing window opens with a 6-digit code', () => {
      const st = server.status();
      assert.equal(st.pairing, true);
      assert.match(st.code, /^\d{6}$/);
      assert.ok(st.expiresAt > Date.now());
      assert.deepEqual(st.devices, []);
    });

    await test('GET /pair/info is unauthenticated and advertises the schema', async () => {
      const r = await fetch(`${base}/pair/info`);
      assert.equal(r.status, 200);
      const body = await r.json();
      assert.equal(body.app, 'Nookstead Player');
      assert.equal(body.schemaVersion, 1);
      assert.equal(body.version, '1.0.0');
      assert.equal(body.pairing, true);
    });

    await test('wrong code fails and burns one attempt', async () => {
      const r = await fetch(`${base}/pair`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ code: '000000', deviceName: 'TV' })
      });
      assert.equal(r.status, 401);
      const body = await r.json();
      assert.equal(body.attemptsLeft, 4);
    });

    let token = '';
    await test('correct code returns a token and the initial library', async () => {
      const code = server.status().code;
      const r = await fetch(`${base}/pair`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ code, deviceName: 'Fire TV Stick 4K', platform: 'android-tv' })
      });
      assert.equal(r.status, 200);
      const body = await r.json();
      assert.match(body.token, /^[a-f0-9]{64}$/);
      assert.equal(body.schemaVersion, 1);
      assert.equal(schema.alive(body.library.channels).length, 2);
      token = body.token;
    });

    await test('pairing window closes after a successful pair', () => {
      const st = server.status();
      assert.equal(st.pairing, false);
      assert.equal(st.code, '');
      assert.equal(st.devices.length, 1);
      assert.equal(st.devices[0].name, 'Fire TV Stick 4K');
    });

    await test('token is stored hashed, never in clear, and the file is persisted', () => {
      const raw = fs.readFileSync(devicesFile, 'utf8');
      assert.ok(!raw.includes(token), 'plaintext token must not be on disk');
      const devices = JSON.parse(raw);
      assert.equal(devices.length, 1);
      assert.match(devices[0].tokenHash, /^[a-f0-9]{64}$/);
    });

    await test('update manifests and APK are public and unauthenticated', async () => {
      for (const path of ['/android.json', '/update/android', '/update/android.json']) {
        const r = await fetch(`${base}${path}`);
        assert.equal(r.status, 200, path);
        const body = await r.json();
        assert.equal(body.version, '0.2.0');
        assert.equal(body.apk, 'update/android.apk');
      }
      for (const path of ['/android.apk', '/update/android.apk']) {
        const r = await fetch(`${base}${path}`);
        assert.equal(r.status, 200, path);
        assert.equal(await r.text(), 'fake-apk');
      }
      // Other unknown routes still require a paired device token.
      const unknown = await fetch(`${base}/unknown`);
      assert.equal(unknown.status, 401);
    });

    await test('GET /library requires a valid bearer token', async () => {
      const noAuth = await fetch(`${base}/library`);
      assert.equal(noAuth.status, 401);

      const good = await fetch(`${base}/library`, { headers: { Authorization: `Bearer ${token}` } });
      assert.equal(good.status, 200);
      const body = await good.json();
      assert.equal(schema.alive(body.library.channels).length, 2);
    });

    await test('a device push is merged server-side and persisted', async () => {
      const pushed = schema.toExport(schema.migrate([
        channel({ id: 'ch-c', url: 'https://cdn.example.com/third.m3u8', title: 'Third', category: 'Sport' })
      ]), {}, { includeTombstones: true });
      const r = await fetch(`${base}/library`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
        body: JSON.stringify({ library: pushed })
      });
      assert.equal(r.status, 200);
      const body = await r.json();
      assert.equal(body.stats.added, 1);
      assert.equal(schema.alive(body.library.channels).length, 3);
      assert.equal(schema.alive(library.channels).length, 3, 'saveLibrary was called');
    });

    await test('a delete tombstone from a device is respected on the desktop', async () => {
      const deleted = schema.toExport(schema.remove(library, 'ch-c', { now: now() }), {}, { includeTombstones: true });
      const r = await fetch(`${base}/library`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
        body: JSON.stringify({ library: deleted })
      });
      const body = await r.json();
      assert.equal(schema.alive(body.library.channels).length, 2);
      assert.equal(schema.alive(library.channels).length, 2);
    });

    await test('incoming health is dropped (device-local by design)', async () => {
      const withHealth = schema.toExport(schema.migrate([
        channel({ id: 'ch-a', health: { state: 'down', checkedAt: now() } })
      ]), {}, { includeTombstones: true });
      const r = await fetch(`${base}/library`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
        body: JSON.stringify({ library: withHealth })
      });
      const body = await r.json();
      const remote = body.library.channels.find((c) => c.id === 'ch-a');
      assert.equal(remote.health, undefined);
    });

    await test('unknown route with a valid token returns 404', async () => {
      const r = await fetch(`${base}/nope`, { headers: { Authorization: `Bearer ${token}` } });
      assert.equal(r.status, 404);
    });

    await test('browser Origin requests are refused', async () => {
      const r = await rawRequest(started.port, {
        route: '/pair/info',
        headers: { Origin: 'https://evil.example.com' }
      });
      assert.equal(r.status, 403);
    });

    await test('domain Host headers are refused (DNS rebinding)', async () => {
      const r = await rawRequest(started.port, {
        route: '/pair/info',
        headers: { Host: 'evil.example.com' }
      });
      assert.equal(r.status, 400);
    });

    await test('non-JSON content type is refused', async () => {
      server.openPairing(); // the pairing window is closed after the successful pair above
      const r = await rawRequest(started.port, {
        method: 'POST',
        route: '/pair',
        headers: { 'Content-Type': 'text/plain', 'Content-Length': 2 },
        body: '{}'
      });
      assert.equal(r.status, 415);
    });

    await test('five bad codes close the pairing window', async () => {
      server.openPairing();
      for (let i = 0; i < 5; i += 1) {
        const r = await fetch(`${base}/pair`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ code: '111111', deviceName: 'Guess' })
        });
        assert.equal(r.status, 401);
      }
      assert.equal(server.status().pairing, false);
      const r = await fetch(`${base}/pair`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ code: '111111', deviceName: 'Guess' })
      });
      assert.equal(r.status, 403, 'window is closed even for a later attempt');
      assert.equal(server.status().devices.length, 1, 'no device was created');
    });

    await test('unpair revokes the token immediately', async () => {
      const deviceId = server.status().devices[0].id;
      server.revoke(deviceId);
      assert.equal(server.status().devices.length, 0);
      const r = await fetch(`${base}/library`, { headers: { Authorization: `Bearer ${token}` } });
      assert.equal(r.status, 401);
    });

    await test('unknown /library route without auth still says 401 first', async () => {
      const r = await fetch(`${base}/nope`);
      assert.equal(r.status, 401);
    });

    await test('status events fired', () => {
      assert.ok(statusEvents > 0);
    });

    await test('stop closes the port', async () => {
      server.stop();
      assert.equal(server.status().running, false);
      await assert.rejects(() => fetch(`${base}/pair/info`));
    });

    await test('an idle server shuts itself down', async () => {
      const idleServer = createSyncServer({
        getLibrary: () => library,
        saveLibrary: () => {},
        devicesFile: path.join(dir, 'idle-devices.json'),
        port: 0,
        idleMs: 250
      });
      const startedIdle = await idleServer.start();
      assert.equal(startedIdle.ok, true);
      const code = idleServer.status().code;
      // pairing must complete first, otherwise the pairing window correctly blocks idle shutdown
      const r = await fetch(`http://127.0.0.1:${startedIdle.port}/pair`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ code, deviceName: 'Idle' })
      });
      assert.equal(r.status, 200);
      await new Promise((resolve) => setTimeout(resolve, 900));
      assert.equal(idleServer.status().running, false, 'server should have stopped itself');
      await assert.rejects(() => fetch(`http://127.0.0.1:${startedIdle.port}/pair/info`));
    });
  } finally {
    server.stop();
    try { fs.rmSync(dir, { recursive: true, force: true }); } catch (_) {}
  }

  console.log(`${pass}/${pass + failures.length} checks passed`);
  for (const f of failures) {
    console.error(`FAIL: ${f.name}`);
    console.error(`  ${f.error && f.error.message ? f.error.message : f.error}`);
  }
  process.exit(failures.length ? 1 : 0);
}

// Pure helpers
assert.equal(isPrivateIp('192.168.1.20'), true);
assert.equal(isPrivateIp('::ffff:10.0.0.5'), true);
assert.equal(isPrivateIp('8.8.8.8'), false);
assert.equal(isPlainHost('127.0.0.1:47616'), true);
assert.equal(isPlainHost('192.168.1.5:47616'), true);
assert.equal(isPlainHost('localhost:47616'), true);
assert.equal(isPlainHost('evil.example.com'), false);

main().catch((e) => { console.error(e); process.exit(1); });
