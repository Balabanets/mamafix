#!/usr/bin/env node

/**
 * MamaFix Standalone Terminal CLI
 * Usage:
 *   node cli.js
 *   node cli.js --url wss://адрес-сервера
 * Пароль панели вводится вручную и нигде не сохраняется.
 */

import readline from 'readline';
import fs from 'fs';
import path from 'path';
import WebSocket from 'ws';
import { askHidden } from './prompt.js';


const args = process.argv.slice(2);
function getArg(flag, defaultValue) {
  const idx = args.indexOf(flag);
  if (idx !== -1 && args[idx + 1]) return args[idx + 1];
  return defaultValue;
}

const SERVER_URL = getArg('--url', process.env.SERVER_URL || 'wss://mamafix.balabanets.uk');

// ANSI Colors
const C = {
  reset: '\x1b[0m',
  bold: '\x1b[1m',
  dim: '\x1b[2m',
  red: '\x1b[31m',
  green: '\x1b[32m',
  yellow: '\x1b[33m',
  blue: '\x1b[34m',
  cyan: '\x1b[36m',
  white: '\x1b[37m',
  gray: '\x1b[90m',
  bgDark: '\x1b[40m'
};

let ws = null;
let devices = [];
let activeDevice = null;
let rl = null;

function printBanner() {
  console.log(`
${C.cyan}${C.bold}╔═══════════════════════════════════════════════════════════════════════╗
║                      MamaFix Interactive Terminal CLI                 ║
║                   All-in-One Android Fleet Remote Control             ║
╚═══════════════════════════════════════════════════════════════════════╝${C.reset}
  Подключение: ${C.yellow}${SERVER_URL}${C.reset}
  Введите ${C.bold}'help'${C.reset} для справки или ${C.bold}'devices'${C.reset} для просмотра устройств.
`);
}

function updatePrompt() {
  if (!rl) return;
  const devName = activeDevice ? `${C.green}${activeDevice.name}${C.reset}` : `${C.yellow}(no-device)${C.reset}`;
  rl.setPrompt(`${C.cyan}mamafix${C.gray} [${devName}${C.gray}] $ ${C.reset}`);
}

function printDevicesTable() {
  if (devices.length === 0) {
    console.log(`${C.yellow}[!] В парке нет зарегистрированных устройств.${C.reset}\n`);
    return;
  }

  const onlineCount = devices.filter(d => d.isOnline).length;
  console.log(`\n${C.bold}Парк устройств (Всего: ${devices.length}, В сети: ${onlineCount}):${C.reset}`);
  console.log(`${C.gray}─────────────────────────────────────────────────────────────────────────────────────────────────${C.reset}`);
  console.log(
    `${C.bold}#  ${'ID'.padEnd(18)} ${'Имя'.padEnd(20)} ${'Модель'.padEnd(18)} ${'Экран'.padEnd(10)} ${'ADB'.padEnd(10)} IP${C.reset}`
  );
  console.log(`${C.gray}─────────────────────────────────────────────────────────────────────────────────────────────────${C.reset}`);

  devices.forEach((d, idx) => {
    const isAct = activeDevice && activeDevice.id === d.id;
    const isWin = (d.os === 'Windows' || (d.model && d.model.toLowerCase().includes('windows')));
    const icon = isWin ? '💻' : '📱';
    const num = `${idx + 1}${isAct ? '*' : ' '}`.padEnd(3);
    const id = d.id.padEnd(18);
    const name = `${icon} ${(d.name || '—')}`.padEnd(20);
    const model = (d.model || (isWin ? 'Windows ПК' : '—')).padEnd(18);
    const screen = d.isOnline ? (isWin || d.accessibilityReady ? `${C.green}READY     ${C.reset}` : `${C.yellow}OFF       ${C.reset}`) : `${C.gray}OFFLINE   ${C.reset}`;
    const adb = d.isOnline ? (isWin ? `${C.green}WIN(PS)   ${C.reset}` : (d.adbReady ? `${C.green}READY     ${C.reset}` : `${C.red}OFF       ${C.reset}`)) : `${C.gray}OFFLINE   ${C.reset}`;
    const ip = d.ip || '—';
    const highlight = isAct ? C.cyan : '';
    console.log(`${highlight}${num}${id} ${name} ${model} ${screen}${adb}${ip}${C.reset}`);
  });

  console.log(`${C.gray}─────────────────────────────────────────────────────────────────────────────────────────────────${C.reset}`);
  console.log(`${C.dim}* = активное устройство. Переключить: use <номер|имя> | Переименовать: rename <номер|имя> <новое_имя>${C.reset}\n`);
}

function printHelp() {
  console.log(`
${C.bold}Команды MamaFix CLI v2.5:${C.reset}
  ${C.cyan}devices, ls${C.reset}              Список всех устройств парка (онлайн и оффлайн)
  ${C.cyan}use <номер|имя|id>${C.reset}       Выбрать активное устройство для команд
  ${C.cyan}screen, screencap${C.reset}        Сделать скриншот (сохраняется в локальный PNG файл)
  ${C.cyan}tap <x> <y>${C.reset}              Кликнуть мышью / пальцем в координаты экрана
  ${C.cyan}swipe <x1> <y1> <x2> <y2>${C.reset}Свайпнуть по экрану (прокрутка на телефоне)
  ${C.cyan}key <home|back|recents>${C.reset}  Нажать системную клавишу (Android / Windows)
  ${C.cyan}text, type <текст>${C.reset}       Ввести текст в активное поле на устройстве
  ${C.cyan}autoconfirm${C.reset}              Автоматически подтвердить системный диалог ADB на телефоне
  ${C.cyan}pair${C.reset}                     Открыть окно сопряжения ADB на телефоне
  ${C.cyan}reconnect${C.reset}                Переподключить встроенный ADB-клиент
  ${C.cyan}ota, update${C.reset}              Запустить обновление APK по воздуху (OTA)
  ${C.cyan}rename <цель> <новое_имя>${C.reset}Переименовать устройство в реестре парка
  ${C.cyan}delete, rm <цель>${C.reset}        Удалить устройство из реестра парка
  ${C.cyan}status, info${C.reset}             Подробная информация о выбранном устройстве
  ${C.cyan}session, auth${C.reset}            Отправить запрос на подтверждение доступа
  ${C.cyan}open <url>${C.reset}               Открыть ссылку в браузере устройства
  ${C.cyan}clear, cls${C.reset}               Очистить экран терминала
  ${C.cyan}exit, quit${C.reset}               Выйти из CLI
  ${C.cyan}<любая shell команда>${C.reset}   Выполнение в ADB shell (Android) или PowerShell (Windows ПК)

${C.dim}Примеры:${C.reset}
  use 1
  rename 1 "ПК Домашний"
  screen
  Get-Process | select -first 5
  ipconfig /all
  dumpsys battery | grep level
`);
}

function resolveDevice(query) {
  if (!query) return null;
  const idx = parseInt(query);
  if (!isNaN(idx) && idx >= 1 && idx <= devices.length) return devices[idx - 1];
  let found = devices.find(d => d.id === query || d.id.startsWith(query));
  if (found) return found;
  return devices.find(d => 
    (d.name && d.name.toLowerCase().includes(query.toLowerCase())) ||
    (d.model && d.model.toLowerCase().includes(query.toLowerCase()))
  );
}

function selectDevice(query) {
  if (!query) {
    console.log(`${C.yellow}[!] Укажите номер, имя или ID устройства: use <запрос>${C.reset}`);
    return;
  }

  const found = resolveDevice(query);
  if (found) {
    activeDevice = found;
    console.log(`${C.green}[✓] Выбрано устройство: «${activeDevice.name}» (${activeDevice.id})${C.reset}`);
    updatePrompt();
    return;
  }

  console.log(`${C.red}[!] Устройство не найдено по запросу "${query}". Введите "devices" для списка.${C.reset}`);
}

function handleCommand(line) {
  const raw = line.trim();
  if (!raw) {
    rl.prompt();
    return;
  }

  const parts = raw.split(/\s+/);
  const cmd = parts[0].toLowerCase();
  const rest = parts.slice(1).join(' ');

  switch (cmd) {
    case 'help':
    case '?':
      printHelp();
      rl.prompt();
      break;

    case 'devices':
    case 'ls':
    case 'list':
      printDevicesTable();
      rl.prompt();
      break;

    case 'use':
    case 'select':
      selectDevice(rest);
      rl.prompt();
      break;

    case 'rename':
      const rMatch = rest.match(/^(\S+)\s+(.+)$/);
      if (!rMatch) {
        console.log(`${C.yellow}[!] Использование: rename <номер|имя|ID> <новое_имя>${C.reset}`);
      } else {
        const targetQuery = rMatch[1];
        const newName = rMatch[2].replace(/^["']|["']$/g, '').trim();
        let target = resolveDevice(targetQuery);
        if (target) {
          ws.send(JSON.stringify({ action: 'rename_device', targetDeviceId: target.id, name: newName }));
          console.log(`${C.green}[✏️] Отправлен запрос на переименование: «${target.name}» -> «${newName}»${C.reset}`);
        } else {
          console.log(`${C.red}[!] Устройство "${targetQuery}" не найдено.${C.reset}`);
        }
      }
      rl.prompt();
      break;

    case 'delete':
    case 'rm':
    case 'forget':
      if (!rest) {
        console.log(`${C.yellow}[!] Использование: delete <номер|имя|ID>${C.reset}`);
      } else {
        let target = resolveDevice(rest);
        if (target) {
          ws.send(JSON.stringify({ action: 'delete_device', targetDeviceId: target.id }));
          console.log(`${C.yellow}[🗑️] Устройство «${target.name}» (${target.id}) удалено из реестра парка.${C.reset}`);
          if (activeDevice && activeDevice.id === target.id) activeDevice = null;
          updatePrompt();
        } else {
          console.log(`${C.red}[!] Устройство "${rest}" не найдено.${C.reset}`);
        }
      }
      rl.prompt();
      break;

    case 'status':
    case 'info':
      if (!activeDevice) {
        console.log(`${C.yellow}[!] Активное устройство не выбрано.${C.reset}`);
      } else {
        console.log(`\n${C.bold}── Информация об устройстве: «${activeDevice.name}» ──${C.reset}`);
        console.log(`• ID:         ${activeDevice.id}`);
        console.log(`• Модель:     ${activeDevice.model}`);
        console.log(`• Версия:     v${activeDevice.verName || '1.0'} (code ${activeDevice.verCode || 1})`);
        console.log(`• ADB:        ${activeDevice.adbReady ? C.green + '🟢 Подключен' : C.red + '🔴 Не подключен'}${C.reset}`);
        console.log(`• IP:         ${activeDevice.ip || '—'}`);
        console.log(`• Обновление: ${activeDevice.updateAvailable ? C.yellow + 'Доступно OTA' : C.green + 'Актуальная версия'}${C.reset}\n`);
      }
      rl.prompt();
      break;

    case 'session':
    case 'auth':
    case 'req':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'request_prompt' }));
      console.log(`${C.yellow}[?] Запрос подтверждения сессии отправлен на «${activeDevice.name}»...${C.reset}`);
      rl.prompt();
      break;

    case 'screen':
    case 'screencap':
    case 'screenshot':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'screenshot' }));
      console.log(`${C.cyan}[*] Запрос скриншота отправлен на «${activeDevice.name}»...${C.reset}`);
      rl.prompt();
      break;

    case 'pair':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'start_auto_pair' }));
      console.log(`${C.yellow}[⚡] Окно сопряжения запущено на «${activeDevice.name}».${C.reset}`);
      rl.prompt();
      break;

    case 'reconnect':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'reconnect_adb' }));
      console.log(`${C.cyan}[🔄] Переподключение ADB на «${activeDevice.name}»...${C.reset}`);
      rl.prompt();
      break;

    case 'ota':
    case 'update':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'ota_update' }));
      console.log(`${C.yellow}[⬆️] Запущено OTA обновление на «${activeDevice.name}»...${C.reset}`);
      rl.prompt();
      break;

    case 'tap':
      if (!ensureActiveDevice()) return;
      const tCoords = rest.split(/\s+/);
      if (tCoords.length >= 2) {
        ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'tap', x: parseFloat(tCoords[0]), y: parseFloat(tCoords[1]) }));
        console.log(`${C.cyan}[👆] Тап в (${tCoords[0]}, ${tCoords[1]}) на «${activeDevice.name}»${C.reset}`);
      } else {
        console.log(`${C.yellow}[!] Использование: tap <x> <y> (от 0.0 до 1.0 или пиксели)${C.reset}`);
      }
      rl.prompt();
      break;

    case 'swipe':
      if (!ensureActiveDevice()) return;
      const sCoords = rest.split(/\s+/);
      if (sCoords.length >= 4) {
        ws.send(JSON.stringify({
          targetDeviceId: activeDevice.id,
          action: 'swipe',
          x1: parseFloat(sCoords[0]),
          y1: parseFloat(sCoords[1]),
          x2: parseFloat(sCoords[2]),
          y2: parseFloat(sCoords[3]),
          duration: parseInt(sCoords[4]) || 300
        }));
        console.log(`${C.cyan}[👉] Свайп (${sCoords[0]},${sCoords[1]}) -> (${sCoords[2]},${sCoords[3]})${C.reset}`);
      } else {
        console.log(`${C.yellow}[!] Использование: swipe <x1> <y1> <x2> <y2> [duration]${C.reset}`);
      }
      rl.prompt();
      break;

    case 'autoconfirm':
    case 'confirm':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'auto_confirm_adb' }));
      console.log(`${C.cyan}[🛡️] Запрос на авто-подтверждение диалогов отладки отправлен на «${activeDevice.name}»...${C.reset}`);
      rl.prompt();
      break;

    case 'key':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'key', key: rest.trim() }));
      console.log(`${C.dim}[>] key: ${rest.trim()}${C.reset}`);
      rl.prompt();
      break;

    case 'text':
    case 'type':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'type', text: rest }));
      console.log(`${C.dim}[>] text: "${rest}"${C.reset}`);
      rl.prompt();
      break;

    case 'open':
      if (!ensureActiveDevice()) return;
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'shell', cmd: `am start -a android.intent.action.VIEW -d '${rest}'` }));
      console.log(`${C.dim}[>] am start -a android.intent.action.VIEW -d '${rest}'${C.reset}`);
      rl.prompt();
      break;

    case 'clear':
    case 'cls':
      console.clear();
      printBanner();
      rl.prompt();
      break;

    case 'exit':
    case 'quit':
      console.log(`${C.gray}Завершение сеанса MamaFix CLI.${C.reset}`);
      process.exit(0);
      break;

    default:
      // Pass-through as ADB shell command
      if (!ensureActiveDevice()) return;
      let shellCmd = raw;
      if (shellCmd.startsWith('adb shell ')) {
        shellCmd = shellCmd.substring(10).trim();
      }
      ws.send(JSON.stringify({ targetDeviceId: activeDevice.id, action: 'shell', cmd: shellCmd }));
      break;
  }
}

function ensureActiveDevice() {
  if (!activeDevice) {
    console.log(`${C.red}[!] Не выбрано целевое устройство!${C.reset}`);
    console.log(`${C.yellow}Введите 'devices' для списка и 'use <номер|имя>' для выбора.${C.reset}`);
    rl.prompt();
    return false;
  }
  return true;
}

async function login() {
  if (!process.stdin.isTTY) throw new Error('запустите команду в терминале, чтобы ввести пароль');
  const password = await askHidden('Пароль панели: ');
  const res = await fetch(`${SERVER_URL.replace(/^ws/, 'http')}/api/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ password })
  });
  if (!res.ok) {
    const data = await res.json().catch(() => ({}));
    throw new Error(data.error || `ответ сервера ${res.status}`);
  }
  return res.headers.get('set-cookie').split(';')[0];
}

async function connect() {
  console.log(`${C.gray}Подключение к ${SERVER_URL}...${C.reset}`);
  const cookie = await login();
  ws = new WebSocket(SERVER_URL, { headers: { Cookie: cookie } });

  const onOpen = () => {
    console.log(`${C.green}✅ Успешно подключено к серверу MamaFix!${C.reset}`);
    initReadline();
  };

  const onMessage = (event) => {
    const rawData = event.data !== undefined ? event.data : event;
    try {
      const data = JSON.parse(rawData.toString());

      if (data.type === 'devices_list') {
        devices = data.devices || [];
        if (!activeDevice && devices.length > 0) {
          activeDevice = devices[0];
          console.log(`\n${C.green}[✓] Активное устройство автоматически установлено: «${activeDevice.name}»${C.reset}`);
        } else if (activeDevice) {
          const updated = devices.find(d => d.id === activeDevice.id);
          if (updated) activeDevice = updated;
        }
        updatePrompt();
        if (rl) rl.prompt();
      } else if (data.type === 'shell_result') {
        console.log(`\n${C.dim}[${data.deviceName || data.deviceId}] $ ${data.cmd}${C.reset}`);
        if (data.output) {
          console.log(data.output);
        } else {
          console.log(`${C.gray}(пустой вывод)${C.reset}`);
        }
        console.log('');
        if (rl) rl.prompt();
      } else if (data.type === 'session_status') {
        const name = data.deviceName || 'Устройство';
        if (data.approved) {
          console.log(`\n${C.green}${C.bold}[!] ✅ «${name}» РАЗРЕШИЛ(А) удаленный доступ!${C.reset}\n`);
        } else {
          console.log(`\n${C.red}${C.bold}[!] ❌ «${name}» ОТКЛОНИЛ(А) запрос на доступ.${C.reset}\n`);
        }
        if (rl) rl.prompt();
      } else if (data.type === 'screenshot') {
        const name = data.deviceName || data.deviceId || 'device';
        const filename = `screen_${Date.now()}.png`;
        const buffer = Buffer.from(data.payload, 'base64');
        fs.writeFileSync(filename, buffer);
        console.log(`\n${C.green}[📸] Скриншот от «${name}» сохранен в файл: ${C.bold}${filename}${C.reset} (${buffer.length} байт)\n`);
        if (rl) rl.prompt();
      } else if (data.type === 'ota_status') {
        console.log(`\n${C.yellow}[🔄 OTA] ${data.status}${C.reset}\n`);
        if (rl) rl.prompt();
      } else if (data.type === 'error') {
        console.log(`\n${C.red}[!] Ошибка: ${data.message}${C.reset}\n`);
        if (rl) rl.prompt();
      }
    } catch (e) {
      console.log(`\n${rawData.toString()}`);
      if (rl) rl.prompt();
    }
  };

  const onClose = (event) => {
    const code = event?.code || '';
    const reason = event?.reason || 'Disconnected';
    console.log(`\n${C.red}[!] Соединение с сервером закрыто (${code}: ${reason}).${C.reset}`);
    process.exit(1);
  };

  const onError = (err) => {
    console.error(`\n${C.red}[!] Ошибка WebSocket: ${err?.message || err}${C.reset}`);
  };

  if (typeof ws.addEventListener === 'function') {
    ws.addEventListener('open', onOpen);
    ws.addEventListener('message', onMessage);
    ws.addEventListener('close', onClose);
    ws.addEventListener('error', onError);
  } else {
    ws.on('open', onOpen);
    ws.on('message', onMessage);
    ws.on('close', onClose);
    ws.on('error', onError);
  }
}

function initReadline() {
  if (rl) return;
  printBanner();

  rl = readline.createInterface({
    input: process.stdin,
    output: process.stdout,
    completer: (line) => {
      const completions = ['devices', 'use', 'status', 'session', 'screen', 'pair', 'reconnect', 'ota', 'help', 'clear', 'key', 'text', 'open', 'exit'];
      const hits = completions.filter(c => c.startsWith(line.trim()));
      return [hits.length ? hits : completions, line];
    }
  });

  updatePrompt();
  rl.prompt();

  rl.on('line', (line) => {
    handleCommand(line);
  });

  rl.on('close', () => {
    console.log(`\n${C.gray}Сеанс завершен.${C.reset}`);
    process.exit(0);
  });
}

connect().catch((err) => {
  console.error(`${C.red}[!] Не удалось войти: ${err.message}${C.reset}`);
  process.exit(1);
});
