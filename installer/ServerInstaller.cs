// 远程控制 · 服务端安装程序（Windows 原生 WinForms 安装器）
// 功能：从 GitHub (firefly575/remote-desktop-pro) 获取服务端文件 → 解压依赖 → 准备 Node.js / FFmpeg 运行时 →
//       写入服务端配置（含公网地址）→ 设置开机自启 → 把「服务端控制台.exe」放到桌面 → 启动服务并验证。
// 编译：csc /target:winexe /codepage:65001 /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll
//           /r:System.IO.Compression.dll /r:System.IO.Compression.FileSystem.dll
//           /resource:ServiceConsole.exe,ServiceConsole.exe /resource:server-deps.zip,server-deps.zip ServerInstaller.cs
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

namespace Firefly.ServerInstaller
{
    static class Program
    {
        [STAThread]
        static void Main(string[] args)
        {
            ServicePointManager.SecurityProtocol = (SecurityProtocolType)3072; // TLS 1.2
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            InstallerForm form = new InstallerForm();
            bool auto = false;
            for (int i = 0; args != null && i < args.Length; i++)
            {
                string a = args[i];
                if (a == "--install" || a == "/install") auto = true;
                else if (a.StartsWith("--dir=")) form.SetDir(a.Substring(6));
                else if (a.StartsWith("--public-url=")) form.SetPublicUrl(a.Substring(13));
                else if (a == "--no-autostart") form.SetAutostart(false);
                else if (a == "--no-start") form.SetStartNow(false);
                else if (a == "--no-ffmpeg") form.SetFfmpeg(false);
            }
            if (auto) form.SetAutoInstall();
            Application.Run(form);
        }
    }

    class InstallerForm : Form
    {
        const string RepoZipUrl = "https://github.com/firefly575/remote-desktop-pro/archive/refs/heads/main.zip";
        const string ServerPort = "18768";
        const string NodeVersion = "v22.11.0";

        TextBox txtDir = new TextBox();
        Button btnBrowse = new Button();
        TextBox txtPublicUrl = new TextBox();
        CheckBox chkAutostart = new CheckBox();
        CheckBox chkStartNow = new CheckBox();
        CheckBox chkFfmpeg = new CheckBox();
        Button btnInstall = new Button();
        Label lblStatus = new Label();
        TextBox txtLog = new TextBox();
        ProgressBar bar = new ProgressBar();
        bool running = false;

        public InstallerForm()
        {
            Text = "远程控制 · 服务端安装程序";
            Font = new Font("Microsoft YaHei UI", 9F);
            StartPosition = FormStartPosition.CenterScreen;
            Size = new Size(760, 620);
            MinimumSize = new Size(700, 560);

            Label title = new Label();
            title.Text = "远程控制 · 服务端安装程序";
            title.Font = new Font("Microsoft YaHei UI", 14F, FontStyle.Bold);
            title.AutoSize = true;
            title.Location = new Point(22, 16);
            Controls.Add(title);

            Label sub = new Label();
            sub.Text = "从 GitHub（firefly575/remote-desktop-pro）自动获取服务端文件并完成配置，安装完成后在桌面生成「服务端控制台」。";
            sub.ForeColor = Color.FromArgb(95, 105, 130);
            sub.AutoSize = true;
            sub.Location = new Point(24, 52);
            Controls.Add(sub);

            Label l1 = new Label();
            l1.Text = "安装目录";
            l1.AutoSize = true;
            l1.Location = new Point(24, 90);
            Controls.Add(l1);

            string defaultDir = Directory.Exists("D:\\") ? "D:\\FireflyCloudPlayServer" : "C:\\FireflyCloudPlayServer";
            txtDir.Text = defaultDir;
            txtDir.Location = new Point(24, 114);
            txtDir.Size = new Size(590, 28);
            Controls.Add(txtDir);

            btnBrowse.Text = "浏览…";
            btnBrowse.Location = new Point(622, 113);
            btnBrowse.Size = new Size(100, 30);
            btnBrowse.Click += delegate
            {
                FolderBrowserDialog dlg = new FolderBrowserDialog();
                dlg.Description = "选择服务端安装目录（将在该目录下新建 FireflyCloudPlayServer 或直接使用所选目录）";
                dlg.SelectedPath = Directory.Exists(txtDir.Text.Trim()) ? txtDir.Text.Trim() : "D:\\";
                if (dlg.ShowDialog() == DialogResult.OK) txtDir.Text = dlg.SelectedPath;
            };
            Controls.Add(btnBrowse);

            Label l2 = new Label();
            l2.Text = "服务端公网地址（可选，安装后可在「服务端控制台」里修改；留空 = 暂不启用公网连接）";
            l2.AutoSize = true;
            l2.Location = new Point(24, 156);
            Controls.Add(l2);

            txtPublicUrl.Location = new Point(24, 180);
            txtPublicUrl.Size = new Size(590, 28);
            txtPublicUrl.Font = new Font("Consolas", 10F);
            txtPublicUrl.Text = "";
            Controls.Add(txtPublicUrl);

            Label l2tip = new Label();
            l2tip.Text = "例如 http://1.2.3.4:18768（需在路由器 / 防火墙把 18768 端口映射到本机）或 https://your.domain.com";
            l2tip.ForeColor = Color.FromArgb(120, 130, 150);
            l2tip.AutoSize = true;
            l2tip.Location = new Point(24, 212);
            Controls.Add(l2tip);

            chkAutostart.Text = "开机自动启动服务端（当前用户登录后后台隐藏运行）";
            chkAutostart.Checked = true;
            chkAutostart.AutoSize = true;
            chkAutostart.Location = new Point(26, 244);
            Controls.Add(chkAutostart);

            chkStartNow.Text = "安装完成后立即启动服务端";
            chkStartNow.Checked = true;
            chkStartNow.AutoSize = true;
            chkStartNow.Location = new Point(26, 272);
            Controls.Add(chkStartNow);

            chkFfmpeg.Text = "本机没有 FFmpeg 时自动从网络下载（约 90MB，画面串流需要；已有可取消）";
            chkFfmpeg.Checked = true;
            chkFfmpeg.AutoSize = true;
            chkFfmpeg.Location = new Point(26, 300);
            Controls.Add(chkFfmpeg);

            btnInstall.Text = "开始安装";
            btnInstall.Location = new Point(24, 338);
            btnInstall.Size = new Size(170, 42);
            btnInstall.BackColor = Color.FromArgb(91, 140, 255);
            btnInstall.ForeColor = Color.White;
            btnInstall.FlatStyle = FlatStyle.Flat;
            btnInstall.Font = new Font("Microsoft YaHei UI", 10.5F, FontStyle.Bold);
            btnInstall.Click += delegate { StartInstall(); };
            Controls.Add(btnInstall);

            lblStatus.Text = "等待安装…";
            lblStatus.AutoSize = false;
            lblStatus.Size = new Size(510, 42);
            lblStatus.Location = new Point(210, 344);
            lblStatus.ForeColor = Color.FromArgb(50, 60, 80);
            Controls.Add(lblStatus);

            bar.Location = new Point(24, 392);
            bar.Size = new Size(700, 16);
            bar.Style = ProgressBarStyle.Marquee;
            bar.Visible = false;
            Controls.Add(bar);

            txtLog.Multiline = true;
            txtLog.ReadOnly = true;
            txtLog.ScrollBars = ScrollBars.Vertical;
            txtLog.Location = new Point(24, 420);
            txtLog.Size = new Size(700, 148);
            txtLog.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom;
            txtLog.Font = new Font("Consolas", 9F);
            txtLog.BackColor = Color.FromArgb(248, 249, 252);
            Controls.Add(txtLog);

            Shown += delegate
            {
                if (pendingAuto) StartInstall();
            };
        }

        bool pendingAuto = false;
        public void SetAutoInstall() { pendingAuto = true; }
        public void SetDir(string dir) { if (!string.IsNullOrEmpty(dir)) txtDir.Text = dir; }
        public void SetPublicUrl(string u) { if (u != null) txtPublicUrl.Text = u; }
        public void SetAutostart(bool on) { chkAutostart.Checked = on; }
        public void SetStartNow(bool on) { chkStartNow.Checked = on; }
        public void SetFfmpeg(bool on) { chkFfmpeg.Checked = on; }

        // ------------------------------------------------------------ 日志 / UI 线程安全
        void Log(string msg)
        {
            string line = "[" + DateTime.Now.ToString("HH:mm:ss") + "] " + msg;
            try
            {
                BeginInvoke((MethodInvoker)delegate
                {
                    txtLog.AppendText(line + "\r\n");
                });
            }
            catch { }
        }

        void SetStatus(string msg)
        {
            try { BeginInvoke((MethodInvoker)delegate { lblStatus.Text = msg; }); } catch { }
        }

        void SetDone(bool ok, string msg)
        {
            try
            {
                BeginInvoke((MethodInvoker)delegate
                {
                    running = false;
                    btnInstall.Enabled = true;
                    btnBrowse.Enabled = true;
                    bar.Visible = false;
                    lblStatus.Text = msg;
                    lblStatus.ForeColor = ok ? Color.FromArgb(30, 140, 90) : Color.FromArgb(200, 60, 60);
                });
            }
            catch { }
        }

        void StartInstall()
        {
            if (running) return;
            string dir = txtDir.Text.Trim();
            if (dir.Length == 0) { MessageBox.Show("请填写安装目录", "服务端安装程序", MessageBoxButtons.OK, MessageBoxIcon.Warning); return; }
            if (dir.Length <= 3) { MessageBox.Show("请不要直接安装到磁盘根目录，请新建一个文件夹（例如 D:\\FireflyCloudPlayServer）", "服务端安装程序", MessageBoxButtons.OK, MessageBoxIcon.Warning); return; }
            string pubRaw = txtPublicUrl.Text.Trim();
            if (pubRaw.Length > 0 && NormalizePublicUrl(pubRaw).Length == 0)
            {
                MessageBox.Show("公网地址格式不正确，请填写例如 http://1.2.3.4:18768 或 https://你的域名（也可以留空稍后在控制台里填写）", "服务端安装程序", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            running = true;
            btnInstall.Enabled = false;
            btnBrowse.Enabled = false;
            bar.Visible = true;
            txtLog.Clear();
            bool autostart = chkAutostart.Checked;
            bool startNow = chkStartNow.Checked;
            bool allowFf = chkFfmpeg.Checked;
            Thread t = new Thread(delegate () { InstallProc(dir, pubRaw, autostart, startNow, allowFf); });
            t.IsBackground = true;
            t.Start();
        }

        // ------------------------------------------------------------ 安装主流程
        void InstallProc(string dir, string pubRaw, bool autostart, bool startNow, bool allowFfmpeg)
        {
            string work = Path.Combine(Path.GetTempPath(), "firefly_server_install_" + Process.GetCurrentProcess().Id);
            try
            {
                SetStatus("准备安装目录…");
                StopPortOwner();
                Directory.CreateDirectory(dir);
                Directory.CreateDirectory(work);
                Directory.CreateDirectory(Path.Combine(dir, "data"));
                Directory.CreateDirectory(Path.Combine(dir, "logs"));
                Directory.CreateDirectory(Path.Combine(dir, "uploads"));
                Log("安装目录：" + dir);

                // 1) 从 GitHub / 国内可用镜像获取服务端源文件
                SetStatus("1/7 正在获取服务端文件（GitHub / 镜像）…");
                string srcZip = Path.Combine(work, "source.zip");
                string[] zipUrls = new string[] {
                    "https://gh-proxy.com/" + RepoZipUrl,
                    "https://ghproxy.net/" + RepoZipUrl,
                    RepoZipUrl,
                    "https://codeload.github.com/firefly575/remote-desktop-pro/zip/refs/heads/main",
                    "https://ghfast.top/" + RepoZipUrl,
                    "https://github.moeyy.xyz/" + RepoZipUrl,
                    "https://gh-proxy.com/https://github.com/firefly575/remote-desktop-pro/archive/refs/heads/master.zip",
                    "https://ghproxy.net/https://github.com/firefly575/remote-desktop-pro/archive/refs/heads/master.zip"
                };
                Exception lastZipErr = null;
                bool gotZip = false;
                foreach (string url in zipUrls)
                {
                    try
                    {
                        if (File.Exists(srcZip)) { try { File.Delete(srcZip); } catch { } }
                        Log("下载源文件：" + url);
                        DownloadFile(url, srcZip, 20000);
                        if (!File.Exists(srcZip) || new FileInfo(srcZip).Length < 1000) throw new Exception("下载内容为空");
                        gotZip = true;
                        break;
                    }
                    catch (Exception ex)
                    {
                        lastZipErr = ex;
                        Log("该地址下载失败，自动切换下一个镜像：" + ex.Message);
                    }
                }
                if (!gotZip) throw new Exception("无法从 GitHub / 镜像下载服务端源码：" + (lastZipErr != null ? lastZipErr.Message : "网络错误"));
                Log("下载完成，大小 " + (new FileInfo(srcZip).Length / 1024) + " KB");
                string hostDir = Path.Combine(dir, "host");
                string webDir = Path.Combine(dir, "web");
                Directory.CreateDirectory(hostDir);
                Directory.CreateDirectory(webDir);
                int nHost = 0, nWeb = 0;
                using (ZipArchive src = ZipFile.OpenRead(srcZip))
                {
                    foreach (ZipArchiveEntry e in src.Entries)
                    {
                        string full = e.FullName.Replace('\\', '/');
                        int p = full.IndexOf('/');
                        if (p < 0) continue;
                        string rel = full.Substring(p + 1);
                        if (rel.Length == 0) continue;
                        if (rel.StartsWith("host/"))
                        {
                            string sub = rel.Substring(5);
                            if (sub.Length == 0 || sub.EndsWith("/")) continue;
                            if (sub == "config.json" || sub.StartsWith("logs/") || sub.StartsWith("certs/") || sub.StartsWith("data/") || sub.StartsWith("node_modules/") || sub.StartsWith("bin/") || sub.StartsWith("vendor/")) continue;
                            string target = Path.Combine(hostDir, sub.Replace('/', '\\'));
                            Directory.CreateDirectory(Path.GetDirectoryName(target));
                            e.ExtractToFile(target, true);
                            nHost++;
                        }
                        else if (rel.StartsWith("web/"))
                        {
                            string sub = rel.Substring(4);
                            if (sub.Length == 0 || sub.EndsWith("/")) continue;
                            string target = Path.Combine(webDir, sub.Replace('/', '\\'));
                            Directory.CreateDirectory(Path.GetDirectoryName(target));
                            e.ExtractToFile(target, true);
                            nWeb++;
                        }
                        else if (rel == "package.json")
                        {
                            e.ExtractToFile(Path.Combine(dir, "package.json"), true);
                        }
                    }
                }
                if (nHost < 3 || nWeb < 3) throw new Exception("从 GitHub 获取到的服务端文件不完整（host=" + nHost + "，web=" + nWeb + "），请检查网络后重试");
                string serverJs = Path.Combine(hostDir, "server.js");
                if (!File.Exists(serverJs)) throw new Exception("未找到 host\\server.js，安装包不完整");
                Log("服务端源文件已解压：host " + nHost + " 个文件，web " + nWeb + " 个文件");

                // 2) 解压服务端运行依赖
                SetStatus("2/7 正在安装服务端运行依赖…");
                string depsZip = Path.Combine(work, "server-deps.zip");
                WriteResource("server-deps.zip", depsZip);
                string nm = Path.Combine(hostDir, "node_modules");
                if (Directory.Exists(nm)) { try { Directory.Delete(nm, true); } catch { } }
                Directory.CreateDirectory(nm);
                using (ZipArchive dz = ZipFile.OpenRead(depsZip))
                {
                    foreach (ZipArchiveEntry de in dz.Entries)
                    {
                        string dn = de.FullName.Replace('\\', '/');
                        if (dn.EndsWith("/")) continue;
                        string dt = Path.Combine(nm, dn.Replace('/', '\\'));
                        Directory.CreateDirectory(Path.GetDirectoryName(dt));
                        de.ExtractToFile(dt, true);
                    }
                }
                Log("服务端依赖已安装到 host\\node_modules");

                // 3) Node.js 运行时
                SetStatus("3/7 正在准备 Node.js 运行时…");
                string nodeExe = ResolveNode(dir, work);
                Log("使用 Node.js：" + nodeExe);

                // 4) FFmpeg（画面串流需要）
                SetStatus("4/7 正在准备 FFmpeg（画面串流组件）…");
                string ffmpegExe = ResolveFfmpeg(dir, work, allowFfmpeg);
                if (ffmpegExe.Length > 0) Log("使用 FFmpeg：" + ffmpegExe);
                else Log("警告：未找到可用的 FFmpeg，画面串流将无法工作。可稍后把 ffmpeg.exe 放到 " + Path.Combine(hostDir, "bin") + " 后重启服务。");

                // 5) 写入配置
                SetStatus("5/7 正在写入服务端配置…");
                string pubNorm = NormalizePublicUrl(pubRaw);
                WriteConfig(dir, pubNorm);
                Log("配置已写入：" + Path.Combine(dir, "config.json") + (pubNorm.Length > 0 ? "，公网地址：" + pubNorm : "，公网地址：未配置"));

                // 6) 启动脚本 + 开机自启动
                SetStatus("6/7 正在写入启动脚本与开机自启动…");
                string vbs = Path.Combine(dir, "launch_server.vbs");
                WriteLaunchVbs(vbs, dir, nodeExe, ffmpegExe);
                Log("已写入隐藏启动脚本：" + vbs);
                if (autostart)
                {
                    using (RegistryKey rk = Registry.CurrentUser.CreateSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run"))
                    {
                        rk.SetValue("FIREFLY-CloudPlay-Server", "wscript.exe \"" + vbs + "\"");
                    }
                    Log("已设置开机自启动：HKCU\\...\\Run\\FIREFLY-CloudPlay-Server");
                }
                else Log("未勾选开机自启动，已跳过");

                // 记录安装目录（服务端控制台据此定位安装位置）
                string appDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "FireflyCloudPlayServer");
                Directory.CreateDirectory(appDir);
                File.WriteAllText(Path.Combine(appDir, "install_dir.txt"), dir, Encoding.UTF8);
                using (RegistryKey rk = Registry.CurrentUser.CreateSubKey(@"Software\FireflyCloudPlayServer"))
                {
                    rk.SetValue("InstallDir", dir);
                }

                // 7) 桌面「服务端控制台.exe」
                SetStatus("7/7 正在放置服务端控制台并启动服务…");
                string consoleInDir = Path.Combine(dir, "服务端控制台.exe");
                WriteResource("ServiceConsole.exe", consoleInDir);
                string desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
                string consoleDesktop = Path.Combine(desktop, "服务端控制台.exe");
                try
                {
                    File.Copy(consoleInDir, consoleDesktop, true);
                    Log("服务端控制台已放到桌面：" + consoleDesktop);
                }
                catch (Exception ex)
                {
                    Log("警告：写入桌面失败（" + ex.Message + "），控制台仍位于 " + consoleInDir);
                }

                if (startNow)
                {
                    Log("正在启动服务端…");
                    ProcessStartInfo psi = new ProcessStartInfo("wscript.exe", "\"" + vbs + "\"");
                    psi.WindowStyle = ProcessWindowStyle.Hidden;
                    psi.UseShellExecute = true;
                    Process.Start(psi);
                    bool ok = false;
                    for (int i = 0; i < 16; i++)
                    {
                        Thread.Sleep(1000);
                        if (PingLocal()) { ok = true; break; }
                    }
                    if (ok) Log("服务端已启动成功：http://127.0.0.1:" + ServerPort + "/  （管理台：http://127.0.0.1:" + ServerPort + "/admin）");
                    else Log("警告：服务端已触发启动，但 8 秒内未检测到端口 " + ServerPort + "，请稍候在「服务端控制台」查看状态或日志 " + Path.Combine(dir, "logs\\server.log"));
                }

                try { Directory.Delete(work, true); } catch { }
                SetDone(true, "安装完成！桌面已生成「服务端控制台.exe」");
                Log("========== 安装完成 ==========");
            }
            catch (Exception ex)
            {
                Log("安装失败：" + ex.Message);
                try { Directory.Delete(work, true); } catch { }
                SetDone(false, "安装失败：" + ex.Message);
            }
        }

        // ------------------------------------------------------------ 下载 / 资源
        void DownloadFile(string url, string dest, int timeoutMs)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.UserAgent = "FireflyServerInstaller/1.0";
            req.Timeout = timeoutMs;
            req.ReadWriteTimeout = timeoutMs;
            req.AllowAutoRedirect = true;
            using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
            using (Stream s = resp.GetResponseStream())
            using (FileStream fs = new FileStream(dest, FileMode.Create, FileAccess.Write))
            {
                byte[] buf = new byte[65536];
                int n;
                while ((n = s.Read(buf, 0, buf.Length)) > 0) fs.Write(buf, 0, n);
            }
        }

        void WriteResource(string name, string dest)
        {
            Assembly asm = Assembly.GetExecutingAssembly();
            using (Stream s = asm.GetManifestResourceStream(name))
            {
                if (s == null) throw new Exception("安装程序缺少内嵌资源：" + name);
                using (FileStream fs = new FileStream(dest, FileMode.Create, FileAccess.Write))
                {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = s.Read(buf, 0, buf.Length)) > 0) fs.Write(buf, 0, n);
                }
            }
        }

        // ------------------------------------------------------------ 运行时查找
        string ResolveNode(string dir, string work)
        {
            string local = Path.Combine(dir, "runtime\\node.exe");
            if (File.Exists(local)) return local;
            string pf = @"C:\Program Files\nodejs\node.exe";
            if (File.Exists(pf)) return pf;
            string pf86 = @"C:\Program Files (x86)\nodejs\node.exe";
            if (File.Exists(pf86)) return pf86;
            string onPath = Where("node.exe");
            if (onPath.Length > 0) return onPath;
            // 下载便携版 Node.js（仅需其中的 node.exe）
            string[] urls = new string[] {
                "https://npmmirror.com/mirrors/node/" + NodeVersion + "/node-" + NodeVersion + "-win-x64.zip",
                "https://nodejs.org/dist/" + NodeVersion + "/node-" + NodeVersion + "-win-x64.zip",
            };
            string zip = Path.Combine(work, "node.zip");
            Exception last = null;
            foreach (string url in urls)
            {
                try
                {
                    Log("下载 Node.js：" + url);
                    DownloadFile(url, zip, 180000);
                    last = null;
                    break;
                }
                catch (Exception ex) { last = ex; Log("下载失败：" + ex.Message + "，尝试下一个地址…"); }
            }
            if (last != null) throw new Exception("下载 Node.js 失败：" + last.Message);
            string exe = Path.Combine(dir, "runtime\\node.exe");
            Directory.CreateDirectory(Path.Combine(dir, "runtime"));
            using (ZipArchive z = ZipFile.OpenRead(zip))
            {
                foreach (ZipArchiveEntry e in z.Entries)
                {
                    if (e.FullName.Replace('\\', '/').EndsWith("/node.exe", StringComparison.OrdinalIgnoreCase) && e.FullName.IndexOf("node_modules") < 0)
                    {
                        e.ExtractToFile(exe, true);
                        break;
                    }
                }
            }
            if (!File.Exists(exe)) throw new Exception("Node.js 压缩包中未找到 node.exe");
            return exe;
        }

        string ResolveFfmpeg(string dir, string work, bool allowDownload)
        {
            string local = Path.Combine(dir, "host\\bin\\ffmpeg.exe");
            if (File.Exists(local)) return local;
            string found = "";
            string onPath = Where("ffmpeg.exe");
            if (onPath.Length > 0) found = onPath;
            if (found.Length == 0)
            {
                string[] candidates = new string[] {
                    @"C:\ffmpeg\bin\ffmpeg.exe",
                    @"C:\Program Files\ffmpeg\bin\ffmpeg.exe",
                    Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Microsoft\WinGet\Links\ffmpeg.exe"),
                };
                foreach (string c in candidates) { if (File.Exists(c)) { found = c; break; } }
            }
            if (found.Length > 0)
            {
                // 把找到的 ffmpeg 复制到安装目录，避免依赖原路径（例如其它目录里的 ffmpeg 被移动 / 删除）
                try
                {
                    Directory.CreateDirectory(Path.Combine(dir, "host\\bin"));
                    if (string.Equals(Path.GetFullPath(found), Path.GetFullPath(local), StringComparison.OrdinalIgnoreCase)) return local;
                    File.Copy(found, local, true);
                    return local;
                }
                catch { return found; }
            }
            if (!allowDownload) return "";
            string[] urls = new string[] {
                "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip",
                "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip",
            };
            string zip = Path.Combine(work, "ffmpeg.zip");
            Exception last = null;
            foreach (string url in urls)
            {
                try
                {
                    Log("下载 FFmpeg（约 90~130MB，请耐心等待）：" + url);
                    DownloadFile(url, zip, 600000);
                    last = null;
                    break;
                }
                catch (Exception ex) { last = ex; Log("下载失败：" + ex.Message + "，尝试下一个地址…"); }
            }
            if (last != null) { Log("FFmpeg 下载失败：" + last.Message); return ""; }
            string binDir = Path.Combine(dir, "host\\bin");
            Directory.CreateDirectory(binDir);
            try
            {
                using (ZipArchive z = ZipFile.OpenRead(zip))
                {
                    foreach (ZipArchiveEntry e in z.Entries)
                    {
                        string n = e.FullName.Replace('\\', '/');
                        if (n.EndsWith("/bin/ffmpeg.exe", StringComparison.OrdinalIgnoreCase))
                        {
                            e.ExtractToFile(local, true);
                            break;
                        }
                    }
                }
            }
            catch (Exception ex) { Log("解压 FFmpeg 失败：" + ex.Message); return ""; }
            return File.Exists(local) ? local : "";
        }

        static string Where(string exeName)
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo("where", exeName);
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.RedirectStandardOutput = true;
                using (Process p = Process.Start(psi))
                {
                    string outp = p.StandardOutput.ReadLine();
                    p.WaitForExit(2000);
                    if (outp != null && File.Exists(outp.Trim())) return outp.Trim();
                }
            }
            catch { }
            return "";
        }

        // ------------------------------------------------------------ 配置 / 启动脚本
        static string NormalizePublicUrl(string raw)
        {
            string s = (raw ?? "").Trim();
            if (s.Length == 0) return "";
            if (Regex.IsMatch(s, @"^[a-zA-Z][a-zA-Z0-9+.\-]*://"))
            {
                if (!Regex.IsMatch(s, @"^https?://", RegexOptions.IgnoreCase)) return "";
            }
            else s = "http://" + s;
            try
            {
                Uri u = new Uri(s);
                if (u.Scheme != "http" && u.Scheme != "https") return "";
                if (u.Host.Length == 0) return "";
                int port = u.Port;
                string portPart = "";
                if (u.IsDefaultPort)
                {
                    if (u.Scheme == "http") portPart = ":" + ServerPort;
                }
                else portPart = ":" + port;
                string path = u.AbsolutePath.Trim('/');
                return u.Scheme + "://" + u.Host + portPart + (path.Length > 0 ? "/" + path : "");
            }
            catch { return ""; }
        }

        void WriteConfig(string dir, string pubNorm)
        {
            string cfgPath = Path.Combine(dir, "config.json");
            JavaScriptSerializer ser = new JavaScriptSerializer();
            Dictionary<string, object> cfg = null;
            if (File.Exists(cfgPath))
            {
                try
                {
                    string raw = File.ReadAllText(cfgPath, Encoding.UTF8);
                    cfg = ser.Deserialize<Dictionary<string, object>>(raw);
                }
                catch { cfg = null; }
            }
            if (cfg == null)
            {
                cfg = new Dictionary<string, object>();
                cfg["port"] = 18768;
                cfg["bind"] = "::";
                cfg["accessKey"] = "";
                cfg["uploadDir"] = Path.Combine(dir, "uploads");
                Dictionary<string, object> stream = new Dictionary<string, object>();
                stream["width"] = 1920; stream["height"] = 1080; stream["fps"] = 30; stream["bitrate"] = 12000;
                stream["cursor"] = false; stream["captureEngine"] = "auto";
                cfg["stream"] = stream;
                Dictionary<string, object> da = new Dictionary<string, object>();
                da["enabled"] = true; da["token"] = "1"; da["password"] = "";
                cfg["desktopAuth"] = da;
                Dictionary<string, object> wt = new Dictionary<string, object>();
                wt["enabled"] = true; wt["port"] = 18769; wt["cert"] = ""; wt["key"] = "";
                cfg["wt"] = wt;
                Dictionary<string, object> input = new Dictionary<string, object>();
                input["coalesce"] = true; input["datagram"] = true; input["rectCacheMs"] = 1000;
                cfg["input"] = input;
                Dictionary<string, object> audio = new Dictionary<string, object>();
                audio["enabled"] = true; audio["bitrate"] = 64000; audio["muteLocal"] = true; audio["gameOnly"] = true; audio["wsPort"] = 0;
                cfg["audio"] = audio;
                Dictionary<string, object> term = new Dictionary<string, object>();
                term["enabled"] = true; term["allowCmd"] = true; term["allowPowerShell"] = true; term["cwd"] = ""; term["maxSessions"] = 4; term["idleTimeoutMs"] = 900000;
                cfg["terminal"] = term;
                Dictionary<string, object> wol = new Dictionary<string, object>();
                wol["enabled"] = true; wol["mac"] = ""; wol["broadcast"] = ""; wol["port"] = 9;
                cfg["wol"] = wol;
            }
            if (!cfg.ContainsKey("port")) cfg["port"] = 18768;
            Dictionary<string, object> remote = null;
            if (cfg.ContainsKey("remote") && cfg["remote"] is Dictionary<string, object>) remote = (Dictionary<string, object>)cfg["remote"];
            if (remote == null) { remote = new Dictionary<string, object>(); cfg["remote"] = remote; }
            if (!remote.ContainsKey("enabled")) remote["enabled"] = true;
            if (!remote.ContainsKey("controlToken")) remote["controlToken"] = "1";
            if (pubNorm.Length > 0) remote["publicUrl"] = pubNorm;
            void_SetIfMissing(remote, "publicUrl", "");
            string json = ser.Serialize(cfg);
            File.WriteAllText(cfgPath, json, new UTF8Encoding(false));
        }

        static void void_SetIfMissing(Dictionary<string, object> d, string key, object val)
        {
            if (!d.ContainsKey(key)) d[key] = val;
        }

        void WriteLaunchVbs(string vbsPath, string dir, string nodeExe, string ffmpegExe)
        {
            string hostDir = Path.Combine(dir, "host");
            string logDir = Path.Combine(dir, "logs");
            StringBuilder sb = new StringBuilder();
            sb.AppendLine("' FIREFLY CloudPlay server hidden launcher (generated by installer)");
            sb.AppendLine("Option Explicit");
            sb.AppendLine("Dim sh, fso, hostDir, logDir, logFile, rc, cmd");
            sb.AppendLine("Set sh = CreateObject(\"WScript.Shell\")");
            sb.AppendLine("Set fso = CreateObject(\"Scripting.FileSystemObject\")");
            sb.AppendLine("hostDir = \"" + hostDir + "\"");
            sb.AppendLine("logDir = \"" + logDir + "\"");
            sb.AppendLine("sh.CurrentDirectory = hostDir");
            sb.AppendLine("rc = sh.Run(\"cmd.exe /c netstat -ano | findstr LISTENING | findstr \"\":" + ServerPort + " \"\" >nul\", 0, True)");
            sb.AppendLine("If rc = 0 Then WScript.Quit 0");
            sb.AppendLine("If Not fso.FolderExists(logDir) Then fso.CreateFolder(logDir)");
            sb.AppendLine("logFile = logDir & \"\\server.log\"");
            sb.AppendLine("If fso.FileExists(logFile) Then");
            sb.AppendLine("  If fso.GetFile(logFile).Size > 10485760 Then");
            sb.AppendLine("    If fso.FileExists(logFile & \".old\") Then fso.DeleteFile (logFile & \".old\"), True");
            sb.AppendLine("    fso.MoveFile logFile, (logFile & \".old\")");
            sb.AppendLine("  End If");
            sb.AppendLine("End If");
            sb.AppendLine("sh.Environment(\"Process\")(\"CLOUDPLAY_CONFIG\") = \"" + Path.Combine(dir, "config.json") + "\"");
            sb.AppendLine("sh.Environment(\"Process\")(\"CLOUDPLAY_DATA_DIR\") = \"" + Path.Combine(dir, "data") + "\"");
            sb.AppendLine("sh.Environment(\"Process\")(\"CLOUDPLAY_WEB_DIR\") = \"" + Path.Combine(dir, "web") + "\"");
            if (ffmpegExe.Length > 0) sb.AppendLine("sh.Environment(\"Process\")(\"CLOUDPLAY_FFMPEG\") = \"" + ffmpegExe + "\"");
            sb.AppendLine("cmd = \"cmd.exe /c \" & Chr(34) & Chr(34) & \"" + nodeExe + "\" & Chr(34) & \" server.js >> \" & Chr(34) & logFile & Chr(34) & \" 2>&1\" & Chr(34)");
            sb.AppendLine("sh.Run cmd, 0, False");
            File.WriteAllText(vbsPath, sb.ToString(), Encoding.Default);
        }

        void StopPortOwner()
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo("netstat.exe", "-ano");
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.RedirectStandardOutput = true;
                psi.WindowStyle = ProcessWindowStyle.Hidden;
                string outp;
                using (Process pr = Process.Start(psi))
                {
                    outp = pr.StandardOutput.ReadToEnd();
                    pr.WaitForExit(3000);
                }
                foreach (string rawLine in outp.Split(new char[] { (char)10, (char)13 }, StringSplitOptions.RemoveEmptyEntries))
                {
                    string line = rawLine.Trim();
                    if (line.IndexOf("LISTENING", StringComparison.OrdinalIgnoreCase) < 0) continue;
                    if (line.IndexOf(":" + ServerPort + " ", StringComparison.Ordinal) < 0 && !line.EndsWith(":" + ServerPort)) continue;
                    string[] parts = System.Text.RegularExpressions.Regex.Split(line, "\\s+");
                    if (parts.Length < 5) continue;
                    int procId = 0;
                    if (!int.TryParse(parts[parts.Length - 1], out procId) || procId <= 0) continue;
                    try
                    {
                        Process owner = Process.GetProcessById(procId);
                        if (owner.ProcessName.ToLower().IndexOf("node") >= 0)
                        {
                            owner.Kill();
                            owner.WaitForExit(3000);
                        }
                    }
                    catch { }
                }
            }
            catch { }
            Thread.Sleep(900);
        }

        bool PingLocal()
        {
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create("http://127.0.0.1:" + ServerPort + "/api/ping");
                req.Timeout = 1500;
                req.Proxy = null;
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    string s = sr.ReadToEnd();
                    return s.IndexOf("\"ok\"") >= 0;
                }
            }
            catch { return false; }
        }
    }
}
