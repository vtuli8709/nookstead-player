'use strict';

/* Nookstead library schema v1 (shared by desktop, Android and Fire TV).
 *
 * One job: turn whatever shape we find (bare array, legacy {version, streams},
 * new {schemaVersion, channels}, LAN payload) into a single canonical library,
 * and merge two libraries deterministically.
 *
 * Rules (must stay identical to the Android :core implementation):
 *   1. identity = stable id, else normalized url
 *   2. last-write-wins per record using updatedAt
 *   3. deletes are tombstones (deletedAt); a delete wins ties, an edit newer
 *      than the tombstone resurrects the channel; tombstones purge after 30d
 *   4. customTitle / customCategory always beat a synced default
 *   5. health is device-local and never merged
 *   6. 500 channel cap
 *
 * Disk format: { schemaVersion, savedAt, streams: [...] } - the `streams` key
 * is deliberate. Older desktop builds already read it, so upgrading and then
 * reinstalling an old build does not look like the library vanished.
 * Export/sync format: { schemaVersion, exportedAt, device, categories, channels }.
 */

const { normalizeHealth } = require('./health');

const SCHEMA_VERSION = 1;
const MAX_CHANNELS = 500;
const TOMBSTONE_DAYS = 30;
const TOMBSTONE_MS = TOMBSTONE_DAYS * 24 * 60 * 60 * 1000;

const CATEGORIES = ['All', 'Entertainment', 'Financial', 'General', 'Kids', 'Local', 'Movies', 'Music',
  'News', 'Religious', 'Specialized', 'Sport', 'Tele Shopping', 'Weather'];
const ASSIGNABLE_CATEGORIES = CATEGORIES.filter((c) => c !== 'All');
const DEFAULT_CATEGORY = 'General';

function normCategory(c) {
  return ASSIGNABLE_CATEGORIES.includes(c) ? c : DEFAULT_CATEGORY;
}

function nowIso() {
  return new Date().toISOString();
}

/* Accept any parseable date and emit a UTC ISO string; otherwise fall back. */
function isoOr(value, fallback) {
  if (value != null && value !== '') {
    const t = Date.parse(value);
    if (Number.isFinite(t)) return new Date(t).toISOString();
  }
  return fallback == null ? null : fallback;
}

function newId(prefix = 'ch') {
  return `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
}

/* Scheme/host lowercased, default port and fragment dropped, path + query kept. */
function normalizeUrl(raw) {
  const s = raw == null ? '' : String(raw).trim();
  if (!s) return '';
  try {
    const u = new URL(s);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return s;
    return `${u.protocol}//${u.host}${u.pathname || '/'}${u.search || ''}`;
  } catch (_) {
    return s;
  }
}

function keyOf(rec) {
  return normalizeUrl(rec && rec.url);
}

function sanitizeChannel(raw, { source = '' } = {}) {
  if (!raw || typeof raw !== 'object') return null;
  const str = (v, n = 2000) => (v == null ? '' : String(v)).slice(0, n);
  const url = str(raw.url);
  if (!url) return null;

  const savedAt = isoOr(raw.savedAt, nowIso());
  const updatedAt = isoOr(raw.updatedAt, savedAt);
  const deletedAt = raw.deletedAt ? isoOr(raw.deletedAt, null) : null;

  const rec = {
    id: str(raw.id, 80) || newId(),
    url,
    type: str(raw.type, 20).toUpperCase(),
    title: str(raw.title || raw.channelName || raw.pageTitle, 500),
    channelName: str(raw.channelName, 500),
    pageTitle: str(raw.pageTitle, 500),
    pageUrl: str(raw.pageUrl),
    origin: str(raw.origin),
    referer: str(raw.referer),
    source: str(raw.source) || source,
    category: normCategory(raw.category),
    savedAt,
    updatedAt,
    deletedAt
  };
  if (raw.customTitle) rec.customTitle = true;
  if (raw.customCategory) rec.customCategory = true;
  const health = normalizeHealth(raw.health);
  if (health) rec.health = health;
  return rec;
}

function tsOf(rec) {
  const u = Date.parse(rec.updatedAt);
  if (Number.isFinite(u)) return u;
  const s = Date.parse(rec.savedAt);
  return Number.isFinite(s) ? s : 0;
}

function earliestIso(a, b) {
  const ta = Date.parse(a);
  const tb = Date.parse(b);
  if (!Number.isFinite(ta)) return b;
  if (!Number.isFinite(tb)) return a;
  return ta <= tb ? a : b;
}

/* Merge two records of the same channel. `local` supplies device-local health. */
function mergeTwo(local, incoming) {
  const l = sanitizeChannel(local);
  const r = sanitizeChannel(incoming);
  if (!l) return r;
  if (!r) return l;

  const lt = tsOf(l);
  const rt = tsOf(r);
  const winner = rt >= lt ? r : l;
  const loser = winner === r ? l : r;
  const out = { ...loser, ...winner };

  // A user's own rename/category is never overwritten by a synced default.
  if (loser.customTitle && !winner.customTitle) {
    out.title = loser.title;
    out.channelName = loser.channelName || winner.channelName;
    out.customTitle = true;
  }
  if (loser.customCategory && !winner.customCategory) {
    out.category = loser.category;
    out.customCategory = true;
  }

  out.id = l.id || r.id;
  out.savedAt = earliestIso(l.savedAt, r.savedAt);

  const lDel = l.deletedAt ? (Date.parse(l.deletedAt) || 0) : 0;
  const rDel = r.deletedAt ? (Date.parse(r.deletedAt) || 0) : 0;
  const del = Math.max(lDel, rDel);
  // Ties go to the delete; a strictly newer edit resurrects the channel.
  out.deletedAt = del && del >= Math.max(lt, rt) ? new Date(del).toISOString() : null;
  out.updatedAt = new Date(Math.max(lt, rt, del)).toISOString();

  // Health describes one device at one moment. Never adopt the other side's.
  if (l.health) out.health = l.health;
  else delete out.health;

  return out;
}

function gcTombstones(list, now = Date.now()) {
  return list.filter((c) => !c.deletedAt || now - (Date.parse(c.deletedAt) || 0) < TOMBSTONE_MS);
}

/* Sort newest first, drop stale tombstones, enforce the 500 channel cap. */
function finalize(list, now = Date.now()) {
  const live = gcTombstones(list, now).sort((a, b) => tsOf(b) - tsOf(a) || Date.parse(b.savedAt) - Date.parse(a.savedAt));
  const alive = live.filter((c) => !c.deletedAt).slice(0, MAX_CHANNELS);
  const dead = live.filter((c) => c.deletedAt).slice(0, MAX_CHANNELS);
  return [...alive, ...dead];
}

function pickList(input) {
  if (Array.isArray(input)) return input;
  if (input && typeof input === 'object') {
    if (Array.isArray(input.channels)) return input.channels;
    if (Array.isArray(input.streams)) return input.streams;
  }
  return [];
}

function emptyLibrary() {
  return { schemaVersion: SCHEMA_VERSION, channels: [] };
}

/* Canonicalize any known shape. Safe to call on an already-migrated library. */
function migrate(input) {
  const list = pickList(input);
  const byKey = new Map();
  for (const raw of list) {
    const rec = sanitizeChannel(raw);
    if (!rec) continue;
    const key = keyOf(rec);
    const prev = byKey.get(key);
    byKey.set(key, prev ? mergeTwo(prev, rec) : rec);
  }
  return { schemaVersion: SCHEMA_VERSION, channels: finalize([...byKey.values()]) };
}

function fromChannels(list) {
  return migrate(list);
}

function alive(channels) {
  return (Array.isArray(channels) ? channels : []).filter((c) => c && !c.deletedAt);
}

function findIndex(list, identity) {
  const want = String(identity == null ? '' : identity);
  const wantUrl = normalizeUrl(want);
  return list.findIndex((c) => c.id === want || (wantUrl && keyOf(c) === wantUrl));
}

/* Insert or refresh a channel from a capture. Re-adding moves it to the top
 * (matches the pre-v1 behaviour), and revives a tombstoned channel. */
function upsert(lib, incoming, { now = nowIso(), revive = true } = {}) {
  const base = migrate(lib);
  const rec = sanitizeChannel(incoming);
  if (!rec) return base;

  const channels = base.channels.slice();
  const byId = findIndex(channels, rec.id);
  const i = byId >= 0 ? byId : findIndex(channels, rec.url);
  if (i < 0) {
    rec.savedAt = isoOr(rec.savedAt, now);
    rec.updatedAt = isoOr(rec.updatedAt, now);
    channels.unshift(rec);
  } else {
    const merged = mergeTwo(channels[i], { ...rec, updatedAt: now });
    merged.savedAt = now;
    merged.updatedAt = now;
    if (revive) merged.deletedAt = null;
    channels[i] = merged;
  }
  return { ...base, channels: finalize(channels) };
}

function patchChannel(lib, identity, patch, { now = nowIso() } = {}) {
  const base = migrate(lib);
  const channels = base.channels.slice();
  const i = findIndex(channels, identity);
  if (i < 0) return base;
  const merged = mergeTwo(channels[i], { ...channels[i], ...patch, updatedAt: now });
  merged.updatedAt = now;
  channels[i] = merged;
  return { ...base, channels: finalize(channels) };
}

function setCategory(lib, identity, category, opts = {}) {
  return patchChannel(lib, identity, { category: normCategory(category), customCategory: true }, opts);
}

function rename(lib, identity, title, opts = {}) {
  const clean = String(title == null ? '' : title).slice(0, 500);
  const lib2 = patchChannel(lib, identity, { title: clean, channelName: clean, customTitle: true }, opts);
  return lib2;
}

function remove(lib, identity, { now = nowIso() } = {}) {
  const base = migrate(lib);
  const channels = base.channels.slice();
  const i = findIndex(channels, identity);
  if (i < 0) return base;
  channels[i] = { ...channels[i], deletedAt: now, updatedAt: now };
  return { ...base, channels: finalize(channels) };
}

function setHealth(lib, identity, health) {
  const base = migrate(lib);
  const channels = base.channels.slice();
  const i = findIndex(channels, identity);
  if (i < 0) return base;
  const clean = normalizeHealth(health);
  // Deliberately does not touch updatedAt: health must not win a merge.
  if (clean) channels[i] = { ...channels[i], health: clean };
  else { const { health: _drop, ...rest } = channels[i]; channels[i] = rest; }
  return { ...base, channels };
}

function clear() {
  return emptyLibrary();
}

/* Merge an incoming library into the local one. Health from the incoming side
 * is discarded: each device re-checks its own streams. */
function mergeLibraries(localInput, incomingInput, { now = Date.now() } = {}) {
  const local = migrate(localInput);
  const incoming = migrate(incomingInput);
  const out = local.channels.slice();
  const byKey = new Map(out.map((c) => [keyOf(c), c]));
  const byId = new Map(out.map((c) => [c.id, c]));
  let added = 0;
  let updated = 0;

  for (const rec of incoming.channels) {
    const clean = { ...rec };
    delete clean.health;
    const hit = (clean.id && byId.get(clean.id)) || byKey.get(keyOf(clean));
    if (!hit) {
      out.push(clean);
      byKey.set(keyOf(clean), clean);
      byId.set(clean.id, clean);
      added += 1;
      continue;
    }
    const merged = mergeTwo(hit, clean);
    const i = out.indexOf(hit);
    out[i] = merged;
    byKey.set(keyOf(merged), merged);
    byId.set(merged.id, merged);
    updated += 1;
  }

  const channels = finalize(out, now);
  return { library: { ...local, channels }, stats: { added, updated, total: alive(channels).length } };
}

/* On-disk envelope. `streams` keeps older builds able to read the file. */
function toDisk(lib, opts = {}) {
  const base = migrate(lib);
  return {
    schemaVersion: SCHEMA_VERSION,
    savedAt: nowIso(),
    streams: finalize(base.channels, opts.now || Date.now())
  };
}

/* Export / sync payload. Tombstones are excluded by default: restoring a
 * backup should not replay deletions the import never knew about. */
function toExport(lib, device = {}, { includeTombstones = false } = {}) {
  const base = migrate(lib);
  const channels = includeTombstones ? base.channels : alive(base.channels);
  return {
    schemaVersion: SCHEMA_VERSION,
    exportedAt: nowIso(),
    device: {
      name: String(device.name || ''),
      app: String(device.app || 'Nookstead Player'),
      version: String(device.version || '')
    },
    categories: ASSIGNABLE_CATEGORIES.slice(),
    channels
  };
}

module.exports = {
  SCHEMA_VERSION,
  MAX_CHANNELS,
  TOMBSTONE_DAYS,
  CATEGORIES,
  ASSIGNABLE_CATEGORIES,
  DEFAULT_CATEGORY,
  normCategory,
  normalizeUrl,
  newId,
  nowIso,
  sanitizeChannel,
  migrate,
  fromChannels,
  emptyLibrary,
  alive,
  upsert,
  patchChannel,
  setCategory,
  rename,
  remove,
  setHealth,
  clear,
  mergeLibraries,
  toDisk,
  toExport
};
