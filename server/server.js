import express from 'express';
import { createServer } from 'http';
import { WebSocketServer, WebSocket } from 'ws';
import path from 'path';
import fs from 'fs';
import { fileURLToPath } from 'url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const PORT = process.env.PORT || 3000;
const AUTH_TOKEN = process.env.AUTH_TOKEN || "REDACTED_OLD_TOKEN";
const FLEET_FILE = path.join(__dirname, 'devices.json');

const CURRENT_VERSION = {
  versionCode: 7,
  versionName: "2.5",
  apkUrl: "https://mamafix.balabanets.uk/download/mamafix.apk",
  desktopUrl: "https://mamafix.balabanets.uk/download/MamaFixDesktop.exe",
  updatedAt: Date.now()
};

const app = express();
const server = createServer(app);
const wss = new WebSocketServer({ server });

app.use(express.json());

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

// Active device sockets: deviceId -> WebSocket
const activeDeviceSockets = new Map();

// Persistent Fleet Registry: deviceId -> Device Record
const fleet = new Map();

function loadFleet() {
  try {
    if (fs.existsSync(FLEET_FILE)) {
      const data = JSON.parse(fs.readFileSync(FLEET_FILE, 'utf-8'));
      if (Array.isArray(data)) {
        for (const item of data) {
          if (item && item.id) {
            fleet.set(item.id, item);
          }
        }
      }
      console.log(`[*] Loaded ${fleet.size} devices from persistent fleet file (${FLEET_FILE})`);
    }
  } catch (err) {
    console.error('[!] Error loading fleet file:', err.message);
  }
}

function saveFleet() {
  try {
    const list = Array.from(fleet.values());
    fs.writeFileSync(FLEET_FILE, JSON.stringify(list, null, 2), 'utf-8');
  } catch (err) {
    console.error('[!] Error saving fleet file:', err.message);
  }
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
    const osParam = url.searchParams.get('os');
    const isWindows = (osParam && osParam.toLowerCase() === 'windows') || deviceModel.toLowerCase().includes('windows');
    const os = isWindows ? 'Windows' : 'Android';
    const adbReady = isWindows ? true : url.searchParams.get('adbReady') === 'true';
    const accessibilityReady = isWindows ? true : url.searchParams.get('accessibilityReady') === 'true';
    const remoteIp = req.headers['x-forwarded-for'] || req.socket.remoteAddress;

    // Replace old socket if already active
    if (activeDeviceSockets.has(deviceId)) {
      const old = activeDeviceSockets.get(deviceId);
      if (old !== ws && old.readyState === WebSocket.OPEN) {
        console.log(`[~] Replacing existing socket for device: ${deviceName} (${deviceId})`);
        old.close(1000, 'Replaced by new connection');
      }
    }

    const isNew = !fleet.has(deviceId);
    let devRecord = fleet.get(deviceId);
    if (!devRecord) {
      devRecord = {
        id: deviceId,
        name: deviceName,
        model: deviceModel,
        os,
        ip: remoteIp,
        firstSeen: Date.now(),
        lastSeen: Date.now(),
        verCode,
        verName,
        adbReady,
        accessibilityReady,
        notes: ''
      };
      fleet.set(deviceId, devRecord);
    } else {
      // Update fields if changed
      if (deviceName && deviceName !== 'Устройство' && !devRecord.customRenamed) {
        devRecord.name = deviceName;
      }
      devRecord.model = deviceModel || devRecord.model;
      devRecord.os = os;
      devRecord.ip = remoteIp;
      devRecord.lastSeen = Date.now();
      devRecord.verCode = verCode;
      devRecord.verName = verName;
      devRecord.adbReady = adbReady;
      devRecord.accessibilityReady = accessibilityReady;
    }

    saveFleet();
    activeDeviceSockets.set(deviceId, ws);

    console.log(`[+] Device connected: "${devRecord.name}" (${devRecord.model}, OS: ${os}, v${verName}, ADB: ${adbReady}, Acc: ${accessibilityReady}, ID: ${deviceId})`);

    if (isNew) {
      console.log(`[🎉] New device registered into fleet: "${devRecord.name}" (${deviceId})`);
      notifyAdmins({
        type: 'new_device_discovered',
        device: devRecord
      });
    }

    notifyAdmins(getDevicesListPayload());

    // Auto-trigger OTA update if device version is outdated (Android APK only)
    if (!isWindows && verCode < CURRENT_VERSION.versionCode) {
      console.log(`[!] Device "${devRecord.name}" is outdated (v${verName} code ${verCode} < code ${CURRENT_VERSION.versionCode}). Initiating auto OTA...`);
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

  } else if (clientType === 'admin') {
    adminSockets.add(ws);
    console.log(`[+] Admin web client connected (total admins: ${adminSockets.size})`);
    
    // Immediately send full list of fleet devices
    ws.send(JSON.stringify(getDevicesListPayload()));

    ws.on('message', (msg) => {
      try {
        const data = JSON.parse(msg.toString());

        if (data.action === 'get_devices' || data.action === 'get_fleet') {
          ws.send(JSON.stringify(getDevicesListPayload()));
          return;
        }

        if (data.action === 'rename_device') {
          const targetId = data.targetDeviceId;
          const newName = (data.name || '').trim();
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
            fleet.delete(targetId);
            saveFleet();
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

  } else {
    console.warn(`[!] Unknown client type: ${clientType}`);
    ws.close(4002, 'Unknown client type');
  }
});

// REST API for Fleet Management
app.get('/api/fleet', (req, res) => {
  res.json(getDevicesListPayload());
});

app.post('/api/fleet/rename', (req, res) => {
  const { id, name } = req.body || {};
  if (!id || !name || !fleet.has(id)) {
    return res.status(400).json({ error: 'Device not found or invalid name' });
  }
  const dev = fleet.get(id);
  dev.name = name.trim();
  dev.customRenamed = true;
  saveFleet();
  const targetWs = activeDeviceSockets.get(id);
  if (targetWs && targetWs.readyState === WebSocket.OPEN) {
    targetWs.send(JSON.stringify({ action: 'set_device_name', name: dev.name }));
  }
  notifyAdmins(getDevicesListPayload());
  res.json({ success: true, device: dev });
});

app.delete('/api/fleet/:id', (req, res) => {
  const id = req.params.id;
  if (!fleet.has(id)) {
    return res.status(404).json({ error: 'Device not found' });
  }
  fleet.delete(id);
  saveFleet();
  notifyAdmins(getDevicesListPayload());
  res.json({ success: true });
});

// Version endpoint for OTA updates
app.get('/version', (req, res) => {
  res.json(CURRENT_VERSION);
});

// Health check endpoint
app.get('/health', (req, res) => {
  res.json({
    status: 'ok',
    fleetTotal: fleet.size,
    onlineDevices: activeDeviceSockets.size,
    devices: Array.from(fleet.values()).map(d => ({ 
      id: d.id, 
      name: d.name, 
      model: d.model, 
      verName: d.verName,
      isOnline: activeDeviceSockets.has(d.id)
    })),
    serverVersion: CURRENT_VERSION,
    adminCount: adminSockets.size,
    uptime: process.uptime()
  });
});

server.listen(PORT, () => {
  console.log(`Server running on http://0.0.0.0:${PORT}`);
});
