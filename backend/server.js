import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { URL } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || '0.0.0.0';
const DATA_DIR = process.env.DATA_DIR || path.join(process.cwd(), 'data');
const DB_FILE = path.join(DATA_DIR, 'relay.sqlite');
const LEGACY_JSON_FILE = path.join(DATA_DIR, 'relay-store.json');
const MAX_BODY_BYTES = 256 * 1024; // 256 KB (texto + fotos/áudios leves cifrados)
const DEFAULT_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7 dias
const MAX_TTL_MS = 30 * 24 * 60 * 60 * 1000; // 30 dias
const ACCOUNT_TTL_HOURS = Number(process.env.ACCOUNT_TTL_HOURS || 24);
const ACCOUNT_TTL_MS = ACCOUNT_TTL_HOURS * 60 * 60 * 1000;
const REQUIRE_AUTH = String(process.env.REQUIRE_AUTH || 'true').toLowerCase() !== 'false';
const ALLOW_DIRECTORY_LIST = String(process.env.ALLOW_DIRECTORY_LIST || 'false').toLowerCase() === 'true';
const MAX_CLOCK_SKEW_MS = 5 * 60 * 1000; // ±5 min contra replay

fs.mkdirSync(DATA_DIR, { recursive: true });

// Inicializa SQLite nativo do Node 24 com WAL para alta concorrência e durabilidade
const db = new DatabaseSync(DB_FILE);
db.exec(`
  PRAGMA journal_mode = WAL;
  PRAGMA synchronous = NORMAL;

  CREATE TABLE IF NOT EXISTS accounts (
    user_id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    display_name TEXT NOT NULL,
    handle TEXT NOT NULL UNIQUE,
    public_key_fingerprint TEXT NOT NULL DEFAULT '',
    identity_public_key_base64 TEXT NOT NULL,
    signed_pre_key_base64 TEXT NOT NULL DEFAULT '',
    signature_base64 TEXT NOT NULL DEFAULT '',
    one_time_pre_key_base64 TEXT,
    updated_at_millis INTEGER NOT NULL,
    last_seen_millis INTEGER NOT NULL
  );

  CREATE TABLE IF NOT EXISTS envelopes (
    envelope_id TEXT PRIMARY KEY,
    conversation_id TEXT NOT NULL DEFAULT '',
    sender_device_id TEXT NOT NULL DEFAULT '',
    sender_user_id TEXT NOT NULL,
    recipient_user_id TEXT NOT NULL,
    protocol_version INTEGER NOT NULL DEFAULT 1,
    ciphertext_base64 TEXT NOT NULL,
    created_at_millis INTEGER NOT NULL,
    expires_at_millis INTEGER NOT NULL
  );

  CREATE INDEX IF NOT EXISTS idx_envelopes_recipient ON envelopes (recipient_user_id, created_at_millis);
  CREATE INDEX IF NOT EXISTS idx_envelopes_expires ON envelopes (expires_at_millis);
`);

const stmts = {
  getAccountById: db.prepare('SELECT * FROM accounts WHERE user_id = ?'),
  getAccountByHandle: db.prepare('SELECT * FROM accounts WHERE handle = ?'),
  upsertAccount: db.prepare(`
    INSERT INTO accounts (
      user_id, device_id, display_name, handle, public_key_fingerprint,
      identity_public_key_base64, signed_pre_key_base64, signature_base64,
      one_time_pre_key_base64, updated_at_millis, last_seen_millis
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(user_id) DO UPDATE SET
      device_id = excluded.device_id,
      display_name = excluded.display_name,
      handle = excluded.handle,
      public_key_fingerprint = excluded.public_key_fingerprint,
      identity_public_key_base64 = excluded.identity_public_key_base64,
      signed_pre_key_base64 = excluded.signed_pre_key_base64,
      signature_base64 = excluded.signature_base64,
      one_time_pre_key_base64 = excluded.one_time_pre_key_base64,
      updated_at_millis = excluded.updated_at_millis,
      last_seen_millis = excluded.last_seen_millis
  `),
  listAccounts: db.prepare('SELECT user_id, display_name, handle, public_key_fingerprint FROM accounts ORDER BY display_name COLLATE NOCASE'),
  countAccounts: db.prepare('SELECT COUNT(*) AS cnt FROM accounts'),
  allAccountsForPurge: db.prepare('SELECT user_id, last_seen_millis, updated_at_millis FROM accounts'),
  deleteAccount: db.prepare('DELETE FROM accounts WHERE user_id = ?'),
  touchAccount: db.prepare('UPDATE accounts SET last_seen_millis = ? WHERE user_id = ?'),

  insertEnvelope: db.prepare(`
    INSERT OR IGNORE INTO envelopes (
      envelope_id, conversation_id, sender_device_id, sender_user_id,
      recipient_user_id, protocol_version, ciphertext_base64,
      created_at_millis, expires_at_millis
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
  `),
  getPendingForRecipient: db.prepare(`
    SELECT * FROM envelopes
    WHERE recipient_user_id = ? AND expires_at_millis > ?
    ORDER BY created_at_millis ASC
    LIMIT ?
  `),
  hasPendingForRecipient: db.prepare(`
    SELECT 1 FROM envelopes WHERE recipient_user_id = ? AND expires_at_millis > ? LIMIT 1
  `),
  getEnvelopeById: db.prepare('SELECT envelope_id, sender_user_id, recipient_user_id FROM envelopes WHERE envelope_id = ?'),
  deleteEnvelopeById: db.prepare('DELETE FROM envelopes WHERE envelope_id = ?'),
  countEnvelopes: db.prepare('SELECT COUNT(*) AS cnt FROM envelopes'),
  purgeExpiredEnvelopes: db.prepare('DELETE FROM envelopes WHERE expires_at_millis <= ?'),
};

function migrateLegacyJsonIfNeeded() {
  if (!fs.existsSync(LEGACY_JSON_FILE)) return;
  try {
    const raw = fs.readFileSync(LEGACY_JSON_FILE, 'utf8');
    const parsed = JSON.parse(raw);
    const accounts = Object.values(parsed.accounts || {});
    for (const acc of accounts) {
      if (!acc?.userId || !acc?.handle || !acc?.identityPublicKeyBase64) continue;
      if (stmts.getAccountByHandle.get(String(acc.handle).toLowerCase())) continue;
      const now = Date.now();
      stmts.upsertAccount.run(
        String(acc.userId),
        String(acc.deviceId || 'migrated'),
        String(acc.displayName || acc.handle),
        String(acc.handle).toLowerCase(),
        String(acc.publicKeyFingerprint || ''),
        String(acc.identityPublicKeyBase64),
        String(acc.signedPreKeyBase64 || ''),
        String(acc.signatureBase64 || ''),
        acc.oneTimePreKeyBase64 ? String(acc.oneTimePreKeyBase64) : null,
        Number(acc.updatedAtMillis || now),
        Number(acc.lastSeenMillis || acc.updatedAtMillis || now)
      );
    }
    fs.renameSync(LEGACY_JSON_FILE, `${LEGACY_JSON_FILE}.migrated`);
    console.log(`[chatmesh-relay] migradas ${accounts.length} contas do JSON legado para SQLite`);
  } catch (err) {
    console.error('[chatmesh-relay] falha ao migrar JSON legado:', err.message);
  }
}

migrateLegacyJsonIfNeeded();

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

  const account = stmts.getAccountById.get(userId);
  if (!account || !account.identity_public_key_base64) {
    return { ok: false, status: 401, error: 'ACCOUNT_NOT_REGISTERED' };
  }

  const canonical = `${method.toUpperCase()}\n${pathname}\n${tsRaw}\n${sha256Hex(rawBody || '')}`;
  const valid = verifyEcdsaSignature(account.identity_public_key_base64, canonical, signature);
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
  stmts.touchAccount.run(Date.now(), userId);
}

function purgeExpired() {
  const now = Date.now();
  const envInfo = stmts.purgeExpiredEnvelopes.run(now);
  let removedAccounts = 0;

  const rows = stmts.allAccountsForPurge.all();
  for (const row of rows) {
    const activeStream = sseClients.has(row.user_id) && sseClients.get(row.user_id).size > 0;
    const lastSeen = Number(row.last_seen_millis || row.updated_at_millis || now);
    if (!activeStream && now - lastSeen > ACCOUNT_TTL_MS) {
      stmts.deleteAccount.run(row.user_id);
      removedAccounts++;
    }
  }
  return { removedEnvelopes: envInfo.changes, removedAccounts };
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
    } else {
      stmts.touchAccount.run(now, userId);
    }
  }
  for (const [key, bucket] of rateBuckets.entries()) {
    if (now >= bucket.resetAt) rateBuckets.delete(key);
  }
}, 20_000).unref();

setInterval(() => {
  purgeExpired();
}, 5 * 60 * 1000).unref();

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

function rowToPublicAccount(row) {
  return {
    userId: row.user_id,
    deviceId: row.device_id,
    displayName: row.display_name,
    handle: row.handle,
    publicKeyFingerprint: row.public_key_fingerprint,
    identityPublicKeyBase64: row.identity_public_key_base64,
    signedPreKeyBase64: row.signed_pre_key_base64,
    signatureBase64: row.signature_base64,
    oneTimePreKeyBase64: row.one_time_pre_key_base64 ?? null,
    updatedAtMillis: row.updated_at_millis,
  };
}

function rowToEnvelopeDto(row) {
  return {
    envelopeId: row.envelope_id,
    conversationId: row.conversation_id,
    senderDeviceId: row.sender_device_id,
    senderUserId: row.sender_user_id,
    recipientUserId: row.recipient_user_id,
    protocolVersion: row.protocol_version,
    ciphertextBase64: row.ciphertext_base64,
    createdAtMillis: row.created_at_millis,
    expiresAtMillis: row.expires_at_millis,
  };
}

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
        storage: 'sqlite',
        authRequired: REQUIRE_AUTH,
        directoryListing: ALLOW_DIRECTORY_LIST,
        e2eeVersion: 1,
        accounts: stmts.countAccounts.get().cnt,
        pendingEnvelopes: stmts.countEnvelopes.get().cnt,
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

      if (stmts.hasPendingForRecipient.get(recipientId, Date.now())) {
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

    // POST /v1/accounts — registra ou atualiza conta com proteção contra tomada de @handle
    if (method === 'POST' && pathname === '/v1/accounts') {
      if (!checkRateLimit(`reg:${ip}`, 25)) {
        return sendJson(res, 429, { error: 'RATE_LIMIT_EXCEEDED' });
      }
      purgeExpired();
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

      if (REQUIRE_AUTH) {
        const keyProofValid = verifyEcdsaSignature(identityPublicKeyBase64, identityPublicKeyBase64, signatureBase64);
        if (!keyProofValid) {
          return sendJson(res, 401, { error: 'INVALID_KEY_PROOF' });
        }
      }

      // Proteção contra tomada de conta: impede outro userId de roubar um @handle ativo
      const existingByHandle = stmts.getAccountByHandle.get(handle);
      if (existingByHandle && existingByHandle.user_id !== userId) {
        return sendJson(res, 409, { error: 'HANDLE_ALREADY_TAKEN' });
      }

      // Se o mesmo userId já existe com outra chave pública, exige assinatura da chave atual
      const existingById = stmts.getAccountById.get(userId);
      if (existingById && existingById.identity_public_key_base64 !== identityPublicKeyBase64 && REQUIRE_AUTH) {
        const auth = verifyRequestAuth(req, method, pathname, raw, userId);
        if (!auth.ok) {
          return sendJson(res, 403, { error: 'KEY_CHANGE_REQUIRES_AUTH' });
        }
      }

      const now = Date.now();
      stmts.upsertAccount.run(
        userId,
        deviceId,
        displayName,
        handle,
        String(body.publicKeyFingerprint || '').trim(),
        identityPublicKeyBase64,
        String(body.signedPreKeyBase64 || ''),
        signatureBase64,
        body.oneTimePreKeyBase64 ? String(body.oneTimePreKeyBase64) : null,
        now,
        now
      );

      const saved = stmts.getAccountById.get(userId);
      return sendJson(res, 200, rowToPublicAccount(saved));
    }

    // GET /v1/accounts — desabilitado por padrão em produção para evitar enumeração
    if (method === 'GET' && pathname === '/v1/accounts') {
      if (!ALLOW_DIRECTORY_LIST) {
        return sendJson(res, 403, { error: 'DIRECTORY_LISTING_DISABLED' });
      }
      purgeExpired();
      const rows = stmts.listAccounts.all();
      const list = rows.map((row) => ({
        userId: row.user_id,
        displayName: row.display_name,
        handle: row.handle,
        publicKeyFingerprint: row.public_key_fingerprint,
      }));
      return sendJson(res, 200, { accounts: list });
    }

    // GET /v1/accounts/:idOrHandle — busca exata por userId ou @handle
    if (method === 'GET' && pathname.startsWith('/v1/accounts/')) {
      purgeExpired();
      const rawKey = decodeURIComponent(pathname.slice('/v1/accounts/'.length));
      const cleanHandle = sanitizeHandle(rawKey);
      const row = stmts.getAccountById.get(rawKey) || stmts.getAccountByHandle.get(cleanHandle);
      if (!row) {
        return sendJson(res, 404, { error: 'ACCOUNT_NOT_FOUND' });
      }
      return sendJson(res, 200, rowToPublicAccount(row));
    }

    // POST /v1/delivery/envelopes — enfileira envelope cifrado autenticado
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

      stmts.insertEnvelope.run(
        envelopeId,
        conversationId,
        senderDeviceId,
        senderUserId,
        recipientUserId,
        Number(body.protocolVersion || 1),
        ciphertextBase64,
        Number(body.createdAtMillis || now),
        safeExpiresAt
      );

      touchAccount(senderUserId);
      notifyRecipient(recipientUserId, envelopeId);
      return sendJson(res, 202, { accepted: true, envelopeId, expiresAtMillis: safeExpiresAt });
    }

    // GET /v1/delivery/envelopes?recipientId=... — busca pendentes (somente o dono)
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

      const rows = stmts.getPendingForRecipient.all(recipientId, Date.now(), limit);
      return sendJson(res, 200, { envelopes: rows.map(rowToEnvelopeDto) });
    }

    // POST /v1/delivery/ack — remove envelopes entregues e emite recibo (✓✓) ao remetente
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

      let removed = 0;
      const deliveredReceipts = [];
      for (const envId of envelopeIds) {
        const row = stmts.getEnvelopeById.get(envId);
        if (!row) continue;
        if (effectiveOwner && row.recipient_user_id !== effectiveOwner) continue;
        stmts.deleteEnvelopeById.run(envId);
        deliveredReceipts.push({ senderUserId: row.sender_user_id, envelopeId: row.envelope_id });
        removed++;
      }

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
  console.log(
    `[chatmesh-relay] SQLite em ${DB_FILE} | http://${HOST}:${PORT} (auth=${REQUIRE_AUTH}, dirList=${ALLOW_DIRECTORY_LIST}, ttl=${ACCOUNT_TTL_HOURS}h)`
  );
});
