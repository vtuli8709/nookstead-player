'use strict';

/* Starts the real desktop LAN server for the opt-in Kotlin integration test.
 *
 *   node tools/lan-test-server.js <path-to-stream-url-extractor-app>/src
 *
 * Prints one JSON line: {"port":47616,"code":"123456"} and stays alive until
 * SIGTERM/SIGINT. No cloud calls, no writes outside a temp directory.
 */

const fs = require('fs');
const os = require('os');
const path = require('path');

const desktop = process.argv[2];
if (!desktop) {
  console.error('usage: node tools/lan-test-server.js <desktop-src-dir>');
  process.exit(2);
}

const schema = require(path.join(desktop, 'schema.js'));
const { createSyncServer } = require(path.join(desktop, 'lan-sync.js'));

const ago = (minutes) => new Date(Date.now() - minutes * 60_000).toISOString();

let library = schema.migrate([
  {
    id: 'ch-alpha',
    url: 'https://cdn.example.com/alpha.m3u8',
    type: 'HLS',
    title: 'Alpha',
    category: 'News',
    savedAt: ago(30),
    updatedAt: ago(30)
  },
  {
    id: 'ch-beta',
    url: 'https://cdn.example.com/beta.m3u8',
    type: 'HLS',
    title: 'Beta',
    category: 'Sport',
    savedAt: ago(20),
    updatedAt: ago(20)
  }
]);

const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'nookstead-lan-'));
const server = createSyncServer({
  getLibrary: () => library,
  saveLibrary: (next) => { library = next; },
  devicesFile: path.join(tempDir, 'paired-devices.json'),
  appVersion: 'junit',
  port: 0
});

server.start().then((status) => {
  if (!status.ok) {
    console.error(status.error || 'could not start sync server');
    process.exit(1);
  }
  console.log(JSON.stringify({ port: status.port, code: status.code }));
  const shutdown = () => {
    try { server.stop('test'); } catch (_) { /* exiting anyway */ }
    process.exit(0);
  };
  process.on('SIGTERM', shutdown);
  process.on('SIGINT', shutdown);
  setInterval(() => { /* keep the event loop alive */ }, 1000);
}).catch((error) => {
  console.error(error && error.stack ? error.stack : String(error));
  process.exit(1);
});
