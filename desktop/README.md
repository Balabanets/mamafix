# MamaFix Desktop для Windows (v1.0) 💻

Клиент удаленной помощи и администрирования для компьютеров Windows. Работает в единой экосистеме **MamaFix** вместе с Android-устройствами через веб-панель [https://mamafix.balabanets.uk](https://mamafix.balabanets.uk).

---

## 🚀 Основные возможности

1. **Полный доступ к терминалу PowerShell & CMD:**
   - Выполнение любых системных команд (`Get-Process`, `Get-Service`, `ipconfig`, `winget`, `sfc`, управление службами и реестром).
   - Вывод в реальном времени в веб-панели и CLI.
   - Полная поддержка UTF-8 и кириллицы в консоли.

2. **Снимки рабочего стола (Скриншоты):**
   - Получение актуального снимка экрана в 1 клик из браузера или CLI (`screen`).
   - Автоматическая оптимизация размера и сжатие JPEG для быстрой передачи.
   - Защита от блокировки экрана и вылетов.

3. **Удаленное управление мышью и ввод:**
   - Клик мышью в любую точку рабочего стола прямо кликом по картинке в браузере.
   - Ввод текста и системных клавиш (Enter, Esc, Tab, Win+D).

4. **Максимальная простота (как APK):**
   - Не требует установки! Один легковесный файл `MamaFixDesktop.exe` (~36 КБ).
   - Работает на всех версиях Windows 10, 11, 8, 7 без дополнительных зависимостей (использует стандартный .NET Framework).
   - Современный темный интерфейс в стиле MamaFix (#0d1117).
   - Поддержка системного трея (сворачивание возле часов, работа в фоне).
   - Опция автозапуска вместе со стартом Windows.

---

## 📥 Как запустить на компьютере

### Вариант 1: Скачать .exe файл
1. Скачайте `MamaFixDesktop.exe` из веб-панели или по прямой ссылке:
   `https://mamafix.balabanets.uk/download/MamaFixDesktop.exe`
2. Запустите файл на компьютере.
3. Компьютер сразу появится в списке устройств в веб-панели и CLI!
4. Нажмите «Свернуть в трей» — приложение продолжит работать в фоне.

### Вариант 2: Запуск в 1 команду через PowerShell
Откройте PowerShell и вставьте команду:
```powershell
irm https://mamafix.balabanets.uk/download/MamaFixDesktop.exe -OutFile "$env:TEMP\MamaFixDesktop.exe"; & "$env:TEMP\MamaFixDesktop.exe"
```

---

## 🛠️ Сборка из исходников

Для сборки не нужны Visual Studio, Node.js или NuGet — сборка выполняется встроенным в Windows компилятором `csc.exe`:

Запустите скрипт:
```cmd
build.bat
```
Либо вручную из PowerShell:
```powershell
& "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:winexe /out:"MamaFixDesktop.exe" /optimize+ /r:System.dll,System.Core.dll,System.Windows.Forms.dll,System.Drawing.dll,System.Web.Extensions.dll src\Program.cs
```

---

## ⚙️ Конфигурация

Настройки хранятся в файле:
`%APPDATA%\MamaFix\config.json`

```json
{
  "ServerUrl": "wss://mamafix.balabanets.uk",
  "AuthToken": "REDACTED_OLD_TOKEN",
  "DeviceId": "win_xxxxxxxxxxxx",
  "DeviceName": "DESKTOP-NAME",
  "AutoStart": false,
  "RequirePrompt": false
}
```
- `AutoStart`: запуск в трее при старте Windows.
- `RequirePrompt`: запрашивать ли подтверждение у пользователя при подключении (по умолчанию `false` для удобного удаленного доступа).
