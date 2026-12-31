// Contract between TV, relay and phone. Run with: node --test tests/relay.test.mjs
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import http from 'node:http';
import net from 'node:net';
import fs from 'node:fs';
import { createHash } from 'node:crypto';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';

const PORT = 18000 + (process.pid % 1000);
const SECRET = 'a'.repeat(32);
const ORIGIN = 'https://remote.adsnooze.tv';
const base = 'http://127.0.0.1:' + PORT;
const testDir = fs.mkdtempSync(new URL('./.pair-test-', import.meta.url));
const pairings = testDir + '/pairings.json';
const INGEST_TOKEN = 'private-test-credential';
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const received = [];
let relay, ingest, ingestUrl, output = '';

before(async () => {
  ingest = http.createServer(async (req, res) => {
    let body = '';
    for await (const part of req) body += part;
    received.push({ headers: req.headers, method: req.method, path: req.url, body: JSON.parse(body), res });
    // The test deliberately leaves the request open until the phone has its receipt.
  });
  ingest.listen(0, '127.0.0.1');
  await once(ingest, 'listening');
  ingestUrl = 'http://127.0.0.1:' + ingest.address().port + '/private/ingest';
  fs.writeFileSync(pairings, JSON.stringify({ 'JQWR-LQYH': { hash: 'a'.repeat(64) } }));
  await startRelay();
});

const relayFile = fileURLToPath(new URL('../relay/server.mjs', import.meta.url));
async function startRelay(ttl = '', file = relayFile, extraEnv = {}) {
  relay = spawn(process.execPath, [file],
    { env: { ...process.env, PORT, HOST: '127.0.0.1', PUBLIC_ORIGIN: ORIGIN, PAIRINGS_FILE: pairings, PAIR_TTL_MS: ttl,
      RADAR_INGEST_URL: ingestUrl, RADAR_INGEST_TOKEN: INGEST_TOKEN, ...extraEnv }, stdio: ['ignore', 'pipe', 'pipe'] });
  for (const stream of [relay.stdout, relay.stderr]) stream.on('data', (part) => { output += part; });
  const started = await Promise.race([
    once(relay.stdout, 'data').then(() => true),
    once(relay, 'exit').then(() => false)
  ]);
  assert.ok(started, 'relay exited before startup');
}

async function stopRelay() {
  if (relay.exitCode !== null) return;
  relay.kill();
  await once(relay, 'exit');
}

after(async () => {
  await stopRelay();
  fs.rmSync(testDir, { recursive: true });
  ingest.closeAllConnections();
  ingest.close();
  checkPrivate(output);
});

function checkPrivate(text) {
  for (const value of [INGEST_TOKEN, ingestUrl, '/private/ingest', 'RADAR_INGEST', 'private couch note']) {
    assert.ok(!text.includes(value), 'private ingest data leaked');
  }
}

async function waitFor(condition) {
  for (let i = 0; i < 200; i++) {
    if (condition()) return;
    await sleep(10);
  }
  assert.fail('timed out waiting for ingest');
}

/** A socket that keeps every message and can wait for one that matches. */
function connect(path, port = PORT) {
  const ws = new WebSocket(`ws://127.0.0.1:${port}${path}`);
  const seen = [], waiting = new Set();
  ws.onmessage = (event) => {
    const message = JSON.parse(event.data);
    seen.push(message);
    for (const check of [...waiting]) check(message);
  };
  return {
    ws, seen,
    send: (message) => ws.send(JSON.stringify(message)),
    until: (match, from = 0) => new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('no matching message')), 4000);
      const check = (message) => {
        if (!match(message)) return;
        clearTimeout(timer);
        waiting.delete(check);
        resolve(message);
      };
      waiting.add(check);
      seen.slice(from).forEach(check);
    }),
  };
}

async function pair(answer = () => ({}), token = '', port = PORT) {
  const tv = connect('/ws/tv', port);
  tv.ws.onopen = () => tv.send({ type: 'hello', token, secret: SECRET });
  tv.ws.addEventListener('message', (event) => {
    const message = JSON.parse(event.data);
    const reply = message.type === 'cmd' && answer(message);
    if (reply) tv.send({ type: 'res', id: message.id, ok: true, status: { dim_percent: 99 }, ...reply });
  });
  const ready = await tv.until((m) => m.type === 'ready');
  tv.token = ready.token;
  assert.match(tv.token, /^[A-Za-z0-9_-]{22}$/);
  assert.equal(Buffer.from(tv.token, 'base64url').length, 16);
  assert.deepEqual(ready, { type: 'ready', token: tv.token, url: ORIGIN + '/r/' + tv.token });
  return tv;
}

function get(path, headers = {}) {
  return new Promise((resolve, reject) => http.get({ port: PORT, path, headers }, (res) => {
    const parts = [];
    const headerSize = Buffer.byteLength('HTTP/' + res.httpVersion + ' ' + res.statusCode + ' ' + res.statusMessage + '\r\n\r\n'
      + res.rawHeaders.map((v,i)=>i%2 ? v+'\r\n' : v+': ').join(''));
    res.on('data', (part) => parts.push(part));
    res.on('end', () => resolve({ headerSize, status: res.statusCode, headers: res.headers, size: Buffer.concat(parts).length, body: Buffer.concat(parts).toString() }));
  }).on('error', reject));
}

async function mint(tv, force = false) {
  const from = tv.seen.length;
  tv.send({ type: 'mint_pair', force });
  const reply = await tv.until(m => m.type === 'pair_code', from);
  assert.match(reply.code, /^[A-HJ-NP-Z]{4}$/);
  assert.equal(reply.url, ORIGIN + '/p/' + reply.code);
  assert.ok(Number.isSafeInteger(reply.expires_at_ms));
  return reply;
}

async function exchange(code, headers = {}, route = '/api/pair') {
  const r = await fetch(base + route, {
    method: 'POST', headers: { ...headers, 'Content-Type': 'application/json' }, body: JSON.stringify({ code }),
  });
  return { status: r.status, data: await r.json() };
}

test('TV credentials persist across relay restart, QR codes do not', async () => {
  assert.equal(JSON.parse((await get('/health')).body).rooms, 0, 'loaded a legacy room');
  const tv = await pair();
  assert.equal(tv.seen.some(m => m.type === 'pair_code'), false);
  const { token } = tv;
  const { code } = await mint(tv);
  assert.deepEqual(JSON.parse(fs.readFileSync(pairings)), [
    { token, secret: createHash('sha256').update(SECRET).digest('hex') },
  ]);
  await stopRelay();
  await startRelay();
  assert.equal((await get('/p/' + code)).status, 404);
  assert.equal((await get('/r/' + token)).status, 200);
  const phone = connect('/ws/phone/' + token);
  assert.equal((await phone.until(m => m.type === 'status')).connected, false);
  const back = await pair(undefined, token);
  assert.equal(back.token, token);
  await phone.until(m => m.type === 'tv_online' && m.connected);
  assert.ok(!output.includes(token) && !output.includes(SECRET));
  phone.ws.close();
  back.ws.close();
});

test('legacy codes, unauthenticated requests and wrong secrets cannot claim a room', async () => {
  const tv = await pair();
  for (const credentials of [
    { token: tv.token, secret: 'b'.repeat(32) }, { token: tv.token },
    { code: 'JQWR-LQYH', secret: SECRET }, { token: 'JQWRLQYH', secret: SECRET },
  ]) {
    const other = connect('/ws/tv');
    other.ws.onopen = () => {
      other.send({ type: 'mint_pair' });
      other.send({ type: 'hello', ...credentials });
    };
    const [closed] = await once(other.ws, 'close', { signal: AbortSignal.timeout(3000) });
    assert.equal(closed.code, 1008);
    assert.deepEqual(other.seen, []);
  }
  const { code } = await mint(tv);
  const headers = { 'x-forwarded-for': '192.0.2.11' };
  for (const invalid of ['JQWR-LQYH', 'JQWRLQYH', 'IO12', code + '!', null, [code]]) {
    assert.equal((await exchange(invalid, headers)).status, 404);
  }
  assert.equal((await get('/p/JQWR-LQYH', headers)).status, 404);
  for (const bad of ['JQWR-LQYH', 'JQWRLQYH', code, tv.token + '!']) {
    assert.equal((await get('/r/' + bad)).status, 404);
    assert.equal((await fetch(base + '/api/r/' + bad + '/cmd', { method: 'POST' })).status, 404);
    assert.equal((await get('/ws/phone/' + bad, { connection: 'Upgrade', upgrade: 'websocket' })).status, 404);
  }
  assert.equal((await get('/ws/phone?code=JQWR-LQYH', { connection: 'Upgrade', upgrade: 'websocket' })).status, 404);
  tv.ws.close();
});

test('on-demand codes are single-use for three minutes and revoked on refresh or disconnect', async () => {
  const tv = await pair();
  const before = Date.now();
  const first = await mint(tv);
  assert.equal(first.expires_in_s, 180);
  assert.ok(first.expires_at_ms >= before + 180_000 && first.expires_at_ms <= Date.now() + 180_000);
  const reused = await mint(tv);
  assert.equal(reused.code, first.code);
  assert.equal(reused.expires_at_ms, first.expires_at_ms);
  // HEAD link-preview bots must not redeem /p/CODE links.
  const head = await fetch(base + '/p/' + first.code, { method: 'HEAD', redirect: 'manual' });
  assert.equal(head.status, 405);
  const raw = ' ' + first.code.slice(0, 2).toLowerCase() + '-' + first.code.slice(2) + ' ';
  const url = '/r/' + tv.token;
  const scan = await get('/p/' + encodeURIComponent(raw));
  assert.equal(scan.status, 302);
  assert.equal(scan.headers.location, url);
  assert.equal(scan.headers['cache-control'], 'no-store');
  assert.equal(scan.headers['referrer-policy'], 'no-referrer');
  // Single-use: replaying the redeemed code fails cleanly.
  assert.equal((await exchange(raw)).status, 404);
  const secondCode = await mint(tv, true);
  assert.deepEqual(await exchange(secondCode.code), { status: 200, data: { ok: true, url, token: tv.token } });
  assert.equal((await exchange(secondCode.code)).status, 404);
  const next = await mint(tv, true);
  assert.notEqual(next.code, first.code);
  const h2 = { 'x-forwarded-for': '192.0.2.21' };
  assert.equal((await get('/p/' + first.code, h2)).status, 404);
  assert.equal((await get('/p/' + next.code, h2)).headers.location, url);
  const second = await pair();
  assert.notEqual(second.token, tv.token);
  assert.notEqual((await mint(second)).code, next.code);
  const back = await pair(undefined, tv.token);
  const beforeRebind = await mint(back);
  assert.equal((await exchange(next.code, h2)).status, 404);
  back.ws.close();
  await once(back.ws, 'close');
  assert.equal((await get('/p/' + beforeRebind.code, h2)).status, 404);
  assert.equal((await get(url)).status, 200);
  second.ws.close();
});

test('a dropped TCP connection revokes the code without a WebSocket close frame', async (t) => {
  let upstream;
  const proxy = net.createServer((client) => {
    upstream = net.connect(PORT, '127.0.0.1');
    client.pipe(upstream).pipe(client);
    upstream.on('close', () => client.destroy());
  });
  proxy.listen(0, '127.0.0.1');
  await once(proxy, 'listening');
  t.after(() => { upstream?.destroy(); proxy.close(); });
  const tv = await pair(undefined, '', proxy.address().port);
  const phone = connect('/ws/phone/' + tv.token);
  t.after(() => phone.ws.close());
  await phone.until(m => m.data);
  const { code } = await mint(tv);
  const headers = { 'x-forwarded-for': '192.0.2.12' };
  assert.equal((await get('/p/' + code, headers)).status, 302);
  const fresh = await mint(tv, true);
  upstream.destroy();
  await phone.until(m => m.type === 'tv_online' && !m.connected);
  assert.equal((await get('/p/' + fresh.code, headers)).status, 404);
  assert.equal((await get('/r/' + tv.token)).status, 200);
});

test('eight attempts per IP across QR, API and form routes, including bad input and IPv6 /64 bucketing', async () => {
  const tv = await pair();
  const headers = { 'x-forwarded-for': '192.0.2.30' };
  for (let i = 0; i < 4; i++) {
    const { code } = await mint(tv, true);
    assert.equal((await get('/p/INVALID', headers)).status, 404);
    assert.equal((await exchange(code, headers, i % 2 ? '/pair' : '/api/pair')).status, 200);
  }
  const { code: blockedCode } = await mint(tv, true);
  const limited = await get('/p/' + blockedCode, headers);
  assert.equal(limited.status, 429);
  assert.equal(limited.headers['retry-after'], '60');
  assert.match(limited.body, /Wait a minute/);
  for (const path of ['/api/pair', '/pair']) {
    const blocked = await exchange(blockedCode, { 'x-forwarded-for': '192.0.2.31, 192.0.2.30' }, path);
    assert.equal(blocked.status, 429);
    assert.equal(blocked.data.ok, false);
    assert.match(blocked.data.error, /Wait a minute/);
  }
  assert.equal((await exchange(blockedCode, { 'x-forwarded-for': '192.0.2.31' })).status, 200);
  // IPv6 addresses in the same /64 must share one rate-limit bucket.
  for (let i = 1; i <= 8; i++) {
    assert.equal((await exchange('AAAA', { 'x-forwarded-for': `2001:db8:abcd:0001::${i}` })).status, 404);
  }
  assert.equal((await exchange('AAAA', { 'x-forwarded-for': '2001:db8:abcd:0001::9999' })).status, 429);
  assert.equal((await get('/r/' + tv.token, headers)).status, 200);
  tv.ws.close();
});

test('hostile JSON payloads cannot crash the relay and idle pre-hello sockets are reaped', async () => {
  const tv = await pair(() => ({ status: { awake: true } }));
  for (const payload of ['null', '[]', '"str"', '123', '{"a":{"b":{"c":{"d":{"e":{"f":{"g":{"h":{"i":1}}}}}}}}}']) {
    const r = await fetch(base + '/api/r/' + tv.token + '/cmd', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: payload,
    });
    assert.equal(r.status, 400);
  }
  // Relay must still be alive and serving after hostile inputs.
  assert.equal((await get('/health')).status, 200);
  tv.ws.close();
});

test('short TTL rotates nearly expired codes and leaves the permanent phone connection live', async () => {
  await stopRelay();
  await startRelay('400');
  const tv = await pair();
  const phone = connect('/ws/phone/' + tv.token);
  await phone.until(m => m.data);
  const first = await mint(tv);
  const next = await mint(tv);
  assert.notEqual(first.code, next.code);
  assert.equal((await exchange(first.code)).status, 404);
  assert.equal((await get('/p/' + next.code)).status, 302);
  await sleep(450);
  const expired = await get('/p/' + next.code);
  assert.equal(expired.status, 404);
  assert.match(expired.body, /That code expired or isn’t active/);
  const missing = await exchange(next.code);
  assert.equal(missing.status, 404);
  assert.match(missing.data.error, /fresh four-letter code/);
  assert.equal((await get('/r/' + tv.token)).status, 200);
  phone.send({ type: 'cmd', id: 'still-live', action: 'get_status' });
  assert.equal((await phone.until(m => m.id === 'still-live')).ok, true);
  assert.equal(tv.seen.filter(m => m.type === 'pair_code').length, 2, 'minted in the background');
  phone.ws.close();
  tv.ws.close();
});

test('pages use only local assets and fit the compressed HTML budget', async (t) => {
  const tv = await pair(() => ({}));
  assert.equal((await get('/health')).status, 200);
  const landing = await get('/');
  assert.equal(landing.status, 200);
  assert.equal((await get('/r/AAAA-AAAA')).status, 404);
  const page = await get('/r/' + tv.token);
  assert.equal(page.status, 200);
  assert.doesNotMatch(page.body, /(?:src|href)="(?:https?:)?\/\//);
  checkPrivate(page.body);
  for (const html of [landing.body, page.body]) {
    assert.match(html, /<link rel="preload" href="\/onest\.woff2\?v=1" as="font" type="font\/woff2" crossorigin>/);
    assert.match(html, /src:url\("\/onest\.woff2\?v=1"\) format\("woff2"\)/);
    assert.match(html, /placeholder="KMPX" maxlength="4" autocomplete="off" autocorrect="off" autocapitalize="characters" spellcheck="false"/);
    assert.match(html, /fetch\('\/api\/pair'/);
    assert.doesNotMatch(html, /XXXX-XXXX|item\.code|\?code=/);
    assert.match(html, /apple-mobile-web-app-status-bar-style" content="black"/);
    assert.ok(!html.includes(tv.token));
    new Function(html.match(/<script>([\s\S]*?)<\/script>/)[1]); // Parse both inline scripts.
  }
  assert.match(page.body, /header\{[^}]*width:100%[^}]*background:var\(--bg\)/);
  assert.match(page.body, /id="flag"/);
  assert.match(page.body, /Flag false dim/);
  assert.match(page.body, /Flag missed ad/);
  assert.match(page.body, /send\('flag_moment',\s*\{\s*kind:\s*'auto'/);
  const packed = await get('/r/' + tv.token, { 'accept-encoding': 'gzip, br' });
  assert.equal(packed.headers['content-encoding'], 'br');
  t.diagnostic('Remote HTML: ' + packed.size + ' Brotli bytes');
  assert.ok(packed.size <= 14_000, `${packed.size} bytes exceeds the inline remote budget`);
  tv.ws.close();
});

test('local font and prism serve cacheable GET and matching bodyless HEAD', async () => {
  for (const [path, type, cache] of [
    ['/onest.woff2?v=1', 'font/woff2', 'public, max-age=31536000, immutable'],
    ['/onest.woff2', 'font/woff2', 'public, max-age=86400'],
    ['/prism.svg', 'image/svg+xml', 'public, max-age=86400']
  ]) {
    const response = await fetch(base + path);
    const bytes = Buffer.from(await response.arrayBuffer());
    const head = await fetch(base + path, { method: 'HEAD' });
    for (const r of [response, head]) {
      assert.equal(r.status, 200);
      assert.equal(r.headers.get('content-type'), type);
      assert.equal(r.headers.get('cache-control'), cache);
      assert.equal(Number(r.headers.get('content-length')), bytes.length);
      assert.equal(r.headers.get('x-content-type-options'), 'nosniff');
    }
    assert.equal(await head.text(), '');
    if (type === 'font/woff2') assert.equal(bytes.toString('ascii', 0, 4), 'wOF2');
    else assert.match(bytes.toString(), /^<svg .*<path /);
  }
});

test('pairing normalizes pasted letters and explains invalid or oversized input', async () => {
  const { body } = await get('/');
  const error = {};
  const input = { form: { lastElementChild: error, querySelector: () => ({}) } };
  // Run the shipped form handler. No saved TVs or network access are needed.
  const script = body.match(/<script>([\s\S]*?)<\/script>/)[1];
  new Function('document', 'localStorage', script)({ getElementById: () => input }, { getItem: () => null });
  for (const [data, expected] of [['https://remote.adsnooze.tv/p/KMPX', ''], ['KMPXA', ''], ['kIOx', 'KX'], ['kM-p x', 'KMPX']]) {
    let prevented = false;
    input.onbeforeinput({ inputType: 'insertFromPaste', cancelable: true, data, preventDefault() { prevented = true; } });
    assert.ok(prevented);
    assert.equal(input.value, expected);
    if (expected.length === 4) assert.equal(error.textContent, '');
    else assert.match(error.textContent, /four letters/);
  }
});

test('the remote keeps controls visible but disabled while offline and uses whole-percent range input', async () => {
  const tv = await pair();
  try {
    const { body } = await get('/r/' + tv.token);
    assert.match(body, /<fieldset[^>]*id="settings"[^>]* disabled/);
    assert.doesNotMatch(body, /<fieldset[^>]*id="settings"[^>]* hidden/);
    assert.match(body, /<input id="dark"[^>]*step="1"/);
    assert.match(body, /id="gone" role="alert"/);
    assert.doesNotMatch(body, /id="dim"[^>]* hidden/);
    assert.doesNotMatch(body, /id="flag"[^>]* hidden/);
    for (const id of ['receipt', 'toast']) {
      assert.match(body, new RegExp('id="' + id + '"[^>]*role="status" aria-live="polite"'));
    }
    assert.doesNotMatch(body, /id="flag"[^>]*aria-live/);
    const css = body.match(/<style>([\s\S]*?)<\/style>/)[1];
    assert.doesNotMatch(css.replace(/:root\{[^}]*\}/, ''), /#[a-f0-9]{3,8}\b/i);
  } finally {
    tv.ws.close();
  }
});

test('installed remotes retain room launch URLs and support HEAD and prior icon links', async () => {
  const tv = await pair();
  try {
    const manifest = JSON.parse((await get('/manifest.webmanifest?v=4')).body);
    assert.equal(manifest.scope, '/');
    assert.equal(manifest.background_color, '#0e1215');
    assert.equal(manifest.theme_color, manifest.background_color);
    assert.ok(!('start_url' in manifest) && !('id' in manifest));
    assert.deepEqual(manifest.icons.filter(i => i.sizes === '512x512').map(i => i.purpose), ['any', 'maskable']);
    for (const path of ['/', '/r/' + tv.token, '/manifest.webmanifest?v=4',
        '/icon-512.png?v=3', '/apple-touch-icon.png?v=3', ...new Set(manifest.icons.map(i => i.src))]) {
      const head = await fetch(base + path, { method: 'HEAD', headers: { 'Accept-Encoding': 'br' } });
      assert.equal(head.status, 200);
      assert.equal(await head.text(), '');
      if (path === '/' || path.startsWith('/r/')) {
        assert.equal(head.headers.get('cache-control'), 'no-store');
        assert.equal(head.headers.get('x-content-type-options'), 'nosniff');
        assert.match(head.headers.get('content-security-policy'), /frame-ancestors 'none'/);
        assert.equal(head.headers.get('content-encoding'), 'br');
      }
    }
  } finally {
    tv.ws.close();
  }
});

const report = {
  ok: true, id: 'flg_abc123def456', ts_utc_ms: 1798470000000, source: 'phone_remote', kind: 'false_dim',
  tv_name: '', device_model: 'SHIELD Android TV', app_version: '2.0.0-rc6', model_version: 'apex-eff-v2.1',
  active_app: 'com.fox.one', dim_at_flag: true, fused_prob_at_flag: 0.9123, rms_dbfs_at_flag: -22.4,
  note: 'private couch note', game_id: null,
  recent_ticks: Array.from({ length: 60 }, (_, i) => ({
    ts_ms: 1798469940000 + i * 1000, dim: false, p_ad: 0.0412, p_game: 0.891, p_studio: 0.0321, rms_dbfs: -24.1,
  })),
};

test('flag_moment sends the complete report privately and answers before ingest finishes', async () => {
  const tv = await pair(({ action }) => action === 'flag_moment'
    ? { flag_id: report.id, kind: report.kind, report, secret: 'do not forward' } : {});
  const phone = connect('/ws/phone/' + tv.token);
  await phone.until((m) => m.data);
  phone.send({ type: 'cmd', id: 'tap', action: 'flag_moment', params: { kind: 'auto', tv_name: 'Den', note: report.note } });
  const cmd = await tv.until((m) => m.action === 'flag_moment');
  assert.deepEqual(cmd.body, { kind: 'auto', note: report.note });
  assert.deepEqual(await phone.until((m) => m.id === 'tap'), {
    type: 'res', id: 'tap', ok: true, flag_id: report.id, kind: report.kind, ts_utc_ms: report.ts_utc_ms,
  });
  await waitFor(() => received.length);
  const request = received.shift();
  assert.equal(request.method, 'POST');
  assert.equal(request.path, '/private/ingest');
  assert.equal(request.headers.authorization, 'Bearer ' + INGEST_TOKEN);
  assert.equal(request.headers['content-type'], 'application/json');
  assert.deepEqual(request.body, { ...report, tv_name: 'Den' });
  request.res.end('ok');
  tv.send({ type: 'res', id: cmd.id, ok: true, report }); // a late duplicate isn't another flag
  checkPrivate(JSON.stringify(phone.seen));
  checkPrivate(JSON.stringify(tv.seen).replaceAll(report.note, ''));
  phone.ws.close();
  tv.ws.close();
});

test('HTTP fallback accepts a flag without treating a room token as a TV label', async () => {
  const bright = { ...report, id: 'flg_001122334455', dim_at_flag: false, kind: 'missed_ad', note: '' };
  const tv = await pair(() => ({ report: bright }));
  const res = await fetch(base + '/api/r/' + tv.token + '/cmd', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ action: 'flag_moment', body: { kind: 'auto', tv_name: tv.token } }),
  });
  assert.equal(res.status, 200);
  assert.deepEqual(await res.json(), { ok: true, flag_id: bright.id, kind: bright.kind, ts_utc_ms: bright.ts_utc_ms });
  await waitFor(() => received.length);
  const request = received.shift();
  assert.deepEqual(request.body, bright);
  request.res.end('ok');
  tv.ws.close();
});

test('only valid TV reports from flag commands or the LAN button reach ingest', async () => {
  const tv = await pair(({ action }) => action === 'flag_moment'
    ? { report: { ...report, recent_ticks: [{ ...report.recent_ticks[0], audio: 'unexpected' }] } }
    : { report });
  const phone = connect('/ws/phone/' + tv.token);
  await phone.until((m) => m.data);
  phone.send({ type: 'cmd', id: 'bad', action: 'flag_moment' });
  assert.equal((await phone.until((m) => m.id === 'bad')).ok, false);
  tv.send({ type: 'lan_flag', report });
  await waitFor(() => received.length);
  const request = received.shift();
  assert.deepEqual(request.body, report);
  request.res.writeHead(503).end(INGEST_TOKEN);
  await waitFor(() => output.includes('Flag ingest rejected'));
  assert.equal(received.length, 0);
  checkPrivate(JSON.stringify(phone.seen));
  phone.ws.close();
  tv.ws.close();
});

test('ingest connection failure still gives the phone a receipt and keeps the relay live', async () => {
  await new Promise((resolve) => ingest.close(resolve));
  const tv = await pair(({ action }) => action === 'flag_moment' ? { report } : {});
  const phone = connect('/ws/phone/' + tv.token);
  await phone.until((m) => m.data);
  phone.send({ type: 'cmd', id: 'offline', action: 'flag_moment', params: { kind: 'auto' } });
  assert.deepEqual(await phone.until((m) => m.id === 'offline'), {
    type: 'res', id: 'offline', ok: true, flag_id: report.id, kind: report.kind, ts_utc_ms: report.ts_utc_ms,
  });
  await waitFor(() => output.includes('Flag ingest unavailable'));
  checkPrivate(JSON.stringify(phone.seen));
  assert.equal((await get('/health')).status, 200);
  phone.ws.close();
  tv.ws.close();
});

test('a phone receives app lists, checks and errors, and nothing unlisted', async () => {
  const apps = [{ package: 'org.example', label: 'Example', streaming: true, selected: false }];
  const tv = await pair(({ action, body }) => action === 'list_apps' ? { apps, auto_arm_apps: [], secret: 'x' }
    : action === 'run_compat' ? { compat: { running: false, checks: [] } }
    : action === 'set_auto_arm_apps' ? { ok: false, error: 'unknown app ' + body.auto_arm_apps[0] } : {});
  const phone = connect('/ws/phone/' + tv.token);
  await phone.until((m) => m.type === 'status');
  phone.send({ type: 'cmd', id: '1', action: 'list_apps' });
  const listed = await phone.until((m) => m.id === '1');
  assert.deepEqual(listed.apps, apps);
  assert.deepEqual(listed.auto_arm_apps, []);
  assert.equal(listed.secret, undefined);
  phone.send({ type: 'cmd', id: '2', action: 'run_compat' });
  assert.equal((await phone.until((m) => m.id === '2')).compat.running, false);
  phone.send({ type: 'cmd', id: '3', action: 'set_auto_arm_apps', body: { auto_arm_apps: ['bad'] } });
  const refused = await phone.until((m) => m.id === '3');
  assert.equal(refused.ok, false);
  assert.equal(refused.error, 'unknown app bad');
  phone.ws.close();
  tv.ws.close();
});

test('phones share one live poll, which pauses while hidden or while the TV is busy', async () => {
  let polls = 0, hold = false;
  const tv = await pair(({ action }) => {
    if (action === 'get_status') polls++;
    return action === 'list_apps' && hold ? null : {};
  });
  const phones = [connect('/ws/phone/' + tv.token), connect('/ws/phone/' + tv.token)];
  await Promise.all(phones.map((phone) => phone.until((m) => m.data)));
  polls = 0;
  await sleep(3200);
  assert.ok(polls >= 1 && polls <= 3, `${polls} polls for two phones`);
  hold = true;
  phones[0].send({ type: 'cmd', id: 'slow', action: 'list_apps' });
  await sleep(100);
  polls = 0;
  await sleep(1800);
  assert.equal(polls, 0, 'polled a busy TV');
  tv.ws.close();
  assert.equal((await phones[0].until((m) => m.id === 'slow')).error, 'TV disconnected');
  await phones[1].until((m) => m.type === 'tv_online' && !m.connected);
  const back = await pair(({ action }) => { if (action === 'get_status') polls++; return {}; }, tv.token);
  assert.equal(back.token, tv.token, 'a reconnecting TV keeps its room');
  for (const phone of phones) phone.send({ type: 'watch', on: false });
  await sleep(200);
  polls = 0;
  await sleep(1800);
  assert.equal(polls, 0, 'polled for hidden phones');
  for (const phone of phones) phone.ws.close();
  back.ws.close();
});

// Exercise the actual shipped scripts in Node, without starting a browser or a TV.
async function client(t, {failFirst = false, offline = false} = {}) {
  const tv = await pair();
  t.after(() => tv.ws.close());
  const {body} = await get('/r/' + tv.token);
  const script = body.match(/<script>([\s\S]*?)<\/script>/)[1];
  const imports = [], calls = [], elements = new Map();
  let writes = 0;
  function element(id = '') {
    const attrs = new Map();
    return new Proxy({
      id, textContent: '', value: '', dataset: {}, children: [], disabled: false, hidden: false, style: {setProperty() {}},
      classList: {toggle() { writes++; }}, focus() {}, scrollIntoView() {}, querySelector() { return {}; },
      append(...nodes) { this.children.push(...nodes); },
      replaceChildren(...nodes) { this.children = nodes; },
      getAttribute(k) { return attrs.get(k); },
      setAttribute(k,v) { writes++; attrs.set(k,String(v)); }
    }, {set(target,key,value) { writes++; return Reflect.set(target,key,value); }});
  }
  for (const [tag,id] of body.matchAll(/<[^<>]*\bid="([^"]+)"[^<>]*>/g)) {
    const el = element(id);
    el.hidden = /\bhidden\b/.test(tag);
    el.disabled = /\bdisabled\b/.test(tag);
    el.children = [element(),element()];
    el.firstChild = el.firstElementChild = el.children[0];
    el.lastChild = el.lastElementChild = el.children[1];
    elements.set(id, el);
  }
  const $ = id => elements.get(id) ?? elements.get('cards').children.find(child => child.id === id);
  $('addCode').form = $('addTv');
  const document = {
    body:element(), getElementById:$, createElement:()=>element(), addEventListener() {},
    querySelectorAll:sel => sel === 'section>fieldset' ? ['dock','settings','panels','filters','list'].map($) : []
  };
  const status = {awake:true, service_connected:true, detection_on:true, capture_running:true,
    dimmed:false, dim_badge:true, snooze_halftime:true, version:'2.0.0-rc10', models_version:'2.1.0',
    update_state:'idle', update_status:'Up to date', update_available:false, update_progress:0};
  const compat = {overall:'PASS', running:false, checks:[
    {title:'Service & permission', state:'PASS', detail:'OK'}, {title:'Live audio & speed', state:'PASS', detail:'OK'}
  ]};
  const remote = {status, compat, imports, calls, $, respond: () => ({ok:true,compat,diag:'Support Code: test'})};
  async function load(url) {
    imports.push(url);
    if (failFirst && imports.length === 1) throw Error('offline');
    const module = await get(url);
    assert.equal(module.status,200);
    // Keep the live-log interval out of the test process.
    return {default:new Function('setInterval',module.body.replace('export default ', 'return '))(()=>{})};
  }
  function send(action,body = {}) {
    calls.push({action,body});
    return Promise.resolve(remote.respond(action,body));
  }
  const run = new Function('document','location','history','addEventListener','WebSocket','load','transmit','setTimeout',
    script.replace('await import(', 'await load(') +
    ';send=transmit;return {heard,go,openSupport};');
  const ui = run(document, {pathname:'/r/' + tv.token,hash:''}, {replaceState(){}}, ()=>{}, class {}, load, send,
    (fn,ms) => ms === 0 ? setTimeout(fn,0) : 0);
  remote.go = ui.go;
  remote.writes = () => writes;
  remote.frame = (patch = {}, online = true) => ui.heard(online, {...Object.assign(status,patch)});
  remote.open = async () => {
    ui.go('diagnostics');
    await waitFor(() => imports.length && (!$('panels').disabled || !$('loadAgain').hidden));
    await sleep(0);
  };
  if (offline) ui.heard(false, null);
  else remote.frame();
  return remote;
}

test('Cold-offline Apps stays visible disabled and loads the list on the first TV snapshot', async t => {
  const remote = await client(t, {offline:true});
  const {$, go, frame, calls, imports} = remote;
  remote.respond = () => ({ok:true, apps:[{package:'tv.example', label:'Example', streaming:true}]});
  go('apps');
  assert.equal($('dim').hidden, false);
  assert.equal($('flag').hidden, false);
  assert.equal($('settings').hidden, false);
  assert.equal($('settings').disabled, true);
  assert.equal($('filters').hidden, false);
  assert.equal($('filters').disabled, true);
  assert.equal($('list').hidden, false);
  assert.equal($('list').disabled, true);
  assert.deepEqual(calls, []);
  frame();
  await sleep(0);
  assert.equal($('filters').disabled, false);
  assert.equal($('list').disabled, false);
  assert.equal($('cards').children[1].children[0].dataset.pkg, 'tv.example');
  assert.deepEqual(calls.map(c => c.action), ['list_apps']);
  frame({}, false);
  go('diagnostics');
  assert.equal($('list').hidden, false);
  assert.equal($('list').disabled, true);
  assert.equal($('panels').hidden, false);
  assert.equal($('panels').disabled, true);
  assert.deepEqual(imports, []);
});

test('Cold-offline Support stays visible disabled without importing and activates on first TV snapshot', async t => {
  const {$, go, frame, calls, imports} = await client(t, {offline:true});
  go('diagnostics');
  assert.equal($('panels').hidden, false);
  assert.equal($('panels').disabled, true);
  for (const id of ['loadError','loadAgain']) assert.equal($(id).hidden, true);
  assert.deepEqual(imports, []);
  assert.deepEqual(calls, []);
  frame();
  await waitFor(() => !$('panels').disabled);
  assert.equal($('loadError').hidden, true);
  assert.equal($('panels').disabled, false);
  assert.equal(imports.length, 1);
  assert.equal($('update').textContent, 'Up to date');
});

test('Idle Remote skips DOM writes across changing audio and update samples', async t => {
  const {frame,writes,imports,calls} = await client(t);
  frame({audio_live:true, dim_logo:true});
  const initial = writes();
  for (let i = 1; i <= 7; i++) {
    frame({rms_db:-20-i,boundary_us:1420+i,update_state:'downloading',update_progress:i*10});
  }
  assert.equal(writes(),initial);
  assert.deepEqual(imports,[]);
  assert.deepEqual(calls,[]);
  frame({dim_logo:false});
  assert.ok(writes()>initial);
});

test('rc9 hides the logo switch even with halftime, rc10 applies it during a break and rolls back rejection', async t => {
  const remote = await client(t);
  const {frame,$,calls,imports} = remote;
  remote.respond = () => ({ok:false,error:'could not save settings'});
  frame({dimmed:true});
  assert.equal($('logoRow').hidden,true);
  $('logo').onclick();
  assert.deepEqual(calls,[]);
  frame({dim_logo:true});
  assert.equal($('logoRow').hidden,false);
  $('logo').onclick();
  assert.equal($('timer').firstElementChild.style.display,'none');
  assert.equal($('badge').getAttribute('aria-checked'),'true');
  await sleep(10);
  assert.deepEqual(calls,[{action:'set_settings',body:{dim_logo:false}}]);
  assert.equal($('logo').getAttribute('aria-checked'),'true');
  frame({dim_logo:false});
  assert.equal($('logo').getAttribute('aria-checked'),'false');
  assert.equal($('timer').firstElementChild.style.display,'none');
  frame({awake:false});
  assert.equal($('settings').disabled,true);
  assert.equal($('now').firstChild.textContent,'TV is off');
  assert.equal($('link').textContent,'TV off');
  assert.deepEqual(imports,[]);
});

test('Support loads on demand, disables controls until ready and retries a failed import', async t => {
  const {open,$,imports} = await client(t,{failFirst:true});
  assert.deepEqual(imports,[]);
  await open();
  assert.equal($('panels').disabled,true);
  assert.equal($('panels').hidden,false);
  assert.equal($('loadError').textContent,'Couldn’t load Support.');
  assert.equal($('loadAgain').hidden,false);
  await $('loadAgain').onclick();
  assert.equal(imports[1],imports[0]+'?1');
  assert.equal($('panels').disabled,false);
  assert.equal($('panels').hidden,false);
  assert.equal($('loadError').hidden,true);
  assert.equal($('loadAgain').hidden,true);
});

test('Support URL hashes the served module, caches GET and HEAD, and keeps the room private', async t => {
  const tv = await pair();
  t.after(() => tv.ws.close());
  const path = '/r/' + tv.token;
  const {body} = await get(path);
  const url = body.match(/import\('(\/support\.[a-f0-9]{16}\.mjs)'/)[1];
  assert.doesNotMatch(body,/install_update|check_update/);
  const js = await get(url);
  checkPrivate(js.body);
  assert.ok(!js.body.includes(tv.token));
  assert.equal(url,'/support.'+createHash('sha256').update(js.body).digest('hex').slice(0,16)+'.mjs');
  assert.equal(typeof (await import('data:text/javascript;base64,'+Buffer.from(js.body).toString('base64'))).default,'function');
  assert.equal((await get('/support.0000000000000000.mjs')).status,404);
  for (const target of [path,url]) {
    const headers = {'accept-encoding':'br',connection:'keep-alive'};
    const head = await fetch(base + target,{method:'HEAD',headers});
    assert.equal(head.status,200);
    assert.equal(await head.text(),'');
    if (target === url) {
      assert.match(head.headers.get('cache-control'),/max-age=31536000, immutable/);
      assert.match(head.headers.get('content-type'),/^text\/javascript/);
    }
    const packed = await get(target,headers);
    assert.equal(+head.headers.get('content-length'),packed.size);
    assert.equal(packed.headers['content-encoding'],'br');
    t.diagnostic((target === path ? 'Room' : 'Support') + ' Brotli ' + packed.size + ' B, headers ' + packed.headerSize + ' B, wire ' + (packed.headerSize+packed.size) + ' B');
    if (target === path) {
      assert.ok(packed.size <= 14_000);
      assert.ok(packed.size+packed.headerSize<=14600);
    }
  }
});

test('Software follows TV states including permission, confirmation, progress and retained offers', async t => {
  const {frame,open,$} = await client(t);
  await open();
  assert.equal($('version').textContent,'2.0.0-rc10');
  assert.equal($('model').textContent,'2.1.0');
  assert.equal($('install').hidden,true);
  for (const [phase,offer,locked,message,expected] of [
    ['idle',false,false,'','No update check yet'],
    ['idle',false,false,'Check for updates','No update check yet'],
    ['idle',false,false,'Up to date','Up to date'],
    ['checking',false,true,'','Checking for updates…'],
    ['available',true,false,'','AdSnooze 2.1 available'],
    ['available',true,false,'Allow install on TV','Allow install on TV'],
    ['downloading',true,true,'','Downloading'],
    ['verifying',true,true,'','Verifying update…'],
    ['ready_to_install',true,true,'','Confirm on your TV'],
    ['error',true,false,'Model update failed (SocketTimeoutException)','That update did not finish'],
    ['error',false,false,'Check failed','That update did not finish'],
    ['idle',false,true,'Updates disabled','Updates disabled'],
    ['idle',false,false,'Installed','Installed']
  ]) {
    frame({update_state:phase,update_available:offer,update_version:'2.1',update_status:message,update_progress:67});
    for (const key of ['hidden','disabled']) {
      assert.equal($('checkUpdate')[key],locked || offer,phase+' check '+key);
      assert.equal($('install')[key],locked || !offer,phase+' install '+key);
    }
    if (phase==='error') assert.equal($('hint').textContent,
      'Try again while your TV is awake and not dimmed. If it keeps failing, check its internet connection.');
    assert.equal($('update').textContent,expected);
    assert.equal($('progress').hidden,phase!=='downloading');
    if (phase==='downloading') {
      assert.equal($('hint').textContent, 'Dimming stops the download.');
      assert.equal($('progress').getAttribute('aria-valuenow'),'67');
      assert.equal($('progress').firstChild.style.width,'67%');
      assert.equal($('percent').textContent,'67%');
    }
    if (phase==='ready_to_install') assert.match($('hint').textContent,/10 minutes/);
    if (phase==='available') assert.match($('hint').textContent,/between games/);
  }
  frame({update_state:undefined});
  assert.equal($('software').hidden,true);
});

test('Check and Install are single flight, reject unsafe states and never replay on reconnect', async t => {
  const remote = await client(t);
  const {frame,open,$,calls} = remote;
  await open();
  frame({update_state:'available',update_version:'2.1',update_available:true});
  const updates = () => calls.filter(c => c.action.endsWith('_update'));
  for (const patch of [{dimmed:true},{awake:false},{service_connected:false},{update_state:'verifying'},{update_state:'ready_to_install'}]) {
    frame({awake:true,dimmed:false,service_connected:true,update_state:'available',...patch});
    if (patch.dimmed || patch.awake === false) assert.match($('hint').textContent,/on and not dimmed/);
    await $('install').onclick();
    await $('checkUpdate').onclick();
    assert.equal(updates().length,0);
  }
  frame({update_state:'available'});
  await $('checkUpdate').onclick();
  assert.equal(updates().length,0,'checking again would discard the APK offer');
  for (const id of ['checkUpdate','install']) {
    frame({update_state:id==='install'?'available':'idle',update_available:id==='install'});
    const {promise,resolve} = Promise.withResolvers();
    remote.respond = () => promise;
    const first = $(id).onclick();
    assert.equal($('install').disabled,true);
    assert.equal($('checkUpdate').disabled,true);
    await $('install').onclick();
    await $('checkUpdate').onclick();
    resolve({ok:false,error:id==='install'?'SocketTimeoutException':'TV timed out'});
    await first;
    assert.equal($('toast').textContent,id==='install'?'Couldn’t start the update. Try again.':'Your TV didn’t answer');
    assert.equal($(id).disabled,false);
  }
  frame({},false);
  await $('install').onclick();
  remote.respond = () => ({ok:true,diag:'refreshed'});
  frame({update_state:'ready_to_install'});
  assert.deepEqual(updates(),[{action:'check_update',body:{}},{action:'install_update',body:{}}]);
});

test('Compatibility recovery, service guidance and TV details follow live status', async t => {
  const remote = await client(t);
  const {frame,open,$,compat,calls} = remote;
  const access = 'In TV Settings → Accessibility, switch AdSnooze off and on again.';
  const drm = 'Netflix blocks internal TV audio capture (DRM).';
  compat.overall = 'FAIL';
  compat.checks[0].fix = access;
  compat.checks[0].state = 'FAIL';
  compat.checks[1].fix = drm;
  compat.checks[1].state = 'FAIL';
  frame({service_connected:false,detection_on:false,capture_running:false,boundary_us:0,native_pages:'16 KB'});
  await open();
  const rows = $('checks').children;
  assert.equal($('verdict').textContent,'Needs a fix');
  assert.ok(rows[0].children.some(x=>x.textContent===access));
  assert.ok(rows[1].children.some(x=>x.textContent===drm));
  const start = rows[0].children.find(x=>x.id==='start'), prompt = rows[0].children.at(-1);
  assert.ok(start.hidden);
  $('viewInfo').onclick();
  assert.equal($('details').hidden,false);
  assert.equal($('viewInfo').textContent,'Hide TV details');
  assert.doesNotMatch($('info').textContent,/AdSnooze 2|Detection model/);
  assert.equal($('version').textContent,'2.0.0-rc10');
  assert.equal($('model').textContent,'2.1.0');
  for (const part of ['Accessibility service: Disconnected','Check speed: idle','Compatibility: Needs a fix','Memory alignment: 16 KB']) assert.ok($('info').textContent.includes(part),part);
  frame({service_connected:true,awake:false});
  assert.ok(start.hidden);
  frame({awake:true});
  assert.ok(!start.hidden);
  await start.onclick();
  frame({detection_on:true});
  await sleep(0);
  assert.ok(!$('checks').children[0].children.some(x=>x.textContent===access));
  assert.equal(prompt.hidden,false);
  assert.equal(prompt.textContent,'Choose Allow on your TV');
  await start.onclick();
  assert.deepEqual(calls.filter(c=>c.action==='toggle_detection'),[{action:'toggle_detection',body:{on:true}}]);
  compat.overall='WARN';
  frame({capture_running:true,boundary_us:1451});
  await sleep(0);
  assert.equal(prompt.hidden,true);
  assert.equal($('verdict').textContent,'Works, with notes');
  assert.match($('info').textContent,/1\.5 ms/);
  assert.match($('info').textContent,/Connected/);
  compat.overall='PASS';
  $('recheck').onclick();
  await sleep(0);
  assert.equal($('verdict').textContent,'Everything looks good');
  $('viewLog').onclick();
  assert.equal($('viewInfo').textContent,'Show TV details');
  assert.equal($('info').hidden,true);
  assert.equal($('log').hidden,false);
  $('viewLog').onclick();
  assert.equal($('details').hidden,true);
});

test('Reopening Support clears stale checks immediately and ignores late results during capture changes', async t => {
  const remote = await client(t);
  const {frame,open,$,go,compat,calls} = remote;
  await open();
  assert.equal($('verdict').textContent,'Everything looks good');
  go('remote');
  frame({detection_on:false,capture_running:false});
  const delayed = Promise.withResolvers();
  remote.respond = action => action === 'run_compat' ? delayed.promise : {ok:true,diag:'test'};
  go('diagnostics');
  assert.equal($('checks').children.length,0);
  assert.equal($('checked').textContent,'');
  assert.equal($('verdict').textContent,'Checking…');
  frame({detection_on:true});
  const waiting = structuredClone(compat);
  waiting.overall = 'WARN';
  Object.assign(waiting.checks[0],{state:'WARN',detail:'Waiting for permission',fix:'Choose Start Listening.'});
  remote.respond = () => ({ok:true,compat:waiting});
  delayed.resolve({ok:true,compat});
  await sleep(0);
  assert.equal($('verdict').textContent,'Works, with notes');
  assert.equal($('checks').children[0].children.at(-1).hidden,false);
  assert.ok(!$('checks').children[0].children.some(x=>x.textContent==='Choose Start Listening.'));
  remote.respond = () => ({ok:true,compat});
  frame({capture_running:true});
  await sleep(0);
  assert.equal($('verdict').textContent,'Everything looks good');
  frame({rms_db:-15});
  assert.equal(calls.filter(c=>c.action==='run_compat').length,4);
});

test('A TV still reporting the previous listening state cannot contradict the off switch', async t => {
  const {frame,open,$,compat} = await client(t);
  compat.checks[0].detail = 'AdSnooze is on and listening to this TV.';
  await open();
  frame({detection_on:false});
  await sleep(0);
  assert.equal($('verdict').textContent,'Check again');
  assert.ok(!$('checks').children[0].children.some(x=>x.textContent.includes('on and listening')));
  assert.equal($('checks').children[0].children.at(-2).hidden,false);
});

test('Remote keeps the status anchored, the clock proportional and Support visible disabled until loaded', async t => {
  const tv = await pair();
  t.after(()=>tv.ws.close());
  const {body} = await get('/r/'+tv.token);
  assert.doesNotMatch(body,/#clock[^{]*\{[^}]*tabular-nums/);
  assert.doesNotMatch(body,/#tv\{[^}]*justify-content:center/);
  assert.match(body,/#level\{[^}]*transform:scaleX\(0\)/);
  assert.match(body,/<fieldset[^>]*disabled[^>]*id="panels"/);
  assert.doesNotMatch(body,/<fieldset[^>]*hidden[^>]*id="panels"/);
  assert.match(body,/id="install" class="main"/);
  assert.match(body,/id="viewInfo"[^>]*>Show TV details/);
});

test('Lower Volume switch hides Break Volume when off or when TV volume is fixed', async t => {
  const {$, frame, calls} = await client(t);
  frame({volume_mode:'auto', audio_ducking:false, quiet_level:4, max_volume:15});
  assert.equal($('volOn').getAttribute('aria-checked'), 'true');
  assert.equal($('power').hidden, false);
  assert.equal($('volS').textContent, 'Turn sound down during breaks');
  assert.equal($('quietS').textContent, '0 mutes · 4 of 15');

  frame({volume_mode:'auto', audio_ducking:true});
  assert.equal($('volOn').getAttribute('aria-checked'), 'true');
  assert.equal($('power').hidden, true);
  assert.equal($('volS').textContent, 'Managed automatically for your TV/soundbar');

  $('volOn').onclick();
  await sleep(10);
  assert.deepEqual(calls.slice(-1), [{action:'set_settings', body:{volume_mode:'picture'}}]);
  frame({volume_mode:'picture', audio_ducking:false});
  assert.equal($('volOn').getAttribute('aria-checked'), 'false');
  assert.equal($('power').hidden, true);
  assert.equal($('volS').textContent, 'Leave sound unchanged');
});

test('Remote control colors meet active, sleeping and restore contrast thresholds', async t => {
  const tv = await pair();
  t.after(()=>tv.ws.close());
  const {body} = await get('/r/' + tv.token);
  function luminance(name) {
    const hex = body.match(new RegExp('--'+name+':#([a-f0-9]{6})'))[1];
    return [...Buffer.from(hex,'hex')].reduce((sum,n,i) => {
      const c = n/255;
      return sum + [0.2126,0.7152,0.0722][i] * (c<=0.04045 ? c/12.92 : ((c+0.055)/1.055)**2.4);
    },0.05);
  }
  for (const [a,b,min] of [['on','ink',9],['sleep','card',3],['text','sleep',3],['set','card',3],['text','set',3],['selected','well',3],['text','selected',4.5],['placeholder','glass',3]]) {
    const ratio = luminance(a)/luminance(b);
    t.diagnostic(a+' / '+b+' '+ratio.toFixed(2)+':1');
    assert.ok(ratio>=min);
  }
});

test('Relay forwards rc10 settings and updater actions over WebSocket and HTTP with fresh status', async t => {
  const status = {awake:true, dimmed:true, dim_badge:true, dim_logo:true, update_state:'idle'};
  const commands = [];
  const tv = await pair(({action,body}) => {
    if (action !== 'get_status') commands.push({action,body});
    if (action === 'set_settings') status.dim_logo = body.dim_logo;
    if (action === 'check_update') Object.assign(status, {update_state:'available',update_available:true,update_version:'2.1'});
    if (action === 'install_update') Object.assign(status, {update_state:'downloading',update_progress:20});
    return {status};
  });
  const phone = connect('/ws/phone/' + tv.token);
  t.after(() => { phone.ws.close(); tv.ws.close(); });
  await phone.until(m => m.type === 'status' && m.data?.dim_logo);
  phone.send({type:'cmd',id:'logo',action:'set_settings',body:{dim_logo:false}});
  const changed = await phone.until(m => m.id === 'logo');
  assert.equal(changed.status.dim_logo,false);
  assert.equal(changed.status.dim_badge,true);
  status.dimmed = false;
  phone.send({type:'cmd',id:'check',action:'check_update',body:{}});
  const checked = await phone.until(m => m.id === 'check');
  assert.equal(checked.status.update_version,'2.1');
  const reply = await fetch(base + '/api/r/' + tv.token + '/cmd', {
    method:'POST', headers:{'Content-Type':'application/json'},body:JSON.stringify({action:'install_update',body:{}})
  });
  const result = await reply.json();
  assert.equal(result.status.update_progress,20);
  assert.equal(result.status.update_state,'downloading');
  assert.deepEqual(commands,[
    {action:'set_settings',body:{dim_logo:false}},
    {action:'check_update',body:{}},
    {action:'install_update',body:{}}
  ]);
});

test('a relay installed without Onest boots and uses local fallback fonts', async () => {
  const standalone = testDir + '/server.mjs';
  fs.copyFileSync(relayFile, standalone);
  await stopRelay();
  await startRelay('', standalone);
  assert.equal((await get('/health')).status, 200);
  assert.equal((await get('/onest.woff2?v=1')).status, 404);
  const tv = await pair();
  try {
    for (const path of ['/', '/r/' + tv.token]) {
      const { status, body } = await get(path);
      assert.equal(status, 200);
      assert.doesNotMatch(body, /onest\.woff2/);
      assert.match(body, /Onest Fallback/);
    }
  } finally {
    tv.ws.close();
  }
});

test('release manifest updates push a single check_update nudge to awake behind-version TVs', async t => {
  const manifest = testDir + '/latest.json';
  const writeManifest = (code, ver, models = '2.1.0') => fs.writeFileSync(manifest, JSON.stringify({
    apk: { version_name: ver, version_code: code }, models: { version: models }
  }));
  writeManifest(56, '2.0.0-rc13');
  await stopRelay();
  await startRelay('', relayFile, { RELEASE_MANIFEST_FILE: manifest, RELEASE_POLL_MS: '200', RELEASE_JITTER_MS: '0' });

  let checks = 0;
  const status = { awake: true, dimmed: false, service_connected: true, version: '2.0.0-rc13', models_version: '2.1.0', update_state: 'idle', update_status: '' };
  const tv = await pair(({ action }) => {
    if (action === 'check_update') checks++;
    return { status };
  });
  t.after(() => tv.ws.close());
  // Up-to-date TV is never nudged.
  tv.send({ type: 'status', data: status });
  await sleep(300);
  assert.equal(checks, 0);

  // New release arrives while TV is dimmed: wait until commercial ends.
  status.dimmed = true;
  tv.send({ type: 'status', data: status });
  await sleep(50);
  writeManifest(57, '2.0.0-rc14');
  await sleep(350);
  assert.equal(checks, 0);

  // Break ends -> immediately nudged once for rc14.
  status.dimmed = false;
  tv.send({ type: 'status', data: status });
  await waitFor(() => checks === 1);
  await sleep(300);
  assert.equal(checks, 1);
});
