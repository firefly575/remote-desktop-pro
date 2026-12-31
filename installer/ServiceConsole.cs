// 远程控制 · 服务端控制台（Windows 原生 WinForms 小程序）
// 功能：查看服务端运行状态；修改服务端「公网地址」与「控制令牌」；查看可连接设备；启动 / 停止 / 重启服务；打开管理台。
// 编译：csc /target:winexe /codepage:65001 /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll ServiceConsole.cs
using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

namespace Firefly.ServiceConsole
{
    static class Program
    {
        [STAThread]
        static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new MainForm());
        }
    }

    class MainForm : Form
    {
        const string DefaultPort = "18768";
        string installDir = "";
        int serverPort = 18768;

        Label lblStatus = new Label();
        Label lblDir = new Label();
        Label lblAddresses = new Label();

        TextBox txtPublicUrl = new TextBox();
        TextBox txtToken = new TextBox();
        Button btnSave = new Button();
        Button btnCopy = new Button();
        Label lblSaveTip = new Label();

        ListView lvDevices = new ListView();
        Button btnRefresh = new Button();

        Button btnStart = new Button();
        Button btnStop = new Button();
        Button btnRestart = new Button();
        Button btnAdmin = new Button();
        Button btnOpenDir = new Button();
        Button btnOpenLog = new Button();

        System.Windows.Forms.Timer pollTimer = new System.Windows.Forms.Timer();
        bool busy = false;

        public MainForm()
        {
            Text = "远程控制 · 服务端控制台";
            Font = new Font("Microsoft YaHei UI", 9F);
            StartPosition = FormStartPosition.CenterScreen;
            Size = new Size(900, 640);
            MinimumSize = new Size(820, 560);

            // 顶部状态区
            Panel top = new Panel();
            top.Dock = DockStyle.Top;
            top.Height = 92;
            top.Padding = new Padding(14, 10, 14, 6);
            top.BackColor = Color.FromArgb(24, 30, 46);

            lblStatus.Text = "正在检测服务端状态…";
            lblStatus.Font = new Font("Microsoft YaHei UI", 11F, FontStyle.Bold);
            lblStatus.ForeColor = Color.White;
            lblStatus.AutoSize = true;
            lblStatus.Location = new Point(14, 10);

            lblDir.Text = "";
            lblDir.ForeColor = Color.FromArgb(170, 180, 205);
            lblDir.AutoSize = true;
            lblDir.Location = new Point(14, 40);

            Label lblPort = new Label();
            lblPort.Text = "服务端口：" + DefaultPort + "    公网连接需在路由器 / 云服务器防火墙放行该端口（或使用 https 域名反向代理）";
            lblPort.ForeColor = Color.FromArgb(140, 152, 180);
            lblPort.AutoSize = true;
            lblPort.Location = new Point(14, 62);
            top.Controls.Add(lblStatus);
            top.Controls.Add(lblDir);
            top.Controls.Add(lblPort);

            TabControl tabs = new TabControl();
            tabs.Dock = DockStyle.Fill;

            // ---------------- Tab 1：公网地址与连接 ----------------
            TabPage tab1 = new TabPage("公网地址与连接");
            tab1.Padding = new Padding(14);

            Label l1 = new Label();
            l1.Text = "服务端公网地址（其它设备选择「公网连接」时使用；留空 = 不提供公网连接）";
            l1.AutoSize = true;
            l1.Location = new Point(18, 20);
            tab1.Controls.Add(l1);

            txtPublicUrl.Location = new Point(20, 46);
            txtPublicUrl.Size = new Size(560, 30);
            txtPublicUrl.Font = new Font("Consolas", 10.5F);
            tab1.Controls.Add(txtPublicUrl);

            btnCopy.Text = "复制地址";
            btnCopy.Location = new Point(590, 45);
            btnCopy.Size = new Size(100, 31);
            btnCopy.Click += delegate { CopyPublicUrl(); };
            tab1.Controls.Add(btnCopy);

            Label l2 = new Label();
            l2.Text = "多端互联控制令牌（其它设备连接本机时校验，默认 1）";
            l2.AutoSize = true;
            l2.Location = new Point(18, 96);
            tab1.Controls.Add(l2);

            txtToken.Location = new Point(20, 122);
            txtToken.Size = new Size(240, 30);
            txtToken.Font = new Font("Consolas", 10.5F);
            tab1.Controls.Add(txtToken);

            btnSave.Text = "保存公网设置";
            btnSave.Location = new Point(20, 166);
            btnSave.Size = new Size(150, 36);
            btnSave.BackColor = Color.FromArgb(91, 140, 255);
            btnSave.ForeColor = Color.White;
            btnSave.FlatStyle = FlatStyle.Flat;
            btnSave.Click += delegate { SaveRemote(); };
            tab1.Controls.Add(btnSave);

            lblSaveTip.Text = "";
            lblSaveTip.AutoSize = true;
            lblSaveTip.Location = new Point(182, 176);
            lblSaveTip.ForeColor = Color.FromArgb(30, 140, 90);
            tab1.Controls.Add(lblSaveTip);

            Label lHint = new Label();
            lHint.Text = "格式示例：  http://1.2.3.4:18768（公网 IP + 端口映射）  或  https://your.domain.com（带证书的 https 域名反向代理）\r\n" +
                         "填写后会自动下发给同一内网 / Tailscale 上发现的其它设备；对方在「连接方式」里选「公网连接」即可连接，无需 Tailscale。\r\n" +
                         "也可以直接把上面的公网地址填到电脑端「无法连接服务器」页面的「公网连接」里，或手机端添加设备时填写。";
            lHint.AutoSize = false;
            lHint.Size = new Size(830, 64);
            lHint.Location = new Point(20, 214);
            lHint.ForeColor = Color.FromArgb(90, 100, 125);
            tab1.Controls.Add(lHint);

            lblAddresses.Text = "";
            lblAddresses.AutoSize = false;
            lblAddresses.Size = new Size(830, 100);
            lblAddresses.Location = new Point(20, 290);
            lblAddresses.Font = new Font("Consolas", 9.5F);
            lblAddresses.ForeColor = Color.FromArgb(40, 50, 70);
            tab1.Controls.Add(lblAddresses);
            tabs.TabPages.Add(tab1);

            // ---------------- Tab 2：连接设备 ----------------
            TabPage tab2 = new TabPage("连接设备");
            tab2.Padding = new Padding(14);

            lvDevices.View = View.Details;
            lvDevices.FullRowSelect = true;
            lvDevices.GridLines = true;
            lvDevices.Location = new Point(16, 16);
            lvDevices.Size = new Size(840, 360);
            lvDevices.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom;
            lvDevices.Columns.Add("类型", 80);
            lvDevices.Columns.Add("设备名称", 150);
            lvDevices.Columns.Add("内网 IP", 150);
            lvDevices.Columns.Add("Tailscale IP", 150);
            lvDevices.Columns.Add("公网地址", 180);
            lvDevices.Columns.Add("状态", 70);
            tab2.Controls.Add(lvDevices);

            btnRefresh.Text = "刷新设备列表";
            btnRefresh.Location = new Point(16, 388);
            btnRefresh.Size = new Size(140, 34);
            btnRefresh.Anchor = AnchorStyles.Left | AnchorStyles.Bottom;
            btnRefresh.Click += delegate { LoadDevices(); };
            tab2.Controls.Add(btnRefresh);

            Label lDevTip = new Label();
            lDevTip.Text = "这里显示本机以及当前在同一内网 / Tailscale 上发现、可被远程控制或远程游戏的设备。";
            lDevTip.AutoSize = true;
            lDevTip.ForeColor = Color.FromArgb(90, 100, 125);
            lDevTip.Location = new Point(176, 397);
            tab2.Controls.Add(lDevTip);
            tabs.TabPages.Add(tab2);

            // ---------------- Tab 3：服务控制 ----------------
            TabPage tab3 = new TabPage("服务控制");
            tab3.Padding = new Padding(14);

            btnStart.Text = "启动服务";
            btnStart.Location = new Point(20, 24);
            btnStart.Size = new Size(150, 40);
            btnStart.Click += delegate { StartServer(); };
            tab3.Controls.Add(btnStart);

            btnStop.Text = "停止服务";
            btnStop.Location = new Point(184, 24);
            btnStop.Size = new Size(150, 40);
            btnStop.Click += delegate { StopServer(); };
            tab3.Controls.Add(btnStop);

            btnRestart.Text = "重启服务";
            btnRestart.Location = new Point(348, 24);
            btnRestart.Size = new Size(150, 40);
            btnRestart.Click += delegate { RestartServer(); };
            tab3.Controls.Add(btnRestart);

            btnAdmin.Text = "打开网页管理台";
            btnAdmin.Location = new Point(20, 88);
            btnAdmin.Size = new Size(150, 40);
            btnAdmin.Click += delegate { OpenUrl(BaseUrl() + "/admin"); };
            tab3.Controls.Add(btnAdmin);

            btnOpenDir.Text = "打开安装目录";
            btnOpenDir.Location = new Point(184, 88);
            btnOpenDir.Size = new Size(150, 40);
            btnOpenDir.Click += delegate { if (Directory.Exists(installDir)) Process.Start("explorer.exe", "\"" + installDir + "\""); };
            tab3.Controls.Add(btnOpenDir);

            btnOpenLog.Text = "查看服务日志";
            btnOpenLog.Location = new Point(348, 88);
            btnOpenLog.Size = new Size(150, 40);
            btnOpenLog.Click += delegate { OpenLog(); };
            tab3.Controls.Add(btnOpenLog);

            Label lCtrlTip = new Label();
            lCtrlTip.Text = "提示：服务启动后会在后台隐藏运行（开机自启动可在安装时勾选）。更多设置（游戏目录、画质、访问口令、桌面权限等）请打开网页管理台。";
            lCtrlTip.AutoSize = false;
            lCtrlTip.Size = new Size(800, 44);
            lCtrlTip.ForeColor = Color.FromArgb(90, 100, 125);
            lCtrlTip.Location = new Point(20, 150);
            tab3.Controls.Add(lCtrlTip);
            tabs.TabPages.Add(tab3);

            tabs.SelectedIndexChanged += delegate
            {
                if (tabs.SelectedIndex == 1) LoadDevices();
            };

            Controls.Add(tabs);
            Controls.Add(top);

            Load += delegate
            {
                installDir = FindInstallDir();
                string portFile = Path.Combine(installDir, "config.json");
                try
                {
                    if (File.Exists(portFile))
                    {
                        string raw = File.ReadAllText(portFile, Encoding.UTF8);
                        var m = System.Text.RegularExpressions.Regex.Match(raw, "\"port\"\\s*:\\s*(\\d+)");
                        if (m.Success) { int p; if (int.TryParse(m.Groups[1].Value, out p) && p > 0) serverPort = p; }
                    }
                }
                catch { }
                lblDir.Text = "安装目录：" + installDir;
                RefreshStatus();
                LoadDevices();
                pollTimer.Interval = 4000;
                pollTimer.Tick += delegate { RefreshStatus(); };
                pollTimer.Start();
            };
        }

        string BaseUrl() { return "http://127.0.0.1:" + serverPort; }

        static string FindInstallDir()
        {
            try
            {
                using (RegistryKey k = Registry.CurrentUser.OpenSubKey(@"Software\FireflyCloudPlayServer"))
                {
                    if (k != null)
                    {
                        object v = k.GetValue("InstallDir");
                        if (v != null && Directory.Exists(v.ToString())) return v.ToString();
                    }
                }
            }
            catch { }
            try
            {
                string f = Path.Combine(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "FireflyCloudPlayServer"), "install_dir.txt");
                if (File.Exists(f))
                {
                    string d = File.ReadAllText(f, Encoding.UTF8).Trim();
                    if (d.Length > 0 && Directory.Exists(d)) return d;
                }
            }
            catch { }
            if (Directory.Exists(@"D:\FireflyCloudPlayServer")) return @"D:\FireflyCloudPlayServer";
            if (Directory.Exists(@"C:\FireflyCloudPlayServer")) return @"C:\FireflyCloudPlayServer";
            return AppDomain.CurrentDomain.BaseDirectory;
        }

        // ------------------------------------------------------------ HTTP
        static string HttpReq(string url, string method, string body, int timeoutMs)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = method;
            req.Timeout = timeoutMs;
            req.ReadWriteTimeout = timeoutMs;
            req.Proxy = null;
            if (body != null)
            {
                byte[] data = Encoding.UTF8.GetBytes(body);
                req.ContentType = "application/json; charset=utf-8";
                req.ContentLength = data.Length;
                using (Stream s = req.GetRequestStream()) s.Write(data, 0, data.Length);
            }
            try
            {
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    return sr.ReadToEnd();
                }
            }
            catch (WebException wex)
            {
                if (wex.Response != null)
                {
                    try
                    {
                        using (StreamReader sr = new StreamReader(wex.Response.GetResponseStream(), Encoding.UTF8))
                        {
                            return sr.ReadToEnd();
                        }
                    }
                    catch { }
                }
                throw;
            }
        }

        static Dictionary<string, object> ParseJson(string s)
        {
            try
            {
                return new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(s) as Dictionary<string, object>;
            }
            catch { return null; }
        }

        static string JStr(Dictionary<string, object> d, string key)
        {
            if (d == null) return "";
            object v;
            if (!d.TryGetValue(key, out v) || v == null) return "";
            return v.ToString();
        }

        bool IsRunning()
        {
            try
            {
                string raw = HttpReq(BaseUrl() + "/api/ping", "GET", null, 1200);
                var d = ParseJson(raw);
                return d != null && JStr(d, "ok") == "True" || (d != null && d.ContainsKey("ok") && Convert.ToBoolean(d["ok"]));
            }
            catch { return false; }
        }

        void RefreshStatus()
        {
            ThreadPool.QueueUserWorkItem(delegate
            {
                bool run = IsRunning();
                try
                {
                    BeginInvoke((MethodInvoker)delegate
                    {
                        if (run)
                        {
                            lblStatus.Text = "● 服务运行中  ·  " + BaseUrl();
                            lblStatus.ForeColor = Color.FromArgb(60, 210, 150);
                            LoadState(false);
                        }
                        else
                        {
                            lblStatus.Text = "○ 服务未运行";
                            lblStatus.ForeColor = Color.FromArgb(255, 120, 120);
                        }
                    });
                }
                catch { }
            });
        }

        void LoadState(bool forceFill)
        {
            try
            {
                string raw = HttpReq(BaseUrl() + "/api/admin/state", "GET", null, 3000);
                var st = ParseJson(raw);
                if (st == null) return;
                object cfgObj;
                Dictionary<string, object> cfg = st.ContainsKey("config") ? st["config"] as Dictionary<string, object> : null;
                Dictionary<string, object> remote = null;
                if (cfg != null && cfg.ContainsKey("remote")) remote = cfg["remote"] as Dictionary<string, object>;
                string pub = JStr(remote, "publicUrl");
                string tk = JStr(remote, "controlToken");
                if (txtPublicUrl.Text.Trim().Length == 0 || forceFill) txtPublicUrl.Text = pub;
                if (txtToken.Text.Trim().Length == 0 || forceFill) txtToken.Text = tk.Length > 0 ? tk : "1";
                Dictionary<string, object> addr = st.ContainsKey("addresses") ? st["addresses"] as Dictionary<string, object> : null;
                string tail = JStr(addr, "tailscale");
                string lan = JStr(addr, "lan");
                StringBuilder sb = new StringBuilder();
                sb.AppendLine("本机局域网地址：" + (lan.Length > 0 ? "http://" + lan + ":" + serverPort + "/" : "（未检测到）"));
                sb.AppendLine("本机 Tailscale 地址：" + (tail.Length > 0 ? "http://" + tail + ":" + serverPort + "/" : "（未安装 / 未登录 Tailscale）"));
                sb.AppendLine("当前生效的公网地址：" + (pub.Length > 0 ? pub : "（未配置）"));
                lblAddresses.Text = sb.ToString();
            }
            catch { }
        }

        void LoadDevices()
        {
            ThreadPool.QueueUserWorkItem(delegate
            {
                List<string[]> rows = new List<string[]>();
                try
                {
                    string raw = HttpReq(BaseUrl() + "/api/remote/overview", "GET", null, 4000);
                    var ov = ParseJson(raw);
                    if (ov != null && ov.ContainsKey("devices"))
                    {
                        var arr = ov["devices"] as object[];
                        if (arr != null)
                        {
                            foreach (object o in arr)
                            {
                                var d = o as Dictionary<string, object>;
                                if (d == null) continue;
                                string kind = JStr(d, "kind_label");
                                string name = JStr(d, "name");
                                if (JStr(d, "self") == "True") name = name + "（本机）";
                                string lan = JoinArr(d, "lan_ips");
                                string ts = JoinArr(d, "tailscale_ips");
                                string pub = JStr(d, "public_url");
                                rows.Add(new string[] { kind, name, lan, ts, pub.Length > 0 ? pub : "—", "在线" });
                            }
                        }
                    }
                }
                catch { }
                try
                {
                    BeginInvoke((MethodInvoker)delegate
                    {
                        lvDevices.BeginUpdate();
                        lvDevices.Items.Clear();
                        foreach (string[] r in rows)
                        {
                            ListViewItem it = new ListViewItem(r);
                            lvDevices.Items.Add(it);
                        }
                        lvDevices.EndUpdate();
                    });
                }
                catch { }
            });
        }

        static string JoinArr(Dictionary<string, object> d, string key)
        {
            object v;
            if (d == null || !d.TryGetValue(key, out v) || v == null) return "—";
            var arr = v as object[];
            if (arr == null || arr.Length == 0) return "—";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.Length; i++)
            {
                if (i > 0) sb.Append(" / ");
                sb.Append(arr[i] == null ? "" : arr[i].ToString());
            }
            return sb.ToString();
        }

        void SaveRemote()
        {
            if (busy) return;
            string pub = txtPublicUrl.Text.Trim();
            string tk = txtToken.Text.Trim();
            if (tk.Length == 0) tk = "1";
            busy = true;
            btnSave.Enabled = false;
            lblSaveTip.Text = "正在保存…";
            lblSaveTip.ForeColor = Color.FromArgb(90, 100, 125);
            ThreadPool.QueueUserWorkItem(delegate
            {
                string msg = "";
                bool ok = false;
                try
                {
                    if (!IsRunning()) { StartServer(); Thread.Sleep(3500); }
                    var payload = new Dictionary<string, object>();
                    var remote = new Dictionary<string, object>();
                    remote["publicUrl"] = pub;
                    remote["controlToken"] = tk;
                    payload["remote"] = remote;
                    string body = new JavaScriptSerializer().Serialize(payload);
                    string raw = HttpReq(BaseUrl() + "/api/admin/config", "POST", body, 5000);
                    var st = ParseJson(raw);
                    if (st != null && st.ContainsKey("error"))
                    {
                        msg = "保存失败：" + JStr(st, "error");
                    }
                    else
                    {
                        ok = true;
                        msg = (pub.Length > 0 ? "已保存：公网地址 " + JStr(st, "publicUrl") : "已保存：已清空公网地址");
                    }
                }
                catch (Exception ex)
                {
                    msg = "保存失败：无法连接服务端（" + ex.Message + "）";
                }
                try
                {
                    BeginInvoke((MethodInvoker)delegate
                    {
                        busy = false;
                        btnSave.Enabled = true;
                        lblSaveTip.Text = msg;
                        lblSaveTip.ForeColor = ok ? Color.FromArgb(30, 140, 90) : Color.FromArgb(200, 60, 60);
                        if (ok) LoadState(true);
                    });
                }
                catch { }
            });
        }

        void CopyPublicUrl()
        {
            try
            {
                if (txtPublicUrl.Text.Trim().Length > 0) Clipboard.SetText(txtPublicUrl.Text.Trim());
            }
            catch { }
        }

        string VbsPath() { return Path.Combine(installDir, "launch_server.vbs"); }

        void StartServer()
        {
            try
            {
                string vbs = VbsPath();
                if (!File.Exists(vbs))
                {
                    MessageBox.Show("未找到启动脚本：" + vbs + "\r\n请重新运行服务端安装程序。", "服务端控制台", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                    return;
                }
                if (IsRunning()) return;
                ProcessStartInfo psi = new ProcessStartInfo("wscript.exe", "\"" + vbs + "\"");
                psi.WindowStyle = ProcessWindowStyle.Hidden;
                psi.UseShellExecute = true;
                Process.Start(psi);
            }
            catch (Exception ex)
            {
                MessageBox.Show("启动服务失败：" + ex.Message, "服务端控制台", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        void StopServer()
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo("cmd.exe", "/c for /f \"tokens=5\" %a in ('netstat -ano ^| findstr \":" + serverPort + " ^| findstr LISTENING') do taskkill /F /PID %a >nul 2>&1");
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.WindowStyle = ProcessWindowStyle.Hidden;
                Process p = Process.Start(psi);
                p.WaitForExit(4000);
            }
            catch { }
        }

        void RestartServer()
        {
            ThreadPool.QueueUserWorkItem(delegate
            {
                StopServer();
                Thread.Sleep(900);
                StartServer();
                Thread.Sleep(2500);
                RefreshStatus();
            });
        }

        void OpenUrl(string url)
        {
            try { Process.Start(url); } catch { }
        }

        void OpenLog()
        {
            string log = Path.Combine(installDir, "logs\\server.log");
            if (File.Exists(log))
            {
                try { Process.Start("notepad.exe", "\"" + log + "\""); } catch { }
            }
            else
            {
                MessageBox.Show("暂无日志文件：" + log, "服务端控制台", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
        }
    }
}
