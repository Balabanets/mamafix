import express from 'express';
import { createServer } from 'http';
import { WebSocketServer, WebSocket } from 'ws';
import path from 'path';
import { fileURLToPath } from 'url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const PORT = process.env.PORT || 3000;
const AUTH_TOKEN = process.env.AUTH_TOKEN || "super_secret_token_123";

const app = express();
const server = createServer(app);
const wss = new WebSocketServer({ server });

app.use(express.static(path.join(__dirname, 'public')));

// Set of connected admin sockets to support multiple tabs or reloads
const adminSockets = new Set();
let deviceSocket = null;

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
    if (deviceSocket && deviceSocket !== ws && deviceSocket.readyState === WebSocket.OPEN) {
      console.log('[~] Replacing existing device socket');
      deviceSocket.close(1000, 'Replaced by new connection');
    }

    deviceSocket = ws;
    console.log('[+] Android device connected');
    notifyAdmins({ type: 'status', deviceOnline: true });

    ws.on('message', (msg) => {
      // Forward messages from device (screenshot, shell output, session status) to admins
      const messageStr = msg.toString();
      for (const admin of adminSockets) {
        if (admin.readyState === WebSocket.OPEN) {
          admin.send(messageStr);
        }
      }
    });

    ws.on('close', () => {
      if (deviceSocket === ws) {
        deviceSocket = null;
        console.log('[-] Android device disconnected');
        notifyAdmins({ type: 'status', deviceOnline: false });
      }
    });

    ws.on('error', (err) => {
      console.error('[!] Device socket error:', err.message);
    });
  } else if (clientType === 'admin') {
    adminSockets.add(ws);
    console.log(`[+] Admin web client connected (total admins: ${adminSockets.size})`);
    
    // Immediately send current device status to newly connected admin
    ws.send(JSON.stringify({ type: 'status', deviceOnline: !!deviceSocket }));

    ws.on('message', (msg) => {
      const messageStr = msg.toString();
      // Forward commands from browser to device
      if (deviceSocket && deviceSocket.readyState === WebSocket.OPEN) {
        deviceSocket.send(messageStr);
      } else {
        ws.send(JSON.stringify({ type: 'error', message: 'Device is offline' }));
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

// Health check endpoint
app.get('/health', (req, res) => {
  res.json({
    status: 'ok',
    deviceOnline: !!deviceSocket,
    adminCount: adminSockets.size,
    uptime: process.uptime()
  });
});

server.listen(PORT, () => {
  console.log(`Server running on http://0.0.0.0:${PORT}`);
});
