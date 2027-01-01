# 远程控制

**支持手机、PC之间彼此互相远程控制的软件**

- 仓库：<https://github.com/firefly575/remote-desktop-pro>
- 安装包下载：<https://github.com/firefly575/remote-desktop-pro/releases/latest>
- 许可证：GNU AGPL v3（见 `LICENSE`）
- 支持平台：Windows 10/11（主机 / 玩家端）、Android 7.0+（手机端）、任意现代浏览器

> **普通用户直接下载 Release 安装包即可使用**，具体文件说明与步骤见下方「下载与安装（Release 版本）」。

> 如果要从源码运行，请先阅读「⚠️ 克隆后必读：占位符与首次配置」。

> **重要：本仓库已做脱敏处理，`git clone` 后不能直接双击使用。**
> 所有真实 IP、Tailscale 域名、本机路径、签名密码都已替换为占位符或通用默认值，请先阅读下一节「⚠️ 克隆后必读：占位符与首次配置」，把该填的地址、路径、密码填好再运行。

---

## 目录

- [下载与安装（Release 版本）](#下载与安装release-版本)
- [⚠️ 克隆后必读：占位符与首次配置](#️-克隆后必读占位符与首次配置)
- [它由哪几部分组成](#它由哪几部分组成)
- [五种典型用法（先看这个）](#五种典型用法先看这个)
- [功能一览](#功能一览)
- [项目结构](#项目结构)
- [端口一览](#端口一览)
- [环境要求](#环境要求)
- [电脑主机端部署步骤](#电脑主机端部署步骤)
- [多端互联（Mesh）使用指南](#多端互联mesh使用指南)
- [游戏白名单设置](#游戏白名单设置)
- [屏幕采集与画质](#屏幕采集与画质)
- [配置文件说明](#配置文件说明)
- [网络访问方式](#网络访问方式)
- [管理台](#管理台)
- [客户端](#客户端)
- [开机自启](#开机自启)
- [开发与构建](#开发与构建)
- [常见问题排查](#常见问题排查)
- [安全注意事项](#安全注意事项)

---

## 下载与安装（Release 版本）

在 [Releases 最新版本](https://github.com/firefly575/remote-desktop-pro/releases/latest) 下载以下文件：

| Release 文件 | 平台 | 用途 |
| --- | --- | --- |
| `RemoteControl-PC-1.0.0.exe` | Windows 10/11 | 电脑桌面客户端（便携版，对应源码构建产物 `远程控制-多端互联版-1.0.0.exe`）。双击运行，内置主机端服务，既能被手机/电脑远程控制，也能作为控制端控制其他设备 |
| `FIREFLY-Mesh-WithRelay.apk` | Android 7.0+ | 手机客户端（含局域网远程开机中继转发，对应本地构建产物 `FIREFLY-Mesh-带转发.apk`），推荐普通手机安装 |
| `FIREFLY-Mesh-NoRelay.apk` | Android 7.0+ | 手机客户端（不含中继转发，对应 `FIREFLY-Mesh-不带转发.apk`，仍支持同局域网直发与经其他设备转发） |
| `RemoteControl-Server-Console.exe` | Windows | 服务端控制台（对应 `服务端控制台.exe`）。如果误删了独立服务端安装后生成的桌面控制台，可从这里重新下载；只使用桌面客户端时不需要 |
| `FIREFLY-PublicServer-Setup.exe` | Windows 公网服务器 | 「公网查找/中转服务」安装程序（对应 `FIREFLY公网服务端安装.exe`）；双击后自动从本仓库 GitHub 下载 `public-server` 源码（GitHub 无法访问时自动切换 gh-proxy / ghproxy 镜像、jsDelivr CDN 逐文件下载，全部失败时使用安装程序内置源码离线安装），准备 Node.js、生成配置与桌面启动脚本 `启动FIREFLY公网服务端.bat`、注册开机自启并放行防火墙端口 |

> 说明：GitHub Release 资源名会自动过滤中文字符，因此 Release 页面使用上面的英文文件名，文件内容与本地中文名构建产物完全一致。

### 安装后怎么用（按场景选）

1. **同一局域网内使用（不需要 Tailscale）**
   - 电脑安装并运行 `RemoteControl-PC-1.0.0.exe`；手机安装任意一个 APK。
   - 两端打开软件后都会自动进行内网搜索（UDP 18771 广播 + 内网 /24 扫描），在「设备」页即可看到对方；首次运行 Windows 客户端时允许防火墙放行，手机和电脑需连接同一 Wi-Fi / 局域网。
2. **电脑控制电脑**
   - 两台电脑都安装并运行桌面客户端，在「设备」/「远程控制」页选择对方即可；被控电脑会请求授权，同意后即可控制桌面或启动游戏。
3. **手机控制电脑**
   - 电脑运行桌面客户端（内置主机端服务），手机打开 App 进入「设备」页 → 点击电脑 →「打开电脑玩家页」，即可远程玩游戏或控制桌面。
4. **电脑控制手机**
   - 被控手机安装 APK 并打开 **设置 → 被控权限**：开启「无障碍」、开启「屏幕共享」、按需申请「录制音频权限」。
   - 电脑在设备页找到该手机，点击「远程控制该手机」，会打开电脑版控制页 `/controller`。
5. **手机控制手机**
   - 被控手机同样先开启无障碍、屏幕共享、录音权限；控制端手机在「设备」页选择该手机，会打开手机专用控制页 `/mobile`，整屏显示画面并转发触控手势。
6. **跨网络（不在同一局域网）**
   - **方式 A：公网查找/中转服务（不需要 Tailscale）**。在一台有公网 IP 的 Windows 服务器上运行 `FIREFLY-PublicServer-Setup.exe`（放行 TCP `19000-19999`）；之后每台电脑在玩家页 **设置 → 公网查找服务**、每台手机在 Hub **设置 → 公网查找服务** 中填入同一个地址 `http://<服务器公网IP>:19000?key=<访问密钥>`，保存一次即可自动互相发现并中转连接。
   - **方式 B：Tailscale 组网**。所有设备登录同一个 Tailscale 网络后，在客户端「设备」页连接，连接方式选择「自动」或「Tailscale」。

> **安全提示**：首次使用请立刻修改默认令牌 `1`（电脑在管理台或「服务端控制台」修改 `accessKey` / `desktopAuth.token` / `remote.controlToken`，手机在应用设置中修改令牌），不要把默认口令的服务端直接暴露到公网。

---

## ⚠️ 克隆后必读：占位符与首次配置

**本仓库不包含任何真实的主机 IP（局域网 IP / Tailscale IP / 公网 IPv6）、Tailscale 域名、游戏安装目录、本机 SDK / JDK 路径、签名密码、访问令牌。** 源码和文档里出现的下列内容全部是**占位符或演示默认值**，必须换成你自己的环境才能正常使用。

### 占位符一览

| 位置 | 占位符 / 默认值 | 请替换为 | 不替换会怎样 |
| --- | --- | --- | --- |
| 客户端首次启动（APK / EXE / 浏览器） | 不内置主机地址，默认连接 `http://127.0.0.1:8765/`（手机端默认进本机设备页 `http://127.0.0.1:18770/hub`） | 你电脑的实际地址，例如 `http://192.168.x.x:8765/`、`http://100.x.y.z:8765/` 或 `https://xxx.ts.net/`；在客户端界面里填写即可，不用改代码 | 连不上主机，只能看到本机页面或错误提示 |
| `host/config.json`（**不提交到仓库**，首次启动自动生成） | 通用默认值 | `accessKey`（玩家访问口令，强烈建议设置）、`desktopAuth.token` / `desktopAuth.password`（控制电脑令牌/密码）、`uploadDir`（上传保存目录，示例 `D:/download` 只是占位路径）、`wt.cert/key`（证书路径）；`remote.controlToken`（多端互联令牌，默认 `1`，**务必改掉**） | 局域网内任何人都可能连上你的电脑 / 手机，或上传文件保存到错误位置 |
| `host/data/games.json`（**不提交到仓库**） | 示例里的 `D:\Games\MyGame\MyGame.exe`、`D:\Games\...` 都是占位路径 | 你电脑上游戏/程序的**真实绝对路径**（`exe`、`cwd`、`preExe`），在管理台添加或手动编辑该文件 | 游戏不会出现在列表里，或启动时报「文件不存在」 |
| `host/data/device.json`（**不提交到仓库**） | 首次启动自动生成，含设备 ID 与名称 | 无需手动填；可在 `config.json` 的 `remote.deviceName` 改显示名 | 无影响 |
| `host/bin/ffmpeg.exe`（**不提交到仓库**） | 无 | 自行放入支持 `gdigrab` + `libx264` 的 Windows 版 ffmpeg | 无法启动游戏串流 / 远程桌面（画面推流失败） |
| `host/certs/ts.crt`、`ts.key`（**不提交到仓库**） | 无 | 用 `tailscale cert <设备名>.<tailnet>.ts.net` 生成后放入（不启用 WebTransport 可跳过） | 仅影响 WebTransport 与 Tailscale HTTPS，会自动退回 WebSocket |
| `host/certs/direct.crt`、`direct.key`（**不提交到仓库**） | 首次启动自动生成自签证书 | 无需手动填 | 直连 HTTPS（9443）不可用 |
| `host/autostart_server.vbs` | 默认写死 `C:\Program Files\nodejs\node.exe`（找不到时退回 `node.exe`） | 如果你的 Node 装在别处，改成自己的 `node.exe` 绝对路径，或把 Node 加入系统 `PATH` | 开机自启找不到 node，服务不启动 |
| `android/build.local.env`（**不提交到仓库**） | 脚本内置占位路径 `C:/Android/Sdk`、`C:/Program Files/Java/jdk-17` 与占位密码 `change-this-signing-password` | 你自己的 `ANDROID_SDK`、`JAVA_HOME`、`FIREFLY_KS_PASS`（签名密码） | 打 APK 时找不到 SDK / JDK 而失败，或用公开的占位密码签名（不安全） |
| `android/firefly.keystore`（**不提交到仓库**） | 首次构建时用 `FIREFLY_KS_PASS` 自动生成 | 自己保留好；换密码需删掉重新生成 | 旧版 APK 无法覆盖安装（签名不一致） |
| 页面 / 代码里的示例地址 | `192.168.x.x`、`192.168.1.8`、`192.168.1.10`、`192.168.1.255`、`100.x.y.z`、`C:\Users\你的用户名`、`xxx.ts.net`、`<设备名>.<tailnet>.ts.net`、`<主机局域网IP>`、`<主机Tailscale IP>`、`<主机IPv6>` | 你自己的真实地址 / 路径（`192.168.1.255`、`255.255.255.255` 是广播地址示例，可保留） | 照抄示例会连不上或找不到文件 |
| 文档中的默认令牌 | `1`（`desktopAuth.token`、`remote.controlToken`、手机被控端默认令牌） | 改成只有你知道的令牌（电脑端在管理台改，手机端可在应用偏好中改） | 任何人都能用默认令牌控制设备 |

> 一句话总结：**先填 IP / 路径 / 密码，再启动**。最少需要做三件事：① 给 `host/config.json` 设置 `accessKey`、`desktopAuth.token`、`remote.controlToken`；② 准备 `host/bin/ffmpeg.exe`；③ 在管理台或 `host/data/games.json` 填好游戏真实路径。手机端和电脑端第一次连接时在界面里填主机地址即可。

### 不提交到仓库的文件（需要你自己准备）

以下文件已被 `.gitignore` 忽略，仓库里没有，属于**本机私有配置 / 运行数据**，请勿提交到公开仓库：

```text
host/config.json            运行配置（口令、令牌、路径）
host/data/                  运行数据（games.json、device.json、日志、上传目录）
host/certs/                 HTTPS / WebTransport 证书与私钥
host/logs/                  运行日志
host/bin/                   ffmpeg.exe 等二进制
host/drivers/               虚拟 HID 等驱动
client/dist/                桌面客户端打包输出
android/build/              Android 构建中间文件
android/dist/               Android APK 输出
android/build.local.env     Android 构建的 SDK / JDK / 签名密码
android/firefly.keystore    APK 签名证书
DEV.md                      本地开发日志（不入库）
dist/                       临时 APK 输出（不入库）
```

---

## 它由哪几部分组成

| 部分 | 目录 | 作用 |
| --- | --- | --- |
| **电脑主机端** | `host/` | Node.js 服务：采集屏幕/游戏窗口、H.264 推流、远程桌面、声音转发、文件传输、命令指示符、远程开机、多端互联设备发现 |
| **玩家端网页** | `web/` | 浏览器打开的玩家页面（游戏 / 远程控制 / 设置 / 在线设备）和管理台（仅本机可访问） |
| **电脑桌面客户端** | `client/` | Electron 便携版，内置上面的主机端服务（独立端口 18768 / 19443 / 18769），双击即可当主机或玩家端 |
| **手机端 App** | `android/` | 「FIREFLY 多端互联」：自带设备页 Hub、本机被控代理、无障碍/录屏/内录、手机控制页、手机控制手机页 |

每个安装的客户端**既是控制端，也是被控端**：

- **控制端**：用电脑或手机去连接、观看、操作另一台设备；
- **被控端**：把自己的屏幕画面、声音交出去，并接收对方的点击 / 滑动 / 按键操作。

---

## 五种典型用法（先看这个）

### 用法 1：电脑当主机，手机 / 电脑远程玩游戏或控制桌面

1. 在 Windows 电脑上按 [电脑主机端部署步骤](#电脑主机端部署步骤) 启动服务（或直接运行打包好的 `远程控制-多端互联版-*.exe`）。
2. 手机安装 `FIREFLY-Mesh-带转发.apk`（或浏览器直接访问），打开后默认停留在「设备」页，自动发现同一局域网 / Tailscale / 公网服务下的电脑；点击电脑卡片「打开电脑玩家页」或「远程控制桌面」进入，不会自动跳转电脑页面。
3. 在电脑玩家页选游戏启动，或在「远程控制」里连接主机桌面。

### 用法 2：手机当被控端（电脑或另一台手机远程控制这台手机）

1. 被控手机打开 App，进入 **设置 → 被控权限**：
   - 点 **开启无障碍**，在系统设置里打开「FIREFLY 多端互联」无障碍服务；
   - 点 **开启屏幕共享**，在系统弹窗允许录屏（Android 10+ 会同时申请录音权限）；
   - 点 **申请录制音频权限** 并允许（被控时把手机声音传给控制端，需要 Android 10+）。
2. 控制端（电脑或另一台手机）在设备列表里找到这台手机，点「远程控制该手机」：
   - 电脑控制手机会打开电脑版控制页（`/controller`）；
   - 手机控制手机会打开新手机控制页（`/mobile`），整屏播放对方画面并转发触控手势。
3. 第一次被控时，被控手机通知栏会显示「远程控制远程服务」前台通知，属正常现象。

### 用法 3：多设备互联（设备页自动发现）

- 同一局域网（或同一个 Tailscale 网络）内，所有打开软件的电脑和手机都会出现在「设备」页，不需要手动填 IP。
- 找不到时，在「添加设备」里手动输入 `IP:端口`（手机默认 `18770`，电脑默认 `18768`），令牌默认 `1`（请改成你自己的）。
- 手机和电脑都可以作为控制端或被控端，连接方式可在 Hub 设置里选择「自动 / 内网直连 / Tailscale / 公网连接」。
  - **自动**：探测可达优先（内网 > Tailscale > 公网 > 数据线），找不到可达地址时按 内网 > Tailscale > 公网 兜底；
  - **内网直连**：完全内网，只用内网 IP，不回退、不经过 Tailscale；
  - **Tailscale**：只用 Tailscale IP；
  - **公网连接**：只用服务端控制台配置的「公网地址」（`http://公网IP:18768` 或 `https://域名`），完全不需要 Tailscale。

### 用法 4：脱离 Tailscale（公网地址直连 + 自建服务端，源码/高级用法）

> 独立服务端安装程序未随 Release 发布；需要单独部署公网直连服务端时，可在源码中运行 `installer/build.ps1` 生成「远程控制服务端安装程序.exe」。

1. 在服务器电脑上运行「**远程控制服务端安装程序.exe**」（由 `installer/build.ps1` 生成）：自动从 GitHub / 国内镜像获取服务端文件 → 准备 Node.js / FFmpeg 运行时 → 写入配置 → 设置开机自启 → 把「**服务端控制台.exe**」放到桌面并启动服务（默认端口 `18768`）。
2. 双击桌面的「服务端控制台.exe」：查看服务状态 / 可连接设备，修改「服务端公网地址」和「多端互联控制令牌」，启动 / 停止 / 重启服务，打开网页管理台（`/admin`，同样有「公网地址与连接设备」一栏）。
3. 使用公网 IP 时，需要在路由器 / 云服务器安全组把 `18768` 端口映射 / 放行到服务器电脑；使用域名时建议用带证书的 `https` 反向代理（如 `https://your.domain.com`）。
4. 电脑端启动软件后若出现「**无法连接服务器**」页面，可在该页面选择连接方式：**1. 自动**（本机内置服务端）/ **2. 内网直连**（自动搜索同一内网下的服务器并列出，选择后连接）/ **3. 公网连接**（手动填写服务器公网地址，可先点「测试连接」）。

### 用法 5：公网查找服务（多设备填同一个公网服务端地址，自动跨网络互相发现）

适合多台电脑 / 手机分布在不同网络、既不在同一局域网也没有 Tailscale 的情况：

1. 在一台有公网 IP 的服务器上运行「**FIREFLY-PublicServer-Setup.exe**」（本地/源码构建产物为「FIREFLY公网服务端安装.exe」，`public-server-installer/build.ps1` 构建，基于仓库里的 `public-server/` 源码）：双击后会自动从 GitHub / 国内镜像 / jsDelivr CDN 获取本仓库服务端源码（全部不可用时使用安装程序内置源码离线安装）、准备 Node.js（优先 npmmirror）、生成带随机访问密钥的 `config.json`、创建桌面「启动FIREFLY公网服务端.bat」、注册开机自启并放行 Windows 防火墙端口，安装完成后自动启动。
2. 在每台电脑的玩家页「**设置 → 公网查找服务**」和每台手机的 Hub「**设置 → 公网查找服务**」里填入同一个地址：`http://<服务器公网IP>:19000?key=<访问密钥>`，保存一次即可（电脑写入本地 `config.json`，手机写入本机配置）。
3. 所有填了同一地址的设备会自动出现在彼此的「设备」/「远程控制」列表里，可自动经公网服务端中转端口连接，无需 Tailscale、无需路由器端口映射到每台设备；服务器只需放行 TCP `19000-19999`。
4. 也可以继续使用「公网连接」方式连接在服务端控制台配置了单个公网地址的主机（见用法 4），两种公网方式可同时使用。

---

## 功能一览

| 功能 | 说明 |
| --- | --- |
| 游戏串流 | 电脑端采集游戏窗口客户区，H.264 编码，自适应码率，关键帧约 1.2 秒 |
| 远程控制电脑 | 采集整块物理 / 虚拟桌面，直接操作鼠标键盘，不启动也不结束任何程序 |
| 远程控制手机 | 手机作为被控端：实时画面（`/screen.jpg`）+ 触控 / 系统键 / 文本转发；支持多控制端并发、令牌校验、被踢下线 |
| 手机控制手机 | 专用页面 `/mobile`：整屏播放对方屏幕，轻点 / 滑动 / 长按 / 返回 / 主页 / 最近任务，支持声音回传与画质/帧率/连接方式设置 |
| 声音 | 电脑端默认使用虚拟声卡模式（VB-Audio Virtual Cable）：远程游戏时只把游戏声音转发给手机、主机不播放游戏声音、其它软件照常出声；远程控制时转发主机全部声音、主机照常出声。两种转发可分别在玩家端「设置 → 声音转发」开关，主机未检测到虚拟声卡时自动回退为 loopback 采集；手机被控时通过 `AudioPlaybackCapture` 内录手机声音传给控制端（需 Android 10+ 与录音权限） |
| 文件传输 | 电脑玩家端可上传/下载主机文件；电脑控制手机时把文件拖进控制页即可发送到手机（重名自动加 `(1)`），也可从手机页面下载文件 |
| 命令指示符 | 电脑端首页「设置 → 命令指示符」打开独立终端页面（CMD / PowerShell），只走 WebSocket 文本，不抓画面 |
| 远程开机 | 基于 Wake-on-LAN 智能选路：同局域网直发；跨网络自动找同一局域网内的 Tailscale 在线设备代为转发；手机 App 与电脑客户端都带「开启主机」按钮 |
| 桌面窗口 | 电脑端按物理屏 / 虚拟屏列出当前打开的软件窗口，可移动到另一块屏幕或结束进程（系统进程受保护） |
| 画面缩放 | 串流设置页可调 50%~400% 缩放，放大后用方向键平移；仅本地显示层缩放，不改变主机分辨率 |
| 游戏白名单 | 只有 `host/data/games.json` 中启用且路径真实存在的游戏才能被玩家启动 |
| 虚拟屏 | 配合 MttVDD 虚拟显示器把游戏放到虚拟屏，主屏仍可正常使用；远程控制「虚拟桌面」默认保持物理屏为主屏（物理桌面图标/窗口不动），可在玩家端「设置 → 虚拟桌面」开启把物理桌面图标移到虚拟屏显示；服务端启动/进入虚拟屏前会把虚拟屏的分辨率与缩放倍率自动对齐物理屏 |
| 输入 | 鼠标、键盘、手机虚拟键盘、文本粘贴、浏览器 Gamepad 手柄、触屏手势；支持按住/长按与多控制端并发 |
| UAC 协助 | 需要管理员权限的游戏弹 UAC 时，手机端也能看到并点击 |
| 多端 | 浏览器、Android APK、Electron 桌面客户端、手机端被控代理 |
| 网络 | 局域网、Tailscale、公网地址连接（http 公网 IP / https 域名，无需 Tailscale）、IPv6 直连 HTTPS（9443）、WebTransport（失败自动回退 WebSocket）、ADB 数据线转发（18772） |

---

## 项目结构

```text
.
├─ host/                          Windows 主机服务端（Node.js）
│  ├─ server.js                   入口：HTTP / WebSocket / WebTransport / API / 多端互联接口
│  ├─ lib/                        采集、窗口、显示器、输入、音频、UAC、虚拟 HID、WOL、终端、mesh 等
│  │  ├─ mesh.js                  多端互联：UDP 发现、Tailscale/ADB 探测、连接与令牌校验、远程接口
│  │  ├─ selfcert.js              纯 JS 生成自签 X.509 证书（无需 openssl）
│  │  ├─ capture.js / runtime.js  屏幕采集与游戏运行时
│  │  ├─ terminal.js / wol.js / wt.js / win.js / audio.js / audioroute.js / audioapproute.js / vhid.js / ...
│  ├─ audiocap/                   Electron 声音采集（虚拟声卡 CABLE Output / 回退 loopbackWithMute）
│  ├─ config.json                 运行配置（不提交，首次启动自动生成）
│  ├─ data/                       运行数据：games.json、device.json、日志、上传目录（不提交）
│  ├─ bin/ffmpeg.exe              需自行准备（不提交）
│  └─ certs/                      HTTPS / WebTransport 证书（不提交）
├─ web/                           玩家端静态页面 + 管理台
│  ├─ index.html                  玩家首页（游戏 / 远程控制 / 设置 / 在线设备）
│  ├─ admin.html                  本机管理台
│  ├─ static/                     app.js / mesh.js / admin.js / 样式 / 图标
│  └─ assets/                     封面与预览图
├─ client/                        Electron 桌面客户端（内置 host 服务）
│  ├─ main.js                     启动内置主机端、设置页、WOL、窗口管理
│  ├─ setup.html                  首次连接设置页
│  └─ package.json                electron-builder 配置
├─ android/                       Android App「FIREFLY 多端互联」
│  ├─ AndroidManifest.xml         包名 com.firefly.cloudplay.mesh，版本 2.0.0-mesh
│  ├─ build_apk.sh                不依赖 Gradle 的打包脚本（生成带转发 / 不带转发两个 APK）
│  ├─ java/com/firefly/cloudplay/mesh/
│  │  ├─ MainActivity.java        WebView 壳 + 原生桥（无障碍、录屏、录音权限、WOL、上传下载）
│  │  ├─ RemoteAgent.java         手机被控代理：HTTP :18770、UDP 18771 信标、画面/输入/上传/声音/Hub API
│  │  ├─ RemoteAgentService.java  前台服务（保活、通知）
│  │  ├─ CloudPlayAccessibilityService.java  无障碍服务（点击/滑动/按键/文本）
│  │  ├─ ScreenCapture.java       MediaProjection 屏幕采集
│  │  ├─ AudioCapture.java        AudioPlaybackCapture 手机内录
│  │  ├─ FileReceiver.java        接收控制端上传的文件（保存到「下载」）
│  │  ├─ RelayService.java        带转发版：监听 8765 替同局域网设备转发 WOL 包
│  │  └─ FireflyApp.java          崩溃留痕
│  └─ res/raw/
│     ├─ hub.html                 设备页 + 设置页 + 远程控制浮层（设备/设置/在线控制端/被控权限）
│     ├─ controller.html          电脑控制手机页（画面、键鼠/触屏、上传、声音、缩放）
│     ├─ mobile.html              手机控制手机专用页（整屏播放、手势、系统键、声音、设置下发）
│     └─ console.html             本机被控端控制台（令牌、在线控制端、远程开机）
├─ package.json                   根依赖
├─ README.md                      本文档
└─ LICENSE                        AGPL v3
```

---

## 端口一览

| 端口 | 协议 | 所在设备 | 用途 |
| --- | --- | --- | --- |
| 8765 | TCP | 电脑主机端 | HTTP、WebSocket、玩家页、管理台、多端互联 API |
| 8766 | UDP | 电脑主机端 | WebTransport（QUIC），可选，失败自动回退 WebSocket |
| 9443 | TCP | 电脑主机端 | 直连 HTTPS（自签证书），可选 |
| 18768 | TCP | 电脑桌面客户端（内置主机端） | 内置服务的 HTTP / WebSocket（与原版 8765 隔离，可共存） |
| 18769 | UDP | 电脑桌面客户端（内置主机端） | 内置服务的 WebTransport |
| 19443 | TCP | 电脑桌面客户端（内置主机端） | 内置服务的直连 HTTPS |
| 18770 | TCP | Android 手机端 | 被控代理 HTTP：设备信息、画面 `/screen.jpg`、输入 `/api/input`、声音 `/audio.pcm`、Hub API 等 |
| 18771 | UDP | 所有设备 | 多端互联广播信标（自动发现同局域网设备） |
| 18772 | TCP | 电脑（本机回环） | ADB 数据线控制手机时的本地转发端口（`adb forward`） |
| 8765 | TCP | Android（仅「带转发」APK） | 手机作为远程开机中继时的极简 HTTP 服务 |

---

## 环境要求

**电脑主机端**

- Windows 10 / 11 64 位
- Node.js **20 或更高**（推荐 22 LTS；WebTransport 需要 Node ≥ 20）
- FFmpeg（需要 `gdigrab`、`libx264`；推荐 static 单文件版，放到 `host/bin/ffmpeg.exe`）
- 管理员权限运行（输入注入、切换主屏、UAC 协助需要）
- 可选：Tailscale（外网访问 / HTTPS 证书）
- 可选：MttVDD 虚拟显示器驱动（虚拟屏功能）
- 可选：OpenUUYC 兼容虚拟 HID 驱动（更真实的键鼠输入，不装则回退 `SendInput`）

**玩家端**

- 任意现代浏览器（Chrome / Edge / Safari 较新版本）
- 或 Android 7.0+（手机 App）
- 或 Windows（Electron 桌面客户端）

**手机被控端（Android）**

- Android 7.0+ 可安装运行；手机内录声音需要 **Android 10+**
- 需要开启：无障碍服务（远程操作）、屏幕共享授权（远程画面）、录音权限（声音回传）
- 建议在系统里允许 App 自启动 / 后台运行（小米 HyperOS、华为 HarmonyOS 等默认会限制后台）

---

## 电脑主机端部署步骤

### 1. 克隆并安装依赖

```powershell
git clone https://github.com/firefly575/remote-desktop-pro.git
cd remote-desktop-pro

# 服务端依赖
npm install

# Electron 依赖：audiocap 也会复用这里的 electron.exe
cd client
npm install
cd ..
```

> `host/audiocap` 没有独立依赖，直接使用 `client/node_modules/electron/dist/electron.exe`。所以 **`client` 的 `npm install` 不能省**，否则没有声音。

### 2. 准备 FFmpeg

仓库不包含 `ffmpeg.exe`（体积大）。下载 Windows static 版本，放到：

```text
host\bin\ffmpeg.exe
```

要求支持 `gdigrab`、`libx264`。常见的 gyan.dev 或 BtbN 的 `ffmpeg-release-essentials` / `ffmpeg-master-latest-win64-gpl` 都可以。

### 3. 准备证书（可选）

不配置证书也能用：HTTP + WebSocket 正常工作，WebTransport 和 9443 HTTPS 会自动跳过。

要启用：

- **Tailscale HTTPS / WebTransport**：把 `tailscale cert <你的设备名>.<tailnet>.ts.net` 生成的证书放到 `host\certs\ts.crt` 和 `host\certs\ts.key`（或在 `config.json` 的 `wt.cert` / `wt.key` 指定路径）。
- **局域网 / IPv6 直连 HTTPS（9443）**：首次启动时若 `host\certs\direct.crt` / `direct.key` 不存在，服务端会用内置 `selfcert.js` 自动生成自签证书（无需 openssl）。

### 4. 启动服务端

**以管理员身份**打开 PowerShell：

```powershell
node host\server.js
```

启动成功后会打印玩家地址、管理台地址、Tailscale / 局域网 IP 和白名单路径。

- 玩家端：`http://127.0.0.1:8765/`
- 管理台：`http://127.0.0.1:8765/admin.html`（仅本机可访问）

### 5. 首次配置（务必修改默认凭据）

1. 打开管理台，设置**访问口令**（`accessKey`，强烈建议）。
2. 设置**控制电脑令牌**（`desktopAuth.token`，密码可留空）和**多端互联令牌**（`remote.controlToken`，默认 `1` 必须改）。
3. 在「游戏白名单」里添加游戏，或直接编辑 `host\data\games.json`（填真实绝对路径）。
4. 调整串流画质（分辨率 / 帧率 / 码率）。
5. 用手机或另一台电脑访问玩家端地址测试。

### 6. 放行防火墙（局域网 / 多端互联需要）

管理员 PowerShell：

```powershell
New-NetFirewallRule -DisplayName "FIREFLY TCP 8765" -Direction Inbound -Protocol TCP -LocalPort 8765 -Action Allow
New-NetFirewallRule -DisplayName "FIREFLY UDP 8766" -Direction Inbound -Protocol UDP -LocalPort 8766 -Action Allow
New-NetFirewallRule -DisplayName "FIREFLY TCP 9443" -Direction Inbound -Protocol TCP -LocalPort 9443 -Action Allow
New-NetFirewallRule -DisplayName "FIREFLY UDP 18771" -Direction Inbound -Protocol UDP -LocalPort 18771 -Action Allow
New-NetFirewallRule -DisplayName "FIREFLY TCP 18770" -Direction Inbound -Protocol TCP -LocalPort 18770 -Action Allow
# 桌面客户端版使用 18768 / 19443 端口（客户端启动时会自动放行，手动运行主机端时可一并添加）
New-NetFirewallRule -DisplayName "FIREFLY Mesh TCP 18768" -Direction Inbound -Protocol TCP -LocalPort 18768 -Action Allow
New-NetFirewallRule -DisplayName "FIREFLY Mesh TCP 19443" -Direction Inbound -Protocol TCP -LocalPort 19443 -Action Allow
```

> 同一局域网内使用不需要 Tailscale；Tailscale 仅用于跨网络访问，更推荐通过 Tailscale 访问而不是把端口直接映射到公网。

---

## 多端互联（Mesh）使用指南

### 设备发现与连接方式

- **自动发现（无需 Tailscale）**：所有打开软件的设备每 3 秒向 UDP `18771` 广播信标；同时电脑端和手机端都会**主动扫描本机所在的内网 /24 网段**（探测 `18768` / `8765` 电脑主机端口和 `18770` 手机代理端口），因此即使路由器不转发 UDP 广播、或设备没有安装 / 登录 Tailscale，只要在同一个局域网内也能自动出现在「设备」页。电脑端还会通过 ADB 数据线扫描发现 Android 设备；Tailscale 在线节点探测仅作为跨网络连接的补充。
- **防火墙**：桌面客户端启动时会自动添加 Windows 防火墙入站规则（TCP `18768` / `19443`、UDP `18771` / `18769`），确保手机端能直连和收到广播。若使用源码直接运行主机端，请按下方「放行防火墙」手动添加规则。
- **手动添加**：设备页「添加设备」填 `IP:端口`（手机 `18770`，电脑 `18768`），令牌填对方设置的控制令牌（默认 `1`，请改成自己的）。
- **连接线路**：Hub 设置 → 连接方式可选「自动（优先内网，否则 Tailscale）/ 内网直连 / Tailscale」；连上后浮层里可随时切换。
- **令牌**：电脑端在管理台 / `config.json` 的 `remote.controlToken` 设置；手机端在 `RemoteAgent` 偏好 `token` 中设置（默认 `1`）。**公开使用前一定要改掉默认令牌。**

### 手机端首次设置（被控权限）

打开手机 App → 底部 **设置** → **被控权限**：

| 项目 | 操作 | 用途 |
| --- | --- | --- |
| 远程服务 | 自动运行（通知栏「远程控制远程服务」） | 本机被控代理（:18770） |
| 无障碍 | 点「开启无障碍」→ 系统设置里打开「FIREFLY 多端互联」 | 远程点击、滑动、系统键、文本输入 |
| 屏幕共享 | 点「开启屏幕共享」→ 系统弹窗点「立即开始」 | 远程画面；每次重启/被系统回收后需重新授权 |
| 录音权限 | 点「申请录制音频权限」→ 点「允许」 | 被控时把手机声音传给控制端（Android 10+；不支持时显示「系统不支持」） |

> 被控期间通知栏会常驻一条前台服务通知，点它也可以快速重新开启屏幕共享。部分系统（小米 / 华为）需要在系统设置里允许 App 自启动、关闭电池优化，否则后台容易被杀。

### 手机控制手机

1. 控制手机打开 App → **设备** 页，找到被控手机卡片，点 **「远程控制该手机」**。
2. 打开 `/mobile` 专用页面：整屏播放对方屏幕，画面按比例居中，黑边不响应触控。
3. 操作方式：
   - 轻点 = 点击；
   - 拖动 = 滑动（带时长）；
   - 按住不动约 0.55 秒 = 长按；
   - 底部浮条按钮：**返回键 / 主页 / 最近 / 声音**（声音默认开启，播放对方手机媒体声音；播放时对方媒体音量会静音，关闭或断开后自动恢复）。
4. 浮层右上角 **⟳ 刷新** 重新加载；**⚙ 设置** 可修改：
   - 连接方式（自动 / 内网直连 / Tailscale）；
   - 画质（流畅 55/720、标准 70/960、高清 80/1280、超清 88/1600）；
   - 帧率（15 / 30 / 45 / 60）。
   画质 / 帧率保存后立即下发到正在播放的页面；连接方式改变会重新连接一次。
5. 对方未开启屏幕共享、令牌错误、被对方断开时，页面会显示提示并停止触控与声音。

### 电脑控制手机

1. 电脑打开玩家页（`http://127.0.0.1:8765/` 或桌面客户端），在「在线设备」里找到手机，点远程控制（电脑版控制页 `/controller`）。
2. 控制页显示手机画面，支持鼠标 / 触屏操作、键盘、文本发送、滚轮、画面缩放（百分比 `−/+/重置`，方向键平移）。
3. 把电脑上的文件**拖进控制页**即可发送到手机（保存到手机「下载」目录，重名自动加 `(1)`），页面显示上传进度。
4. 控制页的「声音」开关控制是否播放手机传回的声音（需要被控手机已授权录音并开启屏幕共享）。

### 手机控制电脑 / 远程玩游戏

- 手机 App 打开后默认进入「设备」页，不再自动跳转电脑页面；同一网络里有在线电脑时会显示在设备列表中，点击电脑卡片的「打开电脑玩家页」或「远程控制桌面」进入。
- 电脑玩家页包含 **游戏 / 远程控制 / 设置 / 在线设备**：启动白名单游戏、控制桌面、调画质/连接方式、远程开机等。
- 电脑端和手机端都可以作为被控端，界面一致。

### 远程开机（Wake-on-LAN）

- 电脑离线时，Android App 与电脑客户端的错误页提供「开启主机」按钮：同一局域网直接发 Magic Packet；不在同一局域网会自动找同一局域网内的 Tailscale 在线设备（PC 客户端 / 主机服务端 / 带转发 APK 手机）代为转发；都不在则提示「无设备和电脑在同一局域网」。
- 需要主板 BIOS 与网卡开启 Wake-on-LAN（通常有线网卡），并关闭 Windows「快速启动」；`powercfg /devicequery wake_armed` 能看到该网卡。
- 带转发的 APK 会在手机前台服务里监听 `8765` 端口提供中继接口，装「不带转发」版则只支持本机直发或经其他设备转发。

---

## 游戏白名单设置

白名单文件：**`host/data/games.json`**。管理台保存的也是这个文件。

只有同时满足以下条件的游戏才会出现在玩家首页：

1. `enabled` 为 `true`；
2. `exe` 指向的文件真实存在；
3. 玩家请求的 `id` 在白名单中。

### 用管理台添加

打开 `http://127.0.0.1:8765/admin.html`：

- **「+ 添加游戏」**：手动填写名称、程序路径、启动参数、工作目录、描述、封面。
- **「扫描文件夹添加」**：输入一个目录（例如 `D:\Games`，这是占位示例），最多向下扫描 3 层，勾选要加入的 `.exe`。
- **「保存白名单」**：写入 `host/data/games.json`，立即生效。

程序路径必须是**绝对路径**，例如：

```text
D:\Games\MyGame\MyGame.exe
```

### 直接编辑 games.json

适合配置管理台表单没有暴露的高级字段（`tokens`、`preExe`、`prePorts`、`preWaitMs`）。

```json
{
  "games": [
    {
      "id": "my-game",
      "name": "我的游戏",
      "exe": "D:\\Games\\MyGame\\MyGame.exe",
      "args": "-windowed -novid",
      "cwd": "D:\\Games\\MyGame",
      "desc": "示例游戏",
      "cover": "🎮",
      "tokens": "MyGame MyGame-Win64-Shipping",
      "preExe": "",
      "prePorts": [],
      "preWaitMs": 0,
      "enabled": true
    }
  ]
}
```

> 上面 `D:\Games\...` 全部是占位路径，请替换为自己电脑上的真实路径。JSON 里 Windows 路径的反斜杠必须写成 `\\`。改完后重启服务端，或在管理台重新保存一次白名单。

### 字段说明

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `id` | 是 | 唯一标识，只能包含字母、数字、`_`、`-`，最长 40；重复会自动重新生成 |
| `name` | 是 | 玩家端显示名称，最长 80 |
| `exe` | 是 | **绝对路径**。支持 `.exe`、`.bat`、`.cmd`、`.url`（Steam 快捷方式） |
| `args` | 否 | 启动参数，带空格的参数用双引号/单引号包起来 |
| `cwd` | 否 | 工作目录；留空则使用 `exe` 所在目录 |
| `desc` | 否 | 描述文字，最长 300 |
| `cover` | 否 | 封面：emoji（如 `🎮`）或图片路径（如 `/assets/my-game.webp`） |
| `tokens` | 否 | 额外的窗口/进程匹配关键词，空格或逗号分隔，用于「启动器拉起游戏本体」的情况 |
| `preExe` | 否 | 前置启动脚本/程序（如私服启动器），必须是绝对路径 |
| `prePorts` | 否 | 前置服务需要监听的端口数组，例如 `[27015, 27016]` |
| `preWaitMs` | 否 | 等待前置服务就绪的最长时间，0–180000 毫秒 |
| `enabled` | 否 | 默认 `true`；设为 `false` 后玩家看不到 |

### 路径与启动规则

- `exe` 必须是绝对路径，服务端会校验；相对路径会被拒绝。
- `.bat` / `.cmd` 会在新的控制台窗口中运行；`.url` 交给 Windows Shell 处理（Steam 快捷方式）。
- 如果 `exe` 是启动器（名字包含 `launcher` / `启动器`），服务端会等待游戏本体窗口出现；本体不在启动器子进程树里时用 `tokens` 指定窗口标题或 exe 名。
- `preExe` + `prePorts` 用于私服：如果 `prePorts` 最后一个端口已在监听就跳过 `preExe`，否则先启动 `preExe`，等端口就绪后再启动游戏本体。

### 游戏模式采集的是哪块屏幕

- **物理桌面（`target=physical`）**：游戏在物理显示器上启动，采集游戏窗口客户区（不含标题栏和边框）。
- **虚拟桌面（`target=virtual`）**：需要主机已安装 MttVDD 虚拟显示器。服务端先把虚拟屏设为主屏让游戏在虚拟屏启动，窗口出现后把主屏还给物理屏，游戏继续留在虚拟屏；采集虚拟屏上的游戏窗口区域。远程控制「虚拟桌面」时默认保持物理屏为主屏、不移动物理桌面图标（物理桌面图标和窗口完全不动，虚拟屏只显示壁纸和副屏任务栏）；在玩家端「设置 → 虚拟桌面」开启「图标移到虚拟屏」后，远程控制期间会把虚拟屏临时切为主屏，由 Windows 原生在虚拟屏绘制桌面图标和任务栏，退出或断开后自动恢复。
- 请让游戏窗口保持可见、不要最小化；服务端会尝试把游戏窗口置前。

---

## 屏幕采集与画质

### 采集引擎

`host/config.json` 的 `stream.captureEngine`：

| 值 | 行为 |
| --- | --- |
| `auto`（默认） | 优先 `gdigrab`；`ddagrab` 只在显式指定时使用，兼容性最好 |
| `gdigrab` | 强制 CPU GDI 抓屏，稳定、兼容性好，CPU 占用略高 |
| `ddagrab` | DXGI Desktop Duplication（GPU），部分机器 GPU→CPU 回读较慢；失败自动回退 `gdigrab` |

### 输出分辨率 / 帧率 / 码率

在管理台「串流画质」或玩家端设置里修改：

- 分辨率：`960×540` / `1280×720` / `1600×900` / `1920×1080`
- 帧率：`24` / `30` / `45` / `60`
- 码率上限：`1000–15000 kbps`
- 主机光标：建议关闭，玩家端会显示本地指针，叠加主机指针容易双指针/闪烁。

玩家端修改会写回 `host/config.json` 并实时生效；高延迟链路下服务端会自动降低码率。

### 采集区域总结

| 模式 | 采集区域 |
| --- | --- |
| 游戏 · 物理桌面 | 游戏窗口客户区（屏幕坐标） |
| 游戏 · 虚拟桌面 | 虚拟屏上的游戏窗口客户区 |
| 远程控制 · 物理桌面 | 物理桌面整屏 |
| 远程控制 · 虚拟桌面 | 虚拟桌面整屏（默认保持物理屏为主屏、不移动物理桌面图标；设置页开启「图标移到虚拟屏」时虚拟屏临时切为主屏以显示原生桌面图标和任务栏） |

> `stream.width/height` 是**编码输出**尺寸，不是采集尺寸。采集按窗口/屏幕原始大小抓取，再由 FFmpeg 缩放到输出尺寸。

---

## 配置文件说明

`host/config.json`（首次启动不存在时会用默认值生成；**该文件不提交到仓库**）：

```json
{
  "port": 8765,
  "httpsPort": 9443,
  "bind": "0.0.0.0",
  "accessKey": "",
  "uploadDir": "",
  "stream": {
    "width": 1280,
    "height": 720,
    "fps": 30,
    "bitrate": 6000,
    "cursor": true,
    "captureEngine": "auto"
  },
  "desktopAuth": {
    "enabled": true,
    "token": "请改成只有你知道的令牌",
    "password": ""
  },
  "wt": {
    "enabled": true,
    "port": 8766,
    "cert": "",
    "key": ""
  },
  "input": {
    "coalesce": true,
    "datagram": true,
    "rectCacheMs": 1000
  },
  "desktop": {
    "iconsToVirtual": false
  },
  "audio": {
    "enabled": true,
    "mode": "vbcable",
    "bitrate": 64000,
    "forwardGame": true,
    "forwardDesktop": true,
    "wsPort": 0
  },
  "terminal": {
    "enabled": true,
    "allowCmd": true,
    "allowPowerShell": true,
    "cwd": "",
    "maxSessions": 4,
    "idleTimeoutMs": 900000
  },
  "wol": {
    "enabled": true,
    "mac": "",
    "broadcast": "",
    "port": 9,
    "relay": true
  },
  "remote": {
    "enabled": true,
    "deviceName": "",
    "controlToken": "请改成只有你知道的令牌",
    "agentPort": 18770,
    "adbPath": "",
    "beaconPort": 18771
  }
}
```

| 字段 | 说明 |
| --- | --- |
| `port` | HTTP/WS 端口，默认 8765 |
| `httpsPort` | 直连 HTTPS 端口，默认 9443（桌面客户端内置服务覆盖为 19443） |
| `bind` | 监听地址，默认 `0.0.0.0`；只想本机用可改 `127.0.0.1` |
| `accessKey` | 玩家访问口令；**留空 = 不校验**。本机访问自动跳过，其他设备需输入口令 |
| `uploadDir` | 玩家上传文件的保存目录；留空 = `<用户目录>\Downloads\CloudPlayUploads`，可改成任意绝对路径（示例 `D:/download` 为占位） |
| `stream.width/height/fps/bitrate/cursor/captureEngine` | 输出分辨率、帧率、码率上限、是否叠加主机光标、采集引擎 |
| `desktopAuth.enabled/token/password` | 「控制电脑」独立验证；`password` 留空只校验令牌 |
| `wt.enabled/port/cert/key` | WebTransport 开关、UDP 端口、证书路径；无证书自动回退 WebSocket |
| `input.coalesce/datagram/rectCacheMs` | 输入低延迟优化 |
| `desktop.iconsToVirtual` | 远程控制「虚拟桌面」期间是否把物理桌面图标移到虚拟屏显示（玩家端「设置 → 虚拟桌面」可切换，接口 `GET/POST /api/desktop`）。`false`（默认）= 物理屏保持主屏，物理桌面图标/窗口不动，虚拟屏只显示壁纸和副屏任务栏；`true` = 远程控制期间把虚拟屏临时切为主屏，由 Windows 原生在虚拟屏绘制桌面图标与任务栏，退出/断开后自动恢复物理屏为主屏 |
| `audio.enabled/mode/bitrate/forwardGame/forwardDesktop/wsPort` | 主机声音转发（Opus）：`mode` 默认 `vbcable`（虚拟声卡路由）；`forwardGame` 控制远程游戏时是否转发游戏声音（主机不播放游戏声音），`forwardDesktop` 控制远程控制时是否转发主机全部声音（主机照常出声）；玩家端「设置 → 声音转发」可即时切换（接口 `GET/POST /api/audio`） |
| `terminal.enabled/allowCmd/allowPowerShell/cwd/maxSessions/idleTimeoutMs` | 命令指示符终端开关、允许的 shell、起始目录、并发数、空闲超时 |
| `wol.enabled/mac/broadcast/port/relay` | 远程开机：目标 MAC / 广播地址（留空自动探测）、UDP 端口、是否允许作为中继 |
| `remote.enabled` | 是否启用多端互联（设备发现、远程控制/游戏协调） |
| `remote.deviceName` | 设备显示名，留空用主机名 |
| `remote.controlToken` | 多端互联统一令牌，**默认 `1`，务必修改**；电脑端控制电脑/手机都校验它 |
| `remote.agentPort` / `remote.beaconPort` | 手机被控代理端口 / UDP 发现端口，默认 18770 / 18771（一般不用改） |
| `remote.adbPath` | `adb.exe` 路径，留空自动从 `PATH` / SDK 探测 |
| `uac.remote` | 可选，`false` 关闭自动把 UAC 弹窗切到普通桌面 |

---

## 网络访问方式

### 局域网

玩家和主机在同一局域网时，直接访问：

```text
http://<主机局域网IP>:8765/
```

例如 `http://192.168.1.10:8765/`（示例地址，请换成你自己的主机 IP）。页面会自动跳到该 IP 的 HTTPS 直连端口（9443，自签证书），不经过 Tailscale。

**内网优先自动切换**：通过 Tailscale 域名打开玩家端时，服务端会在 `/api/ping` 下发本机局域网地址（`lanUrls`）。玩家端探测到内网可达后会自动切到 `https://<主机局域网IP>:9443/` 直连（设置面板「连接方式」显示「当前：内网直连」），离开同一 Wi-Fi 时自动回退到 Tailscale。也可以在设置 → 连接方式里手动选择「自动 / 内网直连 / Tailscale」。

### Tailscale（推荐远程使用）

主机和玩家设备都加入同一个 Tailscale 网络后：

```powershell
tailscale up
tailscale serve --bg 8765
```

服务端会自动检测 `tailscale serve` 配置，在管理台生成 HTTPS 地址和二维码。也可以直接访问：

```text
http://<主机Tailscale IP>:8765/
```

如果要启用 WebTransport，需要 Tailscale 证书：

```powershell
tailscale cert <设备名>.<tailnet>.ts.net
# 把生成的 .crt / .key 放到 host/certs/ts.crt 和 host/certs/ts.key
```

### IPv6 / 直连 HTTPS

服务端会在 `9443` 启动一个自签 HTTPS 服务（`host/certs/direct.crt|key`，首次启动自动生成）。适合主机和玩家都有公网 IPv6 的场景：

```text
https://[<主机IPv6>]:9443/
```

自签证书需要玩家端手动信任；更推荐 Tailscale，避免证书和防火墙问题。

### WebTransport

- 需要 `host/certs/ts.crt|key`，且证书 DNS 名与访问域名一致。
- 需要放行 UDP 8766。
- 启动失败、证书缺失或客户端不支持时，前端会自动回退 WebSocket，不影响使用。

---

## 管理台

地址：`http://127.0.0.1:8765/admin.html`（也支持 `/admin`）。**只能在本机 `127.0.0.1` 打开**，远程访问会被拒绝。

管理台可以：

- 查看服务运行时长、当前游戏、在线玩家、当前模式、采集源、编码帧率；
- 添加 / 编辑 / 删除 / 启用游戏白名单，扫描文件夹批量添加；
- 调整分辨率、帧率、码率、主机光标；
- 设置玩家访问口令；
- 设置「控制电脑」开关、令牌、可选密码；
- 设置「命令指示符」开关、允许的 shell（CMD / PowerShell）、起始目录、最大并发会话数、空闲超时；
- 设置「远程开机」开关、目标 MAC、广播地址、UDP 端口，一键填入检测到的主机网卡，并可发送测试唤醒包；
- 设置多端互联设备名 / 控制令牌（`remote.controlToken`）；
- 查看运行日志、生成玩家入口二维码、诊断开关（虚拟 HID 启停）。

---

## 客户端

### 浏览器

直接用手机/电脑浏览器打开玩家地址即可，无需安装。

### Android App（FIREFLY 多端互联）

- 源码在 `android/`，打包脚本 `android/build_apk.sh` 不依赖 Gradle，一次生成两个变体：
  - `android/dist/FIREFLY-Mesh-带转发.apk`：含「局域网远程开机中继转发」（手机前台服务监听 8765）；
  - `android/dist/FIREFLY-Mesh-不带转发.apk`：不含中继转发（仍支持同局域网直发与经其他设备转发）。
- 包名 `com.firefly.cloudplay.mesh`，应用名「FIREFLY 多端互联」，最低 Android 7.0（API 24），targetSdk 34；可与旧版 FIREFLY 共存。
- 需要：Android SDK（build-tools 36.0.0、platform android-35）、JDK 17+。
- 在 `android/build.local.env` 中填写**你自己的本机路径与密码**（该文件已被 `.gitignore` 忽略，**不要提交**）：

```bash
ANDROID_SDK="D:/Android/Sdk"
JAVA_HOME="C:/Program Files/Java/jdk-17"
FIREFLY_KS_PASS="你自己的签名密码"
```

不填时会退回脚本里的占位路径 `C:/Android/Sdk`、`C:/Program Files/Java/jdk-17` 和占位密码 `change-this-signing-password`，需要按实际环境修改或写入上面的本地文件。

```bash
bash android/build_apk.sh            # 构建两个 APK 到 android/dist/
bash android/build_apk.sh --install  # 构建后通过 adb 安装「不带转发」版到已连接手机
```

> `android/firefly.keystore` 未提交到仓库（已列入 `.gitignore`）；首次构建时脚本会用 `FIREFLY_KS_PASS` 自动生成。请务必把它改成一个自己的密码（默认值只是占位符）。

### Electron 桌面客户端（远程控制 多端互联）

- 源码在 `client/`，内置 `host/` 与 `web/`，启动后本机同时作为主机端（端口 18768 / 19443 / 18769）和玩家端。
- 首次启动填写主机地址；连不上时会进入连接设置页，可改地址，或在已缓存主机网卡信息后点「开启主机」通过 Wake-on-LAN 唤醒主机。
- 自行构建：

```powershell
cd client
npm install
npm start          # 开发运行
npm run dist       # 打包便携版 exe 到 client/dist（输出名：远程控制-多端互联版-1.0.0.exe）
```

- 打包配置为 `requestedExecutionLevel: requireAdministrator`，Windows 启动会弹 UAC 提权（输入注入与桌面控制需要）。
- 打包会带上 `host/`、`web/` 与 `node_modules`，但**不包含** `host/config.json`、`host/certs`、`host/data/*`（首次运行自动生成）。

---

## 开机自启

仓库提供 `host/install_autostart.ps1`，会注册计划任务 `FIREFLY-CloudPlay-Server`：

- 当前用户登录后 5 秒启动；
- 以最高权限运行，不弹 UAC；
- 隐藏窗口运行 `host/autostart_server.vbs`；
- 日志写入 `host/logs/server.log`；
- 异常退出后最多重试 3 次。

```powershell
# 管理员 PowerShell
powershell -ExecutionPolicy Bypass -File host\install_autostart.ps1
```

卸载：`powershell -ExecutionPolicy Bypass -File host\uninstall_autostart.ps1`。

> 如果 Node 不在 `C:\Program Files\nodejs\node.exe`，请先修改 `host/autostart_server.vbs` 里的 `nodeExe`（这是占位默认路径）。

---

## 开发与构建

### 电脑主机端

```powershell
npm install
node host\server.js
```

依赖：`ws`、`qrcode`、`koffi`、`@fails-components/webtransport`（见 `package.json`）。

### 电脑桌面客户端

见 [Electron 桌面客户端](#electron-桌面客户端远程控制-多端互联)。

### Android App

见 [Android App（FIREFLY 多端互联）](#android-appfirefly-多端互联)。构建环境变量占位符见 `android/build.local.env` 说明。

---

## 常见问题排查

| 现象 | 可能原因与处理 |
| --- | --- |
| 电脑端启动即退出 / 报端口占用 | 8765 被其它程序占用；或旧版服务还在运行。关闭旧进程，或改 `config.json` 的 `port` |
| 游戏列表为空 / 启动失败 | `host/data/games.json` 里 `exe` 路径不是本机真实绝对路径，或文件不存在；在管理台重新添加 |
| 游戏模式黑屏 / 推流失败 | 缺少 `host/bin/ffmpeg.exe`，或 ffmpeg 不支持 `gdigrab` / `libx264`；看 `host/logs/server.log` |
| 手机找不到电脑 / 找不到另一台手机 | 不在同一局域网或 Tailscale；检查 Windows 防火墙 UDP 18771 / TCP 8765；可手动「添加设备」填 `IP:端口` |
| 手机被控没有画面 | 被控手机没有授权屏幕共享（通知栏点「远程控制远程服务」→ 开启屏幕共享）；每次重启 App 后需重新授权 |
| 手机被控不能点击 / 滑动 | 被控手机无障碍服务没开；到 设置 → 无障碍 打开「FIREFLY 多端互联」 |
| 控制端听不到手机声音 | 被控手机未授权录音权限（设置 → 被控权限 → 申请录制音频权限）；Android 10 以下不支持内录；被采集应用禁止内录（DRM / `allowAudioPlaybackCapture=false`）时会无声 |
| 手机控制手机底部键条挡住画面 | 键条已压缩为约 34px 高、半透明；仍可点击画面黑边或使用对方系统导航 |
| 手机 App 后台被杀 / 闪退 | 小米 / 华为等系统限制后台：允许自启动、关闭电池优化；Android 14+ 后台拉起应用可能被系统限制 |
| 控制端提示「令牌错误」 | 两端令牌不一致：默认 `1`，请在电脑管理台 / 手机设置里统一改成自己的令牌 |
| 打 APK 失败 | 没配置 `android/build.local.env`，或 SDK / JDK 路径不是本机真实路径；需 build-tools 36.0.0 + platform android-35 |
| 桌面客户端打包后没有声音 | 需要先在 `client/` 执行 `npm install`（audiocap 复用 `client/node_modules/electron`），并确认主机已安装 VB-Audio Virtual Cable（未检测到时会回退为 loopback 采集） |
| 远程开机失败 | BIOS / 网卡未开 WOL、Windows 快速启动未关、发包设备与主机不在同一广播域；看提示是「本机直发」还是「经某设备转发」 |

---

## 安全注意事项

- **不要使用默认令牌 `1` 和空口令对外提供服务。** 首次部署后立刻修改 `accessKey`、`desktopAuth.token`、`remote.controlToken`，并给手机被控端设置自己的令牌。
- 不要把 8765 / 9443 / 18768 / 18770 等端口直接暴露到公网；推荐通过 Tailscale 组网访问，并开启系统防火墙。
- 命令指示符终端以服务端当前用户权限运行，能执行该用户能执行的任意命令；不需要时在管理台关闭（`terminal.enabled=false`）。
- 文件上传目录、游戏白名单、`config.json`、证书私钥、签名 keystore、`build.local.env` 都属于敏感数据，**不要提交到公开仓库**（已在 `.gitignore` 中忽略）。
- 远程控制手机需要对方明确授权（无障碍 + 屏幕共享 + 录音权限），请只控制自己或已获授权的设备。
- 本软件按 AGPL v3 发布，按许可证要求分发修改版时需同时提供对应源码。

---

## 许可证

GNU Affero General Public License v3.0，详见 `LICENSE`。
