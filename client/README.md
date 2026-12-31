# client

Windows 桌面客户端（Electron 便携版，产品名“远程控制 多端互联”）。

- 启动后内置主机端服务（默认 18768 / 19443 端口），同时作为控制端和被控端
- 内置玩家页与连接设置页，支持内网、Tailscale、公网连接
- 构建：先执行 `npm install`，再执行 `npm run dist`，产物输出到 `client/dist/`
