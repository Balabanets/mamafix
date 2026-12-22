// Проверка доступа: сервер запускается по-настоящему, а тест ведёт себя как посторонний, администратор и устройство.
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import WebSocket from 'ws';
import { AuthStore } from '../auth.js';

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'mamafix-'));
const dataDir = path.join(tmp, 'data');
const downloads = path.join(tmp, 'downloads');
const port = 31000 + Math.floor(Math.random() * 2000);
const base = `http://127.0.0.1:${port}`;
const password = randomBytes(12).toString('hex');
let child;
let log = '';

const api = (url, { cookie, ip = '10.0.0.1', body, ...opt } = {}) => fetch(base + url, {
  ...opt,
  headers: {
    'cf-connecting-ip': ip,
    ...(cookie && { cookie }),
    ...(body && { 'content-type': 'application/json' }),
    ...opt.headers
  },
  body: body && JSON.stringify(body)
});

const login = async (opt = {}) => {
  const res = await api('/api/login', { method: 'POST', body: { password }, ...opt });
  return { res, cookie: (res.headers.get('set-cookie') || '').split(';')[0] };
};

/** Код отказа или открытое соединение. */
const connect = (url, headers = {}) => new Promise((resolve) => {
  const ws = new WebSocket(url, { headers });
  ws.queue = [];
  ws.on('message', (m) => ws.queue.push(JSON.parse(m.toString())));
  ws.on('open', () => resolve({ ws }));
  ws.on('unexpected-response', (_, res) => { resolve({ status: res.statusCode }); ws.terminate(); });
  ws.on('error', () => {});
});
const wsUrl = `ws://127.0.0.1:${port}/`;
const until = async (check, what) => {
  for (let i = 0; i < 100; i += 1) {
    const v = check();
    if (v) return v;
    await new Promise((r) => setTimeout(r, 30));
  }
  throw new Error(`не дождались: ${what}`);
};

const enroll = async (cookie, id) => {
  const invite = await (await api('/api/invites', { method: 'POST', cookie })).json();
  const res = await api('/api/enroll', { method: 'POST', body: { code: invite.code, id, name: 'Тест', model: 'M', os: 'Android' } });
  return { invite, key: (await res.json()).deviceKey };
};
const deviceHeaders = (id, key) => ({ authorization: `Bearer ${key}`, 'x-device-id': id, 'x-app-version-code': '9' });

test.before(async () => {
  fs.mkdirSync(downloads, { recursive: true });
  fs.writeFileSync(path.join(downloads, 'mamafix.apk'), 'apk');
  await new AuthStore(dataDir).setPassword(password);
  fs.writeFileSync(path.join(dataDir, 'devices.json'), JSON.stringify([{ id: 'old_device_1', name: 'Старый <img src=x>', os: 'Android' }]));
  child = spawn(process.execPath, ['server.js'], {
    cwd: root,
    env: { ...process.env, PORT: port, DATA_DIR: dataDir, DOWNLOAD_DIR: downloads, PUBLIC_URL: 'https://example.test' }
  });
  child.stdout.on('data', (d) => { log += d; });
  child.stderr.on('data', (d) => { log += d; });
  await until(() => log.includes('Server running'), 'запуск');
});
test.after(() => {
  child.kill();
  fs.rmSync(tmp, { recursive: true, force: true });
});

test('посторонний не видит ничего, кроме страницы входа', async () => {
  const page = await (await api('/')).text();
  assert.match(page, /Вход в панель/);
  assert.doesNotMatch(page, /connectWebSocket|deviceSelect/);
  for (const url of ['/api/fleet', '/api/session', '/download/mamafix.apk']) assert.equal((await api(url)).status, 401, url);
  assert.equal((await api('/api/invites', { method: 'POST' })).status, 401);
  assert.equal((await api('/api/fleet/old_device_1', { method: 'DELETE' })).status, 401);
  for (const url of ['/version', '/server.js', '/data/admin.json', '/panel.html', '/views/panel.html']) assert.equal((await api(url)).status, 404, url);
  assert.deepEqual(await (await api('/health')).json(), { status: 'ok' });
});

test('старый способ с токеном в адресе не работает', async () => {
  for (const type of ['admin', 'device']) {
    assert.equal((await connect(`${wsUrl}?type=${type}&token=any-shared-token&id=old_device_1`)).status, 401);
  }
  assert.equal((await api('/api/fleet?token=any-shared-token')).status, 401);
  assert.equal((await connect(wsUrl, deviceHeaders('old_device_1', 'any-shared-token'))).status, 401);
});

test('подбор пароля останавливается после пяти попыток', async () => {
  for (let i = 0; i < 5; i += 1) {
    assert.equal((await login({ ip: '10.0.0.66', body: { password: `wrong-${i}` } })).res.status, 401);
  }
  assert.equal((await login({ ip: '10.0.0.66' })).res.status, 429);
  assert.equal((await login({ ip: '10.0.0.2' })).res.status, 200);
});

test('вход: защищённая cookie, список без хешей ключей и разметки в именах', async () => {
  const { res, cookie } = await login();
  const raw = res.headers.get('set-cookie');
  for (const flag of ['__Host-', 'HttpOnly', 'Secure', 'SameSite=Strict']) assert.ok(raw.includes(flag), flag);
  assert.match(await (await api('/', { cookie })).text(), /connectWebSocket/);
  const fleet = await (await api('/api/fleet', { cookie })).text();
  assert.doesNotMatch(fleet, /keyHash|</);
  assert.equal((await api('/api/logout', { method: 'POST', cookie, body: {} })).status, 200);
  assert.equal((await api('/api/fleet', { cookie })).status, 401);
});

test('чужой сайт не может подключиться от имени администратора', async () => {
  const { cookie } = await login();
  assert.equal((await connect(wsUrl, { cookie, origin: 'https://evil.example' })).status, 401);
  assert.equal((await api('/api/invites', { method: 'POST', cookie, headers: { origin: 'https://evil.example' } })).status, 401);
  assert.equal((await login({ headers: { origin: 'https://evil.example' } })).res.status, 403);
});

test('приглашение одноразовое, приложение отдаётся только по нему', async () => {
  const { cookie } = await login();
  assert.equal((await api('/i/AAAAAAAAAA')).status, 404);
  assert.equal((await api('/i/AAAAAAAAAA/mamafix.apk')).status, 404);
  const invite = await (await api('/api/invites', { method: 'POST', cookie })).json();
  assert.ok(invite.qr.startsWith('data:image/svg+xml;base64,'));
  assert.match(await (await api(`/i/${invite.code}`)).text(), new RegExp(`mamafix://enroll\\?code=${invite.code}`));
  assert.equal(await (await api(`/i/${invite.code}/mamafix.apk`)).text(), 'apk');
  assert.equal((await api(`/i/${invite.code}/..%2Fdata%2Fadmin.json`)).status, 404);
  const body = { code: invite.code.toLowerCase(), id: 'phone_one', name: '<b>Мама</b>', model: 'X', os: 'Android' };
  const first = await api('/api/enroll', { method: 'POST', body });
  assert.equal(first.status, 200);
  assert.equal((await first.json()).name, 'bМама/b');
  assert.equal((await api('/api/enroll', { method: 'POST', body: { ...body, id: 'phone_two' } })).status, 403);
  assert.equal((await api(`/i/${invite.code}`)).status, 404);
});

test('устройство: свой ключ, команды доходят, удаление отзывает доступ', async () => {
  const { cookie } = await login();
  const { key } = await enroll(cookie, 'old_device_1');
  const { key: otherKey } = await enroll(cookie, 'other_device');
  assert.equal((await connect(wsUrl, deviceHeaders('old_device_1', otherKey))).status, 401);

  const { ws: device } = await connect(wsUrl, deviceHeaders('old_device_1', key));
  const { ws: admin } = await connect(wsUrl, { cookie });
  await until(() => admin.queue.find((m) => m.type === 'devices_list'), 'список');
  admin.send(JSON.stringify({ action: 'ota_update', targetDeviceId: 'old_device_1', url: 'https://evil.example/x.apk' }));
  const cmd = await until(() => device.queue.find((m) => m.action === 'ota_update'), 'команда');
  assert.equal(cmd.url, undefined);
  device.send(JSON.stringify({ type: 'shell_result', output: 'ok' }));
  await until(() => admin.queue.find((m) => m.type === 'shell_result' && m.deviceId === 'old_device_1'), 'ответ');
  assert.equal(await (await api('/download/mamafix.apk', { headers: deviceHeaders('old_device_1', key) })).text(), 'apk');

  const closed = new Promise((r) => { device.on('close', r); });
  admin.send(JSON.stringify({ action: 'delete_device', targetDeviceId: 'old_device_1' }));
  assert.equal(await closed, 4001);
  assert.equal((await connect(wsUrl, deviceHeaders('old_device_1', key))).status, 401);
  admin.close();
});

test('смена пароля отменяет открытые входы', async () => {
  const { cookie } = await login();
  const { ws } = await connect(wsUrl, { cookie });
  await new Promise((r) => setTimeout(r, 20));
  await new AuthStore(dataDir).setPassword(password);
  assert.equal((await api('/api/fleet', { cookie })).status, 401);
  const closed = new Promise((r) => { ws.on('close', r); });
  ws.send(JSON.stringify({ action: 'get_devices' }));
  assert.equal(await closed, 4001);
});

test('секреты не попадают ни в журнал, ни на диск', async () => {
  const { cookie } = await login();
  const { invite, key } = await enroll(cookie, 'log_device');
  const disk = fs.readdirSync(dataDir).map((f) => fs.readFileSync(path.join(dataDir, f), 'utf-8')).join('\n');
  for (const secret of [password, key, invite.code, cookie.split('=')[1]]) {
    assert.ok(!log.includes(secret));
    assert.ok(!disk.includes(secret));
  }
});
