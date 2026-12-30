import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { URL } from 'node:url';

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || '0.0.0.0';
const DATA_DIR = process.env.DATA_DIR || path.join(process.cwd(), 'data');
const STORE_FILE = path.join(DATA_DIR, 'relay-store.json');
const MAX_BODY_BYTES = 256 * 1024; // 256 KB (MVP texto)
const DEFAULT_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7 dias
const MAX_TTL_MS = 30 * 24 * 60 * 60 * 1000; // 30 dias

fs.mkdirSync(DATA_DIR, { recursive: true });

/** @type {{ accounts: Record<string, any>, handleToUserId: Record<string, string>, envelopes: any[] }} */
let store = loadStore();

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
  const before = store.envelopes.length;
  store.envelopes = store.envelopes.filter((env) => Number(env.expiresAtMillis) > now);
  const removed = before - store.envelopes.length;
  if (removed > 0) saveStore();
  return removed;
}

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

function readJsonBody(req) {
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
      if (chunks.length === 0) return resolve({});
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      } catch {
        reject(new Error('INVALID_JSON'));
      }
    });
    req.on('error', reject);
  });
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

  try {
    if (method === 'GET' && pathname === '/health') {
      purgeExpired();
      return sendJson(res, 200, {
        status: 'ok',
        service: 'chatmesh-relay',
        accounts: Object.keys(store.accounts).length,
        pendingEnvelopes: store.envelopes.length,
        timestampMillis: Date.now(),
      });
    }

    // POST /v1/accounts — registra ou atualiza conta + chaves públicas
    if (method === 'POST' && pathname === '/v1/accounts') {
      const body = await readJsonBody(req);
      const userId = String(body.userId || '').trim();
      const deviceId = String(body.deviceId || '').trim();
      const displayName = String(body.displayName || '').trim();
      const handle = sanitizeHandle(body.handle);
      const identityPublicKeyBase64 = String(body.identityPublicKeyBase64 || '').trim();

      if (!userId || !deviceId || !displayName || !handle || !identityPublicKeyBase64) {
        return sendJson(res, 400, { error: 'MISSING_REQUIRED_FIELDS' });
      }

      const existingOwner = store.handleToUserId[handle];
      if (existingOwner && existingOwner !== userId) {
        return sendJson(res, 409, { error: 'HANDLE_ALREADY_TAKEN' });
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
        signatureBase64: String(body.signatureBase64 || ''),
        oneTimePreKeyBase64: body.oneTimePreKeyBase64 ? String(body.oneTimePreKeyBase64) : null,
        updatedAtMillis: now,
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
      const rawKey = decodeURIComponent(pathname.slice('/v1/accounts/'.length));
      const cleanHandle = sanitizeHandle(rawKey);
      const userId = store.accounts[rawKey] ? rawKey : store.handleToUserId[cleanHandle];
      if (!userId || !store.accounts[userId]) {
        return sendJson(res, 404, { error: 'ACCOUNT_NOT_FOUND' });
      }
      return sendJson(res, 200, publicAccountView(store.accounts[userId]));
    }

    // POST /v1/delivery/envelopes — enfileira envelope cifrado opaco
    if (method === 'POST' && pathname === '/v1/delivery/envelopes') {
      purgeExpired();
      const body = await readJsonBody(req);
      const envelopeId = String(body.envelopeId || '').trim();
      const conversationId = String(body.conversationId || '').trim();
      const senderDeviceId = String(body.senderDeviceId || '').trim();
      const senderUserId = String(body.senderUserId || '').trim();
      const recipientUserId = String(body.recipientUserId || '').trim();
      const ciphertextBase64 = String(body.ciphertextBase64 || '').trim();

      if (!envelopeId || !senderUserId || !recipientUserId || !ciphertextBase64) {
        return sendJson(res, 400, { error: 'MISSING_REQUIRED_FIELDS' });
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
          protocolVersion: Number(body.protocolVersion || 0),
          ciphertextBase64,
          createdAtMillis: Number(body.createdAtMillis || now),
          expiresAtMillis: safeExpiresAt,
        });
        saveStore();
      }

      return sendJson(res, 202, { accepted: true, envelopeId, expiresAtMillis: safeExpiresAt });
    }

    // GET /v1/delivery/envelopes?recipientId=... — busca pendentes do destinatário
    if (method === 'GET' && pathname === '/v1/delivery/envelopes') {
      purgeExpired();
      const recipientId = String(reqUrl.searchParams.get('recipientId') || '').trim();
      const limit = Math.min(Math.max(Number(reqUrl.searchParams.get('limit') || 100), 1), 200);
      if (!recipientId) {
        return sendJson(res, 400, { error: 'MISSING_RECIPIENT_ID' });
      }

      const pending = store.envelopes
        .filter((env) => env.recipientUserId === recipientId)
        .sort((a, b) => a.createdAtMillis - b.createdAtMillis)
        .slice(0, limit);

      return sendJson(res, 200, { envelopes: pending });
    }

    // POST /v1/delivery/ack — remove envelopes entregues imediatamente
    if (method === 'POST' && pathname === '/v1/delivery/ack') {
      const body = await readJsonBody(req);
      const envelopeIds = Array.isArray(body.envelopeIds) ? body.envelopeIds.map(String) : [];
      const recipientUserId = body.recipientUserId ? String(body.recipientUserId) : null;
      const idSet = new Set(envelopeIds);

      const before = store.envelopes.length;
      store.envelopes = store.envelopes.filter((env) => {
        if (!idSet.has(env.envelopeId)) return true;
        if (recipientUserId && env.recipientUserId !== recipientUserId) return true;
        return false;
      });
      const removed = before - store.envelopes.length;
      if (removed > 0) saveStore();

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
  console.log(`[chatmesh-relay] escutando em http://${HOST}:${PORT}`);
});
