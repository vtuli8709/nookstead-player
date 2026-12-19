'use strict';

/* Writes latest.yml (the generic update feed) from the built installer.
 * Serve the dist folder over HTTP and point the app's update URL at it. */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const root = path.join(__dirname, '..');
const dist = path.join(root, 'dist');
const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8'));
const setups = fs.readdirSync(dist)
  .filter((f) => f.endsWith('.exe') && f.includes('Setup') && !f.includes('__uninstaller'))
  .map((f) => ({ f, mtime: fs.statSync(path.join(dist, f)).mtimeMs }))
  .sort((a, b) => b.mtime - a.mtime);
// Prefer the installer for this package version, else the newest one.
const setup = (setups.find((s) => s.f.includes(`-${pkg.version}-Setup`)) || setups[0] || {}).f;
if (!setup) {
  console.error('no Setup exe in dist - run npm run dist first');
  process.exit(1);
}
const bytes = fs.readFileSync(path.join(dist, setup));
const sha512 = crypto.createHash('sha512').update(bytes).digest('base64');
const feed = [
  `version: ${pkg.version}`,
  'files:',
  `  - url: ${setup}`,
  `    sha512: ${sha512}`,
  `    size: ${bytes.length}`,
  `path: ${setup}`,
  `sha512: ${sha512}`,
  `releaseDate: '${new Date().toISOString()}'`
];
fs.writeFileSync(path.join(dist, 'latest.yml'), feed.join('\n') + '\n');
console.log('latest.yml written for', pkg.version, '->', setup);
