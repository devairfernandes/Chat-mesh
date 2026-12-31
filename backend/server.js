import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { URL } from 'node:url';

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || '0.0.0.0';
const DATA_DIR = process.env.DATA_DIR || path.join(process.cwd(), 'data');
const STORE_FILE = path.join(DATA_DIR, 'relay-store.json');
const MAX_BODY_BYTES = 256 * 1024; // 256 KB (texto + fotos/áudios leves cifrados)
const DEFAULT_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7 dias
const MAX_TTL_MS = 30 * 24 * 60 * 60 * 1000; // 30 dias
const ACCOUNT_TTL_HOURS = Number(process.env.ACCOUNT_TTL_HOURS || 24);
const ACCOUNT_TTL_MS = ACCOUNT_TTL_HOURS * 60 * 60 * 1000;
const REQUIRE_AUTH = String(process.env.REQUIRE_AUTH || 'true').toLowerCase() !== 'false';
const MAX_CLOCK_SKEW_MS = 5 * 60 * 1000; // ±5 min contra replay

fs.mkdirSync(DATA_DIR, { recursive: true });

/** @type {{ accounts: Record<string, any>, handleToUserId: Record<string, string>, envelopes: any[] }} */
let store = loadStore();

/** @type {Map<string, Set<import('node:http').ServerResponse>>} */
const sseClients = new Map();

/** @type {Map<string, { count: number, resetAt: number }>} */
const rateBuckets = new Map();

function checkRateLimit(key, maxPerMinute) {
  const now = Date.now();
  const bucket = rateBuckets.get(key);
  if (!bucket || now >= bucket.resetAt) {
    rateBuckets.set(key, { count: 1, resetAt: now + 60_000 });
    return true;
  }
  if (bucket.count >= maxPerMinute) return false;
  bucket.count++;
  return true;
}

function getClientIp(req) {
  const cfIp = req.headers['cf-connecting-ip'];
  if (typeof cfIp === 'string' && cfIp.trim()) return cfIp.trim();
  const fwd = req.headers['x-forwarded-for'];
  if (typeof fwd === 'string' && fwd.trim()) return fwd.split(',')[0].trim();
  return req.socket.remoteAddress || 'unknown';
}

function sha256Hex(text) {
  return crypto.createHash('sha256').update(text, 'utf8').digest('hex');
}

function verifyEcdsaSignature(publicKeySpkiBase64, canonicalMessage, signatureDerBase64) {
  try {
    const keyDer = Buffer.from(publicKeySpkiBase64, 'base64');
    const pubKey = crypto.createPublicKey({ key: keyDer, format: 'der', type: 'spki' });
    const sigBuf = Buffer.from(signatureDerBase64, 'base64');
    return crypto.verify('sha256', Buffer.from(canonicalMessage, 'utf8'), pubKey, sigBuf);
  } catch {
    return false;
  }
}

/**
 * Verifica assinatura ECDSA P-256 nas requisições autenticadas:
 *   X-ChatMesh-User-Id: <userId>
 *   X-ChatMesh-Timestamp: <epochMillis>
 *   X-ChatMesh-Signature: Base64(DER SHA256withECDSA over "METHOD\nPATH\nTS\nSHA256_HEX_BODY")
 */
function verifyRequestAuth(req, method, pathname, rawBody, expectedUserId) {
  if (!REQUIRE_AUTH) return { ok: true };

  const userId = String(req.headers['x-chatmesh-user-id'] || '').trim();
  const tsRaw = String(req.headers['x-chatmesh-timestamp'] || '').trim();
  const signature = String(req.headers['x-chatmesh-signature'] || '').trim();

  if (!userId || !tsRaw || !signature) {
    return { ok: false, status: 401, error: 'AUTH_HEADERS_REQUIRED' };
  }
  if (expectedUserId && userId !== expectedUserId) {
    return { ok: false, status: 403, error: 'USER_MISMATCH' };
  }

  const ts = Number(tsRaw);
  if (!Number.isFinite(ts) || Math.abs(Date.now() - ts) > MAX_CLOCK_SKEW_MS) {
    return { ok: false, status: 401, error: 'TIMESTAMP_OUT_OF_RANGE' };
  }

  const account = store.accounts[userId];
  if (!account || !account.identityPublicKeyBase64) {
    return { ok: false, status: 401, error: 'ACCOUNT_NOT_REGISTERED' };
  }

  const canonical = `${method.toUpperCase()}\n${pathname}\n${tsRaw}\n${sha256Hex(rawBody || '')}`;
  const valid = verifyEcdsaSignature(account.identityPublicKeyBase64, canonical, signature);
  if (!valid) {
    return { ok: false, status: 401, error: 'INVALID_SIGNATURE' };
  }
  return { ok: true, userId };
}

function notifyRecipient(recipientUserId, envelopeId) {
  const clients = sseClients.get(recipientUserId);
  if (!clients || clients.size === 0) return;
  const payload = `event: envelope\ndata: ${JSON.stringify({ envelopeId, timestampMillis: Date.now() })}\n\n`;
  for (const clientRes of clients) {
    try {
      clientRes.write(payload);
    } catch {
      clients.delete(clientRes);
    }
  }
}

function notifySenderReceipt(senderUserId, envelopeId) {
  const clients = sseClients.get(senderUserId);
  if (!clients || clients.size === 0) return;
  const payload = `event: receipt\ndata: ${JSON.stringify({ envelopeId, status: 'DELIVERED', timestampMillis: Date.now() })}\n\n`;
  for (const clientRes of clients) {
    try {
      clientRes.write(payload);
    } catch {
      clients.delete(clientRes);
    }
  }
}

function touchAccount(userId) {
  const acc = store.accounts[userId];
  if (acc) {
    acc.lastSeenMillis = Date.now();
  }
}

setInterval(() => {
  const now = Date.now();
  for (const [userId, clients] of sseClients.entries()) {
    for (const clientRes of clients) {
      try {
        clientRes.write(': ping\n\n');
      } catch {
        clients.delete(clientRes);
      }
    }
    if (clients.size === 0) {
      sseClients.delete(userId);
    } else if (store.accounts[userId]) {
      store.accounts[userId].lastSeenMillis = now;
    }
  }
  for (const [key, bucket] of rateBuckets.entries()) {
    if (now >= bucket.resetAt) rateBuckets.delete(key);
  }
}, 20_000).unref();

function loadStore() {
  try {
    if (fs.existsSync(STORE_FILE)) {
      const raw = fs.readFileSync(STORE_FILE, 'utf8');
      const parsed = JSON.parse(raw);
      return {
        accounts: parsed.accounts || {},
        handleToUserId: parsed.handleToUserId || {},
        envelopes: Array.isArray(parsed.envelopes) ? parsed.envelopes : [],
      };
    }
  } catch (err) {
    console.error('[relay] Falha ao carregar store, iniciando vazio:', err.message);
  }
  return { accounts: {}, handleToUserId: {}, envelopes: [] };
}

function saveStore() {
  const tmpFile = `${STORE_FILE}.tmp`;
  fs.writeFileSync(tmpFile, JSON.stringify(store), 'utf8');
  fs.renameSync(tmpFile, STORE_FILE);
}

function purgeExpired() {
  const now = Date.now();
  let changed = false;

  const beforeEnvelopes = store.envelopes.length;
  store.envelopes = store.envelopes.filter((env) => Number(env.expiresAtMillis) > now);
  const removedEnvelopes = beforeEnvelopes - store.envelopes.length;
  if (removedEnvelopes > 0) changed = true;

  let removedAccounts = 0;
  for (const [userId, acc] of Object.entries(store.accounts)) {
    const activeStream = sseClients.has(userId) && sseClients.get(userId).size > 0;
    const lastSeen = Number(acc.lastSeenMillis || acc.updatedAtMillis || now);
    if (!activeStream && now - lastSeen > ACCOUNT_TTL_MS) {
      if (acc.handle && store.handleToUserId[acc.handle] === userId) {
        delete store.handleToUserId[acc.handle];
      }
      delete store.accounts[userId];
      removedAccounts++;
      changed = true;
    }
  }

  if (changed) saveStore();
  return { removedEnvelopes, removedAccounts };
}

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'Referrer-Policy': 'no-referrer',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

function readRawBody(req) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
        req.destroy();
        reject(new Error('PAYLOAD_TOO_LARGE'));
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      resolve(chunks.length === 0 ? '' : Buffer.concat(chunks).toString('utf8'));
    });
    req.on('error', reject);
  });
}

function parseJsonOrThrow(raw) {
  if (!raw) return {};
  try {
    return JSON.parse(raw);
  } catch {
    throw new Error('INVALID_JSON');
  }
}

function sanitizeHandle(handle) {
  return String(handle || '').trim().toLowerCase().replace(/^@/, '');
}

function publicAccountView(acc) {
  return {
    userId: acc.userId,
    deviceId: acc.deviceId,
    displayName: acc.displayName,
    handle: acc.handle,
    publicKeyFingerprint: acc.publicKeyFingerprint,
    identityPublicKeyBase64: acc.identityPublicKeyBase64,
    signedPreKeyBase64: acc.signedPreKeyBase64,
    signatureBase64: acc.signatureBase64,
    oneTimePreKeyBase64: acc.oneTimePreKeyBase64 ?? null,
    updatedAtMillis: acc.updatedAtMillis,
  };
}

setInterval(() => {
  purgeExpired();
}, 5 * 60 * 1000).unref();

const server = http.createServer(async (req, res) => {
  const method = req.method || 'GET';
  const reqUrl = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
  const pathname = reqUrl.pathname;
  const ip = getClientIp(req);

  try {
    if (!checkRateLimit(`global:${ip}`, 180)) {
      return sendJson(res, 429, { error: 'RATE_LIMIT_EXCEEDED' });
    }

    if (method === 'GET' && pathname === '/health') {
      purgeExpired();
      return sendJson(res, 200, {
        status: 'ok',
        service: 'chatmesh-relay',
        authRequired: REQUIRE_AUTH,
        e2eeVersion: 1,
        accounts: Object.keys(store.accounts).length,
        pendingEnvelopes: store.envelopes.length,
        connectedStreams: Array.from(sseClients.values()).reduce((sum, s) => sum + s.size, 0),
        accountTtlHours: ACCOUNT_TTL_HOURS,
        timestampMillis: Date.now(),
      });
    }

    // GET /v1/delivery/stream?recipientId=... — SSE em tempo real autenticado
    if (method === 'GET' && pathname === '/v1/delivery/stream') {
      const recipientId = String(reqUrl.searchParams.get('recipientId') || '').trim();
      if (!recipientId) {
        return sendJson(res, 400, { error: 'MISSING_RECIPIENT_ID' });
      }
      const auth = verifyRequestAuth(req, method, pathname, '', recipientId);
      if (!auth.ok) {
        return sendJson(res, auth.status, { error: auth.error });
      }

      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'Connection': 'keep-alive',
        'X-Accel-Buffering': 'no',
        'X-Content-Type-Options': 'nosniff',
      });
      res.write(`event: ready\ndata: ${JSON.stringify({ recipientId, timestampMillis: Date.now() })}\n\n`);

      let set = sseClients.get(recipientId);
      if (!set) {
        set = new Set();
        sseClients.set(recipientId, set);
      }
      set.add(res);
      touchAccount(recipientId);

      const hasPending = store.envelopes.some(
        (env) => env.recipientUserId === recipientId && Number(env.expiresAtMillis) > Date.now()
      );
      if (hasPending) {
        notifyRecipient(recipientId, 'pending');
      }

      req.on('close', () => {
        const current = sseClients.get(recipientId);
        if (current) {
          current.delete(res);
          if (current.size === 0) sseClients.delete(recipientId);
        }
      });
      return;
    }

    // POST /v1/accounts — registra ou atualiza conta + valida assinatura da chave pública
    if (method === 'POST' && pathname === '/v1/accounts') {
      if (!checkRateLimit(`reg:${ip}`, 25)) {
        return sendJson(res, 429, { error: 'RATE_LIMIT_EXCEEDED' });
      }
      const raw = await readRawBody(req);
      const body = parseJsonOrThrow(raw);
      const userId = String(body.userId || '').trim();
      const deviceId = String(body.deviceId || '').trim();
      const displayName = String(body.displayName || '').trim().slice(0, 64);
      const handle = sanitizeHandle(body.handle);
      const identityPublicKeyBase64 = String(body.identityPublicKeyBase64 || '').trim();
      const signatureBase64 = String(body.signatureBase64 || '').trim();

      if (!userId || !deviceId || !displayName || !handle || !identityPublicKeyBase64) {
        return sendJson(res, 400, { error: 'MISSING_REQUIRED_FIELDS' });
      }
      if (!/^[a-z0-9._-]{3,32}$/.test(handle)) {
        return sendJson(res, 400, { error: 'INVALID_HANDLE' });
      }

      // Valida prova de posse da chave privada (assinatura ECDSA sobre a própria chave pública)
      if (REQUIRE_AUTH) {
        const keyProofValid = verifyEcdsaSignature(identityPublicKeyBase64, identityPublicKeyBase64, signatureBase64);
        if (!keyProofValid) {
          return sendJson(res, 401, { error: 'INVALID_KEY_PROOF' });
        }
      }

      const existingOwner = store.handleToUserId[handle];
      if (existingOwner && existingOwner !== userId) {
        delete store.accounts[existingOwner];
      }

      const now = Date.now();
      const record = {
        userId,
        deviceId,
        displayName,
        handle,
        publicKeyFingerprint: String(body.publicKeyFingerprint || '').trim(),
        identityPublicKeyBase64,
        signedPreKeyBase64: String(body.signedPreKeyBase64 || ''),
        signatureBase64,
        oneTimePreKeyBase64: body.oneTimePreKeyBase64 ? String(body.oneTimePreKeyBase64) : null,
        updatedAtMillis: now,
        lastSeenMillis: now,
      };

      const previous = store.accounts[userId];
      if (previous && previous.handle && previous.handle !== handle) {
        delete store.handleToUserId[previous.handle];
      }

      store.accounts[userId] = record;
      store.handleToUserId[handle] = userId;
      saveStore();

      return sendJson(res, 200, publicAccountView(record));
    }

    // GET /v1/accounts — lista contas públicas (MVP discovery)
    if (method === 'GET' && pathname === '/v1/accounts') {
      purgeExpired();
      const list = Object.values(store.accounts).map((acc) => ({
        userId: acc.userId,
        displayName: acc.displayName,
        handle: acc.handle,
        publicKeyFingerprint: acc.publicKeyFingerprint,
      }));
      return sendJson(res, 200, { accounts: list });
    }

    // GET /v1/accounts/:idOrHandle — consulta chave pública por userId ou @handle
    if (method === 'GET' && pathname.startsWith('/v1/accounts/')) {
      purgeExpired();
      const rawKey = decodeURIComponent(pathname.slice('/v1/accounts/'.length));
      const cleanHandle = sanitizeHandle(rawKey);
      const userId = store.accounts[rawKey] ? rawKey : store.handleToUserId[cleanHandle];
      if (!userId || !store.accounts[userId]) {
        return sendJson(res, 404, { error: 'ACCOUNT_NOT_FOUND' });
      }
      return sendJson(res, 200, publicAccountView(store.accounts[userId]));
    }

    // POST /v1/delivery/envelopes — enfileira envelope cifrado autenticado pelo remetente
    if (method === 'POST' && pathname === '/v1/delivery/envelopes') {
      if (!checkRateLimit(`send:${ip}`, 90)) {
        return sendJson(res, 429, { error: 'RATE_LIMIT_EXCEEDED' });
      }
      purgeExpired();
      const raw = await readRawBody(req);
      const body = parseJsonOrThrow(raw);
      const envelopeId = String(body.envelopeId || '').trim();
      const conversationId = String(body.conversationId || '').trim();
      const senderDeviceId = String(body.senderDeviceId || '').trim();
      const senderUserId = String(body.senderUserId || '').trim();
      const recipientUserId = String(body.recipientUserId || '').trim();
      const ciphertextBase64 = String(body.ciphertextBase64 || '').trim();

      if (!envelopeId || !senderUserId || !recipientUserId || !ciphertextBase64) {
        return sendJson(res, 400, { error: 'MISSING_REQUIRED_FIELDS' });
      }

      const auth = verifyRequestAuth(req, method, pathname, raw, senderUserId);
      if (!auth.ok) {
        return sendJson(res, auth.status, { error: auth.error });
      }

      const now = Date.now();
      const requestedTtl = Number(body.expiresAtMillis) > now
        ? Number(body.expiresAtMillis) - now
        : DEFAULT_TTL_MS;
      const safeExpiresAt = now + Math.min(requestedTtl, MAX_TTL_MS);

      const exists = store.envelopes.some((env) => env.envelopeId === envelopeId);
      if (!exists) {
        store.envelopes.push({
          envelopeId,
          conversationId,
          senderDeviceId,
          senderUserId,
          recipientUserId,
          protocolVersion: Number(body.protocolVersion || 1),
          ciphertextBase64,
          createdAtMillis: Number(body.createdAtMillis || now),
          expiresAtMillis: safeExpiresAt,
        });
        saveStore();
      }

      touchAccount(senderUserId);
      notifyRecipient(recipientUserId, envelopeId);
      return sendJson(res, 202, { accepted: true, envelopeId, expiresAtMillis: safeExpiresAt });
    }

    // GET /v1/delivery/envelopes?recipientId=... — busca pendentes (somente o dono autenticado)
    if (method === 'GET' && pathname === '/v1/delivery/envelopes') {
      purgeExpired();
      const recipientId = String(reqUrl.searchParams.get('recipientId') || '').trim();
      const limit = Math.min(Math.max(Number(reqUrl.searchParams.get('limit') || 100), 1), 200);
      if (!recipientId) {
        return sendJson(res, 400, { error: 'MISSING_RECIPIENT_ID' });
      }
      const auth = verifyRequestAuth(req, method, pathname, '', recipientId);
      if (!auth.ok) {
        return sendJson(res, auth.status, { error: auth.error });
      }
      touchAccount(recipientId);

      const pending = store.envelopes
        .filter((env) => env.recipientUserId === recipientId)
        .sort((a, b) => a.createdAtMillis - b.createdAtMillis)
        .slice(0, limit);

      return sendJson(res, 200, { envelopes: pending });
    }

    // POST /v1/delivery/ack — remove envelopes entregues (somente o dono autenticado)
    if (method === 'POST' && pathname === '/v1/delivery/ack') {
      const raw = await readRawBody(req);
      const body = parseJsonOrThrow(raw);
      const envelopeIds = Array.isArray(body.envelopeIds) ? body.envelopeIds.map(String) : [];
      const recipientUserId = body.recipientUserId ? String(body.recipientUserId).trim() : '';

      const auth = verifyRequestAuth(req, method, pathname, raw, recipientUserId || undefined);
      if (!auth.ok) {
        return sendJson(res, auth.status, { error: auth.error });
      }
      const effectiveOwner = recipientUserId || auth.userId;
      const idSet = new Set(envelopeIds);

      const deliveredReceipts = [];
      const before = store.envelopes.length;
      store.envelopes = store.envelopes.filter((env) => {
        if (!idSet.has(env.envelopeId)) return true;
        if (effectiveOwner && env.recipientUserId !== effectiveOwner) return true;
        deliveredReceipts.push({ senderUserId: env.senderUserId, envelopeId: env.envelopeId });
        return false;
      });
      const removed = before - store.envelopes.length;
      if (removed > 0) saveStore();

      for (const receipt of deliveredReceipts) {
        notifySenderReceipt(receipt.senderUserId, receipt.envelopeId);
      }

      return sendJson(res, 200, { removed });
    }

    return sendJson(res, 404, { error: 'NOT_FOUND' });
  } catch (err) {
    if (err?.message === 'PAYLOAD_TOO_LARGE') {
      return sendJson(res, 413, { error: 'PAYLOAD_TOO_LARGE' });
    }
    if (err?.message === 'INVALID_JSON') {
      return sendJson(res, 400, { error: 'INVALID_JSON' });
    }
    console.error('[relay] Erro interno:', err?.message || err);
    return sendJson(res, 500, { error: 'INTERNAL_ERROR' });
  }
});

server.listen(PORT, HOST, () => {
  console.log(`[chatmesh-relay] escutando em http://${HOST}:${PORT} (auth=${REQUIRE_AUTH}, ttl=${ACCOUNT_TTL_HOURS}h)`);
});
