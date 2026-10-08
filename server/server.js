import express from 'express';
import { createServer } from 'http';
import { WebSocketServer, WebSocket } from 'ws';
import path from 'path';
import { fileURLToPath } from 'url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const PORT = process.env.PORT || 3000;
const AUTH_TOKEN = process.env.AUTH_TOKEN || "REDACTED_OLD_TOKEN";

const CURRENT_VERSION = {
  versionCode: 5,
  versionName: "2.3",
  apkUrl: "https://mamafix.balabanets.uk/download/mamafix.apk",
  updatedAt: Date.now()
};

const app = express();
const server = createServer(app);
const wss = new WebSocketServer({ server });

// Disable caching for index.html to guarantee instant updates in browser
app.use((req, res, next) => {
  if (req.path === '/' || req.path === '/index.html') {
    res.set('Cache-Control', 'no-store, no-cache, must-revalidate, proxy-revalidate');
    res.set('Pragma', 'no-cache');
    res.set('Expires', '0');
  }
  next();
});

app.use(express.static(path.join(__dirname, 'public')));

// Set of connected admin sockets
const adminSockets = new Set();

// Map of connected devices: deviceId -> { ws, id, name, model, ip, connectedAt, verCode, verName }
const connectedDevices = new Map();

function getDevicesListPayload() {
  const list = [];
  for (const [id, dev] of connectedDevices.entries()) {
    list.push({
      id: dev.id,
      name: dev.name || 'Без названия',
      model: dev.model || 'Android устройство',
      ip: dev.ip,
      connectedAt: dev.connectedAt,
      verCode: dev.verCode || 1,
      verName: dev.verName || '1.0',
      adbReady: !!dev.adbReady,
      updateAvailable: (dev.verCode || 1) < CURRENT_VERSION.versionCode
    });
  }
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
}, PING_INTERVAL);

wss.on('close', () => {
  clearInterval(interval);
});

wss.on('connection', (ws, req) => {
  ws.isAlive = true;
  ws.on('pong', () => {
    ws.isAlive = true;
  });

  const host = req.headers.host || 'localhost';
  const url = new URL(req.url, `http://${host}`);
  const clientType = url.searchParams.get('type');
  const token = url.searchParams.get('token');

  if (token !== AUTH_TOKEN) {
    console.warn(`[!] Unauthorized connection attempt with token: ${token}`);
    ws.close(4001, 'Unauthorized');
    return;
  }

  if (clientType === 'device') {
    const deviceId = url.searchParams.get('id') || `dev_${Math.random().toString(36).substring(2, 8)}`;
    const deviceName = decodeURIComponent(url.searchParams.get('name') || 'Устройство');
    const deviceModel = decodeURIComponent(url.searchParams.get('model') || 'Android');
    const verCode = parseInt(url.searchParams.get('verCode')) || 1;
    const verName = decodeURIComponent(url.searchParams.get('verName') || '1.0');
    const adbReady = url.searchParams.get('adbReady') === 'true';
    const remoteIp = req.headers['x-forwarded-for'] || req.socket.remoteAddress;

    // If an existing socket exists for this device ID, close it
    if (connectedDevices.has(deviceId)) {
      const old = connectedDevices.get(deviceId);
      if (old.ws !== ws && old.ws.readyState === WebSocket.OPEN) {
        console.log(`[~] Replacing existing socket for device: ${deviceName} (${deviceId})`);
        old.ws.close(1000, 'Replaced by new connection');
      }
    }

    connectedDevices.set(deviceId, {
      ws,
      id: deviceId,
      name: deviceName,
      model: deviceModel,
      verCode,
      verName,
      adbReady,
      ip: remoteIp,
      connectedAt: Date.now()
    });

    console.log(`[+] Device connected: "${deviceName}" (${deviceModel}, v${verName}, ADB: ${adbReady}, ID: ${deviceId})`);
    notifyAdmins(getDevicesListPayload());

    // Auto-trigger OTA update if device version is outdated
    if (verCode < CURRENT_VERSION.versionCode) {
      console.log(`[!] Device "${deviceName}" is outdated (v${verName} code ${verCode} < code ${CURRENT_VERSION.versionCode}). Initiating auto OTA...`);
      setTimeout(() => {
        if (ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({
            action: 'ota_update',
            url: CURRENT_VERSION.apkUrl,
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
          parsed.deviceId = deviceId;
          parsed.deviceName = deviceName;
          if (parsed.type === 'device_adb_status') {
            const currentDev = connectedDevices.get(deviceId);
            if (currentDev) {
              currentDev.adbReady = !!parsed.adbReady;
              console.log(`[*] Device "${deviceName}" ADB status updated: ${currentDev.adbReady}`);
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
      const current = connectedDevices.get(deviceId);
      if (current && current.ws === ws) {
        connectedDevices.delete(deviceId);
        console.log(`[-] Device disconnected: "${deviceName}" (${deviceId})`);
        notifyAdmins(getDevicesListPayload());
      }
    });

    ws.on('error', (err) => {
      console.error(`[!] Socket error on device "${deviceName}":`, err.message);
    });

  } else if (clientType === 'admin') {
    adminSockets.add(ws);
    console.log(`[+] Admin web client connected (total admins: ${adminSockets.size})`);
    
    // Immediately send full list of connected devices
    ws.send(JSON.stringify(getDevicesListPayload()));

    ws.on('message', (msg) => {
      try {
        const data = JSON.parse(msg.toString());

        if (data.action === 'get_devices') {
          ws.send(JSON.stringify(getDevicesListPayload()));
          return;
        }

        const targetDeviceId = data.targetDeviceId;
        let target = null;

        if (targetDeviceId) {
          if (connectedDevices.has(targetDeviceId)) {
            target = connectedDevices.get(targetDeviceId);
          } else {
            for (const dev of connectedDevices.values()) {
              if (dev.name.toLowerCase() === targetDeviceId.toLowerCase() || dev.id.startsWith(targetDeviceId)) {
                target = dev;
                data.targetDeviceId = dev.id;
                break;
              }
            }
          }
        }

        if (target) {
          if (target.ws.readyState === WebSocket.OPEN) {
            target.ws.send(JSON.stringify(data));
          } else {
            ws.send(JSON.stringify({ type: 'error', message: `Устройство "${target.name}" недоступно`, deviceId: target.id }));
          }
        } else if (!targetDeviceId && connectedDevices.size === 1) {
          const onlyDevice = connectedDevices.values().next().value;
          if (onlyDevice && onlyDevice.ws.readyState === WebSocket.OPEN) {
            data.targetDeviceId = onlyDevice.id;
            onlyDevice.ws.send(JSON.stringify(data));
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

  } else {
    console.warn(`[!] Unknown client type: ${clientType}`);
    ws.close(4002, 'Unknown client type');
  }
});

// Version endpoint for OTA updates
app.get('/version', (req, res) => {
  res.json(CURRENT_VERSION);
});

// Health check endpoint
app.get('/health', (req, res) => {
  res.json({
    status: 'ok',
    devicesCount: connectedDevices.size,
    devices: Array.from(connectedDevices.values()).map(d => ({ 
      id: d.id, 
      name: d.name, 
      model: d.model, 
      verName: d.verName 
    })),
    serverVersion: CURRENT_VERSION,
    adminCount: adminSockets.size,
    uptime: process.uptime()
  });
});

server.listen(PORT, () => {
  console.log(`Server running on http://0.0.0.0:${PORT}`);
});
