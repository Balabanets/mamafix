// Вход администратора, одноразовые приглашения и ключи устройств.
// Секреты в коде и в git не хранятся: на диске (папка data/) лежат только их хеши.
import fs from 'fs';
import path from 'path';
import { createHash, randomBytes, randomInt, scrypt, timingSafeEqual } from 'crypto';
import { promisify } from 'util';

const scryptAsync = promisify(scrypt);
const SCRYPT = { N: 32768, r: 8, p: 1, maxmem: 64 * 1024 * 1024 };

export const MIN_PASSWORD_LENGTH = 12;
export const SESSION_TTL_MS = 30 * 24 * 60 * 60 * 1000;
export const INVITE_TTL_MS = 24 * 60 * 60 * 1000;
const MAX_ACTIVE_INVITES = 10;

// Без похожих символов (I, O, 0, 1): код иногда вводят с экрана вручную
const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const CODE_LENGTH = 10;

export const sha256 = (value) => createHash('sha256').update(value).digest('hex');

export function safeEqualHex(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length || !a) return false;
  return timingSafeEqual(Buffer.from(a), Buffer.from(b));
}

export function writeJsonAtomic(file, value) {
  const tmp = `${file}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(value, null, 2), { encoding: 'utf-8', mode: 0o600 });
  fs.renameSync(tmp, file);
}

export function readJson(file, fallback) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf-8'));
  } catch (err) {
    if (err.code !== 'ENOENT') console.error(`[!] Не удалось прочитать ${path.basename(file)}: ${err.message}`);
    return fallback;
  }
}

export function normalizeCode(raw) {
  return typeof raw === 'string' ? raw.toUpperCase().replace(/[^A-Z0-9]/g, '') : '';
}

export async function hashPassword(password) {
  const salt = randomBytes(16);
  const hash = await scryptAsync(password.normalize('NFKC'), salt, 64, SCRYPT);
  return { salt: salt.toString('hex'), hash: hash.toString('hex'), updatedAt: Date.now() };
}

/** Ограничение числа неудачных попыток с одного адреса. */
export class RateLimiter {
  constructor(max, windowMs) {
    this.max = max;
    this.windowMs = windowMs;
    this.hits = new Map();
  }

  blocked(key) {
    const rec = this.hits.get(key);
    if (!rec) return false;
    if (rec.resetAt <= Date.now()) {
      this.hits.delete(key);
      return false;
    }
    return rec.count >= this.max;
  }

  fail(key) {
    const now = Date.now();
    if (this.hits.size > 10000) {
      for (const [k, v] of this.hits) if (v.resetAt <= now) this.hits.delete(k);
    }
    const rec = this.hits.get(key);
    if (!rec || rec.resetAt <= now) this.hits.set(key, { count: 1, resetAt: now + this.windowMs });
    else rec.count += 1;
  }

  reset(key) {
    this.hits.delete(key);
  }
}

export class AuthStore {
  constructor(dataDir) {
    fs.mkdirSync(dataDir, { recursive: true, mode: 0o700 });
    this.adminFile = path.join(dataDir, 'admin.json');
    this.sessionsFile = path.join(dataDir, 'sessions.json');
    this.invitesFile = path.join(dataDir, 'invites.json');
    this.sessions = new Map(Object.entries(readJson(this.sessionsFile, {})));
    this.invites = new Map(Object.entries(readJson(this.invitesFile, {})));
    this.activeHashes = 0;
  }

  // Файл читается каждый раз: пароль меняет отдельная команда set-password.js
  admin() {
    const a = readJson(this.adminFile, null);
    return a && a.hash && a.salt ? a : null;
  }

  async setPassword(password) {
    writeJsonAtomic(this.adminFile, await hashPassword(password));
  }

  /** null — сервер занят, false — неверно, true — верно. */
  async checkPassword(password) {
    const admin = this.admin();
    if (!admin || typeof password !== 'string' || !password || password.length > 200) return false;
    if (this.activeHashes >= 3) return null;
    this.activeHashes += 1;
    try {
      const hash = await scryptAsync(password.normalize('NFKC'), Buffer.from(admin.salt, 'hex'), 64, SCRYPT);
      return safeEqualHex(hash.toString('hex'), admin.hash);
    } finally {
      this.activeHashes -= 1;
    }
  }

  createSession() {
    const token = randomBytes(32).toString('base64url');
    this.sessions.set(sha256(token), { createdAt: Date.now(), expiresAt: Date.now() + SESSION_TTL_MS });
    this.saveSessions();
    return token;
  }

  /** Возвращает идентификатор сессии (хеш) или null. Смена пароля отменяет все старые сессии. */
  sessionId(token) {
    if (typeof token !== 'string' || !token) return null;
    const id = sha256(token);
    return this.sessionAlive(id) ? id : null;
  }

  sessionAlive(id) {
    const s = this.sessions.get(id);
    if (!s) return false;
    const admin = this.admin();
    if (!admin || s.expiresAt <= Date.now() || s.createdAt < admin.updatedAt) {
      this.sessions.delete(id);
      this.saveSessions();
      return false;
    }
    return true;
  }

  dropSession(id) {
    if (this.sessions.delete(id)) this.saveSessions();
  }

  dropAllSessions() {
    this.sessions.clear();
    this.saveSessions();
  }

  saveSessions() {
    writeJsonAtomic(this.sessionsFile, Object.fromEntries(this.sessions));
  }

  createInvite() {
    this.pruneInvites();
    while (this.invites.size >= MAX_ACTIVE_INVITES) this.invites.delete(this.invites.keys().next().value);
    let code = '';
    for (let i = 0; i < CODE_LENGTH; i += 1) code += CODE_ALPHABET[randomInt(CODE_ALPHABET.length)];
    const expiresAt = Date.now() + INVITE_TTL_MS;
    this.invites.set(sha256(code), { expiresAt });
    this.saveInvites();
    return { code, expiresAt };
  }

  inviteValid(rawCode) {
    this.pruneInvites();
    const code = normalizeCode(rawCode);
    return code.length === CODE_LENGTH && this.invites.has(sha256(code));
  }

  /** Приглашение одноразовое: после подключения устройства оно исчезает. */
  consumeInvite(rawCode) {
    if (!this.inviteValid(rawCode)) return false;
    this.invites.delete(sha256(normalizeCode(rawCode)));
    this.saveInvites();
    return true;
  }

  dropAllInvites() {
    this.invites.clear();
    this.saveInvites();
  }

  pruneInvites() {
    const now = Date.now();
    let changed = false;
    for (const [k, v] of this.invites) {
      if (!v || v.expiresAt <= now) {
        this.invites.delete(k);
        changed = true;
      }
    }
    if (changed) this.saveInvites();
  }

  saveInvites() {
    writeJsonAtomic(this.invitesFile, Object.fromEntries(this.invites));
  }
}

export function newDeviceKey() {
  const key = randomBytes(32).toString('base64url');
  return { key, keyHash: sha256(key) };
}
