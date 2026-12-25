'use strict';

/**
 * End-to-end tests for model_host.js crypto + relay + local OpenAI upstream.
 *
 * Run:
 *   /opt/homebrew/bin/node --test tools/model-relay/test_model_host.js
 *
 * Node's test runner applies each test's timeout, and every child process /
 * HTTP server / socket is destroyed in t.after() cleanup.
 */

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const crypto = require('node:crypto');

const HOST_MODULE = require('./model_host.js');

const HERE = __dirname;
const RELAY_SCRIPT = path.join(HERE, 'model_relay_server.py');
const HOST_SCRIPT = path.join(HERE, 'model_host.js');
const CLIENT_TOKEN = 'test-client-token-abc';
const HOST_TOKEN = 'test-host-token-def';
const UPSTREAM_KEY = 'omlx-secret-upstream-key';
const DEVICE = 'pc';

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function httpJson({ host = '127.0.0.1', port, method = 'GET', path: reqPath, token, body, timeoutMs = 10000 }) {
  return new Promise((resolve, reject) => {
    const headers = { Accept: 'application/json', Connection: 'close' };
    if (token) headers.Authorization = 'Bearer ' + token;
    const data = body === undefined ? null : Buffer.from(JSON.stringify(body), 'utf8');
    if (data) {
      headers['Content-Type'] = 'application/json; charset=utf-8';
      headers['Content-Length'] = String(data.length);
    }
    const req = http.request({ host, port, method, path: reqPath, headers, timeout: timeoutMs }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString('utf8');
        let parsed = null;
        try {
          parsed = JSON.parse(text);
        } catch (_) {
          parsed = null;
        }
        resolve({ status: res.statusCode, text, json: parsed });
      });
      res.on('error', reject);
    });
    req.on('timeout', () => req.destroy(new Error('httpJson timeout')));
    req.on('error', reject);
    if (data) req.write(data);
    req.end();
  });
}

function startRelay() {
  return new Promise((resolve, reject) => {
    const proc = spawn('python3', [RELAY_SCRIPT, '--port', '0', '--bind', '127.0.0.1'], {
      env: {
        ...process.env,
        WMODEL_CLIENT_TOKEN: CLIENT_TOKEN,
        WMODEL_HOST_TOKEN: HOST_TOKEN,
      },
      stdio: ['ignore', 'ignore', 'pipe'],
    });
    let stderr = '';
    const timer = setTimeout(() => {
      proc.kill('SIGKILL');
      reject(new Error('relay start timeout: ' + stderr));
    }, 8000);
    proc.stderr.on('data', (chunk) => {
      stderr += chunk.toString('utf8');
      const match = /listening on http:\/\/127\.0\.0\.1:(\d+)/.exec(stderr);
      if (match) {
        clearTimeout(timer);
        resolve({ proc, port: Number(match[1]), getLogs: () => stderr });
      }
    });
    proc.on('exit', (code, signal) => {
      clearTimeout(timer);
      reject(new Error(`relay exited early code=${code} signal=${signal} logs=${stderr}`));
    });
  });
}

function stopChild(proc) {
  if (!proc || proc.exitCode !== null) return Promise.resolve();
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      try {
        proc.kill('SIGKILL');
      } catch (_) {}
      resolve();
    }, 5000);
    proc.once('exit', () => {
      clearTimeout(timer);
      resolve();
    });
    try {
      proc.kill('SIGTERM');
    } catch (_) {
      clearTimeout(timer);
      resolve();
    }
  });
}

async function waitFor(fn, timeoutMs = 8000, intervalMs = 80) {
  const deadline = Date.now() + timeoutMs;
  let lastErr;
  while (Date.now() < deadline) {
    try {
      const value = await fn();
      if (value) return value;
    } catch (err) {
      lastErr = err;
    }
    await sleep(intervalMs);
  }
  throw lastErr || new Error('waitFor timeout');
}

async function createTestEnv(t, { upstreamHandler }) {
  const relay = await startRelay();
  const upstreamServer = http.createServer(upstreamHandler);
  await new Promise((resolve) => upstreamServer.listen(0, '127.0.0.1', resolve));
  const upstreamPort = upstreamServer.address().port;
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'wmobile-model-host-test-'));
  const rootKey = HOST_MODULE.b64url(crypto.randomBytes(32));
  const config = {
    relay_url: `http://127.0.0.1:${relay.port}`,
    device_id: DEVICE,
    host_token: HOST_TOKEN,
    client_token: CLIENT_TOKEN,
    e2e_key: rootKey,
    upstream_base_url: `http://127.0.0.1:${upstreamPort}/v1`,
    upstream_api_key: UPSTREAM_KEY,
  };
  const configPath = path.join(tmpDir, 'config.json');
  fs.writeFileSync(configPath, JSON.stringify(config), { mode: 0o600 });
  let hostLogs = '';
  const hostProc = spawn(process.execPath, [HOST_SCRIPT, '--config', configPath], {
    stdio: ['ignore', 'ignore', 'pipe'],
    env: { ...process.env, NODE_ENV: 'test' },
  });
  hostProc.stderr.on('data', (chunk) => {
    hostLogs += chunk.toString('utf8');
  });
  const cleanup = async () => {
    await stopChild(hostProc);
    await new Promise((resolve) => {
      try {
        upstreamServer.close(() => resolve());
        upstreamServer.closeAllConnections();
      } catch (_) {
        resolve();
      }
    });
    await stopChild(relay.proc);
    try {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    } catch (_) {}
  };
  t.after(cleanup);

  // Wait until the host has polled the relay and is marked online.
  await waitFor(async () => {
    const res = await httpJson({
      port: relay.port,
      path: `/api/client/recv?device=${DEVICE}&after=latest&wait=0`,
      token: CLIENT_TOKEN,
    });
    return res.status === 200 && res.json && res.json.hostOnline === true;
  });
  return {
    relayPort: relay.port,
    upstreamPort,
    rootKey,
    keys: HOST_MODULE.deriveKeys(rootKey),
    hostLogs: () => hostLogs,
    relayLogs: relay.getLogs,
    hostProc,
  };
}

class TestClient {
  constructor(env) {
    this.env = env;
    this.cursor = null;
    this.hostOnline = false;
  }

  async init() {
    const res = await httpJson({
      port: this.env.relayPort,
      path: `/api/client/recv?device=${DEVICE}&after=latest&wait=0`,
      token: CLIENT_TOKEN,
    });
    assert.equal(res.status, 200);
    this.cursor = res.json.head;
    this.hostOnline = res.json.hostOnline;
  }

  async sendFrame(frame) {
    const res = await httpJson({
      port: this.env.relayPort,
      method: 'POST',
      path: `/api/client/send?device=${DEVICE}`,
      token: CLIENT_TOKEN,
      body: frame,
    });
    assert.equal(res.status, 200, res.text);
    assert.equal(res.json.ok, true);
    return res.json.seq;
  }

  async encryptAndSend(rid, seq, plaintext, keys = this.env.keys) {
    const frame = HOST_MODULE.encryptFrame(keys, HOST_MODULE.DIR_C2H, DEVICE, rid, seq, plaintext);
    await this.sendFrame(frame);
    return frame;
  }

  async sendRequestFrames(rid, { method, path: reqPath, body }) {
    let seq = 1;
    const bodyBuf = body == null ? Buffer.alloc(0) : Buffer.from(JSON.stringify(body), 'utf8');
    await this.encryptAndSend(
      rid,
      seq++,
      HOST_MODULE.makeControlFrame({
        type: 'request',
        method,
        path: reqPath,
        headers: { 'content-type': 'application/json' },
      }),
    );
    const frames = [];
    for (let offset = 0; offset < bodyBuf.length; offset += HOST_MODULE.CHUNK_BYTES) {
      const chunk = bodyBuf.subarray(offset, Math.min(bodyBuf.length, offset + HOST_MODULE.CHUNK_BYTES));
      const frame = await this.encryptAndSend(rid, seq++, HOST_MODULE.makeBodyFrame(HOST_MODULE.FT_REQ_BODY, chunk));
      frames.push(frame);
    }
    await this.encryptAndSend(rid, seq++, HOST_MODULE.makeControlFrame({ type: 'end' }));
    return seq - 1;
  }

  async nextHostFrames(timeoutMs = 12000) {
    const res = await httpJson({
      port: this.env.relayPort,
      path: `/api/client/recv?device=${DEVICE}&after=${this.cursor}&wait=10`,
      token: CLIENT_TOKEN,
      timeoutMs,
    });
    assert.equal(res.status, 200, res.text);
    this.hostOnline = res.json.hostOnline;
    if (res.json.gap) throw new Error('relay gap');
    this.cursor = res.json.head;
    return res.json.messages.map((m) => m.payload);
  }

  async collectResponse(rid, { keys = this.env.keys, maxFrames = 2000, timeoutMs = 20000 } = {}) {
    let expectedSeq = 1;
    let response = null;
    const bodyChunks = [];
    const arrivals = [];
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      const frames = await this.nextHostFrames(Math.min(15000, Math.max(1000, deadline - Date.now())));
      for (const frame of frames) {
        if (frame.control) {
          if (frame.control === 'key_mismatch') {
            return { keyMismatch: true, hostKid: frame.kid };
          }
          continue;
        }
        if (frame.rid !== rid) continue;
        if (frame.seq < expectedSeq) continue; // duplicate outer delivery
        assert.equal(frame.seq, expectedSeq, `expected frame seq ${expectedSeq}, got ${frame.seq}`);
        const plain = HOST_MODULE.decryptFrame(keys, HOST_MODULE.DIR_H2C, DEVICE, rid, expectedSeq, frame);
        expectedSeq += 1;
        const parsed = HOST_MODULE.parsePlaintext(plain);
        if (parsed.type === HOST_MODULE.FT_CONTROL) {
          if (parsed.control.type === 'response') {
            response = parsed.control;
          } else if (parsed.control.type === 'end') {
            return { response, body: Buffer.concat(bodyChunks), arrivals, ended: true, frames: expectedSeq - 1 };
          } else if (parsed.control.type === 'error') {
            return { response, body: Buffer.concat(bodyChunks), arrivals, error: parsed.control, frames: expectedSeq - 1 };
          }
        } else if (parsed.type === HOST_MODULE.FT_RESP_BODY) {
          bodyChunks.push(parsed.payload);
          arrivals.push(Date.now());
        }
        if (expectedSeq > maxFrames) throw new Error('too many response frames');
      }
    }
    throw new Error('collectResponse timeout');
  }
}

function newRid() {
  return crypto.randomBytes(16).toString('hex');
}

test('crypto: HKDF+AES-GCM roundtrip, AAD bindings, tamper/key errors', () => {
  const root = HOST_MODULE.b64url(crypto.randomBytes(32));
  const keys = HOST_MODULE.deriveKeys(root);
  assert.equal(keys.kid.length, 16);
  const rid = newRid();
  const nonce = crypto.randomBytes(12);
  const plain = HOST_MODULE.makeControlFrame({ type: 'request', method: 'GET', path: '/models' });
  const frame = HOST_MODULE.encryptFrame(keys, HOST_MODULE.DIR_C2H, DEVICE, rid, 7, plain, nonce);
  assert.equal(frame.v, 1);
  assert.equal(frame.seq, 7);
  assert.equal(frame.kid, keys.kid);
  const decrypted = HOST_MODULE.decryptFrame(keys, HOST_MODULE.DIR_C2H, DEVICE, rid, 7, frame);
  assert.deepEqual(decrypted, plain);
  assert.deepEqual(HOST_MODULE.parsePlaintext(decrypted).control, {
    type: 'request',
    method: 'GET',
    path: '/models',
  });

  // Wrong direction / request id / sequence / device / AAD mutation must fail.
  assert.throws(() => HOST_MODULE.decryptFrame(keys, HOST_MODULE.DIR_H2C, DEVICE, rid, 7, frame), /decrypt failed/);
  assert.throws(() => HOST_MODULE.decryptFrame(keys, HOST_MODULE.DIR_C2H, 'other', rid, 7, frame), /decrypt failed/);
  assert.throws(() => HOST_MODULE.decryptFrame(keys, HOST_MODULE.DIR_C2H, DEVICE, 'b'.repeat(32), 7, frame), /request id/);
  assert.throws(() => HOST_MODULE.decryptFrame(keys, HOST_MODULE.DIR_C2H, DEVICE, rid, 8, frame), /sequence/);

  // Key mismatch identifies remote kid.
  const other = HOST_MODULE.deriveKeys(HOST_MODULE.b64url(crypto.randomBytes(32)));
  try {
    HOST_MODULE.decryptFrame(other, HOST_MODULE.DIR_C2H, DEVICE, rid, 7, frame);
    assert.fail('expected key mismatch');
  } catch (err) {
    assert.equal(err.code, 'key_mismatch');
    assert.equal(err.remoteKid, keys.kid);
  }

  // Tampering ciphertext or tag fails auth.
  const data = HOST_MODULE.b64urlDecode(frame.data);
  const tampered = { ...frame, data: HOST_MODULE.b64url(data.map((b, i) => (i === 0 ? b ^ 1 : b))) };
  assert.throws(() => HOST_MODULE.decryptFrame(keys, HOST_MODULE.DIR_C2H, DEVICE, rid, 7, tampered), /decrypt failed/);

  // Non-canonical/malformed base64url rejected.
  assert.throws(() => HOST_MODULE.b64urlDecode('abc$'));
  assert.throws(() => HOST_MODULE.decodeKey('short'));
});

test('end-to-end: models, encrypted streaming SSE, key mismatch, cancel', { timeout: 45000 }, async (t) => {
  const upstreamRequests = [];
  let cancelObserved = false;
  let canceledRequestResolve;
  const canceledRequest = new Promise((resolve) => {
    canceledRequestResolve = resolve;
  });
  const env = await createTestEnv(t, {
    upstreamHandler: (req, res) => {
      upstreamRequests.push({ method: req.method, url: req.url, auth: req.headers.authorization });
      if (req.headers.authorization !== 'Bearer ' + UPSTREAM_KEY) {
        res.writeHead(401, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'bad upstream key' } }));
        return;
      }
      if (req.method === 'GET' && req.url === '/v1/models') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ object: 'list', data: [{ id: 'mock-model-1', object: 'model' }] }));
        return;
      }
      if (req.method === 'POST' && req.url === '/v1/chat/completions') {
        const chunks = [];
        req.on('data', (c) => chunks.push(c));
        req.on('end', () => {
          const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
          if (body.messages && body.messages[0].content === 'HANG_FOR_CANCEL') {
            res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
            res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: 'first' } }] })}\n\n`);
            req.on('close', () => {
              cancelObserved = true;
              canceledRequestResolve();
            });
            res.on('close', () => {
              cancelObserved = true;
              canceledRequestResolve();
            });
            return;
          }
          res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
          const parts = ['SECRET_STREAM_A', 'SECRET_STREAM_B', 'SECRET_STREAM_C'];
          let i = 0;
          const sendNext = () => {
            if (res.destroyed || res.writableEnded) return;
            if (i < parts.length) {
              res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: parts[i] } }] })}\n\n`);
              i += 1;
              setTimeout(sendNext, 140);
            } else {
              res.write('data: [DONE]\n\n');
              res.end();
            }
          };
          sendNext();
        });
        return;
      }
      res.writeHead(404, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: { message: 'not found' } }));
    },
  });
  const client = new TestClient(env);
  await client.init();

  // 1) GET /models through E2E relay.
  {
    const rid = newRid();
    await client.sendRequestFrames(rid, { method: 'GET', path: '/models' });
    const got = await client.collectResponse(rid);
    assert.equal(got.ended, true);
    assert.equal(got.response.status, 200);
    assert.match(got.response.headers['content-type'], /application\/json/);
    const parsed = JSON.parse(got.body.toString('utf8'));
    assert.equal(parsed.data[0].id, 'mock-model-1');
    assert.equal(upstreamRequests[0].auth, 'Bearer ' + UPSTREAM_KEY);
  }

  // 2) Streaming POST /chat/completions: ciphertext must not leak plaintext,
  // streaming chunks must arrive incrementally rather than at the end.
  {
    const rid = newRid();
    const prompt = 'SECRET_PROMPT_TOP_SECRET_' + 'x'.repeat(30000);
    const sentFrames = [];
    // Capture outbound frames by wrapping encryptAndSend via manual loop.
    let seq = 1;
    const body = Buffer.from(JSON.stringify({ model: 'mock', stream: true, messages: [{ role: 'user', content: prompt }] }), 'utf8');
    const first = HOST_MODULE.encryptFrame(
      env.keys,
      HOST_MODULE.DIR_C2H,
      DEVICE,
      rid,
      seq++,
      HOST_MODULE.makeControlFrame({ type: 'request', method: 'POST', path: '/chat/completions' }),
    );
    sentFrames.push(first);
    await client.sendFrame(first);
    for (let off = 0; off < body.length; off += HOST_MODULE.CHUNK_BYTES) {
      const frame = HOST_MODULE.encryptFrame(
        env.keys,
        HOST_MODULE.DIR_C2H,
        DEVICE,
        rid,
        seq++,
        HOST_MODULE.makeBodyFrame(HOST_MODULE.FT_REQ_BODY, body.subarray(off, Math.min(body.length, off + HOST_MODULE.CHUNK_BYTES))),
      );
      sentFrames.push(frame);
      await client.sendFrame(frame);
    }
    const endFrame = HOST_MODULE.encryptFrame(
      env.keys,
      HOST_MODULE.DIR_C2H,
      DEVICE,
      rid,
      seq++,
      HOST_MODULE.makeControlFrame({ type: 'end' }),
    );
    sentFrames.push(endFrame);
    await client.sendFrame(endFrame);
    for (const frame of sentFrames) {
      assert.ok(!JSON.stringify(frame).includes('SECRET_PROMPT_TOP_SECRET'));
    }
    const got = await client.collectResponse(rid);
    assert.equal(got.ended, true);
    assert.equal(got.response.status, 200);
    assert.match(got.response.headers['content-type'], /text\/event-stream/);
    const text = got.body.toString('utf8');
    assert.match(text, /SECRET_STREAM_A/);
    assert.match(text, /SECRET_STREAM_B/);
    assert.match(text, /SECRET_STREAM_C/);
    assert.match(text, /\[DONE\]/);
    assert.ok(got.arrivals.length >= 3, 'expected streaming chunks in multiple frames, got ' + got.arrivals.length);
    const span = got.arrivals[got.arrivals.length - 1] - got.arrivals[0];
    assert.ok(span >= 160, 'expected incremental streaming, arrival span ms=' + span);
    assert.ok(upstreamRequests.some((r) => r.method === 'POST' && r.url === '/v1/chat/completions'));
    assert.ok(!env.hostLogs().includes('SECRET_PROMPT'));
    assert.ok(!env.hostLogs().includes('SECRET_STREAM'));
    assert.ok(!env.relayLogs().includes('SECRET_PROMPT'));
    assert.ok(!env.relayLogs().includes('SECRET_STREAM'));
  }

  // 3) Wrong E2E key: host replies minimal key_mismatch control (no plaintext).
  {
    const otherKey = HOST_MODULE.b64url(crypto.randomBytes(32));
    const wrongKeys = HOST_MODULE.deriveKeys(otherKey);
    const rid = newRid();
    const frame = HOST_MODULE.encryptFrame(
      wrongKeys,
      HOST_MODULE.DIR_C2H,
      DEVICE,
      rid,
      1,
      HOST_MODULE.makeControlFrame({ type: 'request', method: 'GET', path: '/models' }),
    );
    await client.sendFrame(frame);
    let mismatch = null;
    const deadline = Date.now() + 5000;
    while (Date.now() < deadline && !mismatch) {
      const frames = await client.nextHostFrames(3000);
      for (const f of frames) {
        if (f.control === 'key_mismatch') mismatch = f;
      }
    }
    assert.ok(mismatch, 'expected key_mismatch control');
    assert.equal(mismatch.kid, env.keys.kid);
  }

  // 4) Cancel aborts the in-flight local upstream request.
  {
    const rid = newRid();
    await client.sendRequestFrames(rid, {
      method: 'POST',
      path: '/chat/completions',
      body: { model: 'mock', stream: true, messages: [{ role: 'user', content: 'HANG_FOR_CANCEL' }] },
    });
    // Wait for the response head / first chunk before canceling.
    let firstContentSeen = false;
    let expectedSeq = 1;
    const deadline = Date.now() + 8000;
    while (Date.now() < deadline && !firstContentSeen) {
      const frames = await client.nextHostFrames(4000);
      for (const frame of frames) {
        if (frame.rid !== rid || frame.seq < expectedSeq) continue;
        const plain = HOST_MODULE.decryptFrame(env.keys, HOST_MODULE.DIR_H2C, DEVICE, rid, frame.seq, frame);
        expectedSeq = frame.seq + 1;
        const parsed = HOST_MODULE.parsePlaintext(plain);
        if (parsed.type === HOST_MODULE.FT_RESP_BODY && parsed.payload.toString('utf8').includes('first')) {
          firstContentSeen = true;
        }
      }
    }
    assert.equal(firstContentSeen, true);
    // Send encrypted cancel frame with next sequence from client side.
    const cancelSeq = 1 + 1 + 1 + 1; // request, body, end = seq 3 => cancel seq 4
    await client.encryptAndSend(rid, cancelSeq, HOST_MODULE.makeControlFrame({ type: 'cancel' }));
    await Promise.race([canceledRequest, sleep(4000).then(() => Promise.reject(new Error('upstream cancel timeout')))]);
    assert.equal(cancelObserved, true);
  }

  // 5) Host enforces route allowlist and surfaces encrypted error.
  {
    const rid = newRid();
    await client.encryptAndSend(
      rid,
      1,
      HOST_MODULE.makeControlFrame({ type: 'request', method: 'GET', path: '/admin' }),
    );
    await client.encryptAndSend(rid, 2, HOST_MODULE.makeControlFrame({ type: 'end' }));
    const got = await client.collectResponse(rid);
    assert.ok(got.error, 'expected encrypted error for disallowed route');
    assert.equal(got.error.code, 'unsupported_route');
  }
});
