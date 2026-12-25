#!/usr/bin/env node
'use strict';

/**
 * WMobileAgent model host daemon (Node.js, macOS/Linux).
 *
 * Connects outbound to the model relay, receives end-to-end encrypted OpenAI
 * requests, decrypts them locally, calls the local OpenAI-compatible server
 * (oMLX) with its local API key, and streams encrypted SSE chunks back.
 *
 * The relay only ever sees ciphertext frames and minimal metadata.
 */

const crypto = require('node:crypto');
const fs = require('node:fs');
const http = require('node:http');
const https = require('node:https');
const os = require('node:os');
const path = require('node:path');
const { URL, URLSearchParams } = require('node:url');

const PROTOCOL = 'wmobile-model-e2e-v1';
const KEY_PREFIX = PROTOCOL + ':';
const KEY_BYTES = 32;
const NONCE_BYTES = 12;
const TAG_BYTES = 16;
const CHUNK_BYTES = 24 * 1024;
const STREAM_FLUSH_BYTES = 16 * 1024;
const STREAM_FLUSH_MS = 40;
const DEFAULT_MAX_REQUEST_BYTES = 8 * 1024 * 1024;
const DEFAULT_UPSTREAM_IDLE_TIMEOUT_MS = 600000;
const RELAY_WAIT_SECONDS = 20;
const RELAY_POLL_TIMEOUT_MS = 35000;
const RELAY_POST_TIMEOUT_MS = 15000;
const HOST_ONLINE_TTL_HINT = 45;
const COMPLETED_RID_TTL_MS = 10 * 60 * 1000;
const PENDING_SESSION_TTL_MS = 120 * 1000;

const SALT = Buffer.from(PROTOCOL, 'utf8');
const INFO_C2H = Buffer.from(PROTOCOL + ' c2h', 'utf8');
const INFO_H2C = Buffer.from(PROTOCOL + ' h2c', 'utf8');
const INFO_KID = Buffer.from(PROTOCOL + ' key-id', 'utf8');
const DIR_C2H = 'c2h';
const DIR_H2C = 'h2c';

const FT_CONTROL = 1;
const FT_REQ_BODY = 2;
const FT_RESP_BODY = 3;

const RID_RE = /^[A-Za-z0-9_-]{8,64}$/;
const DEVICE_RE = /^[A-Za-z0-9._-]{1,64}$/;
const ALLOWED_ROUTES = new Map([
  ['GET /models', true],
  ['POST /chat/completions', true],
]);

function log(message) {
  const stamp = new Date().toISOString().replace('T', ' ').slice(0, 19);
  try {
    process.stderr.write(`[${stamp}] [model-host] ${message}\n`);
  } catch (_) {
    // never fail because of logging
  }
}

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function b64urlDecode(text) {
  if (typeof text !== 'string' || !/^[A-Za-z0-9_-]+$/.test(text)) {
    throw new Error('invalid base64url');
  }
  const buf = Buffer.from(text, 'base64url');
  // Reject non-canonical trailing bits if any (Node is lenient otherwise).
  if (b64url(buf) !== text) throw new Error('non-canonical base64url');
  return buf;
}

function normalizeKey(raw) {
  const trimmed = String(raw == null ? '' : raw).trim();
  if (trimmed.toLowerCase().startsWith(KEY_PREFIX)) {
    return trimmed.slice(KEY_PREFIX.length).trim();
  }
  return trimmed;
}

function decodeKey(raw) {
  const normalized = normalizeKey(raw);
  if (!normalized) throw new Error('empty e2e key');
  const bytes = b64urlDecode(normalized);
  if (bytes.length !== KEY_BYTES) throw new Error('e2e key must be 32 bytes');
  return bytes;
}

function hkdf(root, info, length) {
  return Buffer.from(crypto.hkdfSync('sha256', root, SALT, info, length));
}

function deriveKeys(raw) {
  const root = decodeKey(raw);
  const c2h = hkdf(root, INFO_C2H, KEY_BYTES);
  const h2c = hkdf(root, INFO_H2C, KEY_BYTES);
  const kid = hkdf(root, INFO_KID, 8).toString('hex');
  return { root, c2h, h2c, kid };
}

function buildAad(kid, device, dir, rid, seq, nonceB64) {
  return Buffer.from(
    `${PROTOCOL}\n` +
      `alg=A256GCM\n` +
      `kid=${kid}\n` +
      `device=${device}\n` +
      `dir=${dir}\n` +
      `rid=${rid}\n` +
      `seq=${seq}\n` +
      `nonce=${nonceB64}`,
    'utf8',
  );
}

function encryptFrame(keys, dir, device, rid, seq, plaintext, nonceOverride) {
  const key = dir === DIR_C2H ? keys.c2h : keys.h2c;
  const nonce = nonceOverride ? Buffer.from(nonceOverride) : crypto.randomBytes(NONCE_BYTES);
  if (nonce.length !== NONCE_BYTES) throw new Error('invalid nonce length');
  const nonceB64 = b64url(nonce);
  const aad = buildAad(keys.kid, device, dir, rid, seq, nonceB64);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, nonce, { authTagLength: 16 });
  cipher.setAAD(aad);
  const ciphertext = Buffer.concat([cipher.update(Buffer.from(plaintext)), cipher.final()]);
  const tag = cipher.getAuthTag();
  return {
    v: 1,
    kid: keys.kid,
    rid,
    seq,
    nonce: nonceB64,
    data: b64url(Buffer.concat([ciphertext, tag])),
  };
}

function decryptFrame(keys, dir, device, expectedRid, expectedSeq, frame) {
  if (!frame || typeof frame !== 'object' || Array.isArray(frame)) {
    const err = new Error('invalid frame');
    err.code = 'invalid_frame';
    throw err;
  }
  if (frame.v !== 1) {
    const err = new Error('unsupported frame version');
    err.code = 'unsupported_version';
    throw err;
  }
  if (frame.kid !== keys.kid) {
    const err = new Error('key mismatch');
    err.code = 'key_mismatch';
    err.remoteKid = typeof frame.kid === 'string' ? frame.kid : '';
    throw err;
  }
  if (frame.rid !== expectedRid) {
    const err = new Error('request id mismatch');
    err.code = 'bad_rid';
    throw err;
  }
  if (frame.seq !== expectedSeq) {
    const err = new Error('sequence mismatch');
    err.code = 'bad_seq';
    throw err;
  }
  const nonce = b64urlDecode(frame.nonce);
  if (nonce.length !== NONCE_BYTES) {
    const err = new Error('invalid nonce');
    err.code = 'invalid_frame';
    throw err;
  }
  const data = b64urlDecode(frame.data);
  if (data.length < TAG_BYTES) {
    const err = new Error('invalid ciphertext');
    err.code = 'invalid_frame';
    throw err;
  }
  const ciphertext = data.subarray(0, data.length - TAG_BYTES);
  const tag = data.subarray(data.length - TAG_BYTES);
  const key = dir === DIR_C2H ? keys.c2h : keys.h2c;
  const aad = buildAad(keys.kid, device, dir, expectedRid, expectedSeq, frame.nonce);
  try {
    const decipher = crypto.createDecipheriv('aes-256-gcm', key, nonce, { authTagLength: 16 });
    decipher.setAAD(aad);
    decipher.setAuthTag(tag);
    return Buffer.concat([decipher.update(ciphertext), decipher.final()]);
  } catch (cause) {
    const err = new Error('decrypt failed');
    err.code = 'decrypt_failed';
    err.cause = cause;
    throw err;
  }
}

function makeControlFrame(obj) {
  return Buffer.concat([Buffer.from([FT_CONTROL]), Buffer.from(JSON.stringify(obj), 'utf8')]);
}

function makeBodyFrame(type, data) {
  return Buffer.concat([Buffer.from([type]), Buffer.from(data)]);
}

function parsePlaintext(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 1) {
    const err = new Error('empty plaintext frame');
    err.code = 'invalid_frame';
    throw err;
  }
  const type = buf[0];
  const payload = buf.subarray(1);
  if (type === FT_CONTROL) {
    let obj;
    try {
      obj = JSON.parse(payload.toString('utf8'));
    } catch (_) {
      const err = new Error('invalid control json');
      err.code = 'invalid_frame';
      throw err;
    }
    if (!obj || typeof obj !== 'object' || Array.isArray(obj)) {
      const err = new Error('invalid control object');
      err.code = 'invalid_frame';
      throw err;
    }
    return { type, control: obj };
  }
  return { type, payload };
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function safeLogError(err) {
  const code = err && err.code ? String(err.code) : '';
  const message = err && err.message ? String(err.message) : String(err);
  return code ? `${code}: ${message}` : message;
}

function parseArgs(argv) {
  const args = { config: path.join(os.homedir(), '.config', 'wmobile-model-host', 'config.json'), printPairing: false };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--config' && i + 1 < argv.length) {
      args.config = path.resolve(argv[i + 1]);
      i += 1;
    } else if (arg === '--print-pairing') {
      args.printPairing = true;
    } else if (arg === '--help' || arg === '-h') {
      args.help = true;
    } else {
      throw new Error('unknown argument: ' + arg);
    }
  }
  return args;
}

function loadConfig(configPath) {
  let raw;
  try {
    raw = fs.readFileSync(configPath, 'utf8');
  } catch (err) {
    throw new Error(`cannot read config ${configPath}: ${safeLogError(err)}`);
  }
  let obj;
  try {
    obj = JSON.parse(raw);
  } catch (_) {
    throw new Error(`invalid JSON in ${configPath}`);
  }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) {
    throw new Error('config must be a JSON object');
  }
  const relayUrl = String(obj.relay_url || '').trim().replace(/\/+$/, '');
  if (!/^https?:\/\//i.test(relayUrl)) throw new Error('relay_url must start with http:// or https://');
  const deviceId = obj.device_id == null ? 'pc' : String(obj.device_id).trim();
  if (!DEVICE_RE.test(deviceId)) throw new Error('invalid device_id');
  const hostToken = String(obj.host_token || '');
  if (!hostToken || /[\r\n]/.test(hostToken)) throw new Error('host_token required');
  const clientToken = obj.client_token == null ? '' : String(obj.client_token);
  if (/[\r\n]/.test(clientToken)) throw new Error('invalid client_token');
  const e2eKey = normalizeKey(obj.e2e_key);
  deriveKeys(e2eKey); // validate
  const upstreamBase = String(obj.upstream_base_url || 'http://127.0.0.1:8000/v1').trim().replace(/\/+$/, '');
  let parsedUpstream;
  try {
    parsedUpstream = new URL(upstreamBase);
  } catch (_) {
    throw new Error('invalid upstream_base_url');
  }
  if (parsedUpstream.protocol !== 'http:' && parsedUpstream.protocol !== 'https:') {
    throw new Error('upstream_base_url must be http:// or https://');
  }
  const upstreamApiKey = obj.upstream_api_key == null ? '' : String(obj.upstream_api_key);
  const maxRequestBytes = Number.isFinite(Number(obj.max_request_bytes)) && Number(obj.max_request_bytes) > 0
    ? Math.min(Math.floor(Number(obj.max_request_bytes)), 64 * 1024 * 1024)
    : DEFAULT_MAX_REQUEST_BYTES;
  const upstreamIdleTimeoutMs = Number.isFinite(Number(obj.upstream_idle_timeout_ms)) && Number(obj.upstream_idle_timeout_ms) > 0
    ? Math.min(Math.floor(Number(obj.upstream_idle_timeout_ms)), 60 * 60 * 1000)
    : DEFAULT_UPSTREAM_IDLE_TIMEOUT_MS;
  return {
    relayUrl,
    deviceId,
    hostToken,
    clientToken,
    e2eKey,
    upstreamBase,
    upstreamApiKey,
    maxRequestBytes,
    upstreamIdleTimeoutMs,
  };
}

function pairingUri(config) {
  const params = new URLSearchParams();
  params.set('url', config.relayUrl);
  params.set('device', config.deviceId);
  params.set('token', config.clientToken || '');
  params.set('key', normalizeKey(config.e2eKey));
  return 'wmobile-model://connect?' + params.toString();
}

// ---------------------------------------------------------------------------
// Relay HTTP client
// ---------------------------------------------------------------------------

class RelayClient {
  constructor(baseUrl, deviceId, roleToken) {
    this.baseUrl = baseUrl.replace(/\/+$/, '');
    this.deviceId = deviceId;
    this.roleToken = roleToken;
    this.agents = {
      'http:': new http.Agent({ keepAlive: true, maxSockets: 8 }),
      'https:': new https.Agent({ keepAlive: true, maxSockets: 8 }),
    };
  }

  request(method, pathWithQuery, bodyObj, timeoutMs) {
    return new Promise((resolve, reject) => {
      let url;
      try {
        url = new URL(this.baseUrl + pathWithQuery);
      } catch (err) {
        reject(err);
        return;
      }
      const lib = url.protocol === 'https:' ? https : http;
      const body = bodyObj === undefined ? null : Buffer.from(JSON.stringify(bodyObj), 'utf8');
      const headers = {
        Authorization: 'Bearer ' + this.roleToken,
        Accept: 'application/json',
      };
      if (body) {
        headers['Content-Type'] = 'application/json; charset=utf-8';
        headers['Content-Length'] = String(body.length);
      }
      const req = lib.request(
        url,
        { method, headers, agent: this.agents[url.protocol], timeout: timeoutMs },
        (res) => {
          const chunks = [];
          let total = 0;
          res.on('data', (chunk) => {
            total += chunk.length;
            if (total > 32 * 1024 * 1024) {
              req.destroy(new Error('relay response too large'));
              return;
            }
            chunks.push(chunk);
          });
          res.on('end', () => {
            const text = Buffer.concat(chunks).toString('utf8');
            let obj = null;
            try {
              obj = JSON.parse(text);
            } catch (_) {
              obj = null;
            }
            resolve({ status: res.statusCode || 0, obj, text });
          });
          res.on('error', reject);
        },
      );
      req.on('timeout', () => req.destroy(new Error('relay request timeout')));
      req.on('error', reject);
      if (body) req.write(body);
      req.end();
    });
  }

  async postFrame(frame) {
    let lastErr;
    for (let attempt = 0; attempt < 3; attempt += 1) {
      try {
        const res = await this.request(
          'POST',
          `/api/host/send?device=${encodeURIComponent(this.deviceId)}`,
          frame,
          RELAY_POST_TIMEOUT_MS,
        );
        if (res.status === 200 && res.obj && res.obj.ok === true) return res.obj;
        if (res.status === 401 || res.status === 403) {
          throw new Error('relay auth rejected: HTTP ' + res.status);
        }
        lastErr = new Error('relay HTTP ' + res.status);
      } catch (err) {
        lastErr = err;
        if (String(lastErr && lastErr.message || '').includes('auth rejected')) break;
      }
      await sleep(120 * (attempt + 1));
    }
    throw lastErr || new Error('relay post failed');
  }

  close() {
    try {
      this.agents['http:'].destroy();
      this.agents['https:'].destroy();
    } catch (_) {
      // ignore
    }
  }
}

// ---------------------------------------------------------------------------
// Host runtime
// ---------------------------------------------------------------------------

class Session {
  constructor(ctx, rid) {
    this.ctx = ctx;
    this.rid = rid;
    this.inSeq = 0;
    this.outSeq = 0;
    this.meta = null;
    this.bodyChunks = [];
    this.bodyBytes = 0;
    this.ended = false;
    this.terminal = false;
    this.finished = false;
    this.upstreamReq = null;
    this.upstreamRes = null;
    this.outChain = Promise.resolve();
    this.createdAt = Date.now();
    this.lastIncomingAt = Date.now();
    this.batch = [];
    this.batchBytes = 0;
    this.batchTimer = null;
  }

  enqueuePlaintext(plaintext) {
    if (this.finished) return Promise.resolve();
    const seq = ++this.outSeq;
    let frame;
    try {
      frame = encryptFrame(
        this.ctx.keys,
        DIR_H2C,
        this.ctx.config.deviceId,
        this.rid,
        seq,
        plaintext,
      );
    } catch (err) {
      log(`encrypt failed for rid=${this.rid}: ${safeLogError(err)}`);
      return Promise.resolve();
    }
    const promise = this.outChain.then(() => this.ctx.relay.postFrame(frame));
    this.outChain = promise.catch((err) => {
      log(`frame send failed rid=${this.rid} seq=${seq}: ${safeLogError(err)}`);
    });
    return promise;
  }

  enqueueControl(obj) {
    return this.enqueuePlaintext(makeControlFrame(obj));
  }

  enqueueBody(chunk) {
    return this.enqueuePlaintext(makeBodyFrame(FT_RESP_BODY, chunk));
  }

  flushBatch() {
    if (this.batchTimer) {
      clearTimeout(this.batchTimer);
      this.batchTimer = null;
    }
    if (!this.batch.length) return;
    const data = Buffer.concat(this.batch);
    this.batch = [];
    this.batchBytes = 0;
    this.enqueueBody(data).catch(() => {});
  }

  pushUpstreamChunk(chunk) {
    if (this.terminal || this.finished || !chunk || !chunk.length) return;
    this.batch.push(chunk);
    this.batchBytes += chunk.length;
    if (this.batchBytes >= STREAM_FLUSH_BYTES) {
      this.flushBatch();
    } else if (!this.batchTimer) {
      this.batchTimer = setTimeout(() => {
        this.batchTimer = null;
        this.flushBatch();
      }, STREAM_FLUSH_MS);
    }
  }

  abortUpstream() {
    if (this.batchTimer) {
      clearTimeout(this.batchTimer);
      this.batchTimer = null;
    }
    this.batch = [];
    this.batchBytes = 0;
    const res = this.upstreamRes;
    const req = this.upstreamReq;
    this.upstreamRes = null;
    this.upstreamReq = null;
    try {
      if (res && typeof res.destroy === 'function') res.destroy();
    } catch (_) {
      // ignore
    }
    try {
      if (req && typeof req.destroy === 'function') req.destroy();
    } catch (_) {
      // ignore
    }
  }

  fail(code, message) {
    if (this.terminal || this.finished) return;
    this.terminal = true;
    this.abortUpstream();
    const finalize = this.enqueueControl({
      type: 'error',
      code: String(code || 'host_error'),
      message: String(message || '').slice(0, 500),
    });
    finalize.catch(() => {}).finally(() => this.cleanup());
  }

  finishNormally() {
    if (this.terminal || this.finished) return;
    this.terminal = true;
    this.flushBatch();
    const finalize = this.enqueueControl({ type: 'end' });
    finalize.catch(() => {}).finally(() => this.cleanup());
  }

  cancel() {
    if (this.terminal || this.finished) return;
    this.terminal = true;
    this.abortUpstream();
    this.batch = [];
    this.batchBytes = 0;
    this.outChain.catch(() => {}).finally(() => this.cleanup());
  }

  cleanup() {
    if (this.finished) return;
    this.finished = true;
    if (this.batchTimer) {
      clearTimeout(this.batchTimer);
      this.batchTimer = null;
    }
    this.ctx.sessions.delete(this.rid);
    this.ctx.completedRids.set(this.rid, Date.now());
  }
}

class HostRuntime {
  constructor(config) {
    this.config = config;
    this.keys = deriveKeys(config.e2eKey);
    this.relay = new RelayClient(config.relayUrl, config.deviceId, config.hostToken);
    this.sessions = new Map();
    this.completedRids = new Map();
    this.stopping = false;
    this.cleanupTimer = null;
  }

  async sendKeyMismatch(rid, remoteKid) {
    try {
      await this.relay.postFrame({
        v: 1,
        control: 'key_mismatch',
        kid: this.keys.kid,
        rid: rid || '',
      });
    } catch (err) {
      log(`failed to send key_mismatch control: ${safeLogError(err)}`);
    }
  }

  sendEphemeralError(rid, code, message) {
    if (this.completedRids.has(rid)) return;
    const temp = new Session(this, rid);
    temp
      .enqueueControl({ type: 'error', code: String(code), message: String(message || '').slice(0, 500) })
      .catch(() => {})
      .finally(() => {
        temp.finished = true;
        this.completedRids.set(rid, Date.now());
      });
  }

  handleIncomingFrame(payload) {
    if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return;
    if (payload.control) return; // clients do not send plaintext control frames
    const rid = typeof payload.rid === 'string' ? payload.rid : '';
    if (!RID_RE.test(rid)) {
      log('dropping frame with invalid rid');
      return;
    }
    if (payload.kid !== this.keys.kid) {
      this.sendKeyMismatch(rid, payload.kid);
      return;
    }
    let session = this.sessions.get(rid);
    if (!session && this.completedRids.has(rid)) {
      return; // duplicate/replay of completed request
    }
    let expectedSeq;
    if (session) {
      expectedSeq = session.inSeq + 1;
    } else {
      if (payload.seq !== 1) {
        log('dropping non-initial frame for unknown request');
        return;
      }
      expectedSeq = 1;
    }
    if (typeof payload.seq !== 'number' || payload.seq < expectedSeq) {
      return; // duplicate retry delivery
    }
    if (payload.seq !== expectedSeq) {
      if (session) {
        log(`protocol sequence error rid=${rid}: expected=${expectedSeq} got=${payload.seq}`);
        session.fail('protocol_error', '请求帧序号不正确');
      }
      return;
    }
    let plaintext;
    try {
      plaintext = decryptFrame(
        this.keys,
        DIR_C2H,
        this.config.deviceId,
        rid,
        expectedSeq,
        payload,
      );
    } catch (err) {
      if (err && err.code === 'key_mismatch') {
        this.sendKeyMismatch(rid, err.remoteKid);
      } else if (session) {
        log(`decrypt failed rid=${rid}: ${safeLogError(err)}`);
        session.fail('decrypt_failed', '请求密文校验失败');
      } else {
        log(`undecryptable initial frame rid=${rid}: ${safeLogError(err)}`);
        this.sendEphemeralError(rid, 'decrypt_failed', '请求密文校验失败');
      }
      return;
    }
    let parsed;
    try {
      parsed = parsePlaintext(plaintext);
    } catch (err) {
      if (session) session.fail('invalid_frame', '请求帧格式无效');
      else {
        log(`invalid initial frame rid=${rid}: ${safeLogError(err)}`);
        this.sendEphemeralError(rid, 'invalid_frame', '请求帧格式无效');
      }
      return;
    }
    if (!session) {
      if (!parsed.control || parsed.control.type !== 'request') {
        // Allow a very early cancel/unknown? Drop unknown frames.
        log('dropping initial frame that is not a request');
        return;
      }
      session = new Session(this, rid);
      this.sessions.set(rid, session);
    }
    session.inSeq = expectedSeq;
    session.lastIncomingAt = Date.now();

    if (parsed.type === FT_CONTROL) {
      this.handleControl(session, parsed.control);
    } else if (parsed.type === FT_REQ_BODY) {
      this.handleRequestBody(session, parsed.payload);
    } else {
      session.fail('invalid_frame', '不支持的请求帧类型');
    }
  }

  handleControl(session, control) {
    if (session.terminal) return;
    const type = control && control.type;
    if (type === 'request') {
      if (session.meta) {
        session.fail('protocol_error', '重复的请求头');
        return;
      }
      const method = typeof control.method === 'string' ? control.method.toUpperCase() : '';
      const reqPath = typeof control.path === 'string' ? control.path : '';
      if (!ALLOWED_ROUTES.has(`${method} ${reqPath}`)) {
        session.fail('unsupported_route', '不支持的 OpenAI 接口');
        return;
      }
      session.meta = { method, path: reqPath };
      return;
    }
    if (type === 'cancel') {
      session.cancel();
      return;
    }
    if (type === 'end') {
      if (!session.meta) {
        session.fail('protocol_error', '缺少请求头');
        return;
      }
      if (session.ended) {
        session.fail('protocol_error', '重复的请求结束帧');
        return;
      }
      if (session.meta.method === 'GET' && session.bodyBytes !== 0) {
        session.fail('protocol_error', 'GET 请求不应包含请求体');
        return;
      }
      if (session.meta.method === 'POST' && session.bodyBytes === 0) {
        session.fail('protocol_error', '请求体为空');
        return;
      }
      session.ended = true;
      this.startUpstream(session);
      return;
    }
    session.fail('protocol_error', '未知控制帧');
  }

  handleRequestBody(session, payload) {
    if (session.terminal) return;
    if (!session.meta) {
      session.fail('protocol_error', '请求体出现在请求头之前');
      return;
    }
    if (session.ended) {
      session.fail('protocol_error', '请求体出现在结束帧之后');
      return;
    }
    if (!payload || !payload.length) {
      session.fail('protocol_error', '空的请求体分片');
      return;
    }
    if (session.bodyBytes + payload.length > this.config.maxRequestBytes) {
      session.fail('request_too_large', '请求体超过大小限制');
      return;
    }
    session.bodyChunks.push(Buffer.from(payload));
    session.bodyBytes += payload.length;
  }

  startUpstream(session) {
    if (session.terminal || session.finished) return;
    let targetUrl;
    try {
      targetUrl = new URL(this.config.upstreamBase + session.meta.path);
    } catch (_) {
      session.fail('upstream_config_error', '本地模型地址无效');
      return;
    }
    const lib = targetUrl.protocol === 'https:' ? https : http;
    const body = session.meta.method === 'POST' ? Buffer.concat(session.bodyChunks) : null;
    session.bodyChunks = [];
    const headers = {
      Accept: session.meta.path === '/chat/completions' ? 'text/event-stream, application/json' : 'application/json',
      'User-Agent': 'WMobileModelHost/1',
    };
    if (session.meta.method === 'POST') {
      headers['Content-Type'] = 'application/json; charset=utf-8';
      headers['Content-Length'] = String(body ? body.length : 0);
    }
    if (this.config.upstreamApiKey) {
      headers.Authorization = 'Bearer ' + this.config.upstreamApiKey;
    }
    const req = lib.request(
      targetUrl,
      {
        method: session.meta.method,
        headers,
        agent: false,
      },
      (res) => {
        if (session.terminal || session.finished) {
          try {
            res.destroy();
          } catch (_) {}
          return;
        }
        session.upstreamRes = res;
        const contentType = Array.isArray(res.headers['content-type'])
          ? res.headers['content-type'].join(', ')
          : String(res.headers['content-type'] || 'application/json');
        session.enqueueControl({
          type: 'response',
          status: res.statusCode || 502,
          headers: { 'content-type': contentType },
        }).catch(() => {});
        res.on('data', (chunk) => {
          if (session.terminal || session.finished) return;
          try {
            session.pushUpstreamChunk(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk));
          } catch (err) {
            session.fail('stream_error', '读取模型输出失败');
          }
        });
        res.on('end', () => {
          if (session.terminal || session.finished) return;
          session.finishNormally();
        });
        res.on('aborted', () => {
          if (!session.terminal && !session.finished) {
            session.fail('upstream_aborted', '本地模型连接中断');
          }
        });
        res.on('error', (err) => {
          if (!session.terminal && !session.finished) {
            session.fail('upstream_stream_error', '读取本地模型输出失败');
            log(`upstream response error rid=${session.rid}: ${safeLogError(err)}`);
          }
        });
        res.setTimeout(this.config.upstreamIdleTimeoutMs, () => {
          if (!session.terminal && !session.finished) {
            session.fail('upstream_timeout', '本地模型响应超时');
          }
        });
      },
    );
    session.upstreamReq = req;
    req.setTimeout(this.config.upstreamIdleTimeoutMs, () => {
      if (!session.terminal && !session.finished) {
        session.fail('upstream_timeout', '本地模型响应超时');
      }
    });
    req.on('error', (err) => {
      if (session.terminal || session.finished) return;
      if (session.upstreamRes) {
        session.fail('upstream_stream_error', '本地模型连接中断');
      } else {
        session.fail('upstream_unreachable', '无法连接本地模型服务');
      }
      log(`upstream request error rid=${session.rid}: ${safeLogError(err)}`);
    });
    if (body) req.write(body);
    req.end();
  }

  pruneSessions() {
    const now = Date.now();
    for (const session of Array.from(this.sessions.values())) {
      if (session.terminal || session.finished) continue;
      if (!session.ended && now - session.lastIncomingAt > PENDING_SESSION_TTL_MS) {
        log(`pending request timed out rid=${session.rid}`);
        session.fail('request_timeout', '请求发送超时');
      }
    }
    for (const [rid, ts] of Array.from(this.completedRids.entries())) {
      if (now - ts > COMPLETED_RID_TTL_MS) this.completedRids.delete(rid);
    }
  }

  async pollLoop() {
    let cursor = null;
    let consecutiveErrors = 0;
    const device = encodeURIComponent(this.config.deviceId);
    while (!this.stopping) {
      try {
        const query = cursor === null
          ? `after=latest&wait=0`
          : `after=${cursor}&wait=${RELAY_WAIT_SECONDS}`;
        const res = await this.relay.request(
          'GET',
          `/api/host/recv?device=${device}&${query}`,
          undefined,
          RELAY_POLL_TIMEOUT_MS,
        );
        if (this.stopping) break;
        if (res.status === 401 || res.status === 403) {
          throw new Error('relay auth rejected: HTTP ' + res.status);
        }
        if (res.status !== 200 || !res.obj || res.obj.ok !== true) {
          throw new Error('relay HTTP ' + res.status);
        }
        const data = res.obj;
        if (data.gap) {
          log('relay queue gap detected; resetting cursor and failing active requests');
          for (const session of Array.from(this.sessions.values())) {
            session.fail('relay_gap', '中继队列出现缺口，请重试');
          }
          cursor = typeof data.head === 'number' ? data.head : 0;
          continue;
        }
        const messages = Array.isArray(data.messages) ? data.messages : [];
        for (const msg of messages) {
          if (msg && typeof msg === 'object' && msg.payload && typeof msg.payload === 'object') {
            try {
              this.handleIncomingFrame(msg.payload);
            } catch (err) {
              log(`incoming frame handler error: ${safeLogError(err)}`);
            }
          }
        }
        if (typeof data.head === 'number') cursor = data.head;
        consecutiveErrors = 0;
      } catch (err) {
        if (this.stopping) break;
        consecutiveErrors += 1;
        log(`poll error: ${safeLogError(err)}`);
        const delay = Math.min(15000, 1000 * consecutiveErrors);
        for (let waited = 0; waited < delay && !this.stopping; waited += 250) {
          await sleep(250);
        }
      }
    }
  }

  async run() {
    log(
      `starting relay=${this.config.relayUrl} device=${this.config.deviceId} kid=${this.keys.kid} upstream=${this.config.upstreamBase}`,
    );
    this.cleanupTimer = setInterval(() => this.pruneSessions(), 30000);
    this.cleanupTimer.unref();
    await this.pollLoop();
  }

  stop() {
    this.stopping = true;
    if (this.cleanupTimer) {
      clearInterval(this.cleanupTimer);
      this.cleanupTimer = null;
    }
    for (const session of Array.from(this.sessions.values())) {
      session.terminal = true;
      session.abortUpstream();
    }
    this.relay.close();
  }
}

async function main(argv) {
  let args;
  try {
    args = parseArgs(argv);
  } catch (err) {
    log(safeLogError(err));
    return 2;
  }
  if (args.help) {
    process.stdout.write('Usage: model_host.js [--config <path>] [--print-pairing]\n');
    return 0;
  }
  let config;
  try {
    config = loadConfig(args.config);
  } catch (err) {
    log(safeLogError(err));
    return 2;
  }
  if (args.printPairing) {
    const keys = deriveKeys(config.e2eKey);
    process.stdout.write(pairingUri(config) + '\n');
    process.stdout.write(`kid=${keys.kid}\n`);
    return 0;
  }
  if (!config.clientToken) {
    log('warning: client_token not configured (only needed for pairing output)');
  }
  const runtime = new HostRuntime(config);
  let shuttingDown = false;
  const shutdown = (signal) => {
    if (shuttingDown) return;
    shuttingDown = true;
    log(`received ${signal}, stopping`);
    runtime.stop();
    setTimeout(() => process.exit(0), 100);
  };
  process.on('SIGINT', () => shutdown('SIGINT'));
  process.on('SIGTERM', () => shutdown('SIGTERM'));
  try {
    await runtime.run();
  } catch (err) {
    log(`fatal: ${safeLogError(err)}`);
    runtime.stop();
    return 1;
  }
  return 0;
}

module.exports = {
  PROTOCOL,
  KEY_PREFIX,
  DIR_C2H,
  DIR_H2C,
  FT_CONTROL,
  FT_REQ_BODY,
  FT_RESP_BODY,
  CHUNK_BYTES,
  STREAM_FLUSH_BYTES,
  normalizeKey,
  decodeKey,
  deriveKeys,
  buildAad,
  encryptFrame,
  decryptFrame,
  makeControlFrame,
  makeBodyFrame,
  parsePlaintext,
  b64url,
  b64urlDecode,
  loadConfig,
  pairingUri,
  RelayClient,
  Session,
  HostRuntime,
};

if (require.main === module) {
  main(process.argv.slice(2))
    .then((code) => {
      process.exitCode = code;
    })
    .catch((err) => {
      log(`unhandled: ${safeLogError(err)}`);
      process.exitCode = 1;
    });
}
