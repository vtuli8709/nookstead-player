'use strict';

/* Tiny static file server for testing the update feed:
 *   node tools/serve-updates.js <folder> <port>
 */

const fs = require('fs');
const http = require('http');
const path = require('path');

const folder = path.resolve(process.argv[2] || '');
const port = Number(process.argv[3] || 8899);
if (!process.argv[2]) {
  console.error('usage: node tools/serve-updates.js <folder> [port]');
  process.exit(2);
}

const TYPES = {
  '.yml': 'text/yaml',
  '.exe': 'application/octet-stream',
  '.blockmap': 'application/octet-stream',
  '.apk': 'application/vnd.android.package-archive',
  '.json': 'application/json'
};

http.createServer((req, res) => {
  const name = decodeURIComponent((req.url || '/').split('?')[0]).replace(/^\/+/, '');
  const file = path.join(folder, name);
  if (!file.startsWith(path.resolve(folder)) || !fs.existsSync(file) || !fs.statSync(file).isFile()) {
    res.writeHead(404);
    res.end('not found');
    return;
  }
  const bytes = fs.readFileSync(file);
  res.writeHead(200, {
    'Content-Type': TYPES[path.extname(file).toLowerCase()] || 'application/octet-stream',
    'Content-Length': bytes.length,
    'Cache-Control': 'no-store'
  });
  res.end(bytes);
}).listen(port, '127.0.0.1', () => console.log('serving', folder, 'on http://127.0.0.1:' + port));
