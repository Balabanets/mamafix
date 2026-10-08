# MamaFix — Удаленная помощь для Android

Система удаленного управления и диагностики Android-устройства родственников без необходимости получения Root-прав (на базе Shizuku + ADB shell + WebSocket + Cloudflare Tunnel).

---

## 🏛 Архитектура

1. **Сервер (`server/`)**:
   - Node.js + Express + WebSocket (`ws`).
   - Контейнеризация через Docker / Docker Compose.
   - Защита по токену авторизации `AUTH_TOKEN`.
   - Поддержка нескольких администраторов одновременно.
   - Механизм Heartbeat ping/pong для стабильного соединения через Cloudflare Tunnel.
   - Веб-панель управления: терминал команд ADB, просмотр скриншотов, быстрые команды, скачивание APK.

2. **Android-клиент (`android/`)**:
   - Написан на Kotlin.
   - Работает в `ForegroundService` с автоматическим переподключением к серверу.
   - Интеграция с библиотекой **Shizuku** для выполнения команд `adb shell` и снятия скриншотов `screencap -p` без Root.
   - `OverlayPromptActivity` — системный запрос подтверждения сессии у пользователя перед выполнением команд.

3. **Cloudflare Tunnel**:
   - Проксирование трафика на `mamafix.balabanets.uk` с автоматическим TLS/HTTPS.
   - Безопасный доступ без проброса внешних портов на роутере.

---

## 🚀 Деплой на сервер

Сервер: `192.168.0.139`  
Домен: `https://mamafix.balabanets.uk`  
Порт: `3000` (внутренний на сервере)

### Запуск сервера
```bash
cd /home/creative/Документы/my-projects/mamafix/server
docker compose up -d --build
```

### Настройка Cloudflare Tunnel (`/etc/cloudflared/config.yml`)
```yaml
ingress:
  - hostname: mamafix.balabanets.uk
    service: http://127.0.0.1:3000
  # остальные сервисы...
  - service: http_status:404
```
Перезапуск туннеля:
```bash
sudo systemctl restart cloudflared
```

---

## 📱 Настройка и запуск Android-клиента

1. Установите **Shizuku** на телефон (из Google Play или GitHub).
2. Запустите Shizuku (через беспроводную отладку Wi-Fi / Wireless Debugging в настройках для разработчиков).
3. Установите `MamaFix.apk`.
4. В приложении MamaFix:
   - Предоставьте разрешение Shizuku.
   - Предоставьте разрешение на отображение поверх других окон.
   - При необходимости скорректируйте URL сервера и токен.
   - Нажмите **«Запустить службу»**.
5. На панели управления в браузере `https://mamafix.balabanets.uk` статус изменится на **Device Online**.
6. Нажмите **«Запросить сессию у мамы»** — на экране телефона появится подтверждение («Да / Нет»).
7. После подтверждения доступны скриншоты и выполнение любых команд `adb shell`.
