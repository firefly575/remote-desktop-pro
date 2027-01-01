# FIREFLY 公网服务端

公网查找/中转服务端源码（Node.js）：用于在没有 Tailscale、设备不在同一局域网时，通过一台有公网 IP 的服务器让多台设备互相发现并中转连接。

## 部署

1. 在 Windows 服务器上双击 `FIREFLY公网服务端安装.exe`（由 `public-server-installer` 构建）：
   - 自动从 GitHub 下载本目录的源码到 `%LOCALAPPDATA%\FireflyPublicServer`；GitHub 无法访问时会自动切换 gh-proxy / ghproxy 镜像，以及 jsDelivr CDN 逐文件下载，全部失败时使用安装程序内置源码离线安装
   - 自动准备便携版 Node.js（如系统已安装 `node` 也可直接使用）
   - 在 `%LOCALAPPDATA%\FireflyPublicServer\config.json` 生成配置文件（含随机 `accessKey`）
   - 在桌面创建「启动FIREFLY公网服务端.bat」，并在当前用户“启动”文件夹注册开机自启
   - 自动添加 Windows 防火墙入站规则（TCP 19000-19999）
   - 安装完成后立即启动服务
2. 手动启动/查看日志：双击桌面「启动FIREFLY公网服务端.bat」。
3. 服务器需要放行 TCP `19000`（API）、`19001`（设备隧道）、`19100-19999`（设备转发端口）。如使用云服务器，请在安全组中也放行这些端口（也可以在 `config.json` 中修改端口范围）。

## 配置 `config.json`

| 字段 | 默认值 | 说明 |
| --- | --- | --- |
| `apiPort` | `19000` | HTTP API 端口（设备注册、设备列表） |
| `tunnelPort` | `19001` | 设备反向隧道端口 |
| `relayPortStart` / `relayPortEnd` | `19100` / `19999` | 每台在线设备分配的 TCP 转发端口范围 |
| `accessKey` | 安装时随机生成 | 访问密钥；客户端地址里带 `?key=密钥`；留空表示不校验 |
| `deviceTtlMs` | `15000` | 设备多久没有心跳视为离线 |

## 客户端填写

在电脑端「设置 → 公网查找服务」或手机端 Hub「设置 → 公网查找服务」中填入：

```
http://<服务器公网IP>:19000?key=<accessKey>
```

保存后会写入各自本地的用户配置文件（电脑端 `config.json` 的 `remote.publicServer`，手机端 SharedPreferences 的 `public_server`），以后无需重复填写。

所有填入同一个公网服务地址的设备，都会在彼此的设备列表里显示，并可通过公网转发端口进行远程控制 / 远程游戏，不需要安装 Tailscale。
