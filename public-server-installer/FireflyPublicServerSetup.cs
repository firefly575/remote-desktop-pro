using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Windows.Forms;

namespace FireflyPublicServerSetup
{
    internal sealed class TimedWebClient : WebClient
    {
        private readonly int timeoutMs;
        public TimedWebClient() : this(120000) { }
        public TimedWebClient(int timeout) { timeoutMs = timeout > 0 ? timeout : 120000; }
        protected override WebRequest GetWebRequest(Uri address)
        {
            WebRequest req = base.GetWebRequest(address);
            req.Timeout = timeoutMs;
            HttpWebRequest h = req as HttpWebRequest;
            if (h != null)
            {
                h.ReadWriteTimeout = timeoutMs;
                h.UserAgent = "FireflyPublicServerInstaller/1.0";
            }
            return req;
        }
    }

    internal sealed class InstallerForm : Form
    {
        private TextBox logBox;
        private Label statusLabel;
        private Button openBtn;
        private Button closeBtn;
        private string installDir;
        private string localZip;
        private bool noShortcuts;
        private bool noStart;
        private bool noFirewall;
        private volatile bool busy;
        private bool installed;
        private string accessKey = "";
        private int apiPort = 19000;
        private int tunnelPort = 19001;

        private const string RepoZipMain = "https://github.com/firefly575/remote-desktop-pro/archive/refs/heads/main.zip";
        private const string RepoZipMainFallback = "https://codeload.github.com/firefly575/remote-desktop-pro/zip/refs/heads/main";
        private const string RepoZipMaster = "https://github.com/firefly575/remote-desktop-pro/archive/refs/heads/master.zip";
        private const string RepoZipMasterFallback = "https://codeload.github.com/firefly575/remote-desktop-pro/zip/refs/heads/master";
        private const string RepoRawMain = "https://raw.githubusercontent.com/firefly575/remote-desktop-pro/main/public-server/";
        private const string RepoRawMaster = "https://raw.githubusercontent.com/firefly575/remote-desktop-pro/master/public-server/";

        public InstallerForm(string[] args)
        {
            installDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "FireflyPublicServer");
            for (int i = 0; i < args.Length; i++)
            {
                string a = args[i] == null ? "" : args[i];
                if (a == "--install-dir" && i + 1 < args.Length) { installDir = Path.GetFullPath(args[++i]); }
                else if (a == "--local-zip" && i + 1 < args.Length) { localZip = Path.GetFullPath(args[++i]); }
                else if (a == "--no-shortcuts") { noShortcuts = true; }
                else if (a == "--no-start") { noStart = true; }
                else if (a == "--no-firewall") { noFirewall = true; }
            }
            BuildUi();
            Shown += delegate { StartInstall(); };
        }

        private void BuildUi()
        {
            Text = "FIREFLY 公网服务端安装程序";
            StartPosition = FormStartPosition.CenterScreen;
            Size = new Size(760, 520);
            MinimumSize = new Size(640, 420);
            Font = new Font("Microsoft YaHei UI", 9F);
            BackColor = Color.FromArgb(24, 28, 40);
            ForeColor = Color.FromArgb(235, 240, 250);

            statusLabel = new Label();
            statusLabel.Dock = DockStyle.Top;
            statusLabel.Height = 58;
            statusLabel.Padding = new Padding(16, 12, 16, 6);
            statusLabel.Font = new Font("Microsoft YaHei UI", 11F, FontStyle.Bold);
            statusLabel.Text = "准备安装 FIREFLY 公网服务端…";
            Controls.Add(statusLabel);

            Panel bottom = new Panel();
            bottom.Dock = DockStyle.Bottom;
            bottom.Height = 54;
            bottom.Padding = new Padding(12, 8, 12, 8);

            openBtn = new Button();
            openBtn.Text = "打开安装目录";
            openBtn.Width = 120;
            openBtn.Height = 34;
            openBtn.Dock = DockStyle.Right;
            openBtn.Enabled = false;
            openBtn.Click += delegate
            {
                try { Process.Start("explorer.exe", "\"" + installDir + "\""); } catch (Exception) { }
            };

            closeBtn = new Button();
            closeBtn.Text = "关闭";
            closeBtn.Width = 90;
            closeBtn.Height = 34;
            closeBtn.Dock = DockStyle.Right;
            closeBtn.Click += delegate { Close(); };

            bottom.Controls.Add(closeBtn);
            bottom.Controls.Add(openBtn);
            Controls.Add(bottom);

            logBox = new TextBox();
            logBox.Dock = DockStyle.Fill;
            logBox.Multiline = true;
            logBox.ReadOnly = true;
            logBox.ScrollBars = ScrollBars.Vertical;
            logBox.BackColor = Color.FromArgb(14, 18, 28);
            logBox.ForeColor = Color.FromArgb(200, 225, 245);
            logBox.Font = new Font("Consolas", 9.5F);
            logBox.BorderStyle = BorderStyle.FixedSingle;
            Panel logWrap = new Panel();
            logWrap.Dock = DockStyle.Fill;
            logWrap.Padding = new Padding(12, 0, 12, 4);
            logWrap.Controls.Add(logBox);
            Controls.Add(logWrap);
            logWrap.BringToFront();

            FormClosing += delegate(object sender, FormClosingEventArgs e)
            {
                if (busy) { e.Cancel = true; MessageBox.Show(this, "正在安装，请等待安装完成。", "FIREFLY 公网服务端", MessageBoxButtons.OK, MessageBoxIcon.Information); }
            };
        }

        private void Log(string msg)
        {
            if (InvokeRequired)
            {
                try { BeginInvoke(new Action<string>(Log), msg); } catch (Exception) { }
                return;
            }
            logBox.AppendText("[" + DateTime.Now.ToString("HH:mm:ss") + "] " + msg + "\r\n");
        }

        private void SetStatus(string msg)
        {
            if (InvokeRequired)
            {
                try { BeginInvoke(new Action<string>(SetStatus), msg); } catch (Exception) { }
                return;
            }
            statusLabel.Text = msg;
        }

        private void StartInstall()
        {
            busy = true;
            SetStatus("正在安装 FIREFLY 公网服务端…");
            Thread t = new Thread(RunInstall);
            t.IsBackground = true;
            t.Start();
        }

        private void RunInstall()
        {
            try
            {
                Directory.CreateDirectory(installDir);
                Log("安装目录：" + installDir);

                StopOldServer();
                PrepareServerFiles();
                string nodeExe = EnsureNode();
                WriteConfig();
                string startBat = WriteStartBat(nodeExe);
                if (!noShortcuts)
                {
                    WriteDesktopBat();
                    WriteStartupBat();
                }
                if (!noFirewall) ConfigureFirewall();
                WriteInstallInfo(nodeExe, startBat);
                if (!noStart) StartServer(startBat);
                installed = true;
                SetStatus("安装完成");
                Log("安装完成。");
                if (InvokeRequired)
                {
                    BeginInvoke(new Action(delegate
                    {
                        busy = false;
                        openBtn.Enabled = true;
                        closeBtn.Text = "完成";
                        string tip = "FIREFLY 公网服务端安装完成！\n\n";
                        tip += "安装目录：" + installDir + "\n";
                        tip += "访问密钥：" + accessKey + "\n";
                        tip += "客户端填写地址示例：\nhttp://<服务器公网IP>:" + apiPort + "?key=" + accessKey + "\n\n";
                        tip += "已创建桌面「启动FIREFLY公网服务端.bat」并注册开机自启（当前用户）。\n";
                        tip += "请确认云服务器安全组 / 路由器防火墙放行 TCP " + apiPort + "-19999 端口。";
                        MessageBox.Show(this, tip, "FIREFLY 公网服务端", MessageBoxButtons.OK, MessageBoxIcon.Information);
                    }));
                }
            }
            catch (Exception ex)
            {
                Log("安装失败：" + ex.Message);
                SetStatus("安装失败");
                if (InvokeRequired)
                {
                    try
                    {
                        BeginInvoke(new Action(delegate
                        {
                            busy = false;
                            closeBtn.Text = "关闭";
                            MessageBox.Show(this, "安装失败：" + ex.Message + "\r\n\r\n请查看日志后重试。", "FIREFLY 公网服务端", MessageBoxButtons.OK, MessageBoxIcon.Error);
                        }));
                    }
                    catch (Exception) { }
                }
            }
        }

        private void StopOldServer()
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo("powershell.exe",
                    "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -Command \"Get-CimInstance Win32_Process | Where-Object { $_.Name -eq 'node.exe' -and $_.CommandLine -like '*FireflyPublicServer*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }\"");
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                Process p = Process.Start(psi);
                if (p != null) { p.WaitForExit(5000); }
            }
            catch (Exception) { }
        }

        private void PrepareServerFiles()
        {
            string tmpDir = Path.Combine(Path.GetTempPath(), "firefly-public-server-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(tmpDir);
            try
            {
                if (!String.IsNullOrEmpty(localZip))
                {
                    if (Directory.Exists(localZip))
                    {
                        string src = Path.Combine(localZip, "public-server");
                        if (!Directory.Exists(src)) src = localZip;
                        if (!File.Exists(Path.Combine(src, "server.js"))) throw new Exception("本地目录中未找到 public-server\\server.js：" + src);
                        Log("使用本地目录：" + src);
                        CopyDirectory(src, installDir);
                        return;
                    }
                    if (File.Exists(localZip))
                    {
                        Log("使用本地压缩包：" + localZip);
                        ExtractServerFromZip(localZip, installDir);
                        return;
                    }
                    throw new Exception("指定的 --local-zip 路径不存在：" + localZip);
                }

                string zipPath = Path.Combine(tmpDir, "remote-desktop-pro.zip");
                string[] urls = new string[]
                {
                    "https://gh-proxy.com/" + RepoZipMain,
                    "https://ghproxy.net/" + RepoZipMain,
                    RepoZipMain,
                    RepoZipMainFallback,
                    "https://ghfast.top/" + RepoZipMain,
                    "https://github.moeyy.xyz/" + RepoZipMain,
                    RepoZipMaster,
                    RepoZipMasterFallback,
                    "https://gh-proxy.com/" + RepoZipMaster
                };
                Exception lastErr = null;
                bool extracted = false;
                for (int i = 0; i < urls.Length && !extracted; i++)
                {
                    try
                    {
                        if (File.Exists(zipPath)) File.Delete(zipPath);
                        Log("正在获取服务端源码（GitHub / 镜像）：" + urls[i]);
                        SetStatus("正在下载 FIREFLY 公网服务端（GitHub / 镜像）…");
                        TimedWebClient wc = new TimedWebClient(15000);
                        wc.DownloadFile(urls[i], zipPath);
                        if (!File.Exists(zipPath) || new FileInfo(zipPath).Length < 1000) throw new Exception("下载内容为空");
                        ExtractServerFromZip(zipPath, installDir);
                        extracted = true;
                        Log("源码下载并解压完成：" + new FileInfo(zipPath).Length + " 字节");
                    }
                    catch (Exception ex)
                    {
                        lastErr = ex;
                        Log("该地址获取失败，自动切换下一个镜像：" + ex.Message);
                    }
                }
                if (!extracted)
                {
                    Log("GitHub 压缩包与代理镜像不可用，改用 CDN / 镜像逐文件下载服务端…");
                    SetStatus("GitHub 访问失败，正在从镜像（jsDelivr / gh-proxy）下载…");
                    if (TryDownloadServerFilesByMirror())
                    {
                        extracted = true;
                        Log("已从镜像下载 public-server 源码到安装目录");
                    }
                }
                if (!extracted)
                {
                    Log("所有在线镜像均不可用，改用安装程序内置的离线服务端源码…");
                    if (ExtractEmbeddedServer())
                    {
                        extracted = true;
                        Log("已使用安装程序内置的离线 public-server 源码");
                    }
                }
                if (!extracted) throw new Exception("无法获取公网服务端源码：" + (lastErr != null ? lastErr.Message : "网络错误"));
            }
            finally
            {
                try { if (Directory.Exists(tmpDir)) Directory.Delete(tmpDir, true); } catch (Exception) { }
            }
        }

        private void ExtractServerFromZip(string zipPath, string destDir)
        {
            bool found = false;
            using (ZipArchive zip = ZipFile.OpenRead(zipPath))
            {
                foreach (ZipArchiveEntry e in zip.Entries)
                {
                    string full = e.FullName.Replace('\\', '/');
                    string rel = null;
                    int idx = full.IndexOf("/public-server/", StringComparison.OrdinalIgnoreCase);
                    if (idx >= 0) rel = full.Substring(idx + "/public-server/".Length);
                    else if (full.StartsWith("public-server/", StringComparison.OrdinalIgnoreCase)) rel = full.Substring("public-server/".Length);
                    if (String.IsNullOrEmpty(rel) || rel.EndsWith("/")) continue;
                    rel = rel.Replace('\\', '/');
                    if (rel.StartsWith("/") || rel.IndexOf("..") >= 0) continue;
                    string dest = Path.Combine(destDir, rel.Replace('/', Path.DirectorySeparatorChar));
                    string parent = Path.GetDirectoryName(dest);
                    if (!String.IsNullOrEmpty(parent)) Directory.CreateDirectory(parent);
                    e.ExtractToFile(dest, true);
                    found = true;
                }
            }
            if (!found) throw new Exception("下载的仓库中未找到 public-server 目录（请确认仓库 remote-desktop-pro 已包含 public-server 源码）");
            Log("已解压 public-server 源码到安装目录");
        }

        // GitHub 压缩包 / 代理镜像全部失败时：从 jsDelivr CDN、gh-proxy 等逐文件下载 public-server 源码
        private bool TryDownloadServerFilesByMirror()
        {
            string[] prefixes = new string[]
            {
                "https://cdn.jsdelivr.net/gh/firefly575/remote-desktop-pro@main/public-server/",
                "https://fastly.jsdelivr.net/gh/firefly575/remote-desktop-pro@main/public-server/",
                "https://gcore.jsdelivr.net/gh/firefly575/remote-desktop-pro@main/public-server/",
                "https://testingcf.jsdelivr.net/gh/firefly575/remote-desktop-pro@main/public-server/",
                "https://gh-proxy.com/" + RepoRawMain,
                "https://ghproxy.net/" + RepoRawMain,
                RepoRawMain,
                RepoRawMaster
            };
            string[] files = new string[] { "server.js", "config.example.json", "README.md" };
            bool gotServer = false;
            for (int fi = 0; fi < files.Length; fi++)
            {
                string file = files[fi];
                string body = null;
                for (int i = 0; i < prefixes.Length && body == null; i++)
                {
                    try
                    {
                        string url = prefixes[i] + file;
                        Log("尝试镜像文件：" + url);
                        TimedWebClient wc = new TimedWebClient(file == "server.js" ? 15000 : 8000);
                        byte[] data = wc.DownloadData(url);
                        if (data == null || data.Length < (file == "server.js" ? 5000 : 10)) throw new Exception("下载内容为空或过小");
                        string text = Encoding.UTF8.GetString(data);
                        if (file == "server.js" && text.IndexOf("/api/register", StringComparison.Ordinal) < 0) throw new Exception("返回内容不是公网服务端源码");
                        body = text;
                    }
                    catch (Exception ex)
                    {
                        Log("镜像下载失败：" + ex.Message);
                    }
                }
                if (body == null)
                {
                    if (file == "server.js") return false;
                    continue;
                }
                try { File.WriteAllText(Path.Combine(installDir, file), body, new UTF8Encoding(false)); }
                catch (Exception ex) { Log("写入 " + file + " 失败：" + ex.Message); }
                if (file == "server.js") gotServer = true;
            }
            return gotServer && File.Exists(Path.Combine(installDir, "server.js"));
        }

        // 最后兜底：安装程序内嵌的 public-server 源码（彻底不依赖 GitHub / 镜像网络）
        private bool ExtractEmbeddedServer()
        {
            try
            {
                Assembly asm = Assembly.GetExecutingAssembly();
                string[] res = new string[] { "embedded-server.js", "embedded-config.example.json", "embedded-README.md" };
                string[] files = new string[] { "server.js", "config.example.json", "README.md" };
                bool got = false;
                for (int i = 0; i < res.Length; i++)
                {
                    using (Stream s = asm.GetManifestResourceStream(res[i]))
                    {
                        if (s == null) continue;
                        using (FileStream fs = new FileStream(Path.Combine(installDir, files[i]), FileMode.Create, FileAccess.Write))
                        {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = s.Read(buf, 0, buf.Length)) > 0) fs.Write(buf, 0, n);
                        }
                        if (i == 0) got = true;
                    }
                }
                return got;
            }
            catch (Exception ex)
            {
                Log("读取内置源码失败：" + ex.Message);
                return false;
            }
        }

        private static void CopyDirectory(string srcDir, string destDir)
        {
            Directory.CreateDirectory(destDir);
            foreach (string f in Directory.GetFiles(srcDir))
            {
                string name = Path.GetFileName(f);
                if (name.Equals("config.json", StringComparison.OrdinalIgnoreCase)) continue;
                File.Copy(f, Path.Combine(destDir, name), true);
            }
            foreach (string d in Directory.GetDirectories(srcDir))
            {
                string name = Path.GetFileName(d);
                CopyDirectory(d, Path.Combine(destDir, name));
            }
        }

        private string EnsureNode()
        {
            string bundled = Path.Combine(installDir, "runtime", "node.exe");
            if (File.Exists(bundled))
            {
                Log("使用已安装的便携 Node：" + bundled);
                return bundled;
            }
            string onPath = FindOnPath("node.exe");
            if (!String.IsNullOrEmpty(onPath))
            {
                Log("检测到系统 Node：" + onPath);
                return onPath;
            }
            string[] common = new string[]
            {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "nodejs", "node.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), "nodejs", "node.exe")
            };
            for (int i = 0; i < common.Length; i++)
            {
                if (File.Exists(common[i])) { Log("检测到系统 Node：" + common[i]); return common[i]; }
            }

            string nodeVersion = "v22.11.0";
            string folder = "node-" + nodeVersion + "-win-x64";
            string[] urls = new string[]
            {
                "https://npmmirror.com/mirrors/node/" + nodeVersion + "/" + folder + ".zip",
                "https://nodejs.org/dist/" + nodeVersion + "/" + folder + ".zip"
            };
            string tmpDir = Path.Combine(Path.GetTempPath(), "firefly-node-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(tmpDir);
            try
            {
                string zipPath = Path.Combine(tmpDir, "node.zip");
                Exception lastErr = null;
                bool ok = false;
                for (int i = 0; i < urls.Length && !ok; i++)
                {
                    try
                    {
                        Log("未检测到系统 Node，正在下载便携 Node.js：" + urls[i]);
                        SetStatus("正在下载便携 Node.js 运行环境…");
                        TimedWebClient wc = new TimedWebClient();
                        wc.DownloadFile(urls[i], zipPath);
                        if (File.Exists(zipPath) && new FileInfo(zipPath).Length > 1000000) ok = true;
                    }
                    catch (Exception ex) { lastErr = ex; Log("便携 Node 下载失败：" + ex.Message); }
                }
                if (!ok) throw new Exception("未能下载便携 Node.js：" + (lastErr != null ? lastErr.Message : "网络错误"));
                string runtimeDir = Path.Combine(installDir, "runtime");
                Directory.CreateDirectory(runtimeDir);
                bool extracted = false;
                using (ZipArchive zip = ZipFile.OpenRead(zipPath))
                {
                    foreach (ZipArchiveEntry e in zip.Entries)
                    {
                        string full = e.FullName.Replace('\\', '/');
                        if (full.EndsWith("/node.exe", StringComparison.OrdinalIgnoreCase))
                        {
                            e.ExtractToFile(Path.Combine(runtimeDir, "node.exe"), true);
                            extracted = true;
                            break;
                        }
                    }
                }
                if (!extracted) throw new Exception("便携 Node 压缩包中未找到 node.exe");
                Log("便携 Node.js 已安装到：" + Path.Combine(runtimeDir, "node.exe"));
                return Path.Combine(runtimeDir, "node.exe");
            }
            finally
            {
                try { if (Directory.Exists(tmpDir)) Directory.Delete(tmpDir, true); } catch (Exception) { }
            }
        }

        private static string FindOnPath(string exeName)
        {
            try
            {
                string path = Environment.GetEnvironmentVariable("PATH") ?? "";
                foreach (string part in path.Split(';'))
                {
                    string p = part.Trim().Trim('"');
                    if (p.Length == 0) continue;
                    try
                    {
                        string f = Path.Combine(p, exeName);
                        if (File.Exists(f)) return f;
                    }
                    catch (Exception) { }
                }
            }
            catch (Exception) { }
            return "";
        }

        private static string RandomKey(int len)
        {
            const string chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
            byte[] data = new byte[len];
            using (RNGCryptoServiceProvider rng = new RNGCryptoServiceProvider())
            {
                rng.GetBytes(data);
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < len; i++) sb.Append(chars[data[i] % chars.Length]);
            return sb.ToString();
        }

        private void WriteConfig()
        {
            string cfgPath = Path.Combine(installDir, "config.json");
            if (File.Exists(cfgPath))
            {
                try
                {
                    string raw = File.ReadAllText(cfgPath, Encoding.UTF8);
                    Match mk = Regex.Match(raw, "\"accessKey\"\\s*:\\s*\"([^\"]*)\"");
                    if (mk.Success) accessKey = mk.Groups[1].Value;
                    Match mp = Regex.Match(raw, "\"apiPort\"\\s*:\\s*(\\d+)");
                    if (mp.Success) apiPort = Int32.Parse(mp.Groups[1].Value);
                    Match mt = Regex.Match(raw, "\"tunnelPort\"\\s*:\\s*(\\d+)");
                    if (mt.Success) tunnelPort = Int32.Parse(mt.Groups[1].Value);
                    Log("检测到已有配置，保留原配置文件（访问密钥：" + accessKey + "）");
                    return;
                }
                catch (Exception) { }
            }
            accessKey = RandomKey(8);
            apiPort = 19000;
            tunnelPort = 19001;
            string json = "{\r\n" +
                "  \"name\": \"FIREFLY 公网服务端\",\r\n" +
                "  \"apiPort\": 19000,\r\n" +
                "  \"tunnelPort\": 19001,\r\n" +
                "  \"relayPortStart\": 19100,\r\n" +
                "  \"relayPortEnd\": 19999,\r\n" +
                "  \"accessKey\": \"" + accessKey + "\",\r\n" +
                "  \"deviceTtlMs\": 15000\r\n" +
                "}\r\n";
            File.WriteAllText(cfgPath, json, new UTF8Encoding(false));
            Log("已生成配置文件 config.json（访问密钥：" + accessKey + "）");
        }

        private string WriteStartBat(string nodeExe)
        {
            string startBat = Path.Combine(installDir, "start-server.bat");
            string nodeForBat = String.IsNullOrEmpty(nodeExe) ? "node" : nodeExe;
            StringBuilder sb = new StringBuilder();
            sb.Append("@echo off\r\n");
            sb.Append("chcp 936 >nul\r\n");
            sb.Append("cd /d \"%~dp0\"\r\n");
            sb.Append("set \"NODE_EXE=" + nodeForBat + "\"\r\n");
            sb.Append("if not exist \"%NODE_EXE%\" set \"NODE_EXE=node\"\r\n");
            sb.Append("title FIREFLY Public Server\r\n");
            sb.Append("\"%NODE_EXE%\" \"%~dp0server.js\"\r\n");
            sb.Append("if errorlevel 1 pause\r\n");
            File.WriteAllText(startBat, sb.ToString(), Encoding.Default);
            Log("已生成启动脚本：" + startBat);
            return startBat;
        }

        private void WriteDesktopBat()
        {
            try
            {
                string desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
                if (String.IsNullOrEmpty(desktop) || !Directory.Exists(desktop))
                {
                    Log("未找到桌面目录，跳过创建桌面启动脚本");
                    return;
                }
                string deskBat = Path.Combine(desktop, "启动FIREFLY公网服务端.bat");
                string content = "@echo off\r\nchcp 936 >nul\r\ncd /d \"" + installDir + "\"\r\ncall \"" + Path.Combine(installDir, "start-server.bat") + "\"\r\n";
                File.WriteAllText(deskBat, content, Encoding.Default);
                Log("已创建桌面启动脚本：" + deskBat);
            }
            catch (Exception ex) { Log("创建桌面启动脚本失败：" + ex.Message); }
        }

        private void WriteStartupBat()
        {
            try
            {
                string startup = Environment.GetFolderPath(Environment.SpecialFolder.Startup);
                if (String.IsNullOrEmpty(startup)) { Log("未找到开机启动目录，跳过开机自启"); return; }
                Directory.CreateDirectory(startup);
                string upBat = Path.Combine(startup, "FIREFLY公网服务端.bat");
                string content = "@echo off\r\nchcp 936 >nul\r\ncd /d \"" + installDir + "\"\r\nstart \"FIREFLY Public Server\" /min \"" + Path.Combine(installDir, "start-server.bat") + "\"\r\n";
                File.WriteAllText(upBat, content, Encoding.Default);
                Log("已注册开机自启：" + upBat);
            }
            catch (Exception ex) { Log("注册开机自启失败：" + ex.Message); }
        }

        private void ConfigureFirewall()
        {
            try
            {
                RunHidden("netsh.exe", "advfirewall firewall delete rule name=\"FIREFLY Public Server TCP\"");
                int code = RunHidden("netsh.exe", "advfirewall firewall add rule name=\"FIREFLY Public Server TCP\" dir=in action=allow protocol=TCP localport=19000-19999");
                if (code == 0) Log("已添加 Windows 防火墙入站规则：TCP 19000-19999");
                else Log("添加防火墙规则失败（可能需要在管理员权限下手动放行 TCP 19000-19999）");
            }
            catch (Exception ex) { Log("配置防火墙失败：" + ex.Message); }
        }

        private static int RunHidden(string file, string args)
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo(file, args);
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                Process p = Process.Start(psi);
                if (p == null) return -1;
                p.WaitForExit(15000);
                return p.HasExited ? p.ExitCode : -1;
            }
            catch (Exception) { return -1; }
        }

        private void WriteInstallInfo(string nodeExe, string startBat)
        {
            try
            {
                string[] lines = new string[]
                {
                    "FIREFLY 公网服务端安装信息",
                    "安装时间：" + DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"),
                    "安装目录：" + installDir,
                    "Node 程序：" + nodeExe,
                    "启动脚本（安装目录）：" + startBat,
                    "桌面启动脚本：" + Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "启动FIREFLY公网服务端.bat"),
                    "开机自启脚本：" + Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Startup), "FIREFLY公网服务端.bat"),
                    "",
                    "服务端口：",
                    "  HTTP API / 设备注册：" + apiPort,
                    "  设备反向隧道：" + tunnelPort,
                    "  设备公网转发端口范围：19100-19999",
                    "",
                    "访问密钥：" + accessKey,
                    "",
                    "客户端（电脑 / 手机）设置里填写同一个公网服务地址：",
                    "  http://<服务器公网IP>:" + apiPort + "?key=" + accessKey,
                    "",
                    "请确保云服务器安全组 / 路由器防火墙已放行 TCP " + apiPort + "-19999。"
                };
                File.WriteAllLines(Path.Combine(installDir, "安装信息.txt"), lines, new UTF8Encoding(true));
            }
            catch (Exception) { }
        }

        private void StartServer(string startBat)
        {
            Log("正在启动公网服务端…");
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo(startBat);
                psi.UseShellExecute = true;
                psi.WindowStyle = ProcessWindowStyle.Minimized;
                psi.WorkingDirectory = installDir;
                Process.Start(psi);
                Thread.Sleep(2500);
                bool ok = CheckHealth();
                if (ok) Log("公网服务端已启动，HTTP API 端口 " + apiPort + " 正常响应");
                else Log("已尝试启动服务端，但 " + apiPort + " 端口暂未响应；可双击桌面「启动FIREFLY公网服务端.bat」查看错误信息。");
            }
            catch (Exception ex)
            {
                Log("启动服务端失败：" + ex.Message);
            }
        }

        private bool CheckHealth()
        {
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create("http://127.0.0.1:" + apiPort + "/health");
                req.Timeout = 2500;
                req.ReadWriteTimeout = 2500;
                using (WebResponse resp = req.GetResponse())
                {
                    return resp != null;
                }
            }
            catch (Exception) { return false; }
        }
    }

    internal static class Program
    {
        [STAThread]
        private static void Main(string[] args)
        {
            try { ServicePointManager.SecurityProtocol = (SecurityProtocolType)3072; } catch (Exception) { }
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new InstallerForm(args));
        }
    }
}
