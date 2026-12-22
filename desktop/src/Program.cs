using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Net;
using System.Net.WebSockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

namespace MamaFixDesktop
{
    public class Config
    {
        public string ServerUrl { get; set; }
        // Личный ключ этого компьютера, зашифрованный средствами Windows для текущего пользователя
        public string ProtectedKey { get; set; }
        public string DeviceId { get; set; }
        public string DeviceName { get; set; }
        public bool AutoStart { get; set; }
        public bool RequirePrompt { get; set; }

        public Config()
        {
            ServerUrl = "wss://mamafix.balabanets.uk";
            ProtectedKey = "";
            DeviceId = "";
            DeviceName = Environment.MachineName;
            AutoStart = false;
            RequirePrompt = false;
        }
    }

    public static class ConfigManager
    {
        private static readonly string AppDataFolder = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "MamaFix");
        private static readonly string ConfigPath = Path.Combine(AppDataFolder, "config.json");
        private static readonly JavaScriptSerializer Serializer = new JavaScriptSerializer();

        public static Config Load()
        {
            try
            {
                if (!Directory.Exists(AppDataFolder))
                {
                    Directory.CreateDirectory(AppDataFolder);
                }

                if (File.Exists(ConfigPath))
                {
                    string json = File.ReadAllText(ConfigPath, Encoding.UTF8);
                    Config cfg = Serializer.Deserialize<Config>(json);
                    if (cfg != null)
                    {
                        if (string.IsNullOrEmpty(cfg.DeviceId))
                            cfg.DeviceId = GenerateOrGetDeviceId();
                        if (string.IsNullOrEmpty(cfg.DeviceName))
                            cfg.DeviceName = Environment.MachineName;
                        // Версии до 2.0 хранили в этом файле общий токен: перезаписываем файл без него
                        if (json.Contains("\"AuthToken\""))
                            Save(cfg);
                        return cfg;
                    }
                }
            }
            catch (Exception ex)
            {
                Trace.WriteLine("Config load error: " + ex.Message);
            }

            Config newCfg = new Config();
            newCfg.DeviceId = GenerateOrGetDeviceId();
            Save(newCfg);
            return newCfg;
        }

        public static void Save(Config cfg)
        {
            try
            {
                if (!Directory.Exists(AppDataFolder))
                {
                    Directory.CreateDirectory(AppDataFolder);
                }
                string json = Serializer.Serialize(cfg);
                File.WriteAllText(ConfigPath, json, Encoding.UTF8);
            }
            catch (Exception ex)
            {
                Trace.WriteLine("Config save error: " + ex.Message);
            }
        }

        public static string GetDeviceKey(Config cfg)
        {
            if (string.IsNullOrEmpty(cfg.ProtectedKey)) return null;
            try
            {
                byte[] data = ProtectedData.Unprotect(Convert.FromBase64String(cfg.ProtectedKey), null, DataProtectionScope.CurrentUser);
                return Encoding.UTF8.GetString(data);
            }
            catch (Exception ex)
            {
                Trace.WriteLine("Device key error: " + ex.GetType().Name);
                return null;
            }
        }

        public static void SetDeviceKey(Config cfg, string key)
        {
            byte[] data = ProtectedData.Protect(Encoding.UTF8.GetBytes(key), null, DataProtectionScope.CurrentUser);
            cfg.ProtectedKey = Convert.ToBase64String(data);
            Save(cfg);
        }

        private static string GenerateOrGetDeviceId()
        {
            try
            {
                // Try reading MachineGuid from registry
                using (RegistryKey key = Registry.LocalMachine.OpenSubKey(@"SOFTWARE\Microsoft\Cryptography"))
                {
                    if (key != null)
                    {
                        object val = key.GetValue("MachineGuid");
                        if (val != null)
                        {
                            string s = val.ToString().Replace("-", "").ToLowerInvariant();
                            if (s.Length >= 12)
                                return "win_" + s.Substring(0, 12);
                        }
                    }
                }
            }
            catch { }

            return "win_" + Guid.NewGuid().ToString("N").Substring(0, 12);
        }

        public static void SetAutoStart(bool enable)
        {
            try
            {
                using (RegistryKey key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true))
                {
                    if (key != null)
                    {
                        if (enable)
                        {
                            key.SetValue("MamaFixDesktop", "\"" + Application.ExecutablePath + "\" --tray");
                        }
                        else
                        {
                            key.DeleteValue("MamaFixDesktop", false);
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                Trace.WriteLine("AutoStart error: " + ex.Message);
            }
        }

        public static bool IsAutoStartEnabled()
        {
            try
            {
                using (RegistryKey key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", false))
                {
                    if (key != null)
                    {
                        return key.GetValue("MamaFixDesktop") != null;
                    }
                }
            }
            catch { }
            return false;
        }
    }

    public class WsClient
    {
        private readonly Config _config;
        private ClientWebSocket _ws;
        private CancellationTokenSource _cts;
        private readonly SemaphoreSlim _sendLock = new SemaphoreSlim(1, 1);
        private readonly JavaScriptSerializer _serializer = new JavaScriptSerializer();
        private bool _isRunning = false;

        public event Action<string> OnLog;
        public event Action<string, Color> OnStatusChanged;

        [DllImport("user32.dll")]
        private static extern void mouse_event(int dwFlags, int dx, int dy, int dwData, int dwExtraInfo);
        private const int MOUSEEVENTF_LEFTDOWN = 0x02;
        private const int MOUSEEVENTF_LEFTUP = 0x04;
        private const int MOUSEEVENTF_RIGHTDOWN = 0x08;
        private const int MOUSEEVENTF_RIGHTUP = 0x10;

        public WsClient(Config config)
        {
            _config = config;
            _serializer.MaxJsonLength = int.MaxValue;
        }

        public void Start()
        {
            if (_isRunning) return;
            _isRunning = true;
            _cts = new CancellationTokenSource();
            Task.Run(() => ConnectLoop(_cts.Token));
        }

        public void Stop()
        {
            _isRunning = false;
            if (_cts != null)
            {
                _cts.Cancel();
            }
            try
            {
                if (_ws != null)
                {
                    _ws.Dispose();
                }
            }
            catch { }
        }

        /// <summary>Подключает компьютер по одноразовому коду. Возвращает текст ошибки или null.</summary>
        public async Task<string> EnrollAsync(string rawCode)
        {
            StringBuilder code = new StringBuilder();
            foreach (char c in (rawCode ?? "").ToUpperInvariant())
            {
                if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) code.Append(c);
            }
            if (code.Length != 10) return "В коде должно быть 10 символов.";

            string json = _serializer.Serialize(new Dictionary<string, object>
            {
                { "code", code.ToString() },
                { "id", _config.DeviceId },
                { "name", _config.DeviceName },
                { "model", OsName() },
                { "os", "Windows" }
            });

            string answer = "";
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(Host("https") + "/api/enroll");
                req.Method = "POST";
                req.ContentType = "application/json";
                req.Timeout = 30000;
                byte[] body = Encoding.UTF8.GetBytes(json);
                using (Stream stream = await req.GetRequestStreamAsync())
                {
                    await stream.WriteAsync(body, 0, body.Length);
                }
                using (WebResponse res = await req.GetResponseAsync())
                {
                    answer = ReadAll(res);
                }
            }
            catch (WebException ex)
            {
                if (ex.Response == null) return "Нет связи с сервером. Проверьте интернет и повторите.";
                answer = ReadAll(ex.Response);
            }

            Dictionary<string, object> data = null;
            try { data = _serializer.Deserialize<Dictionary<string, object>>(answer); } catch { }
            if (data != null && data.ContainsKey("deviceKey"))
            {
                ConfigManager.SetDeviceKey(_config, data["deviceKey"].ToString());
                Stop();
                Start();
                return null;
            }
            return data != null && data.ContainsKey("error") ? data["error"].ToString() : "Сервер не принял код.";
        }

        private static string ReadAll(WebResponse response)
        {
            using (StreamReader reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
            {
                return reader.ReadToEnd();
            }
        }

        // Схему задаём сами: ключ не должен уходить по незашифрованному соединению
        private string Host(string scheme)
        {
            string url = _config.ServerUrl ?? "";
            int i = url.IndexOf("://", StringComparison.Ordinal);
            if (i >= 0) url = url.Substring(i + 3);
            return scheme + "://" + url.Split('/', '?')[0];
        }

        private static string OsName()
        {
            return "Windows (" + Environment.OSVersion.VersionString + ")";
        }

        private static bool IsRejected(Exception ex)
        {
            for (Exception e = ex; e != null; e = e.InnerException)
            {
                WebException web = e as WebException;
                HttpWebResponse res = web != null ? web.Response as HttpWebResponse : null;
                if (res != null) return res.StatusCode == HttpStatusCode.Unauthorized;
            }
            return false;
        }

        private async Task ConnectLoop(CancellationToken token)
        {
            while (!token.IsCancellationRequested && _isRunning)
            {
                int retryMs = 5000;
                string key = ConfigManager.GetDeviceKey(_config);
                if (key == null)
                {
                    SetStatus("Введите код подключения", Color.FromArgb(210, 153, 34));
                    return;
                }

                try
                {
                    _ws = new ClientWebSocket();
                    // Ключ и сведения идут в заголовках: адреса запросов попадают в журналы
                    _ws.Options.SetRequestHeader("Authorization", "Bearer " + key);
                    _ws.Options.SetRequestHeader("X-Device-Id", _config.DeviceId);
                    _ws.Options.SetRequestHeader("X-Device-Name", Uri.EscapeDataString(_config.DeviceName));
                    _ws.Options.SetRequestHeader("X-Device-Model", Uri.EscapeDataString(OsName()));
                    _ws.Options.SetRequestHeader("X-App-Version-Code", "200");
                    _ws.Options.SetRequestHeader("X-App-Version", "2.0");

                    Log("Подключение к " + _config.ServerUrl + "...");
                    SetStatus("Подключение...", Color.FromArgb(210, 153, 34));

                    await _ws.ConnectAsync(new Uri(Host("wss") + "/"), token);

                    Log("✅ Успешно подключено к серверу MamaFix!");
                    SetStatus("В сети (Подключено)", Color.FromArgb(46, 160, 67));

                    // Start ping heartbeat task
                    var pingTask = Task.Run(() => HeartbeatLoop(token), token);

                    // Receive loop
                    await ReceiveLoop(token);
                }
                catch (OperationCanceledException)
                {
                    break;
                }
                catch (Exception ex)
                {
                    if (IsRejected(ex))
                    {
                        retryMs = 10 * 60 * 1000;
                        Log("Доступ этого компьютера отключён. Попросите новую ссылку.");
                        SetStatus("Нужен новый код", Color.FromArgb(248, 81, 73));
                    }
                    else if (_isRunning)
                    {
                        Log("Ошибка соединения: " + ex.Message);
                        SetStatus("Отключено (Повтор через 5с...)", Color.FromArgb(248, 81, 73));
                    }
                }
                finally
                {
                    try { _ws.Dispose(); } catch { }
                }

                if (_isRunning && !token.IsCancellationRequested)
                {
                    try { await Task.Delay(retryMs, token); } catch (OperationCanceledException) { return; }
                }
            }
        }

        private async Task HeartbeatLoop(CancellationToken token)
        {
            while (!token.IsCancellationRequested && _ws != null && _ws.State == WebSocketState.Open)
            {
                try
                {
                    await Task.Delay(20000, token);
                    if (_ws.State == WebSocketState.Open)
                    {
                        var pingObj = new Dictionary<string, object> { { "action", "ping" } };
                        await SendJsonAsync(pingObj);
                    }
                }
                catch { }
            }
        }

        private async Task ReceiveLoop(CancellationToken token)
        {
            byte[] buffer = new byte[16384];
            while (!token.IsCancellationRequested && _ws.State == WebSocketState.Open)
            {
                using (MemoryStream ms = new MemoryStream())
                {
                    WebSocketReceiveResult result;
                    do
                    {
                        result = await _ws.ReceiveAsync(new ArraySegment<byte>(buffer), token);
                        if (result.MessageType == WebSocketMessageType.Close)
                        {
                            Log("Сервер закрыл соединение.");
                            return;
                        }
                        ms.Write(buffer, 0, result.Count);
                    } while (!result.EndOfMessage);

                    string json = Encoding.UTF8.GetString(ms.ToArray());
                    HandleServerMessage(json);
                }
            }
        }

        private void HandleServerMessage(string json)
        {
            try
            {
                Dictionary<string, object> msg = _serializer.Deserialize<Dictionary<string, object>>(json);
                if (msg == null) return;

                string action = msg.ContainsKey("action") ? msg["action"].ToString() : "";

                switch (action)
                {
                    case "shell":
                        string cmd = msg.ContainsKey("cmd") ? msg["cmd"].ToString() : "";
                        Task.Run(() => ExecuteShellCommand(cmd));
                        break;

                    case "screenshot":
                        Task.Run(async () => await CaptureAndSendScreenshotAsync());
                        break;

                    case "tap":
                        HandleTap(msg);
                        break;

                    case "type":
                        string text = msg.ContainsKey("text") ? msg["text"].ToString() : "";
                        HandleType(text);
                        break;

                    case "key":
                        string key = msg.ContainsKey("key") ? msg["key"].ToString() : "";
                        HandleKey(key);
                        break;

                    case "request_prompt":
                        HandleSessionPrompt();
                        break;

                    case "set_device_name":
                        string newName = msg.ContainsKey("name") ? msg["name"].ToString() : "";
                        if (!string.IsNullOrEmpty(newName))
                        {
                            _config.DeviceName = newName;
                            ConfigManager.Save(_config);
                            Log("Имя устройства обновлено с сервера: " + newName);
                        }
                        break;

                    case "ping":
                        Task.Run(() => SendJsonAsync(new Dictionary<string, object> { { "action", "pong" } }));
                        break;
                }
            }
            catch (Exception ex)
            {
                Log("Ошибка обработки сообщения: " + ex.Message);
            }
        }

        private async void ExecuteShellCommand(string cmd)
        {
            Log("[PowerShell] $ " + cmd);
            string output = "";
            int exitCode = 0;

            try
            {
                ProcessStartInfo psi = new ProcessStartInfo
                {
                    FileName = "powershell.exe",
                    Arguments = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -Command \"$OutputEncoding = [System.Console]::OutputEncoding = [System.Text.Encoding]::UTF8; " + cmd.Replace("\"", "\\\"") + "\"",
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    StandardOutputEncoding = Encoding.UTF8,
                    StandardErrorEncoding = Encoding.UTF8
                };

                using (Process proc = new Process())
                {
                    proc.StartInfo = psi;
                    proc.Start();

                    Task<string> stdOutTask = proc.StandardOutput.ReadToEndAsync();
                    Task<string> stdErrTask = proc.StandardError.ReadToEndAsync();

                    bool finished = await Task.Run(() => proc.WaitForExit(45000));
                    if (finished)
                    {
                        string stdOut = await stdOutTask;
                        string stdErr = await stdErrTask;
                        output = (stdOut + (string.IsNullOrEmpty(stdErr) ? "" : "\n[STDERR]\n" + stdErr)).Trim();
                        exitCode = proc.ExitCode;
                    }
                    else
                    {
                        try { proc.Kill(); } catch { }
                        output = "[Ошибка: Команда прервана по таймауту 45 сек]";
                        exitCode = -1;
                    }
                }
            }
            catch (Exception ex)
            {
                output = "[Ошибка выполнения: " + ex.Message + "]";
                exitCode = -1;
            }

            var resp = new Dictionary<string, object>
            {
                { "type", "shell_result" },
                { "cmd", cmd },
                { "output", output },
                { "exitCode", exitCode }
            };

            await SendJsonAsync(resp);
        }

        private async Task CaptureAndSendScreenshotAsync()
        {
            try
            {
                Log("[Скриншот] Создание снимка экрана...");
                Rectangle bounds = Screen.PrimaryScreen.Bounds;
                if (bounds.Width <= 0 || bounds.Height <= 0) bounds = new Rectangle(0, 0, 1920, 1080);
                using (Bitmap fullBmp = new Bitmap(bounds.Width, bounds.Height))
                {
                    using (Graphics g = Graphics.FromImage(fullBmp))
                    {
                        try
                        {
                            g.CopyFromScreen(bounds.Location, Point.Empty, bounds.Size);
                        }
                        catch (Exception screenEx)
                        {
                            g.Clear(Color.FromArgb(13, 17, 23));
                            using (Font f = new Font("Segoe UI", 16, FontStyle.Bold))
                            using (SolidBrush b = new SolidBrush(Color.FromArgb(248, 81, 73)))
                            using (SolidBrush subB = new SolidBrush(Color.FromArgb(139, 148, 158)))
                            {
                                g.DrawString("⚠️ Рабочий стол Windows заблокирован", f, b, new PointF(40, 60));
                                using (Font subF = new Font("Segoe UI", 11))
                                {
                                    g.DrawString("Экран недоступен (сессия заблокирована или без GUI):\n" + screenEx.Message, subF, subB, new PointF(40, 100));
                                }
                            }
                        }
                    }

                    Bitmap sendBmp = fullBmp;
                    bool disposeSendBmp = false;
                    int maxW = 1280;
                    if (bounds.Width > maxW)
                    {
                        int targetH = (int)((double)bounds.Height * maxW / bounds.Width);
                        sendBmp = new Bitmap(maxW, targetH);
                        disposeSendBmp = true;
                        using (Graphics g2 = Graphics.FromImage(sendBmp))
                        {
                            g2.InterpolationMode = InterpolationMode.Bilinear;
                            g2.DrawImage(fullBmp, 0, 0, maxW, targetH);
                        }
                    }

                    try
                    {
                        ImageCodecInfo jpgEncoder = GetEncoder(ImageFormat.Jpeg);
                        EncoderParameters encParams = new EncoderParameters(1);
                        encParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 65L);

                        using (MemoryStream ms = new MemoryStream())
                        {
                            sendBmp.Save(ms, jpgEncoder, encParams);
                            byte[] bytes = ms.ToArray();
                            string b64 = Convert.ToBase64String(bytes);

                            var resp = new Dictionary<string, object>
                            {
                                { "type", "screenshot" },
                                { "payload", b64 }
                            };
                            await SendJsonAsync(resp);
                            Log("[Скриншот] Отправлен (" + (bytes.Length / 1024) + " КБ)");
                        }
                    }
                    finally
                    {
                        if (disposeSendBmp && sendBmp != null)
                        {
                            sendBmp.Dispose();
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                Log("[Скриншот] Ошибка: " + ex.Message);
            }
        }

        private void HandleTap(Dictionary<string, object> msg)
        {
            try
            {
                double x = Convert.ToDouble(msg["x"]);
                double y = Convert.ToDouble(msg["y"]);

                Rectangle bounds = Screen.PrimaryScreen.Bounds;
                int pixelX;
                int pixelY;

                if (x <= 1.0 && y <= 1.0)
                {
                    pixelX = (int)(x * bounds.Width);
                    pixelY = (int)(y * bounds.Height);
                }
                else
                {
                    pixelX = (int)x;
                    pixelY = (int)y;
                }

                Cursor.Position = new Point(pixelX, pixelY);
                mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0);
                Thread.Sleep(50);
                mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0);
                Log(string.Format("[Клик] ({0}, {1})", pixelX, pixelY));
            }
            catch (Exception ex)
            {
                Log("[Клик] Ошибка: " + ex.Message);
            }
        }

        private void HandleType(string text)
        {
            try
            {
                if (!string.IsNullOrEmpty(text))
                {
                    SendKeys.SendWait(text);
                    Log("[Ввод текста] " + text);
                }
            }
            catch (Exception ex)
            {
                Log("[Ввод] Ошибка: " + ex.Message);
            }
        }

        private void HandleKey(string key)
        {
            try
            {
                string sendKey = null;
                switch (key.ToLowerInvariant())
                {
                    case "enter": sendKey = "{ENTER}"; break;
                    case "back":
                    case "backspace": sendKey = "{BACKSPACE}"; break;
                    case "esc":
                    case "escape": sendKey = "{ESC}"; break;
                    case "tab": sendKey = "{TAB}"; break;
                    case "home": sendKey = "{HOME}"; break;
                    case "end": sendKey = "{END}"; break;
                    case "up": sendKey = "{UP}"; break;
                    case "down": sendKey = "{DOWN}"; break;
                    case "left": sendKey = "{LEFT}"; break;
                    case "right": sendKey = "{RIGHT}"; break;
                }

                if (sendKey != null)
                {
                    SendKeys.SendWait(sendKey);
                    Log("[Клавиша] " + key);
                }
            }
            catch (Exception ex)
            {
                Log("[Клавиша] Ошибка: " + ex.Message);
            }
        }

        private async void HandleSessionPrompt()
        {
            bool approved = true;
            if (_config.RequirePrompt)
            {
                DialogResult dr = MessageBox.Show(
                    "Запрос на подключение удаленной помощи MamaFix.\n\nРазрешить удаленный доступ?",
                    "MamaFix — Запрос доступа",
                    MessageBoxButtons.YesNo,
                    MessageBoxIcon.Question);
                approved = (dr == DialogResult.Yes);
            }

            var resp = new Dictionary<string, object>
            {
                { "type", "session_status" },
                { "approved", approved }
            };
            await SendJsonAsync(resp);
            Log(approved ? "✅ Сессия разрешена пользователем" : "❌ Сессия отклонена пользователем");
        }

        public async Task SendJsonAsync(object obj)
        {
            if (_ws == null || _ws.State != WebSocketState.Open) return;
            string json = _serializer.Serialize(obj);
            byte[] bytes = Encoding.UTF8.GetBytes(json);

            await _sendLock.WaitAsync();
            try
            {
                if (_ws != null && _ws.State == WebSocketState.Open)
                {
                    await _ws.SendAsync(new ArraySegment<byte>(bytes), WebSocketMessageType.Text, true, CancellationToken.None);
                }
            }
            finally
            {
                _sendLock.Release();
            }
        }

        private ImageCodecInfo GetEncoder(ImageFormat format)
        {
            ImageCodecInfo[] codecs = ImageCodecInfo.GetImageDecoders();
            foreach (ImageCodecInfo codec in codecs)
            {
                if (codec.FormatID == format.Guid)
                {
                    return codec;
                }
            }
            return null;
        }

        private void Log(string msg)
        {
            string line = string.Format("[{0}] {1}", DateTime.Now.ToString("HH:mm:ss"), msg);
            Trace.WriteLine(line);
            if (OnLog != null)
            {
                OnLog(line);
            }
        }

        private void SetStatus(string text, Color color)
        {
            if (OnStatusChanged != null)
            {
                OnStatusChanged(text, color);
            }
        }
    }

    public class MainForm : Form
    {
        private readonly Config _config;
        private readonly WsClient _client;
        private NotifyIcon _trayIcon;
        private ContextMenuStrip _trayMenu;
        private Label _lblStatus;
        private TextBox _txtName;
        private TextBox _txtCode;
        private readonly string _startCode;
        private TextBox _txtLogs;
        private CheckBox _chkAutoStart;
        private CheckBox _chkPrompt;
        private bool _isReallyClosing = false;

        private readonly bool _startMinimized;

        public MainForm(bool startMinimized = false, string startCode = null)
        {
            _startMinimized = startMinimized && string.IsNullOrEmpty(startCode);
            _startCode = startCode;
            _config = ConfigManager.Load();
            _client = new WsClient(_config);

            InitializeComponent();
            SetupTray();

            _client.OnLog += msg => AppendLog(msg);
            _client.OnStatusChanged += (txt, color) => UpdateStatus(txt, color);
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            _client.Start();
            if (!string.IsNullOrEmpty(_startCode))
            {
                _txtCode.Text = _startCode;
                EnrollFromForm();
            }
            if (_startMinimized)
            {
                this.WindowState = FormWindowState.Minimized;
                this.Hide();
            }
        }

        private async void EnrollFromForm()
        {
            string error = await _client.EnrollAsync(_txtCode.Text);
            if (error == null)
            {
                _txtCode.Text = "";
                AppendLog("Компьютер подключён.");
            }
            else
            {
                MessageBox.Show(this, error, "MamaFix", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        private void InitializeComponent()
        {
            this.Text = "MamaFix Desktop v2.0 — Удаленный помощник";
            this.Size = new Size(540, 735);
            this.StartPosition = FormStartPosition.CenterScreen;
            this.FormBorderStyle = FormBorderStyle.FixedSingle;
            this.MaximizeBox = false;
            this.BackColor = Color.FromArgb(13, 17, 23); // Dark theme #0d1117
            this.ForeColor = Color.FromArgb(240, 246, 252);
            this.Font = new Font("Segoe UI", 9.25f, FontStyle.Regular);

            // Icon for Form
            using (Bitmap iconBmp = CreateIconBitmap(Color.FromArgb(46, 160, 67)))
            {
                this.Icon = Icon.FromHandle(iconBmp.GetHicon());
            }

            // Top Header Panel
            Panel pnlHeader = new Panel
            {
                Dock = DockStyle.Top,
                Height = 68,
                BackColor = Color.FromArgb(22, 27, 34),
                Padding = new Padding(16, 12, 16, 12)
            };

            Label lblTitle = new Label
            {
                Text = "🛡️ MamaFix Desktop",
                Font = new Font("Segoe UI", 13f, FontStyle.Bold),
                ForeColor = Color.FromArgb(88, 166, 255),
                Location = new Point(16, 10),
                AutoSize = true
            };

            Label lblSubtitle = new Label
            {
                Text = "Удаленный терминал PowerShell & помощь для Windows",
                Font = new Font("Segoe UI", 8.5f),
                ForeColor = Color.FromArgb(139, 148, 158),
                Location = new Point(18, 38),
                AutoSize = true
            };

            pnlHeader.Controls.Add(lblTitle);
            pnlHeader.Controls.Add(lblSubtitle);
            this.Controls.Add(pnlHeader);

            // Main Content Panel
            Panel pnlBody = new Panel
            {
                Dock = DockStyle.Fill,
                Padding = new Padding(16),
                BackColor = Color.FromArgb(13, 17, 23)
            };
            this.Controls.Add(pnlBody);

            int y = 80;

            // Status Card Panel
            Panel pnlStatus = new Panel
            {
                Location = new Point(16, y),
                Size = new Size(492, 115),
                BackColor = Color.FromArgb(22, 27, 34),
                BorderStyle = BorderStyle.FixedSingle
            };

            Label lblStatusTitle = new Label
            {
                Text = "Статус подключения к серверу:",
                ForeColor = Color.FromArgb(139, 148, 158),
                Location = new Point(14, 10),
                AutoSize = true
            };
            pnlStatus.Controls.Add(lblStatusTitle);

            _lblStatus = new Label
            {
                Text = "🟡 Подключение...",
                Font = new Font("Segoe UI", 11.5f, FontStyle.Bold),
                ForeColor = Color.FromArgb(210, 153, 34),
                Location = new Point(14, 32),
                AutoSize = true
            };
            pnlStatus.Controls.Add(_lblStatus);

            Label lblServer = new Label
            {
                Text = "Сервер: " + _config.ServerUrl,
                ForeColor = Color.FromArgb(139, 148, 158),
                Font = new Font("Segoe UI", 8f),
                Location = new Point(14, 62),
                AutoSize = true
            };
            pnlStatus.Controls.Add(lblServer);

            Label lblDevId = new Label
            {
                Text = "ID устройства: " + _config.DeviceId,
                ForeColor = Color.FromArgb(88, 166, 255),
                Font = new Font("Segoe UI", 8.25f),
                Location = new Point(14, 84),
                AutoSize = true
            };
            pnlStatus.Controls.Add(lblDevId);

            pnlBody.Controls.Add(pnlStatus);
            y += 125;

            // Device Name Settings Card
            Panel pnlSettings = new Panel
            {
                Location = new Point(16, y),
                Size = new Size(492, 85),
                BackColor = Color.FromArgb(22, 27, 34),
                BorderStyle = BorderStyle.FixedSingle
            };

            Label lblNameTitle = new Label
            {
                Text = "Имя этого компьютера в сети:",
                ForeColor = Color.FromArgb(139, 148, 158),
                Location = new Point(14, 10),
                AutoSize = true
            };
            pnlSettings.Controls.Add(lblNameTitle);

            _txtName = new TextBox
            {
                Text = _config.DeviceName,
                Location = new Point(14, 36),
                Size = new Size(330, 26),
                BackColor = Color.FromArgb(13, 17, 23),
                ForeColor = Color.White,
                BorderStyle = BorderStyle.FixedSingle
            };
            pnlSettings.Controls.Add(_txtName);

            Button btnSaveName = new Button
            {
                Text = "Сохранить",
                Location = new Point(354, 35),
                Size = new Size(122, 28),
                BackColor = Color.FromArgb(35, 134, 54),
                ForeColor = Color.White,
                FlatStyle = FlatStyle.Flat
            };
            btnSaveName.FlatAppearance.BorderSize = 0;
            btnSaveName.Click += async (s, e) =>
            {
                string name = _txtName.Text.Trim();
                if (!string.IsNullOrEmpty(name))
                {
                    _config.DeviceName = name;
                    ConfigManager.Save(_config);
                    AppendLog("Имя устройства сохранено: " + name);
                    await _client.SendJsonAsync(new Dictionary<string, object>
                    {
                        { "action", "rename_device" },
                        { "name", name }
                    });
                    MessageBox.Show("Имя компьютера успешно обновлено!", "MamaFix", MessageBoxButtons.OK, MessageBoxIcon.Information);
                }
            };
            pnlSettings.Controls.Add(btnSaveName);

            pnlBody.Controls.Add(pnlSettings);
            y += 95;

            // Код подключения
            Panel pnlCode = new Panel
            {
                Location = new Point(16, y),
                Size = new Size(492, 85),
                BackColor = Color.FromArgb(22, 27, 34),
                BorderStyle = BorderStyle.FixedSingle
            };
            pnlCode.Controls.Add(new Label
            {
                Text = "Код подключения из ссылки-приглашения:",
                ForeColor = Color.FromArgb(139, 148, 158),
                Location = new Point(14, 10),
                AutoSize = true
            });
            _txtCode = new TextBox
            {
                Location = new Point(14, 36),
                Size = new Size(330, 26),
                MaxLength = 14,
                CharacterCasing = CharacterCasing.Upper,
                BackColor = Color.FromArgb(13, 17, 23),
                ForeColor = Color.White,
                BorderStyle = BorderStyle.FixedSingle
            };
            pnlCode.Controls.Add(_txtCode);
            Button btnEnroll = new Button
            {
                Text = "Подключить",
                Location = new Point(354, 35),
                Size = new Size(122, 28),
                BackColor = Color.FromArgb(31, 111, 235),
                ForeColor = Color.White,
                FlatStyle = FlatStyle.Flat
            };
            btnEnroll.FlatAppearance.BorderSize = 0;
            btnEnroll.Click += (s, e) => EnrollFromForm();
            pnlCode.Controls.Add(btnEnroll);
            pnlBody.Controls.Add(pnlCode);
            y += 95;

            // Options Checkboxes
            _chkAutoStart = new CheckBox
            {
                Text = "Автозапуск вместе со стартом Windows",
                Location = new Point(20, y),
                Size = new Size(320, 24),
                Checked = ConfigManager.IsAutoStartEnabled(),
                ForeColor = Color.FromArgb(201, 209, 217)
            };
            _chkAutoStart.CheckedChanged += (s, e) =>
            {
                ConfigManager.SetAutoStart(_chkAutoStart.Checked);
                _config.AutoStart = _chkAutoStart.Checked;
                ConfigManager.Save(_config);
                AppendLog("Автозапуск: " + (_chkAutoStart.Checked ? "Включен" : "Отключен"));
            };
            pnlBody.Controls.Add(_chkAutoStart);

            _chkPrompt = new CheckBox
            {
                Text = "Запрашивать подтверждение доступа у пользователя",
                Location = new Point(20, y + 26),
                Size = new Size(460, 24),
                Checked = _config.RequirePrompt,
                ForeColor = Color.FromArgb(201, 209, 217)
            };
            _chkPrompt.CheckedChanged += (s, e) =>
            {
                _config.RequirePrompt = _chkPrompt.Checked;
                ConfigManager.Save(_config);
                AppendLog("Подтверждение сессии: " + (_chkPrompt.Checked ? "Требуется" : "Без запроса (автономно)"));
            };
            pnlBody.Controls.Add(_chkPrompt);

            Button btnMinimizeTray = new Button
            {
                Text = "Свернуть в трей",
                Location = new Point(360, y),
                Size = new Size(148, 32),
                BackColor = Color.FromArgb(48, 54, 61),
                ForeColor = Color.White,
                FlatStyle = FlatStyle.Flat
            };
            btnMinimizeTray.FlatAppearance.BorderSize = 0;
            btnMinimizeTray.Click += (s, e) =>
            {
                this.Hide();
                _trayIcon.ShowBalloonTip(2000, "MamaFix Desktop", "Приложение свернуто в системный трей и активно в фоне.", ToolTipIcon.Info);
            };
            pnlBody.Controls.Add(btnMinimizeTray);

            y += 62;

            // Logs Card
            Label lblLogTitle = new Label
            {
                Text = "Журнал действий и команд:",
                ForeColor = Color.FromArgb(139, 148, 158),
                Location = new Point(16, y),
                AutoSize = true
            };
            pnlBody.Controls.Add(lblLogTitle);
            y += 22;

            _txtLogs = new TextBox
            {
                Location = new Point(16, y),
                Size = new Size(492, 140),
                Multiline = true,
                ReadOnly = true,
                ScrollBars = ScrollBars.Vertical,
                BackColor = Color.FromArgb(22, 27, 34),
                ForeColor = Color.FromArgb(139, 148, 158),
                Font = new Font("Consolas", 8.5f),
                BorderStyle = BorderStyle.FixedSingle
            };
            pnlBody.Controls.Add(_txtLogs);

            this.FormClosing += MainForm_FormClosing;
        }

        private void SetupTray()
        {
            _trayMenu = new ContextMenuStrip();
            _trayMenu.Items.Add("Открыть MamaFix", null, (s, e) => ShowAndRestore());
            _trayMenu.Items.Add("-");
            _trayMenu.Items.Add("Выход", null, (s, e) =>
            {
                _isReallyClosing = true;
                _client.Stop();
                Application.Exit();
            });

            _trayIcon = new NotifyIcon
            {
                Text = "MamaFix Desktop v2.0",
                ContextMenuStrip = _trayMenu,
                Visible = true
            };

            using (Bitmap bmp = CreateIconBitmap(Color.FromArgb(46, 160, 67)))
            {
                _trayIcon.Icon = Icon.FromHandle(bmp.GetHicon());
            }

            _trayIcon.DoubleClick += (s, e) => ShowAndRestore();
        }

        private void ShowAndRestore()
        {
            this.Show();
            this.WindowState = FormWindowState.Normal;
            this.BringToFront();
            this.Activate();
        }

        private void MainForm_FormClosing(object sender, FormClosingEventArgs e)
        {
            if (!_isReallyClosing && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                this.Hide();
                _trayIcon.ShowBalloonTip(2000, "MamaFix Desktop", "MamaFix работает в фоне возле часов. Кликните дважды для открытия.", ToolTipIcon.Info);
            }
        }

        private void AppendLog(string line)
        {
            if (!this.IsHandleCreated || this.IsDisposed || _txtLogs == null || _txtLogs.IsDisposed) return;
            if (this.InvokeRequired)
            {
                try { this.BeginInvoke(new Action(() => AppendLog(line))); } catch { }
                return;
            }
            _txtLogs.AppendText(line + Environment.NewLine);
        }

        private void UpdateStatus(string text, Color color)
        {
            if (!this.IsHandleCreated || this.IsDisposed || _lblStatus == null || _lblStatus.IsDisposed) return;
            if (this.InvokeRequired)
            {
                try { this.BeginInvoke(new Action(() => UpdateStatus(text, color))); } catch { }
                return;
            }
            _lblStatus.Text = text;
            _lblStatus.ForeColor = color;

            try
            {
                using (Bitmap bmp = CreateIconBitmap(color))
                {
                    _trayIcon.Icon = Icon.FromHandle(bmp.GetHicon());
                }
            }
            catch { }
        }

        private static Bitmap CreateIconBitmap(Color color)
        {
            Bitmap bmp = new Bitmap(32, 32);
            using (Graphics g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.Transparent);
                using (SolidBrush b = new SolidBrush(color))
                {
                    g.FillEllipse(b, 2, 2, 28, 28);
                }
                using (Pen p = new Pen(Color.White, 2f))
                {
                    g.DrawEllipse(p, 4, 4, 24, 24);
                }
            }
            return bmp;
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                if (_trayIcon != null)
                {
                    _trayIcon.Visible = false;
                    _trayIcon.Dispose();
                }
            }
            base.Dispose(disposing);
        }
    }

    static class Program
    {
        [STAThread]
        static void Main(string[] args)
        {
            AppDomain.CurrentDomain.UnhandledException += (s, e) =>
            {
                try
                {
                    string path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "MamaFix", "crash.log");
                    File.WriteAllText(path, e.ExceptionObject != null ? e.ExceptionObject.ToString() : "Unknown crash");
                }
                catch { }
            };
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
            Application.ThreadException += (s, e) =>
            {
                try
                {
                    string path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "MamaFix", "crash.log");
                    File.WriteAllText(path, e.Exception != null ? e.Exception.ToString() : "Unknown thread exception");
                }
                catch { }
            };

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);

            // Старые версии Windows по умолчанию не включают TLS 1.2
            ServicePointManager.SecurityProtocol |= (SecurityProtocolType)3072;

            bool startMinimized = false;
            string startCode = null;
            if (args != null)
            {
                for (int i = 0; i < args.Length; i++)
                {
                    string arg = args[i];
                    if (arg.Equals("--code", StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length)
                    {
                        startCode = args[++i];
                        continue;
                    }
                    if (arg.Equals("--tray", StringComparison.OrdinalIgnoreCase) ||
                        arg.Equals("--minimized", StringComparison.OrdinalIgnoreCase) ||
                        arg.Equals("/tray", StringComparison.OrdinalIgnoreCase))
                    {
                        startMinimized = true;
                    }
                }
            }

            Application.Run(new MainForm(startMinimized, startCode));
        }
    }
}
