'use strict';
/**
 * FIREFLY 多端互联 · 公网服务端
 *
 * 作用：让不在同一局域网、也没有 Tailscale 的设备通过一台有公网 IP 的服务器互相发现并建立连接。
 * 只需要 Node.js 标准库，无第三方依赖。
 *
 * 端口：
 *   apiPort     (默认 19000)  HTTP API：设备注册 / 心跳 / 获取同一公网服务下的在线设备列表
 *   tunnelPort  (默认 19001)  设备反向隧道：设备主动连出，无需公网入站到设备
 *   relayPortStart ~ relayPortEnd (默认 19100-19999) 每台在线设备临时分配的 TCP 转发端口（HTTP / HTTPS 原样透传）
 *
 * 工作流程：
 *   1. 设备（电脑端或手机端）把公网地址（例如 http://1.2.3.4:19000?key=abcd1234）填入设置并保存到本地配置。
 *   2. 设备每 5 秒调用 POST /api/register 上报自己，服务端分配公网转发端口并返回同一服务下的其它在线设备。
 *   3. 设备同时通过 tunnelPort 建立一条 CTRL 控制长连接；控制端访问某设备分配的公网端口时，
 *      服务端向被控设备发送 OPEN，被控设备再连回 DATA 连接并连到本机对应服务端口，服务端在两者之间原样转发 TCP 字节。
 *   4. 因为是 TCP 原样透传，HTTP、WebSocket、HTTPS（自签证书）都可直接使用。
 */
const http = require('http');
const net = require('net');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const VERSION = '1.0.0';
const CONFIG_FILE = process.env.FIREFLY_PUBLIC_CONFIG || path.join(__dirname, 'config.json');

function log(...args) {
  const ts = new Date().toLocaleString('zh-CN', { hour12: false });
  console.log(`[${ts}]`, ...args);
}

function randKey(len) {
  const chars = 'abcdefghjkmnpqrstuvwxyz23456789';
  const buf = crypto.randomBytes(len || 8);
  let out = '';
  for (let i = 0; i < buf.length; i++) out += chars[buf[i] % chars.length];
  return out;
}

function defaultConfig() {
  return {
    name: 'FIREFLY 公网服务端',
    apiPort: 19000,
    tunnelPort: 19001,
    relayPortStart: 19100,
    relayPortEnd: 19999,
    accessKey: '',
    deviceTtlMs: 15000,
  };
}

function loadConfig() {
  const cfg = defaultConfig();
  let exists = false;
  try {
    if (fs.existsSync(CONFIG_FILE)) {
      const raw = JSON.parse(fs.readFileSync(CONFIG_FILE, 'utf8'));
      Object.assign(cfg, raw || {});
      exists = true;
    }
  } catch (err) {
    log('读取 config.json 失败，使用默认配置:', err.message);
  }
  // 没有配置文件：自动生成一份并附带随机访问密钥，避免公网裸奔
  if (!exists) {
    cfg.accessKey = randKey(8);
    try {
      fs.mkdirSync(path.dirname(CONFIG_FILE), { recursive: true });
      fs.writeFileSync(CONFIG_FILE, JSON.stringify(cfg, null, 2), 'utf8');
      log(`已生成配置文件 ${CONFIG_FILE}，访问密钥 accessKey=${cfg.accessKey}`);
    } catch (err) {
      log('写入 config.json 失败:', err.message);
    }
  }
  cfg.apiPort = Number(cfg.apiPort) || 19000;
  cfg.tunnelPort = Number(cfg.tunnelPort) || 19001;
  cfg.relayPortStart = Number(cfg.relayPortStart) || 19100;
  cfg.relayPortEnd = Number(cfg.relayPortEnd) || 19999;
  cfg.deviceTtlMs = Number(cfg.deviceTtlMs) || 15000;
  if (cfg.relayPortEnd < cfg.relayPortStart) cfg.relayPortEnd = cfg.relayPortStart + 500;
  cfg.accessKey = String(cfg.accessKey == null ? '' : cfg.accessKey).trim();
  return cfg;
}

const config = loadConfig();
const devices = new Map(); // id -> device record
const usedPorts = new Set(); // 已分配给设备的转发端口
const relayListeners = new Map(); // port -> net.Server
const controlSockets = new Map(); // deviceId -> net.Socket
const pending = new Map(); // connId -> { client, deviceId, service, timer }
let connSeq = 0;

function keyOk(key) {
  if (!config.accessKey) return true;
  const given = String(key || '').trim();
  if (!given) return false;
  try {
    const a = Buffer.from(given);
    const b = Buffer.from(config.accessKey);
    return a.length === b.length && crypto.timingSafeEqual(a, b);
  } catch (_) {
    return given === config.accessKey;
  }
}

function deviceOnline(dev) {
  return !!dev && (Date.now() - Number(dev.lastSeen || 0) <= config.deviceTtlMs);
}

function cleanIpList(v) {
  const out = [];
  if (Array.isArray(v)) {
    for (const x of v) {
      const ip = String(x || '').trim();
      if (ip && /^[0-9a-fA-F:.]+$/.test(ip) && !out.includes(ip)) out.push(ip);
    }
  }
  return out.slice(0, 12);
}

function cleanGames(v) {
  const out = [];
  if (Array.isArray(v)) {
    for (const g of v.slice(0, 80)) {
      if (!g || typeof g !== 'object') continue;
      out.push({
        id: String(g.id || '').slice(0, 64),
        name: String(g.name || '').slice(0, 80),
        enabled: g.enabled !== false,
      });
    }
  }
  return out;
}

function publicDevice(dev) {
  return {
    id: dev.id,
    name: dev.name,
    kind: dev.kind,
    http_port: dev.httpPort || 0,
    https_port: dev.httpsPort || 0,
    agent_port: dev.agentPort || 0,
    ports: { http: dev.ports.http || 0, https: dev.ports.https || 0 },
    lan_ips: dev.lan_ips || [],
    tailscale_ips: dev.tailscale_ips || [],
    games: dev.games || [],
    last_seen: dev.lastSeen || 0,
  };
}

function onlineDeviceList(excludeId) {
  const now = Date.now();
  const out = [];
  for (const dev of devices.values()) {
    if (excludeId && dev.id === excludeId) continue;
    if (now - Number(dev.lastSeen || 0) > config.deviceTtlMs) continue;
    out.push(publicDevice(dev));
  }
  out.sort((a, b) => String(a.name).localeCompare(String(b.name)));
  return out;
}

function allocPort() {
  for (let p = config.relayPortStart; p <= config.relayPortEnd; p++) {
    if (!usedPorts.has(p) && !relayListeners.has(p)) {
      usedPorts.add(p);
      return p;
    }
  }
  return 0;
}

function ensureRelayListener(port, deviceId, service) {
  if (!port || relayListeners.has(port)) return;
  const srv = net.createServer((client) => {
    handleRelayClient(client, deviceId, service);
  });
  srv.on('error', (err) => {
    log(`转发端口 ${port} 监听失败: ${err.message}`);
    relayListeners.delete(port);
    usedPorts.delete(port);
    const dev = devices.get(deviceId);
    if (dev && dev.ports && dev.ports[service] === port) dev.ports[service] = 0;
  });
  srv.listen(port, '0.0.0.0', () => {
    log(`[relay] ${deviceId} ${service} 公网转发端口 ${port} 已监听`);
  });
  relayListeners.set(port, srv);
}

function ensureDevicePorts(dev, wantHttps) {
  if (!dev.ports) dev.ports = { http: 0, https: 0 };
  if (!dev.ports.http) {
    const p = allocPort();
    if (p) { dev.ports.http = p; ensureRelayListener(p, dev.id, 'http'); }
  }
  if (wantHttps && !dev.ports.https) {
    const p = allocPort();
    if (p) { dev.ports.https = p; ensureRelayListener(p, dev.id, 'https'); }
  }
  if (!wantHttps && dev.ports.https) {
    // 设备关闭了 HTTPS 服务：释放旧的 HTTPS 转发端口
    const old = dev.ports.https;
    const srv = relayListeners.get(old);
    if (srv) { try { srv.close(); } catch (_) { /* ignore */ } relayListeners.delete(old); }
    usedPorts.delete(old);
    dev.ports.https = 0;
  }
}

function handleRelayClient(client, deviceId, service) {
  try { client.pause(); } catch (_) { /* ignore */ }
  const dev = devices.get(deviceId);
  const ctrl = controlSockets.get(deviceId);
  if (!dev || !deviceOnline(dev) || !ctrl || ctrl.destroyed) {
    try { client.destroy(); } catch (_) { /* ignore */ }
    return;
  }
  const connId = `c${++connSeq}-${crypto.randomBytes(4).toString('hex')}`;
  const entry = { client, deviceId, service, timer: null };
  entry.timer = setTimeout(() => {
    if (pending.delete(connId)) {
      log(`[relay] ${deviceId} ${service} 等待设备数据连接超时 (${connId})`);
      try { client.destroy(); } catch (_) { /* ignore */ }
    }
  }, 15000);
  pending.set(connId, entry);
  client.on('error', () => { /* ignore */ });
  client.on('close', () => {
    if (pending.has(connId)) {
      clearTimeout(entry.timer);
      pending.delete(connId);
    }
  });
  try {
    ctrl.write(`OPEN ${connId} ${service}\n`);
  } catch (err) {
    clearTimeout(entry.timer);
    pending.delete(connId);
    try { client.destroy(); } catch (_) { /* ignore */ }
  }
}

function handleTunnelSocket(sock) {
  sock.setNoDelay(true);
  let buf = Buffer.alloc(0);
  let done = false;
  const timer = setTimeout(() => {
    if (!done) { done = true; try { sock.destroy(); } catch (_) { /* ignore */ } }
  }, 8000);

  function cleanupHeaderListener() {
    clearTimeout(timer);
    sock.removeListener('data', onData);
  }

  function onData(chunk) {
    if (done) return;
    buf = Buffer.concat([buf, chunk]);
    const idx = buf.indexOf(0x0a); // '\n'
    if (idx < 0) {
      if (buf.length > 512) { done = true; cleanupHeaderListener(); sock.destroy(); }
      return;
    }
    const line = buf.slice(0, idx).toString('utf8').replace(/\r$/, '');
    const rest = buf.slice(idx + 1);
    const parts = line.split(' ');
    const cmd = parts[0] || '';
    done = true;
    cleanupHeaderListener();
    if (cmd === 'CTRL') {
      const deviceId = parts[1] || '';
      const key = parts[2] || '';
      if (!deviceId || !keyOk(key)) {
        try { sock.end('ERR key\n'); } catch (_) { /* ignore */ }
        return;
      }
      const old = controlSockets.get(deviceId);
      if (old && old !== sock) { try { old.destroy(); } catch (_) { /* ignore */ } }
      controlSockets.set(deviceId, sock);
      const dev = devices.get(deviceId);
      if (dev) dev.lastSeen = Date.now();
      log(`[tunnel] 设备控制连接已建立: ${deviceId} (${dev ? dev.name : '未注册'})`);
      try { sock.write('OK\n'); } catch (_) { /* ignore */ }
      sock.on('data', (d) => {
        // 只处理设备的文本心跳；忽略无法解析的控制行
        const s = d.toString('utf8');
        if (s.includes('PING')) { try { sock.write('PONG\n'); } catch (_) { /* ignore */ } }
      });
      sock.on('close', () => {
        if (controlSockets.get(deviceId) === sock) {
          controlSockets.delete(deviceId);
          const d = devices.get(deviceId);
          if (d) d.lastSeen = 0;
          log(`[tunnel] 设备控制连接断开: ${deviceId}`);
        }
      });
      sock.on('error', () => { try { sock.destroy(); } catch (_) { /* ignore */ } });
      return;
    }
    if (cmd === 'DATA') {
      const deviceId = parts[1] || '';
      const connId = parts[2] || '';
      const key = parts[3] || '';
      if (!deviceId || !connId || !keyOk(key)) { try { sock.destroy(); } catch (_) { /* ignore */ } return; }
      const entry = pending.get(connId);
      if (!entry || entry.deviceId !== deviceId) { try { sock.destroy(); } catch (_) { /* ignore */ } return; }
      clearTimeout(entry.timer);
      pending.delete(connId);
      const client = entry.client;
      try { if (rest.length) client.write(rest); } catch (_) { /* ignore */ }
      sock.setNoDelay(true);
      client.pipe(sock);
      sock.pipe(client);
      try { client.resume(); } catch (_) { /* ignore */ }
      sock.on('error', () => { try { client.destroy(); } catch (_) { /* ignore */ } });
      client.on('error', () => { try { sock.destroy(); } catch (_) { /* ignore */ } });
      sock.on('close', () => { try { client.destroy(); } catch (_) { /* ignore */ } });
      client.on('close', () => { try { sock.destroy(); } catch (_) { /* ignore */ } });
      return;
    }
    try { sock.destroy(); } catch (_) { /* ignore */ }
  }
  sock.on('data', onData);
  sock.on('error', () => { try { sock.destroy(); } catch (_) { /* ignore */ } });
}

function readBody(req, limit) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > limit) { reject(new Error('body too large')); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', () => {
      try {
        const raw = Buffer.concat(chunks).toString('utf8').trim();
        resolve(raw ? JSON.parse(raw) : {});
      } catch (err) { reject(new Error('invalid json')); }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function handleRegister(body) {
  const key = body.key != null ? body.key : '';
  if (!keyOk(key)) return { status: 403, obj: { ok: false, error: '公网服务端访问密钥错误，请检查地址中的 key 参数' } };
  const id = String(body.id || '').trim().slice(0, 80);
  if (!id) return { status: 400, obj: { ok: false, error: '缺少设备 id' } };
  const kind = body.kind === 'android' ? 'android' : 'pc';
  const services = (body.services && typeof body.services === 'object') ? body.services : {};
  const now = Date.now();
  let dev = devices.get(id);
  if (!dev) {
    dev = { id, ports: { http: 0, https: 0 }, firstSeen: now };
    devices.set(id, dev);
  }
  const oldName = dev.name;
  dev.name = String(body.name || dev.name || (kind === 'android' ? '手机端' : '电脑端')).trim().slice(0, 80);
  dev.kind = kind;
  dev.httpPort = kind === 'pc' ? (Number(services.http) || 0) : 0;
  dev.httpsPort = kind === 'pc' ? (Number(services.https) || 0) : 0;
  dev.agentPort = kind === 'android' ? (Number(services.http) || 0) : 0;
  dev.lan_ips = cleanIpList(body.lan_ips);
  dev.tailscale_ips = cleanIpList(body.tailscale_ips);
  dev.games = cleanGames(body.games);
  dev.lastSeen = now;
  ensureDevicePorts(dev, kind === 'pc' && dev.httpsPort > 0);
  if (oldName !== dev.name) log(`设备注册: ${dev.name} (${dev.id}, ${kind})`);
  return {
    status: 200,
    obj: {
      ok: true,
      name: config.name,
      version: VERSION,
      apiPort: config.apiPort,
      tunnelPort: config.tunnelPort,
      self: { id: dev.id, ports: dev.ports },
      devices: onlineDeviceList(dev.id),
      now,
    },
  };
}

const apiServer = http.createServer(async (req, res) => {
  try {
    const u = new URL(req.url || '/', 'http://localhost');
    const p = u.pathname;
    if ((p === '/health' || p === '/api/ping') && req.method === 'GET') {
      return sendJson(res, 200, {
        ok: true, name: config.name, version: VERSION,
        apiPort: config.apiPort, tunnelPort: config.tunnelPort,
        relayPortStart: config.relayPortStart, relayPortEnd: config.relayPortEnd,
        online: onlineDeviceList('').length,
      });
    }
    if (p === '/api/register' && req.method === 'POST') {
      let body;
      try { body = await readBody(req, 256 * 1024); } catch (err) { return sendJson(res, 400, { ok: false, error: '请求格式错误' }); }
      const r = handleRegister(body);
      return sendJson(res, r.status, r.obj);
    }
    if (p === '/api/devices' && req.method === 'GET') {
      const key = req.headers['x-public-key'] || u.searchParams.get('key') || '';
      if (!keyOk(key)) return sendJson(res, 403, { ok: false, error: '公网服务端访问密钥错误' });
      const accept = String(req.headers.accept || '');
      // 兼容浏览器/简单访问：如果是浏览器直接打开可直接看到简易状态页
      if (accept.includes('text/html')) {
        const html = `<!doctype html><meta charset="utf-8"><title>${config.name}</title><body style="font-family:sans-serif;padding:24px"><h2>${config.name}</h2><p>运行中（v${VERSION}） · 在线设备 ${onlineDeviceList('').length} 台</p><pre>${JSON.stringify(onlineDeviceList(''), null, 2).replace(/[<>&]/g, (c) => ({'<':'&lt;','>':'&gt;','&':'&amp;'}[c]))}</pre></body>`;
        res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
        return res.end(html);
      }
      return sendJson(res, 200, { ok: true, name: config.name, version: VERSION, devices: onlineDeviceList(u.searchParams.get('self') || '') });
    }
    sendJson(res, 404, { ok: false, error: 'not found' });
  } catch (err) {
    try { sendJson(res, 500, { ok: false, error: err.message || 'server error' }); } catch (_) { /* ignore */ }
  }
});

const tunnelServer = net.createServer((sock) => handleTunnelSocket(sock));

function listen(server, port, label) {
  return new Promise((resolve) => {
    server.once('error', (err) => {
      log(`${label} 监听 ${port} 失败: ${err.message}`);
      resolve(false);
    });
    server.listen(port, '0.0.0.0', () => {
      log(`${label} 已启动: 0.0.0.0:${port}`);
      resolve(true);
    });
  });
}

(async () => {
  log(`${config.name} v${VERSION} 启动中...`);
  const okApi = await listen(apiServer, config.apiPort, 'HTTP API');
  if (!okApi) process.exitCode = 1;
  const okTunnel = await listen(tunnelServer, config.tunnelPort, '设备隧道');
  if (!okTunnel) process.exitCode = 1;
  log(`访问密钥: ${config.accessKey || '(未设置，任何设备都可注册/查询；建议在 config.json 设置 accessKey)'}`);
  log(`客户端填写地址示例: http://<服务器公网IP>:${config.apiPort}${config.accessKey ? '?key=' + config.accessKey : ''}`);
  log(`转发端口范围: ${config.relayPortStart}-${config.relayPortEnd}`);
  if (!okApi || !okTunnel) {
    log('有端口监听失败，请检查端口是否被占用或权限是否足够');
    process.exit(1);
  }
})();

process.on('SIGINT', () => { log('正在关闭...'); process.exit(0); });
process.on('SIGTERM', () => { log('正在关闭...'); process.exit(0); });
