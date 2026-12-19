'use strict';

/* M0.1 verification for src/schema.js. Run with: node test/schema.check.js
 * Plain node + assert, no test framework, so it works without npm install. */

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const schema = require('../src/schema');

let pass = 0;
const failures = [];
function test(name, fn) {
  try { fn(); pass += 1; }
  catch (e) { failures.push({ name, error: e }); }
}

const minutesAgo = (m) => new Date(Date.now() - m * 60 * 1000).toISOString();
const T1 = minutesAgo(40);
const T2 = minutesAgo(30);
const T3 = minutesAgo(20);
const T4 = minutesAgo(10);

function ch(over = {}) {
  return {
    url: 'https://cdn.example.com/live.m3u8',
    type: 'HLS',
    title: 'News',
    channelName: 'News',
    category: 'News',
    savedAt: T1,
    updatedAt: T1,
    ...over
  };
}

test('normalizeUrl lowercases host, drops default port and fragment', () => {
  assert.equal(schema.normalizeUrl('HTTP://Example.COM:80/a/b?x=1#frag'), 'http://example.com/a/b?x=1');
  assert.equal(schema.normalizeUrl('https://example.com:443/'), 'https://example.com/');
  assert.equal(schema.normalizeUrl('https://example.com:8443/x'), 'https://example.com:8443/x');
  assert.equal(schema.normalizeUrl(''), '');
});

test('migrates a bare v0 array and fills id/updatedAt/deletedAt', () => {
  const lib = schema.migrate([ch({ id: undefined, updatedAt: undefined, type: 'hls' })]);
  assert.equal(lib.schemaVersion, 1);
  assert.equal(lib.channels.length, 1);
  const c = lib.channels[0];
  assert.ok(c.id && c.id.length > 3, 'id generated');
  assert.equal(c.updatedAt, T1, 'updatedAt defaults to savedAt');
  assert.equal(c.deletedAt, null);
  assert.equal(c.type, 'HLS', 'type uppercased');
});

test('accepts legacy {version, streams} and new {schemaVersion, channels}', () => {
  const a = schema.migrate({ version: 1, exportedAt: T1, streams: [ch()] });
  const b = schema.migrate({ schemaVersion: 1, exportedAt: T1, channels: [ch()] });
  assert.equal(a.channels.length, 1);
  assert.equal(b.channels.length, 1);
  assert.equal(a.channels[0].url, b.channels[0].url);
});

test('drops records with no url and junk categories fall back to General', () => {
  const lib = schema.migrate([{ title: 'no url' }, ch({ category: 'Nonsense' })]);
  assert.equal(lib.channels.length, 1);
  assert.equal(lib.channels[0].category, 'General');
});

test('dedupes the same channel saved under mixed-case hosts', () => {
  const lib = schema.migrate([
    ch({ url: 'https://CDN.example.com/live.m3u8', title: 'Old' }),
    ch({ url: 'https://cdn.example.com/live.m3u8', title: 'New', updatedAt: T2 })
  ]);
  assert.equal(lib.channels.length, 1);
  assert.equal(lib.channels[0].title, 'New');
});

test('merge adds new channels and updates newer records', () => {
  const local = { schemaVersion: 1, channels: [ch({ id: 'a', title: 'A' })] };
  const incoming = {
    schemaVersion: 1,
    channels: [
      ch({ id: 'a', title: 'A2', updatedAt: T2 }),
      ch({ id: 'b', url: 'https://cdn.example.com/second.m3u8', title: 'B' })
    ]
  };
  const { library, stats } = schema.mergeLibraries(local, incoming);
  assert.equal(stats.added, 1);
  assert.equal(stats.updated, 1);
  assert.equal(stats.total, 2);
  assert.equal(library.channels.find((c) => c.id === 'a').title, 'A2');
});

test('delete tombstone survives an older edit from another device', () => {
  const local = { schemaVersion: 1, channels: [ch({ id: 'a', deletedAt: T3, updatedAt: T3 })] };
  const incoming = { schemaVersion: 1, channels: [ch({ id: 'a', title: 'Still Here', updatedAt: T2 })] };
  const { library } = schema.mergeLibraries(local, incoming);
  assert.equal(schema.alive(library.channels).length, 0, 'deleted channel stays gone');
  assert.equal(library.channels[0].deletedAt, T3);
});

test('an edit newer than the tombstone resurrects the channel', () => {
  const local = { schemaVersion: 1, channels: [ch({ id: 'a', deletedAt: T3, updatedAt: T3 })] };
  const incoming = { schemaVersion: 1, channels: [ch({ id: 'a', title: 'Back', updatedAt: T4 })] };
  const { library } = schema.mergeLibraries(local, incoming);
  assert.equal(schema.alive(library.channels).length, 1);
  assert.equal(library.channels[0].deletedAt, null);
});

test('custom title beats a newer synced default title', () => {
  const local = { schemaVersion: 1, channels: [ch({ id: 'a', title: 'My Channel', customTitle: true, updatedAt: T2 })] };
  const incoming = { schemaVersion: 1, channels: [ch({ id: 'a', title: 'Auto Name', updatedAt: T3 })] };
  const { library } = schema.mergeLibraries(local, incoming);
  const c = library.channels[0];
  assert.equal(c.title, 'My Channel');
  assert.equal(c.customTitle, true);
});

test('custom category beats a newer synced default category', () => {
  const local = { schemaVersion: 1, channels: [ch({ id: 'a', category: 'Kids', customCategory: true, updatedAt: T2 })] };
  const incoming = { schemaVersion: 1, channels: [ch({ id: 'a', category: 'News', updatedAt: T3 })] };
  const { library } = schema.mergeLibraries(local, incoming);
  assert.equal(library.channels[0].category, 'Kids');
});

test('health is never merged across devices', () => {
  const local = { schemaVersion: 1, channels: [ch({ id: 'a', health: { state: 'live', checkedAt: T2 } })] };
  const incoming = { schemaVersion: 1, channels: [ch({ id: 'a', updatedAt: T3, health: { state: 'down', checkedAt: T3 } })] };
  const { library } = schema.mergeLibraries(local, incoming);
  assert.equal(library.channels[0].health.state, 'live');

  const fresh = schema.mergeLibraries({ schemaVersion: 1, channels: [] }, incoming);
  assert.equal(fresh.library.channels[0].health, undefined, 'incoming health dropped, not adopted');
});

test('tombstones older than 30 days are purged', () => {
  const old = new Date(Date.now() - 31 * 24 * 60 * 60 * 1000).toISOString();
  const lib = schema.migrate([ch({ deletedAt: old, updatedAt: old })]);
  assert.equal(lib.channels.length, 0);
});

test('caps the library at 500 live channels', () => {
  const many = Array.from({ length: 520 }, (_, i) => ch({ url: `https://cdn.example.com/live${i}.m3u8` }));
  assert.equal(schema.migrate(many).channels.length, 500);
});

test('rename and setCategory actually modify the record', () => {
  const lib = schema.migrate([ch({ id: 'a' })]);
  const renamed = schema.rename(lib, 'https://cdn.example.com/live.m3u8', 'Custom TV Name', { now: T2 });
  const c = renamed.channels[0];
  assert.equal(c.title, 'Custom TV Name');
  assert.equal(c.customTitle, true);
  assert.equal(c.url, 'https://cdn.example.com/live.m3u8', 'url survives a rename');

  const recat = schema.setCategory(renamed, 'a', 'Sport', { now: T3 });
  assert.equal(recat.channels[0].category, 'Sport');
  assert.equal(recat.channels[0].customCategory, true);
});

test('remove tombstones, upsert revives and moves to top', () => {
  const lib = schema.migrate([ch({ id: 'a' })]);
  const removed = schema.remove(lib, 'a', { now: T2 });
  assert.equal(schema.alive(removed.channels).length, 0);
  assert.equal(removed.channels[0].deletedAt, T2);

  const back = schema.upsert(removed, { url: 'https://cdn.example.com/live.m3u8', title: 'News' }, { now: T3 });
  assert.equal(schema.alive(back.channels).length, 1);
  assert.equal(back.channels[0].deletedAt, null);
  assert.equal(back.channels[0].savedAt, T3, 're-capture moves to top');
});

test('toExport hides tombstones by default and can include them for sync', () => {
  const lib = schema.migrate([
    ch({ id: 'a' }),
    ch({ id: 'b', url: 'https://cdn.example.com/gone.m3u8', deletedAt: T2, updatedAt: T2 })
  ]);
  assert.equal(schema.toExport(lib, { name: 'PC' }).channels.length, 1);
  assert.equal(schema.toExport(lib, {}, { includeTombstones: true }).channels.length, 2);
  assert.equal(schema.toExport(lib, { name: 'DESKTOP-X', version: '1.0.0' }).device.name, 'DESKTOP-X');
});

test('disk envelope round-trips without changing ids', () => {
  const lib = schema.migrate([ch({ id: 'keep-me' })]);
  const disk = schema.toDisk(lib);
  assert.ok(Array.isArray(disk.streams), 'old builds read .streams');
  const back = schema.migrate(JSON.parse(JSON.stringify(disk)));
  assert.equal(back.channels[0].id, 'keep-me');
  assert.equal(back.channels[0].url, lib.channels[0].url);
});

test('real saved library migrates without data loss', () => {
  const file = path.join(process.env.APPDATA || path.join(os.homedir(), 'AppData', 'Roaming'),
    'stream-url-extractor-app', 'saved-streams.json');
  if (!fs.existsSync(file)) return; // nothing to check on this machine
  const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
  const before = Array.isArray(raw) ? raw.length : (Array.isArray(raw.streams) ? raw.streams.length : 0);
  const lib = schema.migrate(raw);
  assert.ok(lib.channels.length > 0, 'library not empty');
  assert.ok(lib.channels.length <= before, 'no duplicated records');
  for (const c of lib.channels) {
    assert.ok(c.id, 'every record has an id');
    assert.ok(c.url, 'every record has a url');
    assert.ok(c.updatedAt, 'every record has updatedAt');
    assert.ok(c.category, 'every record has a category');
  }
  const ids = new Set(lib.channels.map((c) => c.id));
  assert.equal(ids.size, lib.channels.length, 'ids are unique');
});

const total = pass + failures.length;
console.log(`${pass}/${total} checks passed`);
for (const f of failures) {
  console.error(`FAIL: ${f.name}`);
  console.error(`  ${f.error && f.error.message ? f.error.message : f.error}`);
}
process.exit(failures.length ? 1 : 0);
