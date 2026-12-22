import express from 'express';
import { createServer } from 'http';
import { WebSocketServer, WebSocket } from 'ws';
import QRCode from 'qrcode';
import path from 'path';
import fs from 'fs';
import { fileURLToPath } from 'url';
import {
  AuthStore, RateLimiter, SESSION_TTL_MS, newDeviceKey, normalizeCode, readJson, safeEqualHex, sha256, writeJsonAtomic
} from './auth.js';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const PORT = process.env.PORT || 3000;
const PUBLIC_URL = (process.env.PUBLIC_URL || 'https://mamafix.balabanets.uk').replace(/\/$/, '');
const DATA_DIR = process.env.DATA_DIR || path.join(__dirname, 'data');
const DOWNLOAD_DIR = process.env.DOWNLOAD_DIR || path.join(__dirname, 'downloads');
const VIEWS_DIR = path.join(__dirname, 'views');
const FLEET_FILE = path.join(DATA_DIR, 'devices.json');
const SESSION_COOKIE = '__Host-mamafix';

// Приложения, которые можно скачать. Отдаются только после входа, по приглашению или устройству со своим ключом.
const DOWNLOADS = {
  'mamafix.apk': 'application/vnd.android.package-archive',
  'MamaFixDesktop.exe': 'application/octet-stream'
};

const CURRENT_VERSION = {
  versionCode: 9,
  versionName: '3.0'
};

const auth = new AuthStore(DATA_DIR);
const loginLimiter = new RateLimiter(5, 15 * 60 * 1000);
const inviteLimiter = new RateLimiter(20, 15 * 60 * 1000);

const app = express();
const server = createServer(app);
const wss = new WebSocketServer({ noServer: true, maxPayload: 32 * 1024 * 1024 });

app.disable('x-powered-by');
app.use((req, res, next) => {
  res.set({
    'Cache-Control': 'no-store',
    'Content-Security-Policy':
      "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; " +
      "img-src 'self' data:; connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'",
    'Referrer-Policy': 'no-referrer',
    'Strict-Transport-Security': 'max-age=31536000',
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'X-Robots-Tag': 'noindex, nofollow'
  });
  next();
});
app.use(express.json({ limit: '10kb' }));

// Порт открыт только для cloudflared на этой же машине, поэтому адрес берём из его заголовка
const clientIp = (req) => {
  const ip = req.headers['cf-connecting-ip'] || req.socket.remoteAddress || '';
  return String(ip).replace(/[^0-9a-fA-F:.]/g, '').slice(0, 45);
};

// Имена приходят с устройств и показываются в панели: убираем всё, что может стать разметкой
function cleanText(value, max = 60) {
  return String(value ?? '').replace(/[\u0000-\u001f\u007f<>"'`&\\]/g, '').trim().slice(0, max);
}

const validDeviceId = (id) => typeof id === 'string' && /^[A-Za-z0-9_-]{4,64}$/.test(id);

function headerText(req, name, max = 60) {
  try {
    return cleanText(decodeURIComponent(String(req.headers[name] || '')), max);
  } catch (_) {
    return '';
  }
}

function sessionOf(req) {
  for (const part of String(req.headers.cookie || '').split(';')) {
    const i = part.indexOf('=');
    if (i > 0 && part.slice(0, i).trim() === SESSION_COOKIE) return auth.sessionId(part.slice(i + 1).trim());
  }
  return null;
}

// Чужой сайт не должен отправлять запросы от имени вошедшего администратора
function sameOrigin(req) {
  const origin = req.headers.origin;
  if (!origin) return true;
  try {
    return new URL(origin).host === req.headers.host;
  } catch (_) {
    return false;
  }
}

function deviceOf(req) {
  const id = req.headers['x-device-id'];
  const header = String(req.headers.authorization || '');
  if (!validDeviceId(id) || !header.toLowerCase().startsWith('bearer ')) return null;
  const dev = fleet.get(id);
  return dev && dev.keyHash && safeEqualHex(sha256(header.slice(7).trim()), dev.keyHash) ? dev : null;
}

function requireAdmin(req, res, next) {
  const id = sessionOf(req);
  if (!id || !sameOrigin(req)) return res.status(401).json({ error: 'Нужен вход' });
  req.sessionId = id;
  next();
}

const setSessionCookie = (res, value, maxAgeMs) =>
  res.set('Set-Cookie', `${SESSION_COOKIE}=${value}; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=${Math.floor(maxAgeMs / 1000)}`);

function sendDownload(res, name) {
  const type = Object.hasOwn(DOWNLOADS, name) ? DOWNLOADS[name] : null;
  const file = type && path.join(DOWNLOAD_DIR, name);
  if (!file || !fs.existsSync(file)) return res.status(404).send('Файл не найден');
  res.set({ 'Content-Type': type, 'Content-Disposition': `attachment; filename="${name}"` });
  fs.createReadStream(file).pipe(res);
}

/* ─── Вход администратора ─── */

app.get(['/', '/index.html'], (req, res) => {
  res.sendFile(path.join(VIEWS_DIR, sessionOf(req) ? 'panel.html' : 'login.html'), { cacheControl: false });
});

app.post('/api/login', async (req, res) => {
  if (!sameOrigin(req)) return res.status(403).json({ error: 'Запрос с чужого сайта' });
  const ip = clientIp(req);
  if (loginLimiter.blocked(ip)) {
    return res.status(429).json({ error: 'Слишком много попыток. Подождите 15 минут.' });
  }
  if (!auth.admin()) return res.status(503).json({ error: 'Пароль ещё не задан. Задайте его на сервере.' });
  const ok = await auth.checkPassword(req.body?.password);
  if (ok === null) return res.status(429).json({ error: 'Сервер занят. Повторите через несколько секунд.' });
  if (!ok) {
    loginLimiter.fail(ip);
    console.warn('[!] Неверный пароль панели');
    return res.status(401).json({ error: 'Неверный пароль' });
  }
  loginLimiter.reset(ip);
  setSessionCookie(res, auth.createSession(), SESSION_TTL_MS);
  console.log('[+] Вход в панель');
  res.json({ ok: true });
});

app.get('/api/session', requireAdmin, (req, res) => res.json({ ok: true }));

app.post('/api/logout', requireAdmin, (req, res) => {
  if (req.body?.everywhere) auth.dropAllSessions();
  else auth.dropSession(req.sessionId);
  closeStaleAdmins();
  setSessionCookie(res, '', 0);
  res.json({ ok: true });
});

/* ─── Подключение новых устройств по одноразовому приглашению ─── */

app.post('/api/invites', requireAdmin, async (req, res, next) => {
  try {
    const { code, expiresAt } = auth.createInvite();
    const url = `${PUBLIC_URL}/i/${code}`;
    const qr = await QRCode.toString(url, { type: 'svg', margin: 1, errorCorrectionLevel: 'M' });
    res.json({ code, url, expiresAt, qr: `data:image/svg+xml;base64,${Buffer.from(qr).toString('base64')}` });
  } catch (err) {
    next(err);
  }
});

app.delete('/api/invites', requireAdmin, (req, res) => {
  auth.dropAllInvites();
  res.json({ ok: true });
});

function requireInvite(req, res, next) {
  const ip = clientIp(req);
  if (inviteLimiter.blocked(ip)) return res.status(429).send('Слишком много попыток. Подождите 15 минут.');
  if (!auth.inviteValid(req.params.code)) {
    inviteLimiter.fail(ip);
    return res.status(404).sendFile(path.join(VIEWS_DIR, 'invite-expired.html'), { cacheControl: false });
  }
  next();
}

const inviteView = fs.readFileSync(path.join(VIEWS_DIR, 'invite.html'), 'utf-8');
app.get('/i/:code', requireInvite, (req, res) => {
  // После normalizeCode остаются только латинские буквы и цифры
  res.type('html').send(inviteView.replaceAll('{{CODE}}', normalizeCode(req.params.code)));
});
app.get('/i/:code/:file', requireInvite, (req, res) => sendDownload(res, req.params.file));

app.post('/api/enroll', (req, res) => {
  const ip = clientIp(req);
  if (inviteLimiter.blocked(ip)) {
    return res.status(429).json({ error: 'Слишком много попыток. Подождите 15 минут.' });
  }
  const { code, id, name, model, os } = req.body || {};
  if (!validDeviceId(id)) return res.status(400).json({ error: 'Неверный идентификатор устройства' });
  if (!auth.consumeInvite(code)) {
    inviteLimiter.fail(ip);
    return res.status(403).json({ error: 'Код не подходит или уже использован. Попросите новую ссылку.' });
  }

  const { key, keyHash } = newDeviceKey();
  const now = Date.now();
  const known = fleet.get(id);
  const dev = known || { id, firstSeen: now, notes: '' };
  if (!dev.customRenamed) dev.name = cleanText(name) || 'Устройство';
  dev.model = cleanText(model) || dev.model || 'Неизвестная модель';
  dev.os = os === 'Windows' ? 'Windows' : 'Android';
  dev.lastSeen = now;
  dev.keyHash = keyHash;
  fleet.set(id, dev);
  saveFleet();
  activeDeviceSockets.get(id)?.close(4001, 'Key replaced');
  console.log(`[+] Устройство подключено по приглашению: "${dev.name}" (${id})`);
  notifyAdmins({ type: 'new_device_discovered', device: publicDevice(dev) });
  notifyAdmins(getDevicesListPayload());
  res.json({ deviceKey: key, name: dev.name });
});

app.get('/download/:file', (req, res) => {
  if (!sessionOf(req) && !deviceOf(req)) return res.status(401).send('Нужен вход');
  sendDownload(res, req.params.file);
});

// Set of connected admin sockets
const adminSockets = new Set();

// Active device sockets: deviceId -> WebSocket
const activeDeviceSockets = new Map();

// Persistent Fleet Registry: deviceId -> Device Record
const fleet = new Map();

function loadFleet() {
  const data = readJson(FLEET_FILE, []);
  for (const item of Array.isArray(data) ? data : []) {
    if (!item || !validDeviceId(item.id)) continue;
    item.name = cleanText(item.name) || 'Устройство';
    item.model = cleanText(item.model);
    item.verName = cleanText(item.verName, 20);
    fleet.set(item.id, item);
  }
  console.log(`[*] Устройств в списке: ${fleet.size}, из них с ключом: ${[...fleet.values()].filter((d) => d.keyHash).length}`);
}

function saveFleet() {
  try {
    writeJsonAtomic(FLEET_FILE, Array.from(fleet.values()));
  } catch (err) {
    console.error('[!] Error saving fleet file:', err.message);
  }
}

// Хеш ключа не покидает сервер
function publicDevice({ keyHash, ...dev }) {
  return { ...dev, hasKey: !!keyHash };
}

loadFleet();

function getDevicesListPayload() {
  const list = [];
  for (const [id, dev] of fleet.entries()) {
    const isOnline = activeDeviceSockets.has(id) && activeDeviceSockets.get(id).readyState === WebSocket.OPEN;
    const os = dev.os || ((dev.model && dev.model.toLowerCase().includes('windows')) ? 'Windows' : 'Android');
    const isWin = os === 'Windows';
    list.push({
      id: dev.id,
      name: dev.name || 'Без названия',
      model: dev.model || (isWin ? 'Windows ПК' : 'Android устройство'),
      os,
      ip: dev.ip,
      firstSeen: dev.firstSeen || Date.now(),
      lastSeen: dev.lastSeen || Date.now(),
      isOnline,
      hasKey: !!dev.keyHash,
      verCode: dev.verCode || 1,
      verName: dev.verName || '1.0',
      adbReady: isOnline ? (isWin ? true : !!dev.adbReady) : false,
      accessibilityReady: isOnline ? (isWin ? true : !!dev.accessibilityReady) : false,
      updateAvailable: (!isWin && (dev.verCode || 1) < CURRENT_VERSION.versionCode),
      notes: dev.notes || ''
    });
  }

  // Sort: online devices first, then by lastSeen desc
  list.sort((a, b) => {
    if (a.isOnline === b.isOnline) return (b.lastSeen || 0) - (a.lastSeen || 0);
    return a.isOnline ? -1 : 1;
  });

  return { 
    type: 'devices_list', 
    devices: list,
    serverVersion: CURRENT_VERSION
  };
}

function notifyAdmins(payload) {
  const data = JSON.stringify(payload);
  for (const client of adminSockets) {
    if (client.readyState === WebSocket.OPEN) {
      client.send(data);
    }
  }
}

// Heartbeat ping interval to keep connections alive through Cloudflare Tunnel
const PING_INTERVAL = 25000;
const interval = setInterval(() => {
  wss.clients.forEach((ws) => {
    if (ws.isAlive === false) {
      return ws.terminate();
    }
    ws.isAlive = false;
    ws.ping();
  });
  closeStaleAdmins();
}, PING_INTERVAL);

function closeStaleAdmins() {
  for (const ws of adminSockets) {
    if (!auth.sessionAlive(ws.sessionId)) ws.close(4001, 'Session expired');
  }
}

wss.on('close', () => {
  clearInterval(interval);
});

// Кто подключается, решаем до открытия соединения. Ключи передаются в заголовках, а не в адресе:
// адреса попадают в журналы прокси. Старый общий токен больше нигде не принимается.
server.on('upgrade', (req, socket, head) => {
  const onSocketError = () => socket.destroy();
  socket.on('error', onSocketError);

  const device = deviceOf(req);
  const sessionId = !device && sameOrigin(req) ? sessionOf(req) : null;
  if (!device && !sessionId) {
    socket.end('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
    return;
  }

  wss.handleUpgrade(req, socket, head, (ws) => {
    socket.removeListener('error', onSocketError);
    wss.emit('connection', ws, req, { device, sessionId });
  });
});

wss.on('connection', (ws, req, { device, sessionId }) => {
  ws.isAlive = true;
  ws.on('pong', () => {
    ws.isAlive = true;
  });

  if (device) {
    const deviceId = device.id;
    const deviceName = headerText(req, 'x-device-name') || device.name;
    const deviceModel = headerText(req, 'x-device-model') || device.model;
    const verCode = parseInt(req.headers['x-app-version-code'], 10) || 1;
    const verName = headerText(req, 'x-app-version', 20) || '1.0';
    const isWindows = device.os === 'Windows';
    const os = device.os;
    const adbReady = isWindows ? true : req.headers['x-adb-ready'] === 'true';
    const accessibilityReady = isWindows ? true : req.headers['x-accessibility-ready'] === 'true';
    const remoteIp = clientIp(req);

    // Replace old socket if already active
    if (activeDeviceSockets.has(deviceId)) {
      const old = activeDeviceSockets.get(deviceId);
      if (old !== ws && old.readyState === WebSocket.OPEN) {
        console.log(`[~] Replacing existing socket for device: ${deviceName} (${deviceId})`);
        old.close(1000, 'Replaced by new connection');
      }
    }

    const devRecord = device;
    if (deviceName && !devRecord.customRenamed) devRecord.name = deviceName;
    devRecord.model = deviceModel;
    devRecord.ip = remoteIp;
    devRecord.lastSeen = Date.now();
    devRecord.verCode = verCode;
    devRecord.verName = verName;
    devRecord.adbReady = adbReady;
    devRecord.accessibilityReady = accessibilityReady;

    saveFleet();
    activeDeviceSockets.set(deviceId, ws);

    console.log(`[+] Device connected: "${devRecord.name}" (${devRecord.model}, OS: ${os}, v${verName}, ADB: ${adbReady}, Acc: ${accessibilityReady}, ID: ${deviceId})`);

    notifyAdmins(getDevicesListPayload());

    // Auto-trigger OTA update if device version is outdated (Android APK only)
    if (!isWindows && verCode < CURRENT_VERSION.versionCode) {
      console.log(`[!] Device "${devRecord.name}" is outdated (v${verName} code ${verCode} < code ${CURRENT_VERSION.versionCode}). Initiating auto OTA...`);
      setTimeout(() => {
        if (ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({
            action: 'ota_update',
            targetVersion: CURRENT_VERSION.versionName
          }));
        }
      }, 1500);
    }

    ws.on('message', (msg) => {
      try {
        const messageStr = msg.toString();
        let parsed = null;
        try {
          parsed = JSON.parse(messageStr);
        } catch (_) {}

        if (parsed && typeof parsed === 'object') {
          const currentDev = fleet.get(deviceId);
          parsed.deviceId = deviceId;
          parsed.deviceName = currentDev ? currentDev.name : deviceName;

          if (parsed.type === 'device_adb_status') {
            if (currentDev) {
              currentDev.adbReady = !!parsed.adbReady;
              currentDev.lastSeen = Date.now();
              saveFleet();
              console.log(`[*] Device "${currentDev.name}" ADB status updated: ${currentDev.adbReady}`);
              notifyAdmins(getDevicesListPayload());
            }
          } else if (parsed.type === 'device_accessibility_status') {
            if (currentDev) {
              currentDev.accessibilityReady = !!parsed.accessibilityReady;
              currentDev.lastSeen = Date.now();
              saveFleet();
              console.log(`[*] Device "${currentDev.name}" Accessibility status updated: ${currentDev.accessibilityReady}`);
              notifyAdmins(getDevicesListPayload());
            }
          }
          notifyAdmins(parsed);
        } else {
          notifyAdmins({ type: 'raw', deviceId, payload: messageStr });
        }
      } catch (err) {
        console.error('[!] Error forwarding device message:', err.message);
      }
    });

    ws.on('close', () => {
      const currentSocket = activeDeviceSockets.get(deviceId);
      if (currentSocket === ws) {
        activeDeviceSockets.delete(deviceId);
        const currentDev = fleet.get(deviceId);
        if (currentDev) {
          currentDev.lastSeen = Date.now();
          saveFleet();
          console.log(`[-] Device went offline: "${currentDev.name}" (${deviceId})`);
        }
        notifyAdmins(getDevicesListPayload());
      }
    });

    ws.on('error', (err) => {
      console.error(`[!] Socket error on device "${deviceId}":`, err.message);
    });

  } else {
    ws.sessionId = sessionId;
    adminSockets.add(ws);
    console.log(`[+] Admin web client connected (total admins: ${adminSockets.size})`);
    
    // Immediately send full list of fleet devices
    ws.send(JSON.stringify(getDevicesListPayload()));

    ws.on('message', (msg) => {
      try {
        const data = JSON.parse(msg.toString());
        if (!auth.sessionAlive(sessionId)) return ws.close(4001, 'Session expired');

        if (data.action === 'get_devices' || data.action === 'get_fleet') {
          ws.send(JSON.stringify(getDevicesListPayload()));
          return;
        }

        if (data.action === 'rename_device') {
          const targetId = data.targetDeviceId;
          const newName = cleanText(data.name);
          if (targetId && newName && fleet.has(targetId)) {
            const dev = fleet.get(targetId);
            dev.name = newName;
            dev.customRenamed = true;
            saveFleet();
            console.log(`[✏️] Device "${targetId}" renamed to "${newName}"`);
            
            // Sync new name to device if currently connected
            const targetWs = activeDeviceSockets.get(targetId);
            if (targetWs && targetWs.readyState === WebSocket.OPEN) {
              targetWs.send(JSON.stringify({ action: 'set_device_name', name: newName }));
            }
            notifyAdmins(getDevicesListPayload());
          }
          return;
        }

        if (data.action === 'delete_device') {
          const targetId = data.targetDeviceId;
          if (targetId && fleet.has(targetId)) {
            const dev = fleet.get(targetId);
            removeDevice(targetId);
            console.log(`[🗑️] Device "${targetId}" (${dev.name}) removed from fleet registry`);
            notifyAdmins(getDevicesListPayload());
          }
          return;
        }

        const targetDeviceId = data.targetDeviceId;
        let targetDev = null;
        let targetWs = null;

        if (targetDeviceId) {
          if (fleet.has(targetDeviceId)) {
            targetDev = fleet.get(targetDeviceId);
            targetWs = activeDeviceSockets.get(targetDeviceId);
          } else {
            // Try lookup by name or prefix
            for (const [id, dev] of fleet.entries()) {
              if (dev.name.toLowerCase() === targetDeviceId.toLowerCase() || dev.id.startsWith(targetDeviceId)) {
                targetDev = dev;
                data.targetDeviceId = dev.id;
                targetWs = activeDeviceSockets.get(dev.id);
                break;
              }
            }
          }
        }

        // Адрес обновления устройство знает само: чужую ссылку подсунуть нельзя
        delete data.url;
        if (targetDev) console.log(`[>] Команда "${cleanText(data.action, 30)}" для "${targetDev.name}"`);

        if (targetWs && targetWs.readyState === WebSocket.OPEN) {
          targetWs.send(JSON.stringify(data));
        } else if (targetDev) {
          const lastTimeStr = new Date(targetDev.lastSeen).toLocaleTimeString();
          ws.send(JSON.stringify({ 
            type: 'error', 
            message: `Устройство «${targetDev.name}» оффлайн (последний раз было в сети: ${lastTimeStr})`, 
            deviceId: targetDev.id 
          }));
        } else if (!targetDeviceId && activeDeviceSockets.size === 1) {
          const onlySocket = activeDeviceSockets.values().next().value;
          if (onlySocket && onlySocket.readyState === WebSocket.OPEN) {
            onlySocket.send(JSON.stringify(data));
          }
        } else {
          ws.send(JSON.stringify({ type: 'error', message: 'Целевое устройство не выбрано или оффлайн' }));
        }
      } catch (err) {
        console.error('[!] Error processing admin message:', err.message);
      }
    });

    ws.on('close', () => {
      adminSockets.delete(ws);
      console.log(`[-] Admin web client disconnected (remaining admins: ${adminSockets.size})`);
    });

    ws.on('error', (err) => {
      console.error('[!] Admin socket error:', err.message);
      adminSockets.delete(ws);
    });

  }
});

// Удаление отзывает ключ: устройство сразу отключается и без нового приглашения не вернётся
function removeDevice(id) {
  fleet.delete(id);
  saveFleet();
  const socket = activeDeviceSockets.get(id);
  activeDeviceSockets.delete(id);
  socket?.close(4001, 'Device removed');
}

// REST API for Fleet Management
app.use('/api/fleet', requireAdmin);

app.get('/api/fleet', (req, res) => {
  res.json(getDevicesListPayload());
});

app.post('/api/fleet/rename', (req, res) => {
  const { id } = req.body || {};
  const name = cleanText(req.body?.name);
  if (!id || !name || !fleet.has(id)) {
    return res.status(400).json({ error: 'Device not found or invalid name' });
  }
  const dev = fleet.get(id);
  dev.name = name;
  dev.customRenamed = true;
  saveFleet();
  const targetWs = activeDeviceSockets.get(id);
  if (targetWs && targetWs.readyState === WebSocket.OPEN) {
    targetWs.send(JSON.stringify({ action: 'set_device_name', name: dev.name }));
  }
  notifyAdmins(getDevicesListPayload());
  res.json({ success: true, device: publicDevice(dev) });
});

app.delete('/api/fleet/:id', (req, res) => {
  const id = req.params.id;
  if (!fleet.has(id)) {
    return res.status(404).json({ error: 'Device not found' });
  }
  removeDevice(id);
  notifyAdmins(getDevicesListPayload());
  res.json({ success: true });
});

// Признак жизни для проверки контейнера. Подробностей не отдаёт
app.get('/health', (req, res) => res.json({ status: 'ok' }));

app.use((req, res) => res.status(404).send('Не найдено'));

app.use((err, req, res, next) => {
  console.error('[!] Ошибка запроса:', err.message);
  if (res.headersSent) return next(err);
  res.status(err.status || 500).json({ error: 'Ошибка запроса' });
});

server.listen(PORT, () => {
  console.log(`Server running on port ${PORT}`);
  if (!auth.admin()) console.warn('[!] Пароль панели не задан: node set-password.js');
});
