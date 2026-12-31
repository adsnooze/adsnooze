import http from 'node:http';
import { isIP } from 'node:net';
import crypto from 'node:crypto';
import fs from 'node:fs';
import zlib from 'node:zlib';

const PORT = Number(process.env.PORT || 8766);
const HOST = process.env.HOST || '127.0.0.1';
const PUBLIC_ORIGIN = (process.env.PUBLIC_ORIGIN || 'https://remote.adsnooze.tv').replace(/\/+$/, '');
const PAIRINGS_FILE = process.env.PAIRINGS_FILE ?? 'pairings.json';
const RADAR_INGEST_URL = process.env.RADAR_INGEST_URL?.trim();
const RADAR_INGEST_TOKEN = RADAR_INGEST_URL && ingestToken();

function ingestToken() {
  const { RADAR_INGEST_TOKEN, RADAR_INGEST_TOKEN_FILE, ADSNOOZE_SECRETS_PATH } = process.env;
  if (RADAR_INGEST_TOKEN) return RADAR_INGEST_TOKEN.trim();
  try {
    if (RADAR_INGEST_TOKEN_FILE) return fs.readFileSync(RADAR_INGEST_TOKEN_FILE, 'utf8').trim();
    if (ADSNOOZE_SECRETS_PATH) {
      const secrets = fs.readFileSync(ADSNOOZE_SECRETS_PATH, 'utf8').trim();
      if (secrets.startsWith('{')) {
        const values = JSON.parse(secrets);
        const raw = values.RADAR_INGEST_TOKEN || values.radar_ingest_token;
        return (typeof raw === 'string' ? raw : raw?.value || '').trim();
      }
      return secrets.match(/^(?:export\s+)?RADAR_INGEST_TOKEN\s*=\s*["']?([^\s"']+)/m)?.[1];
    }
  } catch { console.warn('Flag ingest credentials unavailable'); }
}

// Accept only the scalar report fields and up to one minute of numeric summaries.
function validFlag(r) {
  return r?.ok === true && r.source === 'phone_remote' && r.game_id === null &&
    typeof r.id === 'string' && /^flg_[a-f0-9]{12}$/.test(r.id) && Number.isSafeInteger(r.ts_utc_ms) &&
    typeof r.kind === 'string' && /^[a-z_]{1,32}$/.test(r.kind) && typeof r.dim_at_flag === 'boolean' &&
    Number.isFinite(r.fused_prob_at_flag) && Number.isFinite(r.rms_dbfs_at_flag) &&
    ['tv_name', 'device_model', 'app_version', 'model_version', 'active_app', 'note']
      .every((key) => typeof r[key] === 'string' && r[key].length <= 512) &&
    Object.keys(r).length === 16 && Array.isArray(r.recent_ticks) && r.recent_ticks.length <= 60 &&
    r.recent_ticks.every((t) => Number.isSafeInteger(t?.ts_ms) && typeof t.dim === 'boolean' &&
      [t.p_ad, t.p_game, t.p_studio, t.rms_dbfs].every(Number.isFinite) && Object.keys(t).length === 6);
}

async function forwardFlag(report) {
  if (!RADAR_INGEST_URL || !RADAR_INGEST_TOKEN) return;
  try {
    const response = await fetch(RADAR_INGEST_URL, {
      method: 'POST', signal: AbortSignal.timeout(5000), redirect: 'error',
      headers: { Authorization: 'Bearer ' + RADAR_INGEST_TOKEN, 'Content-Type': 'application/json' },
      body: JSON.stringify(report),
    });
    await response.body?.cancel();
    if (!response.ok) console.warn('Flag ingest rejected the report');
  } catch {
    // Exceptions can contain the private URL or headers. Never log them or the report.
    console.warn('Flag ingest unavailable');
  }
}

process.on('uncaughtException', (err) => {
  console.error('Relay uncaughtException:', err?.message || 'unknown');
});
process.on('unhandledRejection', (err) => {
  console.error('Relay unhandledRejection:', err?.message || 'unknown');
});

function isPlainObject(v) {
  return !!v && typeof v === 'object' && !Array.isArray(v);
}

function withinDepth(v, maxDepth = 8, depth = 0) {
  if (depth > maxDepth) return false;
  if (!v || typeof v !== 'object') return true;
  if (Array.isArray(v)) {
    if (v.length > 256) return false;
    for (let i = 0; i < v.length; i++) if (!withinDepth(v[i], maxDepth, depth + 1)) return false;
    return true;
  }
  const keys = Object.keys(v);
  if (keys.length > 64) return false;
  for (let i = 0; i < keys.length; i++) if (!withinDepth(v[keys[i]], maxDepth, depth + 1)) return false;
  return true;
}

const ROOM_TOKEN = /^[A-Za-z0-9_-]{22,43}$/;
const PAIR_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ';
const PAIR_TTL_MS = Number(process.env.PAIR_TTL_MS || 180_000);
if (!Number.isSafeInteger(PAIR_TTL_MS) || PAIR_TTL_MS < 1 || PAIR_TTL_MS > 2_147_483_647) {
  throw new Error('Invalid PAIR_TTL_MS');
}
const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const MAX_FRAME_BYTES = 262144;
const MAX_PHONE_FRAME_BYTES = 4096;
const MAX_TOTAL_SOCKETS = Number(process.env.MAX_TOTAL_SOCKETS || 10_000);
const MAX_SOCKETS_PER_IP = Number(process.env.MAX_SOCKETS_PER_IP || 40);
const MAX_PHONES_PER_ROOM = Number(process.env.MAX_PHONES_PER_ROOM || 8);
const MAX_ROOMS = Number(process.env.MAX_ROOMS || 50_000);
const HELLO_TIMEOUT_MS = Number(process.env.HELLO_TIMEOUT_MS || 10_000);
const MAX_BACKPRESSURE_BYTES = 262_144;
const GLOBAL_FLAG_MAX_PER_HOUR = Number(process.env.GLOBAL_FLAG_MAX_PER_HOUR || 60);
const ROOM_FLAG_MAX_PER_HOUR = Number(process.env.ROOM_FLAG_MAX_PER_HOUR || 10);
const LIVE_POLL_MS = 1100;
const RELEASE_MANIFEST_FILE = process.env.RELEASE_MANIFEST_FILE?.trim() || '';
const RELEASE_POLL_MS = Math.max(200, Number(process.env.RELEASE_POLL_MS || 15_000));
const RELEASE_JITTER_MS = Math.max(0, Number(process.env.RELEASE_JITTER_MS ?? 1_800_000));
/** Reading every installed app label takes several seconds; everything else answers at once. */
const SLOW_ACTIONS = new Map([['list_apps', 15_000], ['set_auto_arm_apps', 12_000], ['get_diag', 10_000]]);
/** Reply fields a phone may see, besides ok, error, status and diag. */
const REPLY_FIELDS = ['apps', 'auto_arm_apps', 'auto_arm_enabled', 'dimmed', 'compat'];

/** @type {Map<string, { token: string, secretHash: string, pairCode: string, expiryTimer: any, tv: WsConn | null, phones: Set<WsConn>, lastStatus: any, misses: number, pending: Map<string, { resolve: Function, timer: any, action: string, tvName: string }>, nudgedRelease: string, nudgeTimer: any, lastSeen: number, paired: boolean, lastRebind: number }>} */
const rooms = new Map();
/** @type {Map<string, { roomToken: string, expiresAt: number }>} */
const pairCodes = new Map();
let totalSockets = 0;
const socketsByIp = new Map();

function trackSocket(ip, socket) {
  const cur = socketsByIp.get(ip) || 0;
  if (totalSockets >= MAX_TOTAL_SOCKETS || cur >= MAX_SOCKETS_PER_IP) return false;
  totalSockets++;
  socketsByIp.set(ip, cur + 1);
  let freed = false;
  const release = () => {
    if (freed) return;
    freed = true;
    totalSockets = Math.max(0, totalSockets - 1);
    const n = (socketsByIp.get(ip) || 1) - 1;
    if (n <= 0) socketsByIp.delete(ip);
    else socketsByIp.set(ip, n);
  };
  socket.once('close', release);
  socket.once('error', release);
  return true;
}

function hashSecret(secret) {
  return crypto.createHash('sha256').update(String(secret)).digest('hex');
}

function sameHash(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false;
  return crypto.timingSafeEqual(Buffer.from(a, 'utf8'), Buffer.from(b, 'utf8'));
}

function newRoom(token, secretHash, paired = false) {
  return { token, secretHash, pairCode: '', expiryTimer: null, tv: null, phones: new Set(),
    lastStatus: null, misses: 0, pending: new Map(), nudgedRelease: '', nudgeTimer: null,
    lastSeen: Date.now(), paired, lastRebind: 0 };
}

function loadPairings() {
  if (!PAIRINGS_FILE || !fs.existsSync(PAIRINGS_FILE)) return;
  try {
    const saved = JSON.parse(fs.readFileSync(PAIRINGS_FILE, 'utf8'));
    // Only permanent credentials survive a restart. Never import a code-keyed room.
    if (!Array.isArray(saved)) return;
    for (const entry of saved) {
      if (typeof entry?.token === 'string' && ROOM_TOKEN.test(entry.token) &&
          typeof entry.secret === 'string' && /^[a-f0-9]{64}$/.test(entry.secret)) {
        rooms.set(entry.token, newRoom(entry.token, entry.secret, true));
      }
    }
  } catch {
    console.warn('Could not load pairings file; starting empty');
  }
}

let saveInFlight = false;
let saveQueued = false;
function serializePairings() {
  return JSON.stringify(Array.from(rooms.values(), (room) => ({ token: room.token, secret: room.secretHash })));
}
function savePairingsSync() {
  if (!PAIRINGS_FILE) return;
  const tmp = `${PAIRINGS_FILE}.tmp.${process.pid}`;
  fs.writeFileSync(tmp, serializePairings(), { mode: 0o600 });
  fs.renameSync(tmp, PAIRINGS_FILE);
}
function savePairings() {
  if (!PAIRINGS_FILE) return;
  // Serialize non-blocking atomic writes so spikes never block the event loop; flush sync on shutdown.
  if (saveInFlight) { saveQueued = true; return; }
  saveInFlight = true;
  const payload = serializePairings();
  const tmp = `${PAIRINGS_FILE}.tmp.${process.pid}.${Date.now()}`;
  fs.promises.writeFile(tmp, payload, { mode: 0o600 })
    .then(() => fs.promises.rename(tmp, PAIRINGS_FILE))
    .catch(() => { try { fs.unlinkSync(tmp); } catch {} })
    .finally(() => {
      saveInFlight = false;
      if (saveQueued) { saveQueued = false; savePairings(); }
    });
}
for (const sig of ['SIGTERM', 'SIGINT']) {
  process.on(sig, () => {
    try { savePairingsSync(); } catch {}
    process.exit(0);
  });
}

// Expire stale unpaired rooms (>24h idle) to bound memory & disk
setInterval(() => {
  const now = Date.now();
  let changed = false;
  for (const [tok, room] of rooms) {
    if (room.tv || room.phones.size) continue;
    const ttl = room.paired ? 180 * 86_400_000 : 24 * 3_600_000;
    if (now - room.lastSeen > ttl) {
      clearPairCode(room);
      rooms.delete(tok);
      changed = true;
    }
  }
  if (changed) savePairings();
}, 300_000).unref();

/** Simple per-key sliding window rate limiter */
const ipHits = new Map();
function allowRate(ip, bucket, maxPerWindow, windowMs = 60_000) {
  const now = Date.now();
  const key = `${bucket}:${ip}`;
  let arr = ipHits.get(key);
  if (!arr) { arr = []; ipHits.set(key, arr); }
  while (arr.length && now - arr[0] > windowMs) arr.shift();
  if (arr.length >= maxPerWindow) return false;
  arr.push(now);
  return true;
}

setInterval(() => {
  const now = Date.now();
  for (const [k, arr] of ipHits) {
    const win = k.startsWith('flag_') ? 3_600_000 : 60_000;
    while (arr.length && now - arr[0] > win) arr.shift();
    if (!arr.length) ipHits.delete(k);
  }
}, 30_000).unref();

loadPairings();

function normalizePairCode(raw) {
  if (typeof raw !== 'string') return '';
  const code = raw.replace(/[\s-]/g, '');
  return /^[A-HJ-NP-Z]{4}$/i.test(code) ? code.toUpperCase() : '';
}

function clearPairCode(room) {
  clearTimeout(room.expiryTimer);
  pairCodes.delete(room.pairCode);
  room.pairCode = '';
  room.expiryTimer = null;
}

function mintPair(room, force) {
  const now = Date.now();
  let entry = pairCodes.get(room.pairCode);
  if (force || !entry || entry.expiresAt - now <= 120_000) {
    // Leave the old code reserved until a different one has been selected.
    let code;
    for (let tries = 0; tries < 64; tries++) {
      code = '';
      for (let i = 0; i < 4; i++) code += PAIR_ALPHABET[crypto.randomInt(PAIR_ALPHABET.length)];
      if (!pairCodes.has(code)) break;
    }
    if (pairCodes.has(code)) return;
    clearPairCode(room);
    entry = { roomToken: room.token, expiresAt: now + PAIR_TTL_MS };
    pairCodes.set(code, entry);
    room.pairCode = code;
    room.expiryTimer = setTimeout(() => clearPairCode(room), PAIR_TTL_MS).unref();
  }
  room.tv.sendJson({ type: 'pair_code', code: room.pairCode, url: PUBLIC_ORIGIN + '/p/' + room.pairCode,
    expires_in_s: Math.ceil((entry.expiresAt - now) / 1000), expires_at_ms: entry.expiresAt });
}

function normalizeIpKey(ip) {
  if (isIP(ip) === 4) return ip;
  if (isIP(ip) === 6 && !ip.includes('%')) {
    // Expand IPv6 and bucket by /64 prefix to block /64 rate-limit rotation.
    const clean = ip.toLowerCase();
    const [head, tail = ''] = clean.split('::');
    const h = head ? head.split(':') : [];
    const t = tail ? tail.split(':') : [];
    const full = clean.includes('::')
      ? [...h, ...Array(Math.max(0, 8 - h.length - t.length)).fill('0'), ...t]
      : h;
    if (full.length === 8) return full.slice(0, 4).map((x) => x.padStart(4, '0')).join(':') + '::/64';
    return new URL('http://[' + ip + ']').hostname;
  }
  return '';
}

function clientIp(req) {
  const peer = req.socket.remoteAddress;
  // Only the local reverse proxy may supply the client IP. Ignore any earlier, client-supplied hops.
  if (peer === '127.0.0.1' || peer === '::1' || peer === '::ffff:127.0.0.1') {
    const ip = req.headers['x-forwarded-for']?.split(',').pop().trim();
    const norm = ip ? normalizeIpKey(ip) : '';
    if (norm) return norm;
  }
  return normalizeIpKey(peer || '') || peer || 'unknown';
}

/** Minimal, zero-dependency RFC 6455 WebSocket wrapper over Node net.Socket */
class WsConn {
  constructor(socket, onMessage, onClose) {
    this.socket = socket;
    this.onMessage = onMessage;
    this.onClose = onClose;
    this.closed = false;
    this.buf = Buffer.alloc(0);
    this.lastPong = Date.now();
    this.watching = true;

    socket.setNoDelay(true);
    socket.on('data', (chunk) => this._onData(chunk));
    // Android may close TLS without sending a WebSocket close frame. An upgraded
    // HTTP socket can otherwise stay half-open until the next keepalive.
    socket.on('end', () => { this._cleanup(); socket.end(); });
    socket.on('close', () => this._cleanup());
    socket.on('error', () => this._cleanup());
  }

  _onData(chunk) {
    if (this.closed) return;
    if (this.buf.length + chunk.length > MAX_FRAME_BYTES * 2) {
      this.close(1009, 'Message too big');
      return;
    }
    this.buf = Buffer.concat([this.buf, chunk]);
    while (!this.closed && this.buf.length >= 2) {
      const b0 = this.buf[0];
      const b1 = this.buf[1];
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let len = b1 & 0x7f;
      let off = 2;
      if (len === 126) {
        if (this.buf.length < 4) return;
        len = this.buf.readUInt16BE(2);
        off = 4;
      } else if (len === 127) {
        if (this.buf.length < 10) return;
        const hi = this.buf.readUInt32BE(2);
        const lo = this.buf.readUInt32BE(6);
        if (hi > 0 || lo > MAX_FRAME_BYTES) { this.close(1009, 'Too large'); return; }
        len = lo;
        off = 10;
      }
      if (len > MAX_FRAME_BYTES) { this.close(1009, 'Too large'); return; }
      const total = off + (masked ? 4 : 0) + len;
      if (this.buf.length < total) return;

      let payload;
      if (masked) {
        const mask = this.buf.subarray(off, off + 4);
        payload = Buffer.allocUnsafe(len);
        const src = this.buf.subarray(off + 4, total);
        for (let i = 0; i < len; i++) payload[i] = src[i] ^ mask[i & 3];
      } else {
        payload = Buffer.from(this.buf.subarray(off, total));
      }
      this.buf = this.buf.subarray(total);

      if (opcode === 0x8) { // close
        this.close(1000, 'bye');
        return;
      } else if (opcode === 0x9) { // ping
        this._sendFrame(0xA, payload);
      } else if (opcode === 0xA) { // pong
        this.lastPong = Date.now();
      } else if (opcode === 0x1) { // text
        this.lastPong = Date.now();
        try {
          this.onMessage(payload.toString('utf8'));
        } catch { /* ignore bad handler */ }
      }
    }
  }

  _sendFrame(opcode, payloadBuf) {
    if (this.closed || this.socket.destroyed) return;
    const len = payloadBuf.length;
    let header;
    if (len < 126) {
      header = Buffer.alloc(2);
      header[0] = 0x80 | opcode;
      header[1] = len;
    } else if (len < 65536) {
      header = Buffer.alloc(4);
      header[0] = 0x80 | opcode;
      header[1] = 126;
      header.writeUInt16BE(len, 2);
    } else {
      return;
    }
    try {
      this.socket.write(Buffer.concat([header, payloadBuf]));
    } catch {
      this._cleanup();
    }
  }

  sendJson(obj) {
    if (this.closed || this.socket.destroyed) return;
    if (this.socket.writableLength > MAX_BACKPRESSURE_BYTES) {
      this.close(1008, 'Slow consumer');
      return;
    }
    let text;
    try { text = JSON.stringify(obj); } catch { return; }
    this._sendFrame(0x1, Buffer.from(text, 'utf8'));
  }

  ping() {
    this._sendFrame(0x9, Buffer.alloc(0));
  }

  close(code = 1000, reason = '') {
    if (this.closed) return;
    const r = Buffer.from(reason, 'utf8').subarray(0, 60);
    const p = Buffer.alloc(2 + r.length);
    p.writeUInt16BE(code, 0);
    r.copy(p, 2);
    this._sendFrame(0x8, p);
    this._cleanup();
    try { this.socket.end(); } catch { /* ignore */ }
  }

  _cleanup() {
    if (this.closed) return;
    this.closed = true;
    try { this.onClose(); } catch { /* ignore */ }
  }
}

function upgradeToWs(req, socket, onMessage, onClose) {
  const key = req.headers['sec-websocket-key'];
  if (!key || typeof key !== 'string') {
    socket.write('HTTP/1.1 400 Bad Request\r\n\r\n');
    socket.destroy();
    return null;
  }
  const accept = crypto.createHash('sha1').update(key + WS_GUID).digest('base64');
  socket.write(
    'HTTP/1.1 101 Switching Protocols\r\n' +
    'Upgrade: websocket\r\n' +
    'Connection: Upgrade\r\n' +
    `Sec-WebSocket-Accept: ${accept}\r\n\r\n`
  );
  return new WsConn(socket, onMessage, onClose);
}

// Keepalive ping loop
setInterval(() => {
  const now = Date.now();
  for (const room of rooms.values()) {
    if (room.tv) {
      if (now - room.tv.lastPong > 75_000) room.tv.close(1001, 'Ping timeout');
      else room.tv.ping();
    }
    for (const p of room.phones) {
      if (now - p.lastPong > 75_000) p.close(1001, 'Ping timeout');
      else p.ping();
    }
  }
}, 25_000).unref();

function broadcastToPhones(room, msg) {
  for (const p of room.phones) p.sendJson(msg);
}

function tvAnswering(room) {
  return !!room.tv && room.misses < 2;
}

function shareStatus(room, status) {
  room.lastStatus = status;
  room.misses = 0;
  broadcastToPhones(room, { type: 'status', connected: true, data: status });
  maybeNudgeUpdate(room);
}

let latestRelease = null;
let lastManifestMtime = 0;

function readReleaseManifest() {
  if (!RELEASE_MANIFEST_FILE) return false;
  try {
    const st = fs.statSync(RELEASE_MANIFEST_FILE);
    if (st.mtimeMs === lastManifestMtime && latestRelease) return false;
    const data = JSON.parse(fs.readFileSync(RELEASE_MANIFEST_FILE, 'utf8'));
    const apk = data?.apk, models = data?.models;
    if (!apk?.version_name || !Number.isSafeInteger(apk.version_code) || !models?.version) return false;
    lastManifestMtime = st.mtimeMs;
    const key = `${apk.version_code}:${apk.version_name}:${models.version}`;
    if (latestRelease?.key === key) return false;
    latestRelease = { key, apkVersion: String(apk.version_name), modelsVersion: String(models.version) };
    return true;
  } catch {
    return false;
  }
}

function maybeNudgeUpdate(room) {
  if (!latestRelease || !room.tv || room.tv.closed || room.nudgedRelease === latestRelease.key) return;
  const s = room.lastStatus;
  if (!s) return;
  if (s.version === latestRelease.apkVersion && s.models_version === latestRelease.modelsVersion) {
    room.nudgedRelease = latestRelease.key;
    return;
  }
  if (s.awake !== true || s.dimmed || s.service_connected === false) return;
  if ((s.update_state !== 'idle' && s.update_state !== 'error') || s.update_status === 'Updates disabled') return;
  if (room.nudgeTimer) return;
  const targetKey = latestRelease.key;
  const waitMs = RELEASE_JITTER_MS ? Math.floor(Math.random() * RELEASE_JITTER_MS) : 0;
  room.nudgeTimer = setTimeout(() => {
    room.nudgeTimer = null;
    if (!latestRelease || latestRelease.key !== targetKey || !room.tv || room.tv.closed) return;
    const cur = room.lastStatus;
    if (!cur || cur.awake !== true || cur.dimmed || cur.service_connected === false) return;
    if (cur.version === latestRelease.apkVersion && cur.models_version === latestRelease.modelsVersion) {
      room.nudgedRelease = targetKey;
      return;
    }
    if (room.pending.size) return;
    room.nudgedRelease = targetKey;
    // Zero-trust nudge: relay sends no URLs or payloads; TV verifies latest.json against its own release key.
    sendTvCommand(room, 'check_update', {});
  }, waitMs);
  room.nudgeTimer.unref?.();
}

function scheduleStatusProbe(room) {
  if (!latestRelease || !room.tv || room.tv.closed || room.nudgedRelease === latestRelease.key || room.nudgeTimer) return;
  const targetKey = latestRelease.key;
  const waitMs = RELEASE_JITTER_MS ? Math.floor(Math.random() * RELEASE_JITTER_MS) : 0;
  room.nudgeTimer = setTimeout(() => {
    room.nudgeTimer = null;
    if (!latestRelease || latestRelease.key !== targetKey || !room.tv || room.tv.closed || room.pending.size) return;
    if (room.lastStatus) maybeNudgeUpdate(room);
    else sendTvCommand(room, 'get_status', {});
  }, waitMs);
  room.nudgeTimer.unref?.();
}

function pollReleaseManifest() {
  if (!readReleaseManifest()) return;
  for (const room of rooms.values()) {
    if (!room.tv || room.tv.closed || room.nudgedRelease === latestRelease.key) continue;
    if (room.lastStatus) maybeNudgeUpdate(room);
    else scheduleStatusProbe(room);
  }
}

if (RELEASE_MANIFEST_FILE) {
  readReleaseManifest();
  setInterval(pollReleaseManifest, RELEASE_POLL_MS).unref();
}

// One poll per room keeps every open phone live, however many there are, without spending anyone's
// command budget. It stops as soon as no phone is on screen, and waits while the TV is busy with a
// command. TVs answer in order and most replies already include fresh status.
setInterval(() => {
  for (const room of rooms.values()) {
    if (!room.tv || room.pending.size || ![...room.phones].some((p) => p.watching)) continue;
    sendTvCommand(room, 'get_status', {}).then((res) => {
      // A TV that lost power leaves its socket open for a minute. Two silent polls are enough to say so.
      if (!res.ok && room.tv && ++room.misses === 2) broadcastToPhones(room, { type: 'tv_online', connected: false });
    });
  }
}, LIVE_POLL_MS).unref();

function sendTvCommand(room, action, body) {
  return new Promise((resolve) => {
    if (!room || !room.tv || room.tv.closed) {
      resolve({ ok: false, error: 'TV is offline' });
      return;
    }
    const id = crypto.randomBytes(6).toString('hex');
    const timer = setTimeout(() => {
      room.pending.delete(id);
      resolve({ ok: false, error: 'TV timed out' });
    }, SLOW_ACTIONS.get(action) || 5000);
    let tvName = '';
    if (action === 'flag_moment') {
      const name = typeof body?.tv_name === 'string' ? body.tv_name.trim() : '';
      if (!name.includes(room.token) && (!room.pairCode || normalizePairCode(name) !== room.pairCode)) {
        tvName = name.slice(0, 24);
      }
      body = {
        kind: typeof body?.kind === 'string' ? body.kind.slice(0, 32) : 'auto',
        note: typeof body?.note === 'string' ? body.note.slice(0, 512) : '',
      };
    }
    room.pending.set(id, { resolve, timer, action, tvName });
    room.tv.sendJson({ type: 'cmd', id, action, body: body || {} });
  });
}

function handleTvWs(req, socket) {
  const ip = clientIp(req);
  if (!allowRate(ip, 'tv_ws', 60) || !trackSocket(ip, socket)) {
    socket.write('HTTP/1.1 429 Too Many Requests\r\n\r\n');
    socket.destroy();
    return;
  }
  let boundRoom = null;
  let helloTimer = null;
  const conn = upgradeToWs(req, socket, (raw) => {
    let msg;
    try { msg = JSON.parse(raw); } catch { return; }
    if (!isPlainObject(msg)) return;

    if (msg.type === 'hello') {
      if (boundRoom || 'code' in msg || typeof msg.secret !== 'string' || msg.secret.length < 16 ||
          msg.secret.length > 64 || (msg.token != null && msg.token !== '' &&
          (typeof msg.token !== 'string' || !ROOM_TOKEN.test(msg.token)))) {
        conn.close(1008, 'Invalid TV credentials');
        return;
      }
      const secretHash = hashSecret(msg.secret);
      let room = rooms.get(msg.token);
      if (room && !sameHash(room.secretHash, secretHash)) {
        conn.close(1008, 'Invalid TV credentials');
        return;
      }
      if (!room) {
        if (rooms.size >= MAX_ROOMS || !allowRate(ip, 'new_room', 30)) {
          conn.close(1013, 'Try again later');
          return;
        }
        // The relay alone assigns tokens, even when a TV's saved room is missing.
        let token;
        do { token = crypto.randomBytes(16).toString('base64url'); } while (rooms.has(token));
        room = newRoom(token, secretHash, false);
        rooms.set(token, room);
        savePairings();
      }
      clearTimeout(helloTimer);
      helloTimer = null;
      if (room.tv) {
        const prev = room.tv;
        room.tv = null;
        prev._cleanup();
        try { prev.socket.destroy(); } catch {}
      }
      room.tv = conn;
      room.lastSeen = Date.now();
      room.misses = 0;
      boundRoom = room;
      conn.sendJson({ type: 'ready', token: room.token, url: PUBLIC_ORIGIN + '/r/' + room.token });
      broadcastToPhones(room, { type: 'tv_online', connected: true });
      if (latestRelease && room.nudgedRelease !== latestRelease.key) scheduleStatusProbe(room);
      return;
    }

    if (!boundRoom || boundRoom.tv !== conn) return;
    boundRoom.lastSeen = Date.now();
    if (msg.type === 'mint_pair') {
      mintPair(boundRoom, msg.force === true);
    } else if (msg.type === 'lan_flag') {
      // LAN taps reach the TV directly, without a pending phone command.
      if (allowRate(ip, 'lan_flag', 20) &&
          allowRate(boundRoom.token, 'flag_room', ROOM_FLAG_MAX_PER_HOUR, 3_600_000) &&
          allowRate('global', 'flag_global', GLOBAL_FLAG_MAX_PER_HOUR, 3_600_000) &&
          validFlag(msg.report)) {
        void forwardFlag(msg.report);
      }
    } else if (msg.type === 'status' && msg.data) {
      shareStatus(boundRoom, msg.data);
    } else if (msg.type === 'res' && typeof msg.id === 'string') {
      const p = boundRoom.pending.get(msg.id);
      if (p) {
        clearTimeout(p.timer);
        boundRoom.pending.delete(msg.id);
        if (p.action === 'flag_moment') {
          const r = msg.report;
          if (!msg.ok || !validFlag(r)) {
            p.resolve({ ok: false, error: msg.error || 'Invalid flag report' });
            return;
          }
          if (p.tvName) r.tv_name = p.tvName;
          p.resolve({ ok: true, flag_id: r.id, kind: r.kind, ts_utc_ms: r.ts_utc_ms });
          if (allowRate(boundRoom.token, 'flag_room', ROOM_FLAG_MAX_PER_HOUR, 3_600_000) &&
              allowRate('global', 'flag_global', GLOBAL_FLAG_MAX_PER_HOUR, 3_600_000)) {
            setImmediate(() => forwardFlag(r));
          }
          return;
        }
        if (msg.status) shareStatus(boundRoom, msg.status);
        const reply = { ok: !!msg.ok, error: msg.error || null, status: msg.status || boundRoom.lastStatus, diag: msg.diag || null };
        for (const field of REPLY_FIELDS) if (msg[field] !== undefined) reply[field] = msg[field];
        p.resolve(reply);
      }
    }
  }, () => {
    clearTimeout(helloTimer);
    helloTimer = null;
    if (boundRoom && boundRoom.tv === conn) {
      boundRoom.tv = null;
      boundRoom.lastStatus = null;
      clearTimeout(boundRoom.nudgeTimer);
      boundRoom.nudgeTimer = null;
      clearPairCode(boundRoom);
      for (const [id, p] of boundRoom.pending) {
        clearTimeout(p.timer);
        p.resolve({ ok: false, error: 'TV disconnected' });
      }
      boundRoom.pending.clear();
      broadcastToPhones(boundRoom, { type: 'tv_online', connected: false });
    }
  });
  if (!conn) return;
  helloTimer = setTimeout(() => {
    if (!boundRoom && !conn.closed) {
      conn.close(1008, 'Hello timeout');
      try { socket.destroy(); } catch {}
    }
  }, HELLO_TIMEOUT_MS);
  helloTimer.unref?.();
}

function handlePhoneWs(req, socket, token) {
  const ip = clientIp(req);
  const room = rooms.get(token);
  if (!room) {
    socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
    socket.destroy();
    return;
  }
  if (room.phones.size >= MAX_PHONES_PER_ROOM || !allowRate(ip, 'phone_ws', 60) || !trackSocket(ip, socket)) {
    socket.write('HTTP/1.1 429 Too Many Requests\r\n\r\n');
    socket.destroy();
    return;
  }
  const conn = upgradeToWs(req, socket, async (raw) => {
    try {
      if (raw.length > MAX_PHONE_FRAME_BYTES) return;
      let msg;
      try { msg = JSON.parse(raw); } catch { return; }
      if (!isPlainObject(msg) || !withinDepth(msg, 8)) return;
      if (msg.type === 'watch') {
        conn.watching = msg.on !== false;
        return;
      }
      if (msg.type !== 'cmd' || typeof msg.action !== 'string' || msg.action.length > 64) return;
      if (!allowRate(ip, 'phone_cmd', 120)) {
        conn.sendJson({ type: 'res', id: typeof msg.id === 'string' ? msg.id : '', ok: false, error: 'Rate limited' });
        return;
      }
      const res = await sendTvCommand(room, msg.action, msg.params ?? msg.body);
      conn.sendJson({ type: 'res', id: typeof msg.id === 'string' ? msg.id : '', ...res });
    } catch {
      /* never crash relay on malformed phone frames */
    }
  }, () => {
    room.phones.delete(conn);
  });
  if (!conn) return;
  room.paired = true;
  room.lastSeen = Date.now();
  room.phones.add(conn);
  conn.sendJson({ type: 'status', connected: tvAnswering(room), data: room.lastStatus });
  if (room.tv) {
    // Request a fresh live snapshot immediately
    sendTvCommand(room, 'get_status', {}).then((res) => {
      if (res.ok && res.status && !conn.closed) {
        conn.sendJson({ type: 'status', connected: true, data: res.status });
      }
    }).catch(() => {});
  }
}

function exchangePairCode(req, res, ip, path) {
  const scan = req.method === 'GET';
  const fail = (status, error, page) => {
    if (scan) return sendPage(req, res, status, page);
    res.writeHead(status, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: false, error }));
  };
  if (!allowRate(ip, 'pair', 8)) {
    res.setHeader('Retry-After', '60');
    return fail(429, RATE_MESSAGE, RATE_PAGE);
  }
  const exchange = (raw) => {
    const norm = normalizePairCode(raw);
    const entry = norm ? pairCodes.get(norm) : null;
    if (!entry || entry.expiresAt <= Date.now()) {
      if (!allowRate('global', 'pair_miss', 120)) {
        res.setHeader('Retry-After', '60');
        return fail(429, RATE_MESSAGE, RATE_PAGE);
      }
      return fail(404, EXPIRED_MESSAGE, EXPIRED_PAGE);
    }
    const token = entry.roomToken;
    const room = rooms.get(token);
    if (room) {
      // Single-use pairing code: revoke on redemption so guessed/leaked codes cannot be replayed.
      clearPairCode(room);
      room.paired = true;
      room.lastSeen = Date.now();
    } else {
      pairCodes.delete(norm);
    }
    const url = '/r/' + token;
    if (scan) {
      res.writeHead(302, { Location: url });
      res.end();
    } else {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, url, token }));
    }
  };
  if (scan) {
    let code;
    try { code = decodeURIComponent(path.slice(3)); } catch { /* malformed escape */ }
    return exchange(code);
  }
  let body = '';
  req.setEncoding('utf8');
  req.on('data', (chunk) => { if (body.length <= 1024) body += chunk; });
  req.on('end', () => {
    let code;
    try {
      if (body.length <= 1024) {
        const parsed = JSON.parse(body);
        if (isPlainObject(parsed)) code = parsed.code;
      }
    } catch { /* invalid JSON */ }
    exchange(code);
  });
}

const server = http.createServer((req, res) => {
  const isHead = req.method === 'HEAD';
  const ip = clientIp(req);
  let urlObj;
  try {
    urlObj = new URL(req.url || '/', PUBLIC_ORIGIN);
  } catch {
    res.writeHead(400, { 'Content-Type': 'text/plain' });
    res.end('Bad request');
    return;
  }
  const path = urlObj.pathname;

  // Never let HEAD link-preview bots redeem /p/CODE links.
  if (isHead && path.startsWith('/p/')) {
    res.writeHead(405, { Allow: 'GET' });
    res.end();
    return;
  }
  if (isHead) req.method = 'GET';

  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Cache-Control', 'no-store');

  if (req.method === 'GET' && ((ONEST && path === '/onest.woff2') || path === '/prism.svg')) {
    const font = path === '/onest.woff2', asset = font ? ONEST : ICON;
    res.writeHead(200, { 'Content-Type': font ? 'font/woff2' : 'image/svg+xml', 'Content-Length': asset.length,
      'Cache-Control': font && req.url === FONT_URL ? 'public, max-age=31536000, immutable' : 'public, max-age=86400' });
    res.end(asset);
    return;
  }

  if (req.method === 'GET' && (path === SUPPORT_URL || path === VIZ_URL)) {
    res.setHeader('Cache-Control', 'public, max-age=31536000, immutable');
    sendPage(req, res, 200, path === VIZ_URL ? VIZ : SUPPORT, 'text/javascript');
    return;
  }

  if (req.method === 'GET' && path === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, rooms: rooms.size }));
    return;
  }

  if (req.method === 'GET' && (path === '/apple-touch-icon.png' || path === '/apple-touch-icon-precomposed.png')) {
    if (APPLE_ICON_PNG) {
      res.writeHead(200, { 'Content-Type': 'image/png', 'Cache-Control': 'public, max-age=86400', 'Content-Length': APPLE_ICON_PNG.length });
      res.end(APPLE_ICON_PNG);
      return;
    }
  }

  if (req.method === 'GET' && path === '/icon-512.png') {
    if (ICON_512_PNG) {
      res.writeHead(200, { 'Content-Type': 'image/png', 'Cache-Control': 'public, max-age=86400', 'Content-Length': ICON_512_PNG.length });
      res.end(ICON_512_PNG);
      return;
    }
  }

  if (req.method === 'GET' && path === '/manifest.webmanifest') {
    res.writeHead(200, { 'Content-Type': 'application/manifest+json; charset=utf-8', 'Cache-Control': 'public, max-age=3600' });
    res.end(MANIFEST_JSON);
    return;
  }

  if (req.method === 'GET' && path === '/') {
    sendPage(req, res, 200, LANDING_HTML);
    return;
  }

  if ((req.method === 'GET' && path.startsWith('/p/')) ||
      (req.method === 'POST' && (path === '/api/pair' || path === '/pair'))) {
    return exchangePairCode(req, res, ip, path);
  }

  if (req.method === 'GET' && path.startsWith('/r/')) {
    const room = rooms.get(path.slice(3));
    sendPage(req, res, room ? 200 : 404, room ? REMOTE_HTML : NOT_FOUND_HTML);
    return;
  }

  const apiMatch = path.match(/^\/api\/r\/([^/]+)\/cmd$/);
  if (req.method === 'POST' && apiMatch) {
    if (!allowRate(ip, 'phone_cmd', 120)) {
      res.writeHead(429, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'Rate limited' }));
      return;
    }
    const room = rooms.get(apiMatch[1]);
    if (!room) {
      res.writeHead(404, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'TV session not found' }));
      return;
    }
    let body = '';
    let tooLarge = false;
    req.setEncoding('utf8');
    req.on('data', (c) => {
      body += c;
      if (body.length > MAX_PHONE_FRAME_BYTES) {
        tooLarge = true;
        res.writeHead(413, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, error: 'Payload too large' }));
        req.destroy();
      }
    });
    req.on('end', async () => {
      if (tooLarge || res.writableEnded) return;
      try {
        let parsed = {};
        try { parsed = JSON.parse(body || '{}'); } catch {
          res.writeHead(400, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: 'Invalid JSON' }));
          return;
        }
        if (!isPlainObject(parsed) || !withinDepth(parsed, 8)) {
          res.writeHead(400, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: 'Invalid request body' }));
          return;
        }
        const action = typeof parsed.action === 'string' && parsed.action.length <= 64 ? parsed.action : '';
        if (!action) {
          res.writeHead(400, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: 'Missing action' }));
          return;
        }
        const out = await sendTvCommand(room, action, parsed.params ?? parsed.body);
        res.writeHead(out.ok ? 200 : 502, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify(out));
      } catch {
        if (!res.writableEnded) {
          res.writeHead(500, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: 'Internal error' }));
        }
      }
    });
    return;
  }

  res.writeHead(404, { 'Content-Type': 'text/plain' });
  res.end('Not found');
});

server.on('upgrade', (req, socket) => {
  let urlObj;
  try {
    urlObj = new URL(req.url || '/', PUBLIC_ORIGIN);
  } catch {
    socket.write('HTTP/1.1 400 Bad Request\r\n\r\n');
    socket.destroy();
    return;
  }
  if (urlObj.pathname === '/ws/tv') {
    handleTvWs(req, socket);
  } else if (urlObj.pathname.startsWith('/ws/phone/')) {
    handlePhoneWs(req, socket, urlObj.pathname.slice('/ws/phone/'.length));
  } else {
    socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
    socket.destroy();
  }
});

/** Pages are fixed text, so they are compressed once here and a phone gets the whole remote in one round trip. */
function page(html) {
  // The inline scripts and styles use standalone comment lines. Keep them out of the first TCP window.
  html = html.replace(/^[ \t]*(?:\/\/[^\n]*|\/\*[^\n]*\*\/)[ \t]*\n/gm, '');
  // These fixed scripts use quoted strings and simple regex literals. Leave both intact.
  html = html.replace(/<script>([\s\S]*?)<\/script>/g, script =>
    script.replace(/'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|\/(?:\\.|[^/\\\n])+\/| ?([=,:;{}()<>?!|&]) ?/g, (part, op) => op || part));
  // Trim indentation and join complete statements, tag boundaries and CSS rules.
  const raw = Buffer.from(html.replace(/^ +/gm, '').replace(/([;{}>])\n+/g, '$1'), 'utf8');
  return compress(raw);
}

function compress(raw) {
  return { raw, br: zlib.brotliCompressSync(raw, { params: {
    [zlib.constants.BROTLI_PARAM_MODE]: zlib.constants.BROTLI_MODE_TEXT,
    [zlib.constants.BROTLI_PARAM_SIZE_HINT]: raw.length
  } }), gzip: zlib.gzipSync(raw, { level: 9 }) };
}

function sendPage(req, res, status, body, type = 'text/html') {
  const accepts = String(req.headers['accept-encoding'] || '');
  const coding = /\bbr\b/.test(accepts) ? 'br' : /\bgzip\b/.test(accepts) ? 'gzip' : null;
  const payload = coding ? body[coding] : body.raw;
  const headers = {
    'Content-Type': type + '; charset=utf-8',
    'Content-Length': payload.length,
    'Vary': 'Accept-Encoding',
    // Nothing on these pages comes from another origin, and no other site may frame the remote.
    'Content-Security-Policy': "default-src 'self' 'unsafe-inline' data:; connect-src 'self' ws: wss:; frame-ancestors 'none'; base-uri 'none'",
  };
  if (coding) headers['Content-Encoding'] = coding;
  res.writeHead(status, headers);
  res.end(payload);
}

const FACETS = '<path d="M32 10 13 52h8.5L32 27.5 42.5 52H51L32 10z" fill="#f4f6fa"/><path d="M25 35h14l-11 11h13v5H21l11-11H25z" fill="#84b7f9"/>';
const MARK = `<svg viewBox="0 0 64 64" aria-hidden="true"><rect x="1" y="1" width="62" height="62" rx="12" fill="#0c1018" stroke="#48525b"/>${FACETS}</svg>`;
const PRISM = `<svg viewBox="10 9 44 44" aria-hidden="true">${FACETS}</svg>`;
const MOON = 'M20.8 14.4A9 9 0 0 1 9.6 3.2a9 9 0 1 0 11.2 11.2Z';
function icon(d) {
  return `<svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="${d}"/></svg>`;
}
const ICON = Buffer.from(MARK.replace('aria-hidden="true"', 'xmlns="http://www.w3.org/2000/svg"'));
// Latin Onest, weights 400–600 with kerning and tabular figures. See onest-OFL.txt.
const FONT_URL = '/onest.woff2?v=1';
function optionalAsset(name) {
  try { return fs.readFileSync(new URL(name, import.meta.url)); } catch { return null; }
}
const ONEST = optionalAsset('./onest.woff2');
const APPLE_ICON_PNG = optionalAsset('./apple-touch-icon.png');
const ICON_512_PNG = optionalAsset('./icon-512.png');

const MANIFEST_JSON = JSON.stringify({
  name: 'Snooze Remote', short_name: 'Snooze Remote', display: 'standalone', scope: '/',
  background_color: '#0e1215', theme_color: '#0e1215',
  icons: [
    { src: '/apple-touch-icon.png?v=5', sizes: '180x180', type: 'image/png' },
    ...['any', 'maskable'].map(purpose => ({ src: '/icon-512.png?v=5', sizes: '512x512', type: 'image/png', purpose }))
  ]
});

const HEAD = String.raw`<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#0e1215"><meta name="color-scheme" content="dark">
<meta name="description" content="AdSnooze TV remote"><meta name="robots" content="noindex"><meta name="format-detection" content="telephone=no">
<meta name="apple-mobile-web-app-capable" content="yes"><meta name="apple-mobile-web-app-title" content="Snooze Remote">
<meta name="apple-mobile-web-app-status-bar-style" content="black">
${ONEST ? `<link rel="preload" href="${FONT_URL}" as="font" type="font/woff2" crossorigin>` : ''}
<link rel="apple-touch-icon" sizes="180x180" href="/apple-touch-icon.png?v=5">
<link rel="manifest" href="/manifest.webmanifest?v=5">
<link rel="icon" href="/prism.svg">
<style>

${ONEST ? `@font-face{font-family:Onest;src:url("${FONT_URL}") format("woff2");font-weight:400 600;font-display:swap}` : ''}
@font-face{font-family:"Onest Fallback";src:local("Arial");font-weight:400 499;size-adjust:104.42%;ascent-override:92.89%;descent-override:29.21%;line-gap-override:0%}
@font-face{font-family:"Onest Fallback";src:local("Arial Bold");font-weight:500 700;size-adjust:99.53%;ascent-override:97.46%;descent-override:30.64%;line-gap-override:0%}
@font-face{font-family:"Android Fallback";src:local("Roboto"),local("Roboto Regular");font-weight:400 499;size-adjust:105.93%;ascent-override:91.57%;descent-override:28.79%;line-gap-override:0%}
@font-face{font-family:"Android Fallback";src:local("Roboto Bold"),local("Roboto-Bold"),local("Roboto");font-weight:500 700;size-adjust:105.71%;ascent-override:91.76%;descent-override:28.85%;line-gap-override:0%}
:root{
 color-scheme:dark;--bg:#0e1215;--card:#161b1f;--control:#252d34;--press:#2f3941;--well:#0a0d10;--line:#272c2f;
 --text:#e2e9ee;--sub:#9ba3a8;--on:#84b7f9;--set:#3f6da6;--ink:#0b1117;--warn:#f08c45;--glass:#18222b;--black:#050607;
 --rail:#333e48;--rim:#2c343b;--selected:#4c6275;--placeholder:#6a7177;
 --sleep:#586a80;--veil:#0009
}
*{box-sizing:border-box;margin:0;-webkit-tap-highlight-color:transparent;scrollbar-width:thin;scrollbar-color:var(--press) transparent}
[hidden]{display:none!important}
html,body,dialog{background:var(--bg);color:var(--text);font:400 16px/22px Onest,"Onest Fallback","Android Fallback",system-ui,sans-serif;letter-spacing:0;word-spacing:.02em;overflow-wrap:anywhere;-webkit-font-smoothing:antialiased;-moz-osx-font-smoothing:grayscale}
::selection{background:var(--text);color:var(--ink)}
button,input{background:none;color:inherit;font:inherit;word-spacing:inherit;min-width:0;min-height:44px;padding:0;border:0;border-radius:14px;caret-color:var(--on)}
button,b{font-weight:500}
button{cursor:pointer;touch-action:manipulation}
button:active:enabled{transform:translateY(1px);opacity:.8}
button:disabled,fieldset:disabled{cursor:default}
.away fieldset:disabled,body:not(.boot) button:disabled{color:var(--sub)}
:focus-visible{outline:2px solid var(--on);outline-offset:2px}
input:not([type=range]){width:100%;padding:12px 16px;background:var(--glass)}
input::placeholder,small,p,h2{color:var(--sub);opacity:1}
small{display:block;font-size:13px;line-height:18px;font-weight:400}
h1,dialog h2{font-size:20px;line-height:26px;font-weight:600;letter-spacing:-.02em;color:var(--text)}
h2,#now small,#link,.mark,#flag{font-size:14px;line-height:20px;font-weight:500}
h2{margin:28px 0 10px}
h2:first-child{margin-top:0}
.row,.grouping{display:flex;align-items:center;gap:12px;justify-content:space-between;text-align:left}
.row{padding:12px 0;min-height:56px;width:100%;font-weight:400}
.row:has(small){min-height:64px}
.row+.row{border-top:1px solid var(--line);border-radius:0}
form{display:grid;gap:12px}
.mc::placeholder{color:var(--placeholder)}
.mc:focus::placeholder{opacity:0}
form input.mc{font-size:44px;line-height:1.2;font-weight:500;text-align:center;letter-spacing:.24em;text-indent:.24em}
.mc,#darkV,output,#percent{font-variant-numeric:tabular-nums}
.main,.main:disabled{background:var(--text);color:var(--ink);min-height:52px}
.main:disabled{opacity:.65}
#pairError,.warn{color:var(--warn)}
#pairError:empty{display:none}
.group,dialog{background:var(--card);border:1px solid var(--line);border-radius:20px;padding:4px 20px}
`;

const PAIR_INPUT = 'placeholder="KMPX" maxlength="4" autocomplete="off" autocorrect="off" autocapitalize="characters" spellcheck="false" enterkeyhint="go" aria-label="Four letters shown on your TV"';
const PAIR_BUTTON = '<button class="main">Connect</button><div id="pairError" role="alert"></div>';

// Both entry points exchange the four letters before navigating or saving a TV.
const PAIR_SCRIPT = String.raw`
const TV_KEY = 'adsnooze_tvs_v2';
function loadTvs() {
  try {
    return JSON.parse(localStorage.getItem(TV_KEY) || '[]').filter(x =>
      typeof x?.token === 'string' && ${ROOM_TOKEN}.test(x.token) && typeof x.name === 'string' && x.name && !x.name.includes(x.token));
  } catch { return []; }
}
function pairForm(input, save) {
  const form = input.form, error = form.lastElementChild, button = form.querySelector('button');
  const letters = s => s.replace(/[^A-HJ-NP-Z]/gi, '').toUpperCase();
  input.oninput = () => { input.value = letters(input.value); error.textContent = ''; };
  input.onbeforeinput = e => {
    if (e.inputType !== 'insertFromPaste' || !e.cancelable) return;
    const data = e.data ?? e.dataTransfer?.getData('text');
    if (data == null) return;
    e.preventDefault();
    const code = data.replace(/[\s-]/g, '');
    input.value = code.length <= 4 ? letters(code) : '';
    error.textContent = input.value.length === 4 ? '' : 'Paste just the four letters on your TV.';
  };
  form.onsubmit = async e => {
    e.preventDefault();
    if (button.disabled) return;
    const code = input.value;
    if (code.length !== 4) { error.textContent = 'Enter the four letters on your TV.'; input.focus(); return; }
    button.disabled = true;
    try {
      const r = await fetch('/api/pair', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ code }) });
      const data = await r.json();
      if (data.ok) {
        if (save) save(data.token);
        location.href = data.url;
        return;
      }
      error.textContent = data.error;
      input.select();
    } catch { error.textContent = 'Check your connection and try again.'; }
    button.disabled = false;
  };
}
`;


const LANDING_REDIRECT = `<script id="r">try{if(location.pathname==='/'&&!location.search){const l=JSON.parse(localStorage.getItem('adsnooze_tvs_v2')||'[]');if(l[0]?.token&&${ROOM_TOKEN}.test(l[0].token))location.replace('/r/'+l[0].token)}}catch{}</script>`;
function codePage(title, message) {
  return page(HEAD + String.raw`
body{padding:calc(72px + env(safe-area-inset-top)) 16px 32px}
main{max-width:396px;margin:auto}
main svg{display:block;width:44px;height:44px}
h1{margin:24px 0 10px;font-size:28px;line-height:32px;letter-spacing:-.025em}
form{margin-top:20px}
#tvs{display:grid;gap:10px;margin-top:16px}
#tvs button{background:var(--control);color:var(--text);font-weight:600;padding:16px;border:1px solid var(--rim);border-radius:16px;min-height:58px}
.row:after{content:"›";color:var(--on);font-size:20px}
#addWrap{margin-top:24px;border-top:1px solid var(--line);padding-top:16px}
#addToggle{color:var(--sub);font-size:15px;width:100%;justify-content:flex-start}
</style><title>${title} · AdSnooze</title>${LANDING_REDIRECT}</head><body><main>
${MARK}
<h1>${title}</h1>
<div id="tvs"></div>
<div id="addWrap">
  <button id="addToggle" type="button" hidden>+ Pair another TV</button>
  <div id="pairBox">
    <p>${message}</p>
    <form id="f"><input id="c" class="mc" ${PAIR_INPUT}>${PAIR_BUTTON}</form>
  </div>
</div>
</main><footer style="max-width:396px;margin:20px auto 0;font-size:13px"><a href="https://adsnooze.tv/privacy" style="color:var(--sub);display:inline-block;padding:12px 0">Privacy &amp; Accessibility</a></footer><script>
${PAIR_SCRIPT}
pairForm(document.getElementById('c'));
const list = loadTvs(), box = document.getElementById('tvs');
if (list.length) {
  if (location.pathname === '/' && !location.search) { location.replace('/r/' + list[0].token); }
  else {
    if (location.pathname === '/') document.querySelector('h1').textContent = 'Your TVs';
    else box.before(document.querySelector('p'));
    const pb = document.getElementById('pairBox'), tog = document.getElementById('addToggle');
    pb.hidden = true;
    tog.hidden = false;
    tog.onclick = () => { tog.hidden = true; pb.hidden = false; document.getElementById('c').focus(); };
    for (const item of list) {
      const b = document.createElement('button');
      b.className = 'row';
      b.textContent = item.name;
      b.onclick = () => { location.href = '/r/' + item.token; };
      box.append(b);
    }
  }
}
</script></body></html>`);
}
const LANDING_HTML = codePage('Your phone is the remote',
  'Scan the QR code in AdSnooze on your TV or enter the four letters below it.');
const EXPIRED_MESSAGE = 'That code expired or isn’t active. Open AdSnooze on your TV for a fresh four-letter code.';
const EXPIRED_PAGE = codePage('That code expired or isn’t active', 'Open AdSnooze on your TV for a fresh four-letter code.');
const RATE_MESSAGE = 'Too many attempts. Wait a minute and try again.';
const RATE_PAGE = codePage('Too many attempts', 'Wait a minute and try again.');
const NOT_FOUND_HTML = codePage('TV link unavailable', 'Open AdSnooze on your TV and scan the QR code to reconnect.');


// Served as a static ES module. Pass helpers explicitly so the module contains no room data.
function supportPanel({$, text, make, attr, lock, buzz, delay, send, plain, toast, appName, state, live, visible}) {
  let report = '', reportBusy, checkedAt, summary = '', overall = '', lastChecks;
  let pending = false, starting = false, checking = false, checkedState;
  const verdicts = {PASS:'Everything looks good', WARN:'Works, with notes', FAIL:'Needs a fix', RUN:'Checking…'};
  const labels = {PASS:'Good', WARN:'Check', FAIL:'Fix', RUN:'Checking'};
  const start = make('button', '', 'Start Listening'), prompt = make('small', '', 'Choose Allow on your TV');
  start.id = 'start';

  // The TV can retain an APK offer even when a model update fails.
  function updateAction(s) {
    if (!['idle','available','error'].includes(s.update_state) || s.update_status === 'Updates disabled') return '';
    return s.update_available === true ? 'install' : 'checkUpdate';
  }
  function allowed(s) {
    return live() && s.awake === true && !s.dimmed && !pending && s.service_connected !== false;
  }
  function software(s) {
    const phase = s.update_state, card = $('software'), action = updateAction(s);
    if (card.hidden !== (phase === undefined)) card.hidden = phase === undefined;
    if (card.hidden) return;
    const offer = s.update_available === true, download = phase === 'downloading';
    const percent = Math.min(100, Math.max(0, Number(s.update_progress) || 0));
    const status = String(s.update_status || '').trim();
    let title = status, note = '';
    if (phase === 'idle' && (!status || status === 'Check for updates')) title = 'No update check yet';
    if (phase === 'available' && offer) note = 'Install between games. Dimming stops the download.';
    if (phase === 'error') {
      title = 'That update did not finish';
      note = 'Try again while your TV is awake and not dimmed. If it keeps failing, check its internet connection.';
    }
    if (phase === 'checking') title = 'Checking for updates…';
    if (phase === 'verifying') title = 'Verifying update…';
    if (download) {
      title = 'Downloading';
      note = 'Dimming stops the download.';
    }
    if (phase === 'ready_to_install') {
      title = 'Confirm on your TV';
      note = 'The request expires after 10 minutes.';
    }
    if (phase === 'available' && offer && !status.startsWith('Allow')) {
      title = 'AdSnooze ' + s.update_version + ' available';
    }
    if (status === 'Updates disabled') { title = status; note = ''; }
    else if (phase !== 'error' && action && (!s.awake || s.dimmed)) note = 'Available when your TV is on and not dimmed.';
    text($('version'), s.version || 'Unknown');
    text($('model'), s.models_version || 'Unknown');
    text($('update'), title);
    text($('hint'), note);
    text($('percent'), download ? percent + '%' : '');
    const bar = $('progress');
    if (bar.hidden === download) bar.hidden = !download;
    if (download && bar.getAttribute('aria-valuenow') !== String(percent)) {
      attr(bar, 'aria-valuenow', percent);
      bar.firstChild.style.width = percent + '%';
    }
    for (const button of [$('checkUpdate'), $('install')]) {
      const hide = button.id !== action;
      if (button.hidden !== hide) button.hidden = hide;
      lock(button, hide || !allowed(s));
    }
  }

  async function update(install) {
    const s = state();
    if (!allowed(s) || updateAction(s) !== (install ? 'install' : 'checkUpdate')) return;
    buzz();
    pending = true;
    software(s);
    try {
      const res = await send(install ? 'install_update' : 'check_update');
      if (!res.ok) toast(plain(res.error, 'Couldn’t start the update. Try again.'), true);
    } finally {
      pending = false;
      software(state());
    }
  }

  function details(s) {
    const tick = s.boundary_us > 0 ? (s.boundary_us / 1000).toFixed(1) + ' ms' : 'idle';
    const service = s.service_connected == null ? 'Unknown' : s.service_connected ? 'Connected' : 'Disconnected';
    text($('info'), [
      'Accessibility service: ' + service, 'Check speed: ' + tick, 'Memory alignment: ' + (s.native_pages || 'Unknown'),
      'Compatibility: ' + (verdicts[overall] || 'Unchecked'), '', summary
    ].join('\n'));
  }

  function recovery(s) {
    const usable = live() && s.awake === true && s.service_connected === true;
    const canStart = usable && s.detection_on === false;
    if (start.hidden === canStart) start.hidden = !canStart;
    lock(start, !canStart || starting);
    const waiting = usable && s.detection_on === true && !s.capture_running;
    if (prompt.hidden === waiting) prompt.hidden = !waiting;
  }
  start.onclick = async () => {
    recovery(state());
    if (start.disabled) return;
    starting = true;
    recovery(state());
    const res = await send('toggle_detection', {on:true});
    starting = false;
    if (!res.ok) toast(plain(res.error), true);
    render(state());
  };

  // A running Android probe retains its initial service result, even as live capture changes.
  const probeState = s => [s.detection_on, s.capture_running, s.service_connected, s.awake].join('/');
  function invalidate() {
    checkedState = undefined;
    checkedAt = overall = lastChecks = '';
    $('checks').replaceChildren();
    text($('checked'), '');
    text($('verdict'), verdicts.RUN);
  }
  function observe(s) {
    if (checkedState !== undefined && checkedState !== probeState(s)) {
      invalidate();
      check();
    }
  }
  function render(s) {
    observe(s);
    software(s);
    recovery(s);
    if (!$('info').hidden) details(s);
    const active = live() && s.awake !== false && s.detection_on && s.capture_running && !s.capture_blocked && s.audio_live;
    const hear = $('hear');
    text(hear.firstChild, active ? 'Hearing ' + (appName(s) || 'your TV') : (!live() || s.awake === false) ? 'TV is off'
      : s.capture_blocked ? 'This app’s sound is blocked'
      : !s.detection_on ? 'AdSnooze is off' : !s.capture_running ? 'Audio capture isn’t allowed yet' : 'Waiting for sound');
    const level = active ? Math.max(.03, Math.min(1, (s.rms_db + 60) / 60)) : 0;
    const scale = 'scaleX(' + Number(level.toFixed(3)) + ')';
    if ($('level').style.transform !== scale) $('level').style.transform = scale;
  }

  function read(id) {
    for (const [pre, button, name] of [['log','viewLog','activity log'],['info','viewInfo','TV details']]) {
      const show = pre === id && $(pre).hidden;
      $(pre).hidden = !show;
      attr($(button), 'aria-expanded', show);
      text($(button), (show ? 'Hide ' : 'Show ') + name);
    }
    $('details').hidden = $(id).hidden;
    if (id === 'info') details(state());
    if (!$(id).hidden) $('details').scrollIntoView({block:'nearest'});
    if (!$('log').hidden) $('log').scrollTop = $('log').scrollHeight;
  }

  function loadReport() {
    if (reportBusy) return reportBusy;
    lock($('reload'), true);
    reportBusy = send('get_diag', {}, 11000).then((res) => {
      reportBusy = null;
      lock($('reload'), false);
      if (!res.ok || !res.diag) {
        if (!report) { summary = plain(res.error || 'offline'); details(state()); }
        throw new Error('no report');
      }
      report = res.diag;
      const [info, log] = report.split(/\n--- Last \d+ log lines ---\n/);
      // Copy the full report, but avoid repeating Software and live status in TV details.
      summary = info.split('\n').filter(line => /^(Support Code:|Android\b|CPU ABI:|Audio Output:|Last Crash:)/.test(line)).join('\n');
      if (!$('info').hidden) details(state());
      const pre = $('log'), atEnd = pre.scrollHeight - pre.scrollTop - pre.clientHeight < 40;
      text(pre, (log || '').trim());
      if (atEnd) pre.scrollTop = pre.scrollHeight;
      return report;
    });
    return reportBusy;
  }

  async function copyReport() {
    const ready = report ? Promise.resolve(report) : loadReport();
    try {
      // Safari only allows copying inside the tap, so it gets the promise rather than the finished text.
      if (report && navigator.clipboard) await navigator.clipboard.writeText(report);
      else if (navigator.clipboard && window.ClipboardItem) await navigator.clipboard.write([new ClipboardItem({ 'text/plain': ready.then((t) => new Blob([t], { type: 'text/plain' })) })]);
      else throw new Error('no clipboard');
    } catch {
      const value = await ready.catch(() => ''), box = make('textarea', '', value);
      box.readOnly = true;
      box.style.cssText = 'position:fixed;opacity:0';
      document.body.append(box);
      box.select();
      const ok = value && document.execCommand('copy');
      box.remove();
      if (!ok) { toast(value ? 'Couldn’t copy. Copy it from TV Details.' : 'Your TV didn’t answer', true); return; }
    }
    buzz();
    text($('copy').firstElementChild, 'Copied');
    setTimeout(() => text($('copy').firstElementChild, 'Copy Support Report'), 2000);
  }

  async function check() {
    if (checking || !visible() || !live()) return;
    checking = true;
    checkedState = probeState(state());
    checkedAt = '';
    lock($('recheck'), true);
    try {
      let res = await send('run_compat');
      while (true) {
        if (checkedState !== probeState(state())) { invalidate(); return; }
        if (!res.ok || !res.compat) break;
        drawChecks(res.compat);
        if (!res.compat.running) return;
        await delay(800);
        if (!visible() || !live() || checkedState === undefined) return;
        res = await send('get_compat');
      }
      overall = lastChecks = '';
      text($('checked'), '');
      text($('verdict'), 'Check unavailable');
      text($('checks'), plain(res.error || 'invalid remote'));
    } finally {
      checking = false;
      lock($('recheck'), false);
      if (checkedState === undefined) check();
    }
  }
  function drawChecks(c) {
    const s = state();
    recovery(s);
    // The service can still report the previous capture while it is shutting down.
    const stale = (!s.detection_on || !s.capture_running) && c.checks[0]?.detail === 'AdSnooze is on and listening to this TV.';
    overall = stale ? '' : c.overall;
    text($('verdict'), stale ? 'Check again' : verdicts[overall] || 'Compatibility');
    const snapshot = JSON.stringify(c.checks);
    if (snapshot !== lastChecks) {
      lastChecks = snapshot;
      $('checks').replaceChildren(...c.checks.map((x,i) => {
        const row = make('div','row stack');
        if (stale && (i === 0 || i === 3)) {
          row.append(make('span','',x.title), make('small','','Check again when listening starts.'));
          if (i === 0) row.append(start, prompt);
          return row;
        }
        row.append(make('b','mark' + (['WARN','FAIL'].includes(x.state) ? ' warn' : ''),labels[x.state] || x.state),
          make('span','',x.title), make('small','',x.detail));
        // The native app's standby fix refers to a TV-only button below that row.
        if (x.fix && !(i === 0 && !prompt.hidden) &&
            !(i === 3 && x.state === 'WARN' && (!s.detection_on || !s.capture_running)))
          row.append(make('small','',x.fix));
        if (i === 0) row.append(start, prompt);
        return row;
      }));
    }
    if (!$('info').hidden) details(s);
    if (!c.running) checkedAt = new Date().toLocaleTimeString([], {hour:'numeric',minute:'2-digit'});
    text($('checked'), checkedAt ? 'Checked ' + checkedAt : '');
  }

  $('checkUpdate').onclick = () => update(false);
  $('install').onclick = () => update(true);
  $('copy').onclick = copyReport;
  $('reload').onclick = () => { buzz(); loadReport().catch(() => toast('Your TV didn’t answer', true)); };
  $('recheck').onclick = () => { buzz(); check(); };
  $('viewLog').onclick = () => { buzz(); read('log'); };
  $('viewInfo').onclick = () => { buzz(); read('info'); };
  setInterval(() => { if (visible() && live() && !$('log').hidden) loadReport().catch(() => {}); }, 4000);
  function resume() {
    if (!checkedAt || checkedState !== probeState(state())) check();
  }
  function open() {
    render(state());
    loadReport().catch(() => {});
    resume();
  }
  return {observe, render, open, resume};
}

const SUPPORT = compress(Buffer.from('export default ' + supportPanel.toString()));
const SUPPORT_URL = '/support.' + crypto.createHash('sha256').update(SUPPORT.raw).digest('hex').slice(0,16) + '.mjs';

function vizPanel(cv, active) {
  const EQN = 24, SPECB = 16;
  const eq = new Float32Array(EQN), eqPk = new Float32Array(EQN), eqTgt = new Float32Array(EQN);
  const sQueue = [];
  let on = false, dim = false, ad = [], gm = [], raf = 0, lastAt = -1;
  let lastSpecTick = 0, lastHistAt = 0, lastHistKey = '';
  let headAd = 0, headGm = 0, tgtAd = 0, tgtGm = 0, hasProb = false, hasSpec = false;

  function decodeSpec(b64) {
    if (typeof b64 !== 'string' || !b64) return [];
    try {
      const bin = atob(b64), frames = Math.floor(bin.length / SPECB), out = [];
      for (let f = 0; f < frames; f++) {
        const row = new Float32Array(SPECB);
        for (let b = 0; b < SPECB; b++) row[b] = Math.min(1, bin.charCodeAt(f * SPECB + b) / 99);
        out.push(row);
      }
      return out;
    } catch { return []; }
  }

  function mapEq(row) {
    for (let i = 0; i < EQN; i++) {
      const pos = i * (SPECB - 1) / (EQN - 1);
      const lo = Math.floor(pos), hi = Math.min(SPECB - 1, lo + 1), t = pos - lo;
      eqTgt[i] = row[lo] * (1 - t) + row[hi] * t;
    }
  }

  function start() {
    if (!raf && on && active() && typeof requestAnimationFrame === 'function') raf = requestAnimationFrame(draw);
  }
  function feed(s, live, dimmed, seenAt) {
    on = live; dim = dimmed;
    if (!live) {
      ad = []; gm = []; sQueue.length = 0; hasProb = hasSpec = false; lastHistKey = '';
      eq.fill(0); eqPk.fill(0); eqTgt.fill(0);
      return;
    }
    if (seenAt !== lastAt) {
      const dt = lastAt > 0 ? Math.max(200, Math.min(2000, seenAt - lastAt)) : 0;
      lastAt = seenAt;

      // 16-band log-spaced spectrum frames (8 Hz from rc12+)
      const frames = decodeSpec(s.spec);
      if (frames.length) {
        hasSpec = true;
        if (!dt || (!sQueue.length && eq[0] === 0 && eq[8] === 0)) {
          mapEq(frames[frames.length - 1]);
        } else {
          const take = Math.max(2, Math.min(frames.length, Math.round(dt / 125)));
          for (let i = frames.length - take; i < frames.length; i++) sQueue.push(frames[i]);
          if (sQueue.length > 24) sQueue.splice(0, sQueue.length - 24);
        }
      } else {
        // Graceful fallback for pre-rc12 TVs
        const lv = Math.max(.08, Math.min(.92, ((s.rms_db ?? -96) + 58) / 52));
        for (let i = 0; i < EQN; i++) {
          const arch = 0.55 + 0.45 * Math.sin((i + 1) / (EQN + 1) * Math.PI);
          eqTgt[i] = Math.max(.05, Math.min(1, lv * arch * (.65 + Math.random() * .55)));
        }
      }

      // 30 s p(ad) / p(game) history
      const nextAd = Array.isArray(s.hist_ad) ? s.hist_ad : ad;
      const nextGm = Array.isArray(s.hist_game) ? s.hist_game : gm;
      const pA = Number.isFinite(s.p_ad) ? s.p_ad * 100 : (nextAd.length ? nextAd[nextAd.length - 1] : null);
      const pG = Number.isFinite(s.p_game) ? s.p_game * 100 : (nextGm.length ? nextGm[nextGm.length - 1] : null);
      const key = nextAd.length + ':' + nextAd.slice(-4).join(',') + '|' + nextGm.slice(-4).join(',');
      if (key !== lastHistKey && (nextAd.length || nextGm.length)) {
        lastHistKey = key;
        lastHistAt = performance.now();
        ad = nextAd;
        gm = nextGm;
      }
      if (pA != null) {
        if (!hasProb) { headAd = pA; headGm = pG ?? 0; hasProb = true; }
        tgtAd = pA;
        if (pG != null) tgtGm = pG;
      }
    }
    start();
  }

  function draw(ts) {
    raf = 0;
    if (!on || !active()) return;
    const g = cv?.getContext?.('2d');
    if (!g) return;
    const cw = cv.clientWidth | 0, ch = cv.clientHeight | 0;
    if (cw > 0 && ch > 0) {
      const dpr = Math.min(devicePixelRatio || 1, 3), pw = Math.round(cw * dpr), ph = Math.round(ch * dpr);
      if (cv.width !== pw || cv.height !== ph) { cv.width = pw; cv.height = ph; }
      g.setTransform(dpr, 0, 0, dpr, 0, 0);
      g.clearRect(0, 0, cw, ch);

      // Advance queued 8 Hz spectrum frames smoothly
      if (!lastSpecTick) lastSpecTick = ts;
      const sStep = sQueue.length > 10 ? 95 : 125;
      while (ts - lastSpecTick >= sStep) {
        lastSpecTick += sStep;
        if (sQueue.length) mapEq(sQueue.shift());
        else { lastSpecTick = ts; break; }
      }

      // Top lane: 24-band live frequency spectrum with floating peak caps
      const wH = Math.round(ch * .40);
      const adMix = Math.max(0, Math.min(1, headAd / 100));
      const step = cw / EQN, bw = Math.max(3, step * .62), r = bw / 2;
      const cr = Math.round(132 + (240 - 132) * adMix);
      const cg = Math.round(183 + (140 - 183) * adMix);
      const cb = Math.round(249 + (69 - 249) * adMix);
      for (let i = 0; i < EQN; i++) {
        const tgt = eqTgt[i] + Math.sin(ts * .009 + i * .9) * .03 * (eqTgt[i] + .1);
        eq[i] += (tgt - eq[i]) * (tgt > eq[i] ? .42 : .16);
        if (eq[i] > eqPk[i]) eqPk[i] = eq[i];
        else eqPk[i] = Math.max(eq[i], eqPk[i] - .012);
        const bh = Math.max(2, Math.min(wH - 4, eq[i] * (wH - 4)));
        const x = i * step + (step - bw) / 2, y = wH - bh;
        const a = (0.45 + 0.55 * Math.min(1, eq[i])).toFixed(2);
        g.fillStyle = `rgba(${cr},${cg},${cb},${a})`;
        g.beginPath();
        if (g.roundRect) g.roundRect(x, y, bw, bh, [r, r, 1, 1]);
        else g.rect(x, y, bw, bh);
        g.fill();
        const py = Math.max(1, wH - Math.min(wH - 3, eqPk[i] * (wH - 4)) - 2);
        g.fillStyle = `rgba(226,233,238,${(0.3 + 0.5 * eqPk[i]).toFixed(2)})`;
        g.fillRect(x, py, bw, 1.5);
      }

      // Divider, real-rate legend strip, and continuous smooth 30s p(ad) / p(game) plotter
      const divY = wH + 4, lblY = divY + 3, pTop = lblY + 13, pH = Math.max(18, ch - pTop - 2), pMid = pTop + pH * .5;
      g.fillStyle = 'rgba(226,233,238,0.08)';
      g.fillRect(0, divY, cw, 1);
      g.save();
      g.setLineDash([3, 3]);
      g.strokeStyle = 'rgba(226,233,238,0.16)';
      g.lineWidth = 1;
      g.beginPath(); g.moveTo(0, pMid); g.lineTo(cw, pMid); g.stroke();
      g.restore();

      headAd += (tgtAd - headAd) * .12;
      headGm += (tgtGm - headGm) * .12;
      const dx = (cw - 4) / 29;
      const frac = lastHistAt ? Math.min(1, Math.max(0, (performance.now() - lastHistAt) / 1050)) : 0;
      const shift = frac * dx;

      const plot = (arr, liveVal, color, topRgba) => {
        const len = arr.length;
        if (!len) return;
        const xEnd = cw - 4;
        const pts = [];
        for (let i = 0; i < len; i++) {
          const age = len - 1 - i;
          const x = xEnd - age * dx - shift;
          const y = pTop + 2 + (pH - 4) * (1 - Math.max(0, Math.min(100, arr[i])) / 100);
          pts.push([x, y]);
        }
        const ly = pTop + 2 + (pH - 4) * (1 - Math.max(0, Math.min(100, liveVal)) / 100);
        if (shift > 0.5 || len === 1) pts.push([xEnd, ly]);

        g.save();
        g.beginPath(); g.rect(0, pTop - 2, cw, pH + 4); g.clip();
        g.beginPath();
        g.moveTo(pts[0][0], pts[0][1]);
        if (pts.length === 2) {
          g.lineTo(pts[1][0], pts[1][1]);
        } else if (pts.length > 2) {
          for (let i = 1; i < pts.length - 1; i++) {
            const mx = (pts[i][0] + pts[i + 1][0]) * .5;
            const my = (pts[i][1] + pts[i + 1][1]) * .5;
            g.quadraticCurveTo(pts[i][0], pts[i][1], mx, my);
          }
          const last = pts[pts.length - 1];
          g.lineTo(last[0], last[1]);
        }
        g.strokeStyle = color; g.lineWidth = 1.8; g.lineJoin = 'round'; g.lineCap = 'round'; g.stroke();
        if (pts.length > 1) {
          g.lineTo(xEnd, pTop + pH); g.lineTo(pts[0][0], pTop + pH); g.closePath();
          const grad = g.createLinearGradient(0, pTop, 0, pTop + pH);
          grad.addColorStop(0, topRgba); grad.addColorStop(1, 'rgba(0,0,0,0)');
          g.fillStyle = grad; g.fill();
        }
        g.fillStyle = color; g.beginPath(); g.arc(xEnd, ly, 2.6, 0, Math.PI * 2); g.fill();
        g.restore();
      };

      if (ad.length || gm.length) {
        g.font = '600 10px Onest,system-ui,sans-serif';
        g.textBaseline = 'top';
        const adLbl = 'AD ' + Math.round(tgtAd) + '%';
        g.textAlign = 'left';
        g.fillStyle = '#f08c45'; g.fillText(adLbl, 0, lblY);
        g.fillStyle = '#84b7f9'; g.fillText('GAME ' + Math.round(tgtGm) + '%', g.measureText(adLbl).width + 10, lblY);
        g.textAlign = 'right'; g.fillStyle = 'rgba(155,163,168,0.55)'; g.fillText('30s', cw, lblY);
        plot(gm, headGm, '#84b7f9', 'rgba(132,183,249,0.20)');
        plot(ad, headAd, '#f08c45', 'rgba(240,140,69,0.24)');
      } else {
        g.font = '500 10px Onest,system-ui,sans-serif';
        g.textBaseline = 'middle'; g.textAlign = 'left';
        g.fillStyle = 'rgba(155,163,168,0.7)';
        g.fillText(!hasProb ? 'Update TV for live p(ad) / p(game)' : 'Warming up p(ad) / p(game)…', 0, pMid);
      }
    }
    raf = requestAnimationFrame(draw);
  }
  return { feed, start };
}

const VIZ = compress(Buffer.from('export default ' + vizPanel.toString()));
const VIZ_URL = '/viz.' + crypto.createHash('sha256').update(VIZ.raw).digest('hex').slice(0,16) + '.mjs';

const REMOTE_HTML = page(HEAD + String.raw`
html,body{height:100%;overflow:hidden;overscroll-behavior:none;touch-action:manipulation}
body{position:fixed;inset:0;height:100dvh;display:flex;flex-direction:column;padding:0 max(16px,env(safe-area-inset-right)) 0 max(16px,env(safe-area-inset-left));max-width:584px;margin:0 auto}
header{position:sticky;top:0;z-index:10;width:100%;background:var(--bg);display:flex;align-items:center;gap:8px;flex:none;min-height:calc(56px + env(safe-area-inset-top));padding-top:env(safe-area-inset-top)}
h1,main,section,fieldset,.scroll,#panels>div{min-width:0;min-height:0}
h1,#tvBtn,nav>[role=tablist],nav button,#dim,#flag,#quiet{display:flex;align-items:center;justify-content:center;gap:8px}
h1>svg{width:32px;height:32px}
svg{flex:none;width:20px;height:20px}
.icon{fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round}
#tvBtn{font-size:18px;line-height:24px;font-weight:600;letter-spacing:-.01em}
#tvName,#now>*{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
#tvBtn svg,#link,#flag,.mark{color:var(--sub)}
#link{margin-left:auto;flex:none}
#link.warn,.mark.warn{color:var(--warn)}
.sr{position:absolute;clip-path:inset(50%);width:1px;height:1px;overflow:hidden}
main,.scroll{flex:1}
main,.open{display:flex}
section{display:none;flex:1}
.open{flex-direction:column}
fieldset{border:0;padding:0}
.scroll{overflow:auto;padding-bottom:24px}
@media(max-width:899px) and (min-height:481px){
main{margin-inline:-16px}
#dock,#liveWrap,.scroll{padding-inline:16px}
#loadError,#loadAgain{margin-inline:16px}
}
.scroll :focus-visible{outline-offset:-2px}
#dock{flex:none;padding-bottom:14px}
#liveWrap{display:flex;flex-direction:column;gap:12px;flex:1;min-height:0;overflow:auto;padding-bottom:14px}
.waiting{padding:20px;grid-column:1/-1}
.waiting small{margin-top:4px}
#stage{background:var(--card);border-color:var(--rim);padding:6px 6px 10px}
#tv{position:relative;height:clamp(164px,23.5dvh,198px);padding:14px 18px;display:flex;flex-direction:column;background:var(--well);border-radius:14px;transition:background-color .6s cubic-bezier(.2,.8,.2,1)}
#tv.sound{background:var(--glass)}
#viz{display:none;width:100%;height:88px;margin-top:auto}
#tv.live #viz{display:block}
#tv.dim{background:var(--black);justify-content:space-between}
#now b{display:block;color:var(--text);font-size:28px;line-height:32px;letter-spacing:-.02em;font-weight:600}
#timer{font-size:48px;font-weight:400;line-height:1;letter-spacing:-.035em}
#timer svg{position:absolute;width:28px;height:28px;right:18px;bottom:18px;opacity:.58}
.dim #now small{padding-right:34px}
.dim.live{justify-content:flex-start}
.dim.live #timer{font-size:32px}
.dim.live #timer svg{width:22px;height:22px;top:14px;right:18px;bottom:auto}
.dim.live #now{display:flex;align-items:baseline;gap:8px;margin-top:2px}
.dim.live #now b{font-size:15px;line-height:20px;flex:none}
.dim.live #now small{font-size:12px;line-height:16px;padding-right:0}
#actions{display:flex;align-items:center;gap:10px;padding-top:12px}
#dim{background:var(--control);flex:1;min-height:54px;font-size:16px;font-weight:600}
#dim.dim{background:var(--on);color:var(--ink)}
#dim.dim svg:first-child,#dim:not(.dim) svg+svg{display:none}
#flag{flex:0 0 auto;min-height:54px;padding:0 14px;background:var(--card);border:1px solid var(--line);font-size:14px}
#flag svg{width:16px}
.sw{position:relative;display:grid;place-items:center;flex:none;width:48px;height:44px;margin-block:-6px}
.sw:before,.sw:after{content:"";border-radius:50px;transition:transform .2s,background-color .2s}
.sw:before{width:48px;height:28px;background:var(--rail)}
.sw:after{position:absolute;width:22px;height:22px;background:var(--text);transform:translateX(-10px)}
[aria-checked=true].sw:before,[aria-checked=true] .sw:before{background:var(--set)}
[aria-checked=true].sw:after,[aria-checked=true] .sw:after{transform:translateX(10px)}
.asleep,.away{--set:var(--sleep)}
.away .sw:after{background:var(--sub)}
#toSettings svg,#openApps svg{color:var(--sub)}
#appsSheet{display:none;flex-direction:column;height:86dvh;max-height:86dvh;overflow:hidden}
#appsSheet[open]{display:flex}
#appsSheet .grouping{flex:none}
#appsSheet #list{padding-inline:0;margin-top:8px}
#appsSheet .grouping+.group,#appsSheet #filters{margin-top:12px}
#appsSheet #list .grouping{position:sticky;top:0;background:var(--card);z-index:1;margin:4px 0}
.stack{display:block}
#darkV,.mark{float:right}
#darkV{font-weight:500}
#dark{display:block;width:100%;appearance:none;touch-action:pan-y;--fill:linear-gradient(90deg,var(--sub) var(--pct),var(--rail) 0)}
#dark::-webkit-slider-runnable-track{background:var(--fill);height:6px;border-radius:10px}
#dark::-moz-range-track{background:var(--fill);height:6px;border-radius:10px}
#dark::-webkit-slider-thumb{margin-top:-8px;appearance:none;width:22px;height:22px;border-radius:50%;background:var(--text)}
#dark::-moz-range-thumb{width:22px;height:22px;border:0;border-radius:50%;background:var(--text)}
#mode,#quiet{display:flex;background:var(--well);border-radius:10px}
#mode{margin:8px 0}
#mode button{flex:1;color:var(--sub);font-size:14px;border:3px solid transparent;border-radius:10px}
#mode [aria-checked=true]{background:var(--selected) padding-box;color:var(--text)}
#quiet{flex:none;width:140px;gap:0;margin-block:-6px}
#quiet button{width:48px;display:grid;place-items:center;border-radius:10px}
output{width:44px;text-align:center;font-size:18px;font-weight:500}
#test{font-weight:500}
#dark+small{margin-top:-6px}
nav{margin:0 -16px;border-top:1px solid var(--line);padding-bottom:env(safe-area-inset-bottom);flex:none}
nav button{flex:1;font-size:12px;line-height:16px;color:var(--sub);flex-direction:column;gap:4px;min-height:60px}
nav [aria-selected=true]{color:var(--text)}
#tab-diagnostics{position:relative}
#tab-diagnostics.upd:after{content:"";position:absolute;top:10px;left:calc(50% + 9px);width:7px;height:7px;border-radius:50%;background:var(--on);box-shadow:0 0 0 2px var(--bg)}
#a2hs{margin:0 0 8px;padding:8px 12px;min-height:0;flex:none;background:var(--glass);border-color:var(--set)}
#a2hs span{flex:1}
#a2hs button{flex:none;padding:0 10px;min-height:36px;background:var(--set)}
#a2hs #aX{background:none;padding:0;min-width:44px;color:var(--sub);font-size:18px}
@media(forced-colors:active){.sw:before,.sw:after{border:1px solid}}
#filters input{margin-top:12px}
.grouping h2{margin:0}
#filters{flex:none}
#only,#recheck,dialog .row button:not(.grow){font-size:14px;color:var(--sub);flex:none}
#tvClose,#appsClose{min-width:44px}
#recheck{margin-block:-6px}
#only,#a2hs svg{color:var(--on)}
#cards h2{margin-top:16px}
#none:not(:empty){padding-top:16px}
#panels>div+div{margin-top:28px}
#software[hidden]+h2{margin-top:0}
#hear{padding:16px 20px}
#meter{height:12px;background:var(--press);margin-top:14px;mask:repeating-linear-gradient(90deg,var(--text) 0 4px,transparent 4px 7px)}
#level{transform:scaleX(0);display:block;height:100%;background:var(--on);transform-origin:left}
#checks .row{border-top:1px solid var(--line)}
#checks small,#checked{margin-top:4px}
#checks small~small{color:var(--text)}
#progress{height:4px;background:var(--control);border-radius:10px;margin:12px 0;overflow:hidden}
#progress i{display:block;height:100%;background:var(--text)}
#percent{float:right}
#checkUpdate,#start,#loadAgain,#retry,#reload{background:var(--control);padding:0 16px;margin-top:12px}
#install{width:100%;margin-top:12px}
#install:disabled{background:var(--control);color:var(--sub);opacity:1}
[aria-expanded]:after,[aria-current]:after{content:"";width:8px;height:8px;border:solid var(--sub);border-width:0 2px 2px 0;transform:rotate(45deg);margin-right:6px}
[aria-expanded=true]:after{transform:rotate(225deg)}
[aria-current]:after{display:inline-block;width:5px;height:11px;border-color:var(--on);margin:0 0 0 12px}
#info{font:14px/21px Onest,system-ui}
pre{font:13px/18px ui-monospace,monospace;overflow:auto;max-height:32dvh;white-space:pre-wrap}
#toast{position:absolute;bottom:calc(68px + env(safe-area-inset-bottom));align-self:center;z-index:2;text-align:center;pointer-events:none;font-size:14px}
#toast:not(:empty){background:var(--press);padding:8px 16px;border-radius:14px}
dialog{margin:auto auto 0;width:min(100%,500px);max-width:100%;max-height:90dvh;overflow:auto;padding:16px 20px max(24px,env(safe-area-inset-bottom))}
dialog::backdrop{background:var(--veil)}
dialog form{margin-top:24px}
dialog .row{gap:20px}
.grow{flex:1;text-align:left}
#gone{position:fixed;inset:0;background:var(--bg);display:grid;place-content:center;text-align:center;padding:24px;gap:12px;z-index:3}
@media(max-width:370px){
.row,.grouping{gap:6px}
.group{padding-inline:14px}
#power{flex-wrap:wrap}
#power>span{flex:1;min-width:96px}
}
@media(max-height:740px){
#dock{padding-bottom:10px}
#tv{height:132px;padding:10px 14px}
#viz{height:66px}
#timer{font-size:38px}
#now b{font-size:23px;line-height:27px}
.dim.live #timer{font-size:26px}
.dim.live #timer svg{width:18px;height:18px;top:10px;right:14px}
#dim,#flag{min-height:48px}
#dim{font-size:15px}
#flag{font-size:13px;padding:0 12px}
#timer svg{bottom:12px;right:12px}
.dim #now b,.dim #now small{padding-right:28px}
#liveCtl .row,#toSettings{min-height:48px;padding-block:8px}
}
@media(min-width:900px),(max-height:480px) and (orientation:landscape){
body{max-width:1120px}
#remote.open,#settings,#panels{display:grid;grid-template-columns:minmax(0,1.3fr) minmax(0,1fr);gap:56px;grid-template-rows:minmax(0,1fr)}
#settings,#panels{grid-template-rows:auto}
#panels>div+div{margin:0}
#dock{overflow:auto}
}
@media(min-width:900px){
body{padding-inline:40px}
header{min-height:calc(88px + env(safe-area-inset-top));padding-right:320px}
nav{position:absolute;top:22px;right:40px;gap:28px;margin:0;padding:0;border:0}
nav button{flex:none;white-space:nowrap;font-size:16px;line-height:22px;min-height:44px;min-width:44px}
nav svg{display:none}
nav [aria-selected=true]{text-decoration:underline;text-underline-offset:6px}
#tab-diagnostics.upd:after{left:auto;right:2px}
#tv{aspect-ratio:16/9;height:auto}
#viz{height:112px}
#prefsScroll{padding-bottom:40px}
#stage{position:relative;margin-bottom:24px}
#stage:before,#stage:after{content:"";position:absolute;bottom:-9px;left:12%;width:26px;height:8px;background:var(--rail);transform:skew(-36deg)}
#stage:after{left:auto;right:12%;transform:skew(36deg)}
#only{display:flex;line-height:20px}
#filters{padding:0}
#prefs h2{margin-bottom:8px}
#prefs h2:not(:first-child){margin-top:20px}
#prefs .row{padding-block:9px;min-height:52px}
#prefs .row:has(small){min-height:58px}
#toast{bottom:24px}
dialog{margin:auto}
}
@media(max-height:480px){
#remote.open,#settings,#panels{gap:16px;grid-template-columns:repeat(2,minmax(0,1fr))}
#panels{display:block}
#filters{overflow:auto}
#panels>div+div{margin-top:28px}
#tv{aspect-ratio:auto}
nav button{min-height:44px;gap:0}
header{min-height:calc(44px + env(safe-area-inset-top))}
#dock{overflow:auto}
#power{flex-wrap:wrap}
}
@media(prefers-reduced-motion:reduce){*,*:before,*:after{transition:none!important}}
</style><title>Snooze Remote</title></head><body class="boot">

<header>
<h1>${MARK}<button id="tvBtn" aria-haspopup="dialog"><span id="tvName">This TV</span><span class="sr">, switch TV</span>${icon('m6 9 6 6 6-6')}</button></h1>
<span id="link"></span>
</header>
<div id="toast" role="status" aria-live="polite"></div>
<main>
<section id="remote" role="tabpanel" aria-labelledby="tab-remote">
  <fieldset id="dock" disabled>
    <div id="stage" class="group">
      <div id="tv">
        <div id="timer" hidden>${PRISM}<span id="clock"></span></div>
        <div id="now" role="status"><b></b><small></small></div>
        <canvas id="viz" aria-hidden="true"></canvas>
      </div>
    </div>
    <div id="actions"><button id="dim">${icon(MOON)}${icon('M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1 1m12 12 1 1M5 19l1-1M18 6l1-1M17 12a5 5 0 1 1-10 0 5 5 0 0 1 10 0')}<span></span></button>
    <button id="flag" disabled>${icon('M5 21V4q4-3 8 0t7 0v10q-3 3-7 0t-8 0')}<span>Flag missed ad</span></button>
    </div>
    <span id="receipt" class="sr" role="status" aria-live="polite"></span>
  </fieldset>
  <div id="liveWrap">
    <fieldset id="liveCtl" disabled>
      <div class="group">
        <label class="row">Enable AdSnooze<button class="sw" id="det" role="switch" aria-label="Enable AdSnooze"></button></label>
        <label class="row"><span>Auto-Start<small id="armS">Choose apps</small></span><button class="sw arm" role="switch" aria-label="Auto-Start"></button></label>
        <label class="row" id="htRow"><span>Snooze Halftime<small>Dims the studio show too</small></span><button class="sw" id="ht" role="switch" aria-label="Snooze Halftime"></button></label>
      </div>
    </fieldset>
    <div class="group"><button class="row" id="toSettings" type="button"><span>Break &amp; Screen Settings<small id="prefSum">99% dark · Auto · Vol 4</small></span>${icon('m9 6 6 6-6 6')}</button></div>
  </div>
</section>
<section id="prefs" role="tabpanel" aria-labelledby="tab-prefs">
  <div class="scroll" id="prefsScroll">
    <h2>Auto-Start</h2>
    <div class="group"><button class="row" id="openApps" type="button"><span>Auto-Start Apps<small id="appsSum">Choose apps</small></span>${icon('m9 6 6 6-6 6')}</button></div>
    <fieldset id="settings" disabled>
      <div>
        <h2>During a break</h2>
        <div class="group">
          <label class="row stack"><span id="darkV">99%</span>Darkness<input id="dark" type="range" min="0" max="100" step="1" value="99" style="--pct:99%" aria-label="Darkness"><small class="grouping" aria-hidden="true">0%<span>100%</span></small></label>
          <div class="row stack"><span id="modeL">Break Audio</span>
            <div id="mode" role="radiogroup" aria-labelledby="modeL" aria-describedby="modeS"><button role="radio" data-v="auto">Auto</button><button role="radio" data-v="duck">Duck</button><button role="radio" data-v="picture">Picture</button></div>
            <small id="modeS"></small>
          </div>
          <div class="row" id="power"><span>Quiet Volume<small id="quietS"></small></span>
            <fieldset id="quiet"><button data-d="-1" aria-label="Quieter">${icon('M5 12h14')}</button><output>4</output><button data-d="1" aria-label="Louder">${icon('M5 12h14m-7-7v14')}</button></fieldset></div>
          <button class="row" id="test">Test 5-Second Dim</button>
        </div>
      </div>
      <div>
        <h2>On the dark screen</h2>
        <div class="group">
          <label class="row">Corner Timer<button class="sw" id="badge" role="switch" aria-label="Corner Timer"></button></label>
          <label class="row" id="logoRow"><span>Bouncing Logo<small>Drifts across the dark screen</small></span><button class="sw" id="logo" role="switch" aria-label="Bouncing Logo"></button></label>
        </div>
      </div>
    </fieldset>
  </div>
</section>
<section id="diagnostics" role="tabpanel" aria-labelledby="tab-diagnostics">
  <p id="loadError" role="status" hidden></p>
  <button id="loadAgain" hidden>Retry</button>
  <fieldset disabled class="scroll" id="panels">
    <div>
      <h2>Sound</h2>
      <div id="hear" class="group"><b>TV is off</b><div id="meter"><i id="level"></i></div></div>
      <h2>Compatibility</h2>
      <div class="group">
        <div class="row"><span><b id="verdict" role="status">TV is off</b><small id="checked">Checks run when your TV is on.</small></span><button id="recheck">Check again</button></div>
        <div id="checks"></div>
      </div>
    </div>
    <div>
      <div id="software">
        <h2>Software</h2>
        <div class="group">
          <div class="row">AdSnooze<b id="version">—</b></div>
          <div class="row"><span>Detection model<small>Updates by itself</small></span><b id="model">—</b></div>
          <div class="row stack">
            <span id="percent"></span><b id="update" role="status">TV is off</b><small id="hint">Available when your TV is on.</small>
            <div id="progress" role="progressbar" aria-label="Download" hidden><i></i></div>
            <button id="checkUpdate">Check for updates</button><button id="install" class="main" hidden>Install on TV</button>
          </div>
        </div>
      </div>
      <h2 id="help">Help</h2>
      <div class="group">
        <button class="row stack" id="copy"><b>Copy Support Report</b><small>Includes recent TV activity. Send it only to support.</small></button>
        <button class="row" id="viewLog" aria-controls="log" aria-expanded="false">Show activity log</button>
        <button class="row" id="viewInfo" aria-controls="info" aria-expanded="false">Show TV details</button>
        <div class="row stack" id="details" hidden>
          <pre id="log" role="region" tabindex="0" aria-label="Activity log" hidden></pre>
          <pre id="info" role="region" tabindex="0" aria-label="TV details" hidden></pre>
          <button id="reload">Refresh</button>
        </div>
      </div>
    </div>
  </fieldset>
</section>
</main>
<aside id="a2hs" class="group row" aria-label="Add to Home Screen" hidden>${icon('M12 3v11m-4-7 4-4 4 4M5 14v5h14v-5')}<span><b>Add to Home Screen</b><small id="aT"></small></span><button id="aGo" hidden>Install</button><button id="aX" aria-label="Dismiss">×</button></aside>
<nav aria-label="Remote control"><div id="tabs" role="tablist">
  <button role="tab" id="tab-remote" aria-controls="remote">${icon('M9 2h6q3 0 3 3v14q0 3-3 3H9q-3 0-3-3V5q0-3 3-3ZM15 9a3 3 0 1 1-6 0 3 3 0 0 1 6 0m-5 8h4')}Remote</button>
  <button role="tab" id="tab-prefs" aria-controls="prefs">${icon('M4 7h10m4 0h2M4 17h4m4 0h8M14 7a2 2 0 1 0 4 0 2 2 0 1 0-4 0M8 17a2 2 0 1 0 4 0 2 2 0 1 0-4 0')}Settings</button>
  <button role="tab" id="tab-diagnostics" aria-controls="diagnostics">${icon('M2 12h5l3-8 4 16 3-8h5')}System</button>
</div></nav>
<div id="gone" role="alert" hidden><h2>TV link unavailable</h2><p>Open AdSnooze on your TV and scan the QR code to reconnect.</p><button id="retry">Try again</button><button id="goneSwitch">Switch TV / Enter Code</button></div>
<dialog id="appsSheet" aria-label="Auto-Start Apps">
  <div class="grouping"><h2>Auto-Start Apps</h2><button id="appsClose">Done</button></div>
  <fieldset id="filters" disabled>
    <div class="group"><label class="row"><span>Auto-Start<small>Stops a minute after you leave</small></span><button class="sw arm" role="switch" aria-label="Auto-Start"></button></label></div>
    <input id="find" type="search" placeholder="Filter apps…" aria-label="Filter apps" autocomplete="off" autocapitalize="off" spellcheck="false">
  </fieldset>
  <fieldset disabled id="list" class="scroll">
    <div class="grouping"><h2 id="category">Apps</h2><button id="only" aria-pressed="false">Show 0 selected</button></div>
    <div id="cards"></div>
  </fieldset>
</dialog>
<dialog id="tvSheet" aria-label="Your TVs">
  <div class="grouping"><h2>Your TVs</h2><button id="tvClose">Done</button></div>
  <div id="tvList"></div>
  <form id="addTv">
    <b>Add another TV</b>
    <input id="addCode" class="mc" ${PAIR_INPUT}>
    <input id="addName" placeholder="TV name (optional)" maxlength="24" autocomplete="off" aria-label="TV name">
    ${PAIR_BUTTON}
  </form>
</dialog>
<script>

'use strict';
const $ = id => document.getElementById(id);
const all = selector => document.querySelectorAll(selector);
const ROOM = location.pathname.slice(3);
const text = (el, value) => { value = String(value); if (el.textContent !== value) el.textContent = value; };
function make(tag, cls, value) {
  const el = document.createElement(tag);
  if (cls) el.className = cls;
  if (value != null) el.textContent = value;
  return el;
}
const delay = ms => new Promise(done => setTimeout(done, ms));
const buzz = () => navigator.vibrate?.(8);

const CK = 'c_' + ROOM;
let cache = {};
try { cache = JSON.parse(localStorage.getItem(CK) || '{}') || {}; } catch {}
const putCache = () => { try { localStorage.setItem(CK, JSON.stringify(cache)); } catch {} };
let parked = false, ws = null, link = 'connecting', tv = null, seenAt = 0, wait = 600, retryTimer = 0, lostTimer = 0, seq = 0, booting = !!cache.tv;
let bootTimer = booting ? setTimeout(() => { booting = false; render(); }, 900) : 0;
const replies = new Map(), held = new Map();
const state = () => { const s = tv ? {...tv} : {...cache.tv, awake:true, dimmed:false}; for (const [k, h] of held) s[k] = h.value; return s; };

function failPending() {
  for (const done of replies.values()) done({ok:false,error:'Connection lost'});
}

function connect() {
  clearTimeout(retryTimer);
  if (parked || ws && ws.readyState < 2) return;
  let opened = false;
  const sock = ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws/phone/' + ROOM);
  sock.onopen = () => { opened = true; wait = 600; watch(); };
  sock.onmessage = (e) => {
    let m; try { m = JSON.parse(e.data); } catch { return; }
    if (m.type === 'status') heard(m.connected, m.data);
    else if (m.type === 'tv_online') heard(m.connected, null);
    else if (m.type === 'res') replies.get(m.id)?.(m);
  };
  sock.onclose = () => {
    if (ws !== sock) return;
    failPending();
    if (parked) return;
    if (!lostTimer) lostTimer = setTimeout(() => { link = 'lost'; render(); }, 1500);
    retryTimer = setTimeout(opened ? connect : probe, wait);
    wait = Math.min(8000, wait * 1.8);
  };
}

async function probe() {
  try {
    const r = await post('get_status', {});
    if (parked) return;
    if (r.status === 404) { clearTimeout(lostTimer); link = 'gone'; render(); retryTimer = setTimeout(probe, 20000); return; }
  } catch {}
  connect();
}

function watch() { if (ws?.readyState === 1) ws.send(JSON.stringify({ type: 'watch', on: !document.hidden })); }

function heard(connected, status) {
  if (status) { tv = cache.tv = status; seenAt = performance.now(); putCache(); }
  clearTimeout(lostTimer);
  clearTimeout(bootTimer);
  lostTimer = bootTimer = 0;
  booting = false;
  const was = link;
  link = connected && tv ? 'live' : connected ? 'connecting' : 'tvoff';
  if (link === 'live' && was !== 'live') opened(tab);
  render();
}

const post = (action, body) => fetch('/api/r/' + ROOM + '/cmd', {
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ action, body }) });

function send(action, body = {}, limit = 7000) {
  return new Promise((resolve) => {
    if (ws?.readyState !== 1) {
      post(action, body).then((r) => r.json()).then(resolve, () => resolve({ ok: false, error: 'Connection lost' }));
      return;
    }
    const id = 'p' + (++seq);
    const done = (res) => { clearTimeout(timer); replies.delete(id); resolve(res); };
    const timer = setTimeout(done, limit, { ok: false, error: 'TV timed out' });
    replies.set(id, done);
    ws.send(JSON.stringify({ type: 'cmd', id, action, [action === 'flag_moment' ? 'params' : 'body']: body }));
  }).then((res) => { if (res.status && link !== 'tvoff') { tv = res.status; seenAt = performance.now(); } return res; });
}

function plain(error = '', fallback = 'Couldn’t save. Try again.') {
  if (/offline|disconnected|timed out/i.test(error)) return 'Your TV didn’t answer';
  if (/asleep/i.test(error) && !/dimmed/i.test(error)) return 'TV is off';
  if (/just dimmed/i.test(error)) return 'Just dimmed. Try again.';
  if (/already dimmed/i.test(error)) return 'Already dimmed';
  if (/rate|too many/i.test(error)) return 'Wait a moment and try again.';
  if (/invalid remote/i.test(error)) return 'Update AdSnooze on your TV';
  if (/lost/i.test(error)) return 'Reconnecting…';
  return fallback;
}

async function apply(patch, action, body, saved) {
  const token = ++seq;
  for (const k in patch) held.set(k, { value: patch[k], token });
  render();
  const res = await send(action, body);
  for (const k in patch) if (held.get(k)?.token === token) held.delete(k);
  render();
  if (!res.ok) toast(plain(res.error), true);
  else if (saved) toast(saved);
  return res;
}

let pending = {}, saveTimer = 0;
function setting(key, value, delay = 0) {
  pending[key] = value;
  held.set(key, { value, token: ++seq });
  render();
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => { const patch = pending; pending = {}; apply(patch, 'set_settings', patch, 'Saved'); }, delay);
}

let toastTimer, testing = false;
function toast(message, bad) {
  const el = $('toast');
  text(el, message);
  el.className = bad ? 'warn' : '';
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => text(el, ''), bad ? 3200 : 2200);
}

const appName = s => s.foreground_label || s.foreground_app?.split('.').pop() || '';
const modes = {auto:'Lowers the volume, then restores it.', duck:'Apps play softer. Best with soundbars.', picture:'Leaves the sound on.'};
const keys = Object.keys(modes);
const flag = $('flag');
let flagging = false, lastView, dimStart, clockTimer;
const attr = (el, key, value) => {
  if (el.getAttribute(key) !== String(value)) el.setAttribute(key, value);
};
const flip = (el, on) => attr(el, 'aria-checked', !!on);
const lock = (el, off) => { if (el.disabled !== off) el.disabled = off; };

function banner(s) {
  if (link === 'lost') return ['Connection lost','Trying to reconnect…'];
  if (link === 'tvoff' || (link === 'live' && s.awake === false)) return ['TV is off','Controls resume when your TV is on.'];
  if (link !== 'live' && !booting) return ['Connecting to TV…','Checking status.'];
  const app = appName(s);
  if (s.dimmed) return [testing ? 'Testing dim' : s.dim_manual ? 'Dimmed by hand' : 'Commercial break',
    app ? app + ' is still playing' : 'Playback continues'];
  if (s.capture_blocked) return ['Can’t hear this app','See Support for audio options.'];
  if (!s.detection_on) return ['AdSnooze is off','Turn it on below.'];
  if (!s.capture_running) return ['Check your TV','Choose Allow to finish turning on.'];
  return [app || 'AdSnooze is on',s.audio_live ? 'Listening for commercials' : 'Waiting for sound'];
}

function tick() {
  clearTimeout(clockTimer);
  if (document.hidden || tab !== 'remote' || dimStart == null) return;
  const elapsed = performance.now() - dimStart, n = Math.floor(elapsed / 1000);
  text($('clock'), Math.floor(n/60) + ':' + String(n%60).padStart(2,'0'));
  clockTimer = setTimeout(tick, Math.ceil(1000 - elapsed % 1000));
}

let viz, vizBusy;
function vizFeed(s, on, dim) {
  if (viz) viz.feed(s, on, dim, seenAt);
  else if (on && !vizBusy && $('viz')?.getContext) {
    vizBusy = 1;
    import('${VIZ_URL}').then(m => {
      viz = m.default($('viz'), () => tab === 'remote' && !document.hidden);
      const cur = state(), live = link === 'live' && cur.awake !== false;
      viz.feed(cur, live && cur.detection_on && cur.capture_running && !cur.capture_blocked && !!cur.audio_live, live && !!cur.dimmed, seenAt);
    }, () => { vizBusy = 0; });
  }
}
const vizStart = () => viz?.start();

function render() {
  const s = state(), live = link === 'live', asleep = s.awake === false;
  const enabled = live && !asleep && s.detection_on && s.capture_running && !s.capture_blocked;
  const chosen = s.auto_arm_apps?.length || s.auto_arm_count || 0;
  const [title, sub] = banner(s);
  const mode = keys.includes(s.volume_mode) ? s.volume_mode : 'auto';
  const dim = live && !asleep && !!s.dimmed;
  const liveViz = enabled && !!s.audio_live;
  vizFeed(s, liveViz, dim);
  // Keep one time origin for the break, even across late or duplicate status frames.
  if (!dim || !Number.isFinite(s.dimmed_ms)) dimStart = null;
  else dimStart ??= held.has('dimmed') ? performance.now() : seenAt - s.dimmed_ms;
  // Exclude volatile meter samples from the Remote view. Always keep the latest TV snapshot.
  const view = [link, booting, asleep, s.audio_live, title, sub, dim, s.capture_blocked, s.capture_running, s.detection_on,
    chosen, s.auto_arm_enabled, s.dim_percent, mode, s.audio_ducking, s.quiet_level,
    s.dim_badge, s.dim_logo, s.snooze_halftime, !!s.update_available, support, testing, flagging, dimStart];
  if (appsOpen) renderApps(s);
  if (tab === 'diagnostics') support?.render(s);
  else support?.observe(s);
  if (lastView && view.every((v,i) => v === lastView[i])) return;
  lastView = view;
  document.body.classList.toggle('boot', booting);
  document.body.classList.toggle('away', (!live && !booting) || asleep);
  document.body.classList.toggle('asleep', asleep);
  $('tab-diagnostics').classList.toggle('upd', live && !asleep && s.update_available === true);
  $('gone').hidden = link !== 'gone';
  if (link === 'gone') $('retry').focus();
  for (const el of all('header,main,nav')) el.inert = link === 'gone';
  for (const id of ['dock','liveCtl','settings','filters','list','panels']) {
    const el = $(id);
    if (el) lock(el, !live || asleep || (id === 'panels' && !support));
  }
  if (!support) {
    text($('version'), s.version || '—');
    text($('model'), s.models_version || '—');
  }
  if (!apps && !appsBusy) drawApps();
  const tvOff = link === 'tvoff' || (live && asleep);
  const label = tvOff ? 'TV off' : (!live && !booting) ? (link === 'lost' ? 'Reconnecting…' : 'Connecting…') : s.capture_blocked ? 'Audio blocked' : '';
  $('link').classList.toggle('warn', label === 'Audio blocked');
  text($('link'), label);
  text($('now').firstChild, title);
  text($('now').lastChild, sub);
  attr($('tv'), 'class', (dim ? 'dim' : liveViz ? 'sound' : ((!live && !booting) || asleep) ? 'off' : 'quiet') + (liveViz ? ' live' : ''));
  $('timer').firstElementChild.style.display = s.dim_logo === false ? 'none' : '';
  $('timer').hidden = !dim;
  $('clock').hidden = dimStart == null;
  tick();
  $('dim').classList.toggle('dim', dim);
  text($('dim').lastElementChild, dim ? 'Restore Screen' : 'Dim Screen');
  if (!flagging) {
    lock(flag, !enabled || testing);
    text(flag.lastElementChild, s.dimmed ? 'Flag false dim' : 'Flag missed ad');
  }
  lock($('det'), asleep);
  lock($('test'), asleep || testing);
  flip($('det'), s.detection_on);
  for (const el of all('.arm')) flip(el, s.auto_arm_enabled);
  text($('armS'), !chosen ? 'Choose apps' : (s.auto_arm_enabled ? 'In ' : 'Paused, ') + chosen + (chosen === 1 ? ' app' : ' apps'));
  text($('appsSum'), !chosen ? 'Choose apps' : chosen + (chosen === 1 ? ' app selected' : ' apps selected'));
  flip($('badge'), s.dim_badge);
  $('logoRow').hidden = !!tv && s.dim_logo === undefined;
  flip($('logo'), s.dim_logo);
  $('htRow').hidden = !!tv && s.snooze_halftime === undefined;
  flip($('ht'), s.snooze_halftime);
  const dark = $('dark'), value = s.dim_percent ?? 99;
  dark.value = value;
  dark.style.setProperty('--pct', value + '%');
  attr(dark, 'aria-valuetext', value + '%');
  text($('darkV'), value + '%');
  const mLabel = mode === 'duck' ? 'Duck' : mode === 'picture' ? 'Picture' : 'Auto';
  text($('prefSum'), value + '% dark · ' + mLabel + (mode === 'auto' ? ' · Vol ' + (s.quiet_level ?? 4) : ''));
  for (const b of $('mode').children) {
    flip(b, b.dataset.v === mode);
    attr(b,'tabindex',b.dataset.v === mode ? 0 : -1);
  }
  text($('modeS'), modes[mode]);
  lock($('quiet'), mode !== 'auto');
  text($('quiet').querySelector('output'), s.quiet_level ?? 4);
  text($('quietS'), mode !== 'auto' ? 'Not used with ' + (mode === 'duck' ? 'Duck' : 'Picture')
    : s.audio_ducking ? 'Fixed volume. Apps play softer.' : 'During a break');
}

$('dim').onclick = () => {
  buzz();
  const s = state(), on = !s.dimmed;
  text($('toast'), '');
  apply({ dimmed:on, dimmed_ms:0, dim_manual:true }, 'toggle_dim', { on },
    !on && s.dim_manual === false && !testing ? 'Back on. AdSnooze waits 30 seconds.' : '');
};
flag.onclick = async () => {
  buzz();
  flagging = flag.disabled = true;
  text(flag.lastElementChild, 'Flagging…');
  const res = await send('flag_moment', { kind: 'auto', tv_name: $('tvName').textContent });
  if (res.ok) {
    text(flag.lastElementChild, 'Noted on TV');
    text($('receipt'), 'Noted on TV');
    await delay(3000);
    text($('receipt'), '');
  } else toast(plain(res.error), true);
  flagging = false;
  lastView = null;
  render();
};
$('det').onclick = () => { buzz(); const on = !state().detection_on; apply({ detection_on: on }, 'toggle_detection', { on }); };
$('logo').onclick = () => {
  if (link === 'live' && tv?.dim_logo !== undefined) { buzz(); setting('dim_logo', !state().dim_logo); }
};
$('badge').onclick = () => { buzz(); setting('dim_badge', !state().dim_badge); };
$('ht').onclick = () => { buzz(); setting('snooze_halftime', !state().snooze_halftime); };
for (const el of all('.arm')) el.onclick = () => {
  const s = state(), on = !s.auto_arm_enabled;
  buzz();
  if (on && !s.auto_arm_apps?.length && !s.auto_arm_count) { openApps(); toast('Choose an app first'); return; }
  setting('auto_arm_enabled', on);
};
$('dark').oninput = () => setting('dim_percent', $('dark').valueAsNumber, 260);
$('mode').onclick = (e) => { const v = e.target.dataset.v; if (v && v !== state().volume_mode) { buzz(); setting('volume_mode', v); } };
$('mode').onkeydown = (e) => {
  const d = {ArrowRight:1,ArrowDown:1,ArrowLeft:-1,ArrowUp:-1}[e.key];
  if (!d) return;
  e.preventDefault();
  const v = keys[(keys.indexOf(state().volume_mode) + d + 3) % 3];
  setting('volume_mode', v);
  $('mode').querySelector('[data-v=' + v + ']').focus();
};

function nudge(d) {
  const s = state(), next = Math.max(0, Math.min(s.max_volume || 15, (s.quiet_level ?? 4) + d));
  if (next !== s.quiet_level) { buzz(); setting('quiet_level', next, 380); }
}
for (const b of all('#quiet button')) {
  // Tap for one step, hold to keep going.
  let timer = 0, holding = false;
  const stop = () => clearTimeout(timer);
  const again = () => {
    if (document.hidden || b.matches(':disabled')) return;
    holding = true;
    nudge(Number(b.dataset.d));
    timer = setTimeout(again, 85);
  };
  b.onpointerdown = () => { stop(); holding = false; timer = setTimeout(again, 420); };
  b.onpointerup = b.onpointercancel = b.onpointerleave = stop;
  b.onclick = () => { if (!holding) nudge(Number(b.dataset.d)); holding = false; };
  b.oncontextmenu = (e) => e.preventDefault();
}

$('test').onclick = async () => {
  buzz();
  testing = true;
  render();
  try {
    const res = await send('test_dim');
    if (res.ok) {
      text($('test'), 'Look at your TV…');
      await delay(5400);
      text($('test'), 'Test 5-Second Dim');
    } else toast(plain(res.error), true);
  } finally {
    testing = false;
    render();
  }
};

let apps = Array.isArray(cache.apps) ? cache.apps : null, appsBusy = false, appsError = '', picks = new Set(cache.tv?.auto_arm_apps || []), dirty = false, saving = false, pickTimer = 0;
async function loadApps() {
  if (appsBusy) return;
  appsBusy = true;
  appsError = '';
  if (!apps) drawApps();
  const res = await send('list_apps', {}, 16000);
  appsBusy = false;
  if (res.ok && Array.isArray(res.apps)) {
    apps = cache.apps = res.apps;
    if (!dirty && !saving) picks = new Set(res.auto_arm_apps || apps.filter((a) => a.selected).map((a) => a.package));
    putCache();
  } else if (!apps) {
    appsError = plain(res.ok ? 'invalid remote' : res.error);
  } else {
    toast(plain(res.error), true);
  }
  drawApps();
}

function drawApps() {
  const list = $('cards');
  list.replaceChildren();
  if (!apps && !appsError) {
    if (link === 'live') return text(list, 'Reading apps…');
    const c = make('div', 'group waiting');
    c.append(make('b', '', 'TV is off'), make('small', '', 'Apps load when your TV is on.'));
    list.append(c);
    return;
  }
  if (appsError) {
    const again = make('button', '', 'Try again');
    again.onclick = () => loadApps();
    list.append(appsError, again);
    return;
  }
  const twice = new Set(), names = new Set();
  for (const a of apps) (names.has(a.label) ? twice : names).add(a.label);
  for (const streaming of [true, false]) {
    const group = apps.filter((a) => !!a.streaming === streaming);
    if (!group.length) continue;
    const head = make('h2', '', streaming ? 'Sports & streaming' : 'All other apps'), card = make('div', 'group');
    for (const a of group) {
      const sw = make('button', 'row'), name = make('span', '', a.label);
      if (twice.has(a.label)) name.append(make('small', '', a.package));
      sw.setAttribute('role', 'switch');
      sw.onclick = () => pick(a.package);
      sw.dataset.pkg = a.package;
      sw.dataset.find = a.label.toLowerCase();
      sw.append(name, make('span', 'sw'));
      card.append(sw);
    }
    list.append(head, card);
  }
  const none = make('div', 'none');
  none.id = 'none';
  list.append(none);
  renderApps(state());
}

function renderApps(s) {
  if (Array.isArray(s.auto_arm_apps) && !dirty && !saving) picks = new Set(s.auto_arm_apps);
  const only = $('only').getAttribute('aria-pressed') === 'true';
  text($('only'), only ? 'Show all' : 'Show ' + picks.size + ' selected');
  if (!apps) return;
  const term = $('find').value.trim(), query = term.toLowerCase();
  let shown = 0;
  for (const card of all('#list .group')) {
    let here = 0;
    for (const row of card.children) {
      const on = picks.has(row.dataset.pkg), match = row.dataset.find.includes(query) && (!only || on);
      flip(row, on);
      if (row.hidden === match) row.hidden = !match;
      if (match) here++;
    }
    if (card.hidden === !!here) card.hidden = !here;
    const head = card.previousSibling;
    if (here && !shown) text($('category'), head.textContent);
    if (head.hidden !== (!here || !shown)) head.hidden = !here || !shown;
    shown += here;
  }
  if (!shown) text($('category'), 'Apps');
  text($('none'), shown ? '' : !apps.length ? 'No apps found on this TV' : query ? 'No match for “' + term + '”' : 'Nothing selected yet');
}

function pick(pkg) {
  buzz();
  if (!picks.delete(pkg)) picks.add(pkg);
  dirty = true;
  renderApps(state());
  clearTimeout(pickTimer);
  pickTimer = setTimeout(savePicks, 250);
}

async function savePicks() {
  if (saving || !dirty) return;
  saving = true;
  dirty = false;
  const res = await send('set_auto_arm_apps', { auto_arm_apps: [...picks] }, 13000);
  saving = false;
  if (dirty && res.ok) { savePicks(); return; }
  if (res.ok) {
    if (cache.tv) { cache.tv.auto_arm_apps = [...picks]; putCache(); }
    toast('Saved');
  } else {
    dirty = false;
    clearTimeout(pickTimer);
    picks = new Set(tv.auto_arm_apps || apps.filter((a) => a.selected).map((a) => a.package));
    toast(plain(res.error), true);
  }
  render();
}

let support, loading = false, attempts = 0;
async function openSupport() {
  if (loading) return;
  if (!support) {
    loading = true;
    $('loadAgain').hidden = true;
    $('loadError').hidden = false;
    text($('loadError'), 'Loading Support…');
    try {
      const mod = await import('${SUPPORT_URL}' + (attempts ? '?' + attempts : ''));
      support = mod.default({$, text, make, attr, lock, buzz, delay, send, plain, toast, appName, state,
        live: () => link === 'live', visible: () => tab === 'diagnostics' && !document.hidden});
      $('loadError').hidden = true;
      $('panels').hidden = false;
    } catch {
      text($('loadError'), 'Couldn’t load Support.');
      attempts++;
      $('loadAgain').hidden = false;
    } finally { loading = false; }
    render();
  }
  if (tab === 'diagnostics' && link === 'live') support?.open();
}
$('loadAgain').onclick = openSupport;

const tabs = ['remote', 'prefs', 'diagnostics'];
let appsOpen = false, tab = location.hash.slice(2);
const wantApps = tab === 'apps';
if (!tabs.includes(tab)) tab = wantApps ? 'prefs' : 'remote';

function openApps() {
  appsOpen = true;
  if (!apps && !appsBusy) drawApps();
  renderApps(state());
  $('appsSheet').showModal?.();
  if (link === 'live') loadApps();
}
function closeApps() {
  appsOpen = false;
  $('appsSheet').close?.();
}

function go(name) {
  if (name === 'apps') { go('prefs'); openApps(); return; }
  tab = name;
  for (const id of tabs) { $(id).classList.toggle('open', id === name); attr($('tab-' + id), 'aria-selected', id === name); }
  document.title = $('tab-' + name).textContent + ' · AdSnooze';
  tick();
  vizStart();
  history.replaceState(null, '', '#/' + name);
  if (link === 'live') opened(name);
  render();
}

/** Loads what a tab needs the moment it is both on screen and connected. */
function opened(name) {
  if (appsOpen) loadApps();
  if (name === 'diagnostics') openSupport();
}

/* ---- Multi-TV Switcher ------------------------------------------------------------------- */
${PAIR_SCRIPT}
const saveTvs = (a) => { try { localStorage.setItem(TV_KEY, JSON.stringify(a)); } catch {} };
function remember(token, name) {
  const list = loadTvs();
  const idx = list.findIndex(x => x.token === token);
  let item = idx >= 0 ? list[idx] : null;
  const isNew = !item;
  if (isNew) {
    let number = list.length + 1;
    while (list.some(x => x.name === 'TV #' + number)) number++;
    item = { token, name: list.length ? 'TV #' + number : 'Living Room TV' };
    list.unshift(item);
  } else if (token === ROOM && idx > 0) {
    list.splice(idx, 1);
    list.unshift(item);
  }
  if (name && !name.includes(token)) item.name = name;
  if (isNew || name || (token === ROOM && idx > 0)) saveTvs(list);
  if (token === ROOM) text($('tvName'), item.name);
  return list;
}
const sheet = $('tvSheet');
function drawTvSheet() {
  const list = remember(ROOM), box = $('tvList');
  box.replaceChildren();
  for (const {token, name} of list) {
    const current = token === ROOM, row = make('div','row');
    const sel = make('button', 'grow', name);
    if (current) attr(sel, 'aria-current', 'true');
    sel.onclick = () => { if (current) sheet.close(); else location.href = '/r/' + token; };
    const ren = make('button', '', 'Rename');
    attr(ren, 'aria-label', 'Rename ' + name);
    ren.onclick = () => {
      const next = prompt('TV name', name);
      if (next) { remember(token, next.trim().slice(0,24)); drawTvSheet(); }
    };
    row.append(sel, ren);
    if (list.length > 1) {
      const del = make('button', '', 'Remove');
      attr(del, 'aria-label', 'Remove ' + name);
      del.onclick = () => {
        if (!confirm('Remove ' + name + ' from this phone?')) return;
        const left = list.filter(x => x.token !== token);
        saveTvs(left);
        if (current) location.href = '/r/' + left[0].token;
        else drawTvSheet();
      };
      row.append(del);
    }
    box.append(row);
  }
}
function backdrop(d, onClose) {
  d.onclick = e => {
    const r = d.getBoundingClientRect();
    if (e.target === d && (e.x < r.left || e.x > r.right || e.y < r.top || e.y > r.bottom)) onClose();
  };
}
$('tvBtn').onclick = $('goneSwitch').onclick = () => { buzz(); drawTvSheet(); sheet.showModal(); };
$('tvClose').onclick = () => sheet.close();
backdrop(sheet, () => sheet.close());
const aSheet = $('appsSheet');
$('toSettings').onclick = () => { buzz(); go('prefs'); };
$('openApps').onclick = () => { buzz(); openApps(); };
$('appsClose').onclick = closeApps;
aSheet.onclose = () => { appsOpen = false; };
backdrop(aSheet, closeApps);
pairForm($('addCode'), token => remember(token, $('addName').value.trim()));
remember(ROOM);
for (const id of tabs) $('tab-' + id).onclick = () => {
  if (id !== tab) { buzz(); go(id); }
};
$('tabs').onkeydown = e => {
  const d = {ArrowRight:1,ArrowLeft:-1}[e.key];
  if (d) { e.preventDefault(); const n = tabs[(tabs.indexOf(tab) + d + 3) % 3]; go(n); $('tab-' + n).focus(); }
};
$('retry').onclick = () => location.reload();
document.addEventListener('visibilitychange', () => { watch(); if (!document.hidden && link !== 'gone') { wait = 600; connect(); tick(); vizStart(); support?.resume(); } });
addEventListener('online', () => { if (link !== 'gone') connect(); });
addEventListener('pagehide', () => {
  parked = true;
  failPending();
  clearTimeout(retryTimer);
  clearTimeout(lostTimer);
  lostTimer = 0;
  ws?.close();
});
addEventListener('pageshow', () => { if (parked) { parked = false; connect(); } });
if (apps) drawApps();
connect();
go(tab);
if (wantApps) openApps();
$('find').oninput = () => renderApps(state());
$('find').onkeydown = (e) => { if (e.key === 'Enter') e.target.blur(); };
$('only').onclick = () => { $('list').scrollTop = 0; attr($('only'),'aria-pressed',$('only').getAttribute('aria-pressed') !== 'true'); renderApps(state()); };
let bip;
if (typeof matchMedia === 'function' && !navigator.standalone && !matchMedia('(display-mode:standalone)').matches) {
  const a = $('a2hs'), g = $('aGo'), t = $('aT'), ua = navigator.userAgent, ios = /iP(hone|ad)/.test(ua);
  const off = () => { try { return localStorage.getItem('a2hs'); } catch {} };
  if (!off() && (ios || /Android/.test(ua))) { text(t, ios ? 'Share → Add to Home Screen' : 'Menu → Install app'); a.hidden = false; }
  addEventListener('beforeinstallprompt', e => { e.preventDefault(); bip = e; if (!off()) { text(t, 'Install remote'); g.hidden = a.hidden = false; } });
  g.onclick = async () => { bip?.prompt(); await bip?.userChoice; bip = null; a.hidden = true; };
  $('aX').onclick = () => { a.hidden = true; try { localStorage.setItem('a2hs', '1'); } catch {} };
}

</script></body></html>`);


server.listen(PORT, HOST, () => {
  console.log(`adsnooze-relay listening on http://${HOST}:${PORT} (${PUBLIC_ORIGIN})`);
});
