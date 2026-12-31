'use strict';
/**
 * 远程控制 · 玩家端（Windows 桌面壳）
 *
 * 原理：窗口加载服务端地址（默认地址见下，可在连接设置页修改）。
 * 前端页面由服务端下发，本壳只负责：
 *   1. 记住用户配置的服务端地址（可改）
 *   2. 提供一个极简的「连接设置」页，地址不可达时让用户修改
 *   3. 全屏、菜单等桌面体验
 */
const { app, BrowserWindow, ipcMain, shell, Menu } = require('electron');
const dgram = require('dgram');
const http = require('http');
const https = require('https');
const { execFile, execFileSync, spawn } = require('child_process');
const path = require('path');
const fs = require('fs');
const os = require('os');

// ---------------------------------------------------------------- 与原版隔离
// 本二次开发版本与原版「远程控制」/「FIREFLY」并存：
//   - 使用独立的 userData 目录，避免原版保存的配置（如 https://127.0.0.1:9443/）导致本版打开后黑屏；
//   - 内嵌服务端使用独立端口（HTTP 18768 / HTTPS 19443 / WT 18769），不与原版 8765 / 9443 / 8766 冲突。
const LOCAL_PORT = 18768;
const LOCAL_HTTPS_PORT = 19443;
const LOCAL_WT_PORT = 18769;
// 默认独立目录；CLOUDPLAY_USER_DATA 仅用于开发/自动化测试时隔离数据
app.setPath('userData', process.env.CLOUDPLAY_USER_DATA
  ? path.resolve(process.env.CLOUDPLAY_USER_DATA)
  : path.join(app.getPath('appData'), 'yinghuo-cloudplay-mesh'));

// 默认连接本机内置服务端
const DEFAULT_URL = 'http://127.0.0.1:' + LOCAL_PORT + '/';

const CONFIG_DIR = path.join(app.getPath('userData'));
const CONFIG_FILE = path.join(CONFIG_DIR, 'config.json');

// ---------------------------------------------------------------- 内嵌服务端（每个安装的客户端都是被控端 + 协调器）
// 打包后 host/ 与 web/ 位于 resources 目录；开发模式下取仓库根目录下的 host/ web/
const IS_PACKAGED = app.isPackaged;
const RES_BASE = IS_PACKAGED ? process.resourcesPath : path.join(__dirname, '..');
const HOST_DIR = path.join(RES_BASE, 'host');
const WEB_DIR = path.join(RES_BASE, 'web');
const HOST_CONFIG_DIR = path.join(CONFIG_DIR, 'host');
const HOST_CONFIG_FILE = path.join(HOST_CONFIG_DIR, 'config.json');
const HOST_DATA_DIR = path.join(HOST_CONFIG_DIR, 'data');
let hostChild = null;

function ensureLocalHostFiles() {
  try {
    fs.mkdirSync(HOST_DATA_DIR, { recursive: true });
    // 首次运行：把随应用打包的配置（含默认令牌 1）与已有游戏白名单复制到用户目录
    if (!fs.existsSync(HOST_CONFIG_FILE)) {
      let seed = {};
      try { seed = JSON.parse(fs.readFileSync(path.join(HOST_DIR, 'config.json'), 'utf8')); } catch (err) { seed = {}; }
      seed.port = LOCAL_PORT;
      seed.httpsPort = LOCAL_HTTPS_PORT;
      if (!seed.desktopAuth) seed.desktopAuth = { enabled: true, token: '1', password: '' };
      if (!seed.desktopAuth.token) seed.desktopAuth.token = '1';
      seed.wt = Object.assign({}, seed.wt || {}, { enabled: false, port: LOCAL_WT_PORT });
      fs.writeFileSync(HOST_CONFIG_FILE, JSON.stringify(seed, null, 2), 'utf8');
    } else {
      // 已存在的配置若仍是旧默认端口（与原版冲突），自动迁移到本版独立端口
      try {
        const cur = JSON.parse(fs.readFileSync(HOST_CONFIG_FILE, 'utf8'));
        let changed = false;
        if (!cur.port || Number(cur.port) === 8765) { cur.port = LOCAL_PORT; changed = true; }
        if (!cur.httpsPort || Number(cur.httpsPort) === 9443) { cur.httpsPort = LOCAL_HTTPS_PORT; changed = true; }
        if (cur.wt && Number(cur.wt.port) === 8766) { cur.wt.port = LOCAL_WT_PORT; changed = true; }
        if (changed) fs.writeFileSync(HOST_CONFIG_FILE, JSON.stringify(cur, null, 2), 'utf8');
      } catch (err) { /* 配置损坏时保持原样，由设置页重新保存 */ }
    }
    if (!fs.existsSync(path.join(HOST_DATA_DIR, 'games.json'))) {
      try {
        fs.copyFileSync(path.join(HOST_DIR, 'data', 'games.json'), path.join(HOST_DATA_DIR, 'games.json'));
      } catch (err) { /* 没有预置白名单则首次启动时自动生成空列表 */ }
    }
  } catch (err) {
    console.error('初始化内嵌服务端配置失败', err);
  }
}

// 发布版首次启动自动放行内网访问端口（HTTP/HTTPS/局域网设备发现 UDP/WebTransport），
// 否则 Windows 防火墙会拦截手机端 HTTP 直连与 UDP 广播，导致没有 Tailscale 时搜索不到设备/打不开页面。
function ensureWindowsFirewallRules() {
  return new Promise((resolve) => {
    if (process.platform !== 'win32') { resolve(); return; }
    const rules = [
      ['FIREFLY Mesh HTTP TCP', 'TCP', String(LOCAL_PORT)],
      ['FIREFLY Mesh HTTPS TCP', 'TCP', String(LOCAL_HTTPS_PORT)],
      ['FIREFLY Mesh Discovery UDP', 'UDP', '18771'],
      ['FIREFLY Mesh WT UDP', 'UDP', String(LOCAL_WT_PORT)],
    ];
    let i = 0;
    const next = () => {
      if (i >= rules.length) { resolve(); return; }
      const [name, proto, port] = rules[i++];
      execFile('netsh', ['advfirewall', 'firewall', 'show', 'rule', `name=${name}`], { windowsHide: true, timeout: 4000 }, (err) => {
        if (!err) { next(); return; }
        execFile('netsh', ['advfirewall', 'firewall', 'add', 'rule', `name=${name}`, 'dir=in', 'action=allow', `protocol=${proto}`, `localport=${port}`, 'profile=any'], { windowsHide: true, timeout: 5000 }, () => next());
      });
    };
    next();
  });
}

function startLocalHost() {
  return new Promise((resolve) => {
    const serverJs = path.join(HOST_DIR, 'server.js');
    if (!fs.existsSync(serverJs)) { resolve(false); return; }
    ensureLocalHostFiles();
    try {
      hostChild = spawn(process.execPath, [serverJs], {
        env: Object.assign({}, process.env, {
          ELECTRON_RUN_AS_NODE: '1',
          CLOUDPLAY_CONFIG: HOST_CONFIG_FILE,
          CLOUDPLAY_DATA_DIR: HOST_DATA_DIR,
          CLOUDPLAY_WEB_DIR: WEB_DIR,
          CLOUDPLAY_FFMPEG: path.join(HOST_DIR, 'bin', 'ffmpeg.exe'),
        }),
        windowsHide: true,
        stdio: 'ignore',
      });
      hostChild.on('exit', () => { hostChild = null; });
    } catch (err) {
      console.error('启动内嵌服务端失败', err);
      resolve(false);
      return;
    }
    // 等待本机服务就绪（或已有同端口服务在运行）
    const started = Date.now();
    const poll = () => {
      const req = http.get({ host: '127.0.0.1', port: LOCAL_PORT, path: '/api/ping', timeout: 900 }, (res) => {
        let raw = '';
        res.setEncoding('utf8');
        res.on('data', (chunk) => { if (raw.length < 65536) raw += chunk; });
        res.on('end', () => {
          // 确认应答的是本版内置服务端（带 remote 字段），而不是同端口的其它旧程序
          let ok = false;
          try { const j = JSON.parse(raw); ok = res.statusCode === 200 && !!(j && j.ok && j.remote); } catch (err) { ok = false; }
          if (ok) resolve(true); else retry();
        });
      });
      req.on('error', retry);
      req.on('timeout', () => { try { req.destroy(); } catch (err) { /* ignore */ } retry(); });
      function retry() {
        if (Date.now() - started > 7000) { resolve(false); return; }
        setTimeout(poll, 300);
      }
    };
    poll();
  });
}

function stopLocalHost() {
  try { if (hostChild) hostChild.kill(); } catch (err) { /* ignore */ }
  hostChild = null;
}

// ---------------------------------------------------------------- 关键：WebCodecs 需要安全上下文
// 服务端是 http:// 私网地址，默认 isSecureContext=false，导致 VideoDecoder 等 API 不存在。
// 必须把 http 地址标记为安全源，否则前端报「浏览器不支持视频解码」。
// 注意：必须在 app ready 之前设置。
/** 旧版本/原版残留的本机地址（如 https://127.0.0.1:9443/）不是本机内置服务端 → 回到默认地址，避免启动黑屏 */
function normalizeSavedUrl(raw) {
  const u = String(raw == null ? '' : raw).trim();
  if (!u) return DEFAULT_URL;
  try {
    const p = new URL(u);
    const host = p.hostname.toLowerCase();
    const port = String(p.port || (p.protocol === 'https:' ? 443 : 80));
    const loop = host === '127.0.0.1' || host === 'localhost' || host === '::1' || host === '[::1]';
    if (loop && port !== String(LOCAL_PORT)) return DEFAULT_URL;
    // 旧版本点击「手机游戏」后会把手机控制页 / Hub 地址当成客户端主地址保存（跨源跳转重启 bug 的残留），
    // 这些页面不是客户端入口，一律回到本机内置服务端地址。
    const pathname = String(p.pathname || '').replace(/\/+$/, '');
    if (/^\/(controller|hub|console)(\.html)?$/i.test(pathname) || port === '18770') return DEFAULT_URL;
  } catch (err) { /* 非法地址按原样处理，由加载失败兜底 */ }
  return u;
}

function readRawConfigUrl() {
  try {
    const raw = fs.readFileSync(CONFIG_FILE, 'utf8');
    const cfg = JSON.parse(raw);
    if (cfg && typeof cfg.url === 'string' && cfg.url.trim()) return normalizeSavedUrl(cfg.url.trim().replace(/\/+$/, '')).replace(/\/+$/, '');
  } catch (err) { /* ignore */ }
  return DEFAULT_URL.replace(/\/+$/, '');
}

const SECURE_ORIGINS = [
  DEFAULT_URL.replace(/\/+$/, ''),
  readRawConfigUrl(),
  'http://127.0.0.1:' + LOCAL_PORT,
  'http://localhost:' + LOCAL_PORT,
];
app.commandLine.appendSwitch('unsafely-treat-insecure-origin-as-secure', Array.from(new Set(SECURE_ORIGINS)).join(','));
app.commandLine.appendSwitch('enable-features', 'WebCodecs');
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');

// ---------------------------------------------------------------- 配置读写
// 配置文件：{ url: 服务端地址, wol: { mac, broadcast, port } }
// wol 由玩家端设置页通过 preload 桥保存，用于主机离线时在连接设置页「开启主机」
const EMPTY_WOL = { mac: '', broadcast: '', port: 9, lanIps: [], peers: [] };

function normalizeMac(raw) {
  const s = String(raw == null ? '' : raw).trim().replace(/[^0-9a-fA-F]/g, '').toLowerCase();
  if (s.length !== 12 || /^0{12}$/.test(s) || s === 'ffffffffffff') return '';
  return s.match(/../g).join(':');
}

function isValidIpv4(raw) {
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(String(raw || '').trim());
  if (!m) return false;
  return m.slice(1).every((x) => Number(x) >= 0 && Number(x) <= 255);
}

function clampPort(raw) {
  const n = parseInt(raw, 10);
  return (Number.isFinite(n) && n >= 1 && n <= 65535) ? n : 9;
}

function sanitizeWol(raw) {
  const w = (raw && typeof raw === 'object') ? raw : {};
  const ipList = (arr) => (Array.isArray(arr) ? arr.map((x) => String(x || '').trim()).filter(isValidIpv4) : []);
  const peerList = Array.isArray(w.peers) ? w.peers.map((p) => ({
    ip: String((p && p.ip) || '').trim(),
    name: String((p && p.name) || '').slice(0, 80),
  })).filter((p) => isValidIpv4(p.ip)) : [];
  return {
    mac: normalizeMac(w.mac),
    broadcast: isValidIpv4(w.broadcast) ? String(w.broadcast).trim() : '',
    port: clampPort(w.port),
    lanIps: ipList(w.lanIps),
    peers: peerList,
  };
}

function loadConfig() {
  try {
    const raw = fs.readFileSync(CONFIG_FILE, 'utf8');
    const cfg = JSON.parse(raw);
    const out = { url: DEFAULT_URL, connMode: 'auto', publicUrl: '', wol: Object.assign({}, EMPTY_WOL) };
    if (cfg && typeof cfg.url === 'string' && cfg.url.trim()) out.url = normalizeSavedUrl(cfg.url.trim());
    if (cfg && (cfg.connMode === 'lan' || cfg.connMode === 'public' || cfg.connMode === 'auto')) out.connMode = cfg.connMode;
    if (cfg && typeof cfg.publicUrl === 'string') out.publicUrl = normalizePublicUrl(cfg.publicUrl);
    if (cfg && cfg.wol) out.wol = sanitizeWol(cfg.wol);
    return out;
  } catch (err) { /* 首次运行或损坏，用默认 */ }
  return { url: DEFAULT_URL, connMode: 'auto', publicUrl: '', wol: Object.assign({}, EMPTY_WOL) };
}

function saveConfig(patch) {
  try {
    const cur = loadConfig();
    const next = {
      url: (patch && typeof patch.url === 'string' && patch.url.trim()) ? patch.url.trim() : cur.url,
      connMode: (patch && (patch.connMode === 'lan' || patch.connMode === 'public' || patch.connMode === 'auto')) ? patch.connMode : cur.connMode,
      publicUrl: (patch && typeof patch.publicUrl === 'string') ? normalizePublicUrl(patch.publicUrl) : cur.publicUrl,
      wol: (patch && patch.wol !== undefined) ? sanitizeWol(patch.wol) : cur.wol,
    };
    fs.mkdirSync(CONFIG_DIR, { recursive: true });
    fs.writeFileSync(CONFIG_FILE, JSON.stringify(next, null, 2), 'utf8');
    return next;
  } catch (err) {
    console.error('保存配置失败', err);
    return null;
  }
}

// ---------------------------------------------------------------- 远程开机（Wake-on-LAN）
function detectBroadcast() {
  try {
    const ifs = os.networkInterfaces() || {};
    for (const name of Object.keys(ifs)) {
      if (/tailscale|vethernet|hyper-v|wsl|vmware|virtualbox|vbox|docker|loopback|bluetooth|zerotier|^tun|^tap/i.test(name)) continue;
      for (const a of ifs[name] || []) {
        if (!a || a.internal) continue;
        if (a.family !== 'IPv4' && a.family !== 4) continue;
        const ip = String(a.address || '').split('%')[0];
        const mask = String(a.netmask || '').split('%')[0];
        if (!isValidIpv4(ip) || !isValidIpv4(mask) || /^169\.254\./.test(ip)) continue;
        const ipN = ip.split('.').reduce((n, x) => ((n << 8) | Number(x)) >>> 0, 0);
        const mN = mask.split('.').reduce((n, x) => ((n << 8) | Number(x)) >>> 0, 0);
        if (!mN) continue;
        const bcN = ((ipN & mN) | (~mN >>> 0)) >>> 0;
        return [24, 16, 8, 0].map((s) => (bcN >>> s) & 255).join('.');
      }
    }
  } catch (err) { /* ignore */ }
  return '';
}

function buildMagicPacket(mac) {
  const norm = normalizeMac(mac);
  if (!norm) return null;
  const bytes = Buffer.from(norm.split(':').map((h) => parseInt(h, 16)));
  const packet = Buffer.alloc(6 + 16 * 6, 0xff);
  for (let i = 0; i < 16; i++) bytes.copy(packet, 6 + i * 6);
  return packet;
}

function sendMagicPacket(wol) {
  return new Promise((resolve) => {
    const cfg = sanitizeWol(wol);
    const packet = buildMagicPacket(cfg.mac);
    if (!packet) { resolve({ ok: false, error: '尚未缓存主机网卡 MAC，请先连接一次主机并在「设置 → 远程开机」保存配置' }); return; }
    const targets = [];
    const add = (t) => { if (isValidIpv4(t) && !targets.includes(String(t).trim())) targets.push(String(t).trim()); };
    add(cfg.broadcast);
    add(detectBroadcast());
    add('255.255.255.255');
    const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    let packets = 0;
    const errors = [];
    const sendAll = async () => {
      try { sock.setBroadcast(true); } catch (err) { /* ignore */ }
      for (let r = 0; r < 3; r++) {
        for (const t of targets) {
          await new Promise((done) => {
            sock.send(packet, 0, packet.length, cfg.port, t, (err) => {
              if (err) errors.push(`${t}: ${err.message || err}`); else packets += 1;
              done();
            });
          });
        }
        if (r < 2) await new Promise((done) => setTimeout(done, 90));
      }
    };
    sock.bind(0, () => {
      sendAll().catch((err) => errors.push(String(err && err.message || err))).finally(() => {
        try { sock.close(); } catch (err) { /* ignore */ }
        if (!packets) resolve({ ok: false, error: errors[0] || '发送失败（请确认电脑与主机在同一局域网）' });
        else resolve({ ok: true, mac: cfg.mac, targets, port: cfg.port, packets });
      });
    });
    sock.once('error', (err) => {
      try { sock.close(); } catch (_) { /* ignore */ }
      resolve({ ok: false, error: err.message || '发送失败' });
    });
  });
}

// ---------------------------------------------------------------- 远程开机：局域网判断 + Tailscale 设备转发
function ipToInt(ip) {
  return String(ip || '').split('.').reduce((n, x) => ((n << 8) | (Number(x) & 255)) >>> 0, 0);
}

/** 本机所有物理网卡（非 VPN/虚拟网卡）的 IPv4 与掩码 */
function localIpv4List() {
  const out = [];
  try {
    const ifs = os.networkInterfaces() || {};
    for (const name of Object.keys(ifs)) {
      if (/tailscale|vethernet|hyper-v|wsl|vmware|virtualbox|vbox|docker|loopback|bluetooth|zerotier|^tun|^tap/i.test(name)) continue;
      for (const a of ifs[name] || []) {
        if (!a || a.internal) continue;
        if (a.family !== 'IPv4' && a.family !== 4) continue;
        const ip = String(a.address || '').split('%')[0];
        const mask = String(a.netmask || '').split('%')[0];
        if (!isValidIpv4(ip) || !isValidIpv4(mask) || /^169\.254\./.test(ip)) continue;
        out.push({ ip, mask });
      }
    }
  } catch (err) { /* ignore */ }
  return out;
}

function listLocalLanIps() {
  return localIpv4List().map((x) => x.ip);
}

/** 本机是否与主机在同一局域网（按本机网卡掩码判断主机任一局域网 IP 是否同网段） */
function isLocalOnSameLan(hostLanIps) {
  const hosts = Array.isArray(hostLanIps) ? hostLanIps.filter(isValidIpv4) : [];
  if (!hosts.length) return false;
  const locals = localIpv4List();
  for (const l of locals) {
    const lN = ipToInt(l.ip);
    const mN = ipToInt(l.mask);
    if (!mN) continue;
    for (const h of hosts) {
      if (((lN & mN) >>> 0) === ((ipToInt(h) & mN) >>> 0)) return true;
    }
  }
  return false;
}

/** 两个局域网 IP 列表是否属于同一网段（按前三段判断，常见家庭/办公 /24） */
function sameLanPrefix(aList, bList) {
  const pref = (ip) => String(ip || '').split('.').slice(0, 3).join('.');
  const setA = new Set((aList || []).filter(isValidIpv4).map(pref));
  return (bList || []).filter(isValidIpv4).some((ip) => setA.has(pref(ip)));
}

/** 读取本机 Tailscale 在线设备（未安装/未登录时返回空数组） */
function tailscaleOnlinePeersLocal() {
  const out = [];
  const candidates = ['tailscale', 'C:\\Program Files\\Tailscale\\tailscale.exe'];
  for (const exe of candidates) {
    try {
      const raw = execFileSync(exe, ['status', '--json'], { timeout: 3500, windowsHide: true, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
      const j = JSON.parse(String(raw || '{}'));
      const map = (j && j.Peer && typeof j.Peer === 'object') ? j.Peer : {};
      for (const k of Object.keys(map)) {
        const p = map[k];
        if (!p || !p.Online) continue;
        const ip = (Array.isArray(p.TailscaleIPs) ? p.TailscaleIPs : []).find((x) => /^\d{1,3}(\.\d{1,3}){3}$/.test(String(x)));
        if (ip) out.push({ ip, name: p.HostName || '' });
      }
      break;
    } catch (err) { /* ignore */ }
  }
  return out;
}

function relayHttpJson(ip, method, urlPath, body, timeoutMs) {
  return new Promise((resolve) => {
    let done = false;
    const finish = (v) => { if (!done) { done = true; resolve(v); } };
    try {
      const payload = body ? Buffer.from(JSON.stringify(body), 'utf8') : null;
      const req = http.request({
        host: ip, port: LOCAL_PORT, path: urlPath, method,
        headers: payload ? { 'Content-Type': 'application/json', 'Content-Length': payload.length } : {},
        timeout: timeoutMs || 2000,
      }, (res) => {
        let raw = '';
        res.setEncoding('utf8');
        res.on('data', (d) => { raw += d; if (raw.length > 65536) { req.destroy(); finish(null); } });
        res.on('end', () => {
          try { finish(JSON.parse(raw)); } catch (err) { finish(null); }
        });
      });
      req.on('timeout', () => { try { req.destroy(); } catch (err) { /* ignore */ } finish(null); });
      req.on('error', () => finish(null));
      if (payload) req.write(payload);
      req.end();
    } catch (err) { finish(null); }
  });
}

/**
 * 智能远程开机：
 *   1. 发起者与主机在同一局域网 → 直接发送 Magic Packet；
 *   2. 不在同一局域网 → 检查 Tailscale 在线设备，找一台与主机同一局域网的设备代为转发；
 *   3. 都不满足 → 返回「无设备和电脑在同一局域网」。
 */
async function wakeHostSmart() {
  const cfg = loadConfig();
  const wol = cfg.wol;
  if (!wol.mac) return { ok: false, code: 'no-mac', error: '尚未缓存主机网卡 MAC，请先连接一次主机并在「设置 → 远程开机」保存配置' };
  const hostLan = wol.lanIps || [];
  // 1) 同局域网直接发；没有缓存主机局域网信息时也按旧逻辑直接广播
  if (!hostLan.length || isLocalOnSameLan(hostLan)) {
    const r = await sendMagicPacket(wol);
    return r.ok ? Object.assign({}, r, { mode: 'lan' }) : r;
  }
  // 2) 找 Tailscale 在线设备里与主机同局域网的设备转发
  const candidates = [];
  const seen = new Set();
  const addCand = (ip, name) => {
    if (!isValidIpv4(ip) || seen.has(ip)) return;
    seen.add(ip);
    candidates.push({ ip, name: name || '' });
  };
  for (const p of tailscaleOnlinePeersLocal()) addCand(p.ip, p.name);
  for (const p of (wol.peers || [])) addCand(p.ip, p.name);
  for (const c of candidates) {
    const info = await relayHttpJson(c.ip, 'GET', '/api/wol/relay-info', null, 1600);
    if (!info || !info.ok) continue;
    const peerLan = Array.isArray(info.lanIps) ? info.lanIps.filter(isValidIpv4) : [];
    if (!sameLanPrefix(hostLan, peerLan)) continue;
    const r = await relayHttpJson(c.ip, 'POST', '/api/wol/relay', { mac: wol.mac, port: wol.port }, 3500);
    if (r && r.ok) {
      return {
        ok: true, mode: 'relay', mac: wol.mac, port: r.port || wol.port,
        relay: r.relay || info.name || c.name || c.ip,
        targets: Array.isArray(r.targets) ? r.targets : [],
        packets: r.packets || 0,
      };
    }
  }
  return { ok: false, code: 'no-lan-peer', error: '无设备和电脑在同一局域网' };
}

/** 作为局域网中继的 HTTP 服务（监听 8765）：供 Tailscale 上其他设备请求本机代为发送 Magic Packet */
function startRelayServer() {
  try {
    const srv = http.createServer((req, res) => {
      const send = (code, obj) => {
        try {
          res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8' });
          res.end(JSON.stringify(obj));
        } catch (err) { /* ignore */ }
      };
      let pathname = '';
      try { pathname = new URL(req.url, 'http://relay.local').pathname; } catch (err) { pathname = ''; }
      if (req.method === 'GET' && pathname === '/api/wol/relay-info') {
        return send(200, { ok: true, relay: true, name: os.hostname(), lanIps: listLocalLanIps() });
      }
      if (req.method === 'POST' && pathname === '/api/wol/relay') {
        let raw = '';
        req.on('data', (d) => { raw += d; if (raw.length > 4096) { try { req.destroy(); } catch (err) { /* ignore */ } } });
        req.on('end', async () => {
          try {
            const b = JSON.parse(raw || '{}');
            const mac = normalizeMac(b && b.mac);
            if (!mac) return send(400, { error: 'MAC 地址格式不正确' });
            const r = await sendMagicPacket({ mac, broadcast: detectBroadcast(), port: clampPort(b && b.port) });
            if (r.ok) return send(200, { ok: true, relay: os.hostname(), mac, targets: r.targets, port: r.port, packets: r.packets });
            return send(500, { error: r.error || '转发失败' });
          } catch (err) {
            send(500, { error: String((err && err.message) || err) });
          }
        });
        return;
      }
      send(404, { error: 'not found' });
    });
    srv.on('error', () => { /* 端口被占用（例如本机同时运行 FIREFLY 主机服务端）时忽略 */ });
    srv.listen(LOCAL_PORT, () => { /* relay ready（通常已被本机内置服务端占用，由 host 提供同样接口） */ });
  } catch (err) { /* ignore */ }
}

function normalizeUrl(input) {
  let u = (input || '').trim();
  if (!u) return '';
  if (!/^https?:\/\//i.test(u)) u = 'http://' + u;
  // 去掉结尾多余斜杠，但保留根
  u = u.replace(/\/+$/, '');
  return u;
}

/** 规范化公网地址：没写协议默认 http://；http 未写端口默认补 18768；https 未写端口保持 443 */
function normalizePublicUrl(input) {
  let s = String(input == null ? '' : input).trim();
  if (!s) return '';
  if (/^[a-z][a-z0-9+.-]*:\/\//i.test(s)) {
    if (!/^https?:\/\//i.test(s)) return '';
  } else {
    s = 'http://' + s;
  }
  let u;
  try { u = new URL(s); } catch (err) { return ''; }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') return '';
  if (!u.hostname) return '';
  let port = u.port;
  if (!port && u.protocol === 'http:') port = '18768';
  const hostPart = u.hostname.includes(':') && !u.hostname.startsWith('[') ? `[${u.hostname}]` : u.hostname;
  const pathRaw = String(u.pathname || '').replace(/^\/+|\/+$/g, '');
  const pathPart = pathRaw ? '/' + pathRaw : '';
  return `${u.protocol}//${hostPart}${port ? ':' + port : ''}${pathPart}`;
}

function isBlockedEntryUrl(url) {
  try {
    const p = new URL(url);
    const pathname = String(p.pathname || '').replace(/\/+$/, '');
    const port = String(p.port || (p.protocol === 'https:' ? 443 : 80));
    if (/^\/(controller|hub|console)(\.html)?$/i.test(pathname) || port === '18770') return '这是手机控制页 / 被控页地址，不是电脑客户端入口；请填写电脑端玩家页地址（默认 http://127.0.0.1:18768/）';
  } catch (err) { /* ignore */ }
  return '';
}

// ---------------------------------------------------------------- 内网服务器搜索（无法连接服务器页：内网直连）
function probeJson(host, port, pathName, timeoutMs, rejectUnauthorized) {
  return new Promise((resolve) => {
    let done = false;
    const finish = (v) => { if (!done) { done = true; resolve(v); } };
    try {
      const req = http.request({ host, port, path: pathName, method: 'GET', timeout: timeoutMs || 400,
        headers: { Accept: 'application/json', Connection: 'close' } }, (res) => {
        let raw = '';
        res.setEncoding('utf8');
        res.on('data', (d) => { raw += d; if (raw.length > 65536) { try { req.destroy(); } catch (_) { /* ignore */ } finish({ ok: false }); } });
        res.on('end', () => {
          try {
            const j = JSON.parse(raw);
            finish({ ok: res.statusCode === 200, data: j });
          } catch (err) { finish({ ok: false }); }
        });
      });
      req.on('timeout', () => { try { req.destroy(); } catch (_) { /* ignore */ } finish({ ok: false }); });
      req.on('error', () => finish({ ok: false }));
      req.end();
    } catch (err) { finish({ ok: false }); }
  });
}

function probeHttpJson(fullUrl, timeoutMs) {
  return new Promise((resolve) => {
    let done = false;
    const finish = (v) => { if (!done) { done = true; resolve(v); } };
    try {
      const u = new URL(fullUrl);
      const isHttps = u.protocol === 'https:';
      const lib = isHttps ? https : http;
      const req = lib.request({
        protocol: u.protocol, hostname: u.hostname, port: u.port || (isHttps ? 443 : 80),
        path: u.pathname + (u.search || ''), method: 'GET', timeout: timeoutMs || 3000, rejectUnauthorized: false,
        headers: { Accept: 'application/json', Connection: 'close' },
      }, (res) => {
        let raw = '';
        res.setEncoding('utf8');
        res.on('data', (d) => { raw += d; if (raw.length > 131072) { try { req.destroy(); } catch (_) { /* ignore */ } finish({ ok: false }); } });
        res.on('end', () => {
          try { finish({ ok: res.statusCode >= 200 && res.statusCode < 300, status: res.statusCode, data: JSON.parse(raw) }); }
          catch (err) { finish({ ok: false, status: res.statusCode }); }
        });
      });
      req.on('timeout', () => { try { req.destroy(); } catch (_) { /* ignore */ } finish({ ok: false, error: 'timeout' }); });
      req.on('error', (err) => finish({ ok: false, error: err.message || 'error' }));
      req.end();
    } catch (err) { finish({ ok: false, error: err.message || 'error' }); }
  });
}

function lanScanHosts() {
  const hosts = [];
  const seen = new Set();
  const selfIps = new Set(localIpv4List().map((x) => x.ip));
  for (const it of localIpv4List()) {
    const a = it.ip.split('.').map(Number);
    const m = it.mask.split('.').map(Number);
    if (a.length !== 4 || m.length !== 4) continue;
    let size = 1;
    for (let i = 0; i < 4; i++) size *= (256 - m[i]);
    if (size > 2 && size <= 256) {
      const base = ((a[0] & m[0]) << 24 | (a[1] & m[1]) << 16 | (a[2] & m[2]) << 8 | (a[3] & m[3])) >>> 0;
      for (let i = 1; i < size - 1; i++) {
        const v = (base + i) >>> 0;
        const ip = `${(v >>> 24) & 255}.${(v >>> 16) & 255}.${(v >>> 8) & 255}.${v & 255}`;
        if (!selfIps.has(ip) && !seen.has(ip)) { seen.add(ip); hosts.push(ip); }
      }
    } else {
      const prefix = `${a[0]}.${a[1]}.${a[2]}.`;
      for (let h = 1; h <= 254; h++) {
        const ip = prefix + h;
        if (!selfIps.has(ip) && !seen.has(ip)) { seen.add(ip); hosts.push(ip); }
      }
    }
  }
  return hosts;
}

async function scanLanServers() {
  const hosts = lanScanHosts();
  const ports = [18768, 8765];
  const found = [];
  let idx = 0;
  const CONCURRENCY = 80;
  const worker = async () => {
    while (idx < hosts.length) {
      const ip = hosts[idx++];
      for (const port of ports) {
        const r = await probeJson(ip, port, '/api/ping', 380);
        if (r.ok && r.data && r.data.ok && r.data.remote) {
          found.push({
            url: `http://${ip}:${port}/`, ip, port,
            name: r.data.name || '远程控制服务端',
            version: r.data.version || '',
            publicUrl: r.data.publicUrl || '',
            httpsUrl: r.data.httpsUrl || '',
          });
          break;
        }
      }
    }
  };
  const runners = [];
  for (let i = 0; i < Math.min(CONCURRENCY, Math.max(1, hosts.length)); i++) runners.push(worker());
  await Promise.all(runners);
  found.sort((a, b) => a.ip.split('.').map(Number).reduce((n, x) => n * 256 + x, 0) - b.ip.split('.').map(Number).reduce((n, x) => n * 256 + x, 0) || a.port - b.port);
  return { ok: true, servers: found, scanned: hosts.length, localIps: Array.from(new Set(localIpv4List().map((x) => x.ip))) };
}

// ---------------------------------------------------------------- 窗口
let mainWindow = null;
let currentUrl = '';

function createMainWindow(url) {
  currentUrl = url;
  mainWindow = new BrowserWindow({
    width: 1280,
    height: 800,
    minWidth: 960,
    minHeight: 600,
    backgroundColor: '#070b16',
    title: '远程控制 · 多端互联',
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      // 允许播放音视频（自动播放）
      autoplayPolicy: 'no-user-gesture-required',
    },
  });

  let errorShown = false;
  mainWindow.loadURL(url).catch((err) => {
    // 加载失败（连接被拒、自签证书等）时 did-fail-load 会触发；这里兜底，避免停在黑屏
    if (!errorShown) {
      errorShown = true;
      showSetup('无法加载 ' + (url || '') + '：' + ((err && err.message) || '未知错误') + '。本机内置服务端地址为 ' + DEFAULT_URL + ' ，请检查地址后重试。');
    }
  });
  mainWindow.webContents.on('did-finish-load', () => { errorShown = false; });

  // 从本机页面跳转到其它设备（另一台电脑 / 手机控制页）时：
  //   - 优先调用页面暴露的 window.fireflyOpenRemoteUrl(url)，在当前页「统一远程游戏浮层」内以 iframe 打开，
  //     不离开本机页面、不重启客户端（旧逻辑保存地址后 app.relaunch() 会表现为闪退/丢页面）；
  //   - 页面无法内嵌时（例如 https 页面不能嵌 http 子页）用独立子窗口打开，同样不重启主窗口。
  mainWindow.webContents.on('will-navigate', (event, target) => {
    try {
      const from = new URL(currentUrl);
      const to = new URL(target);
      const sameOrigin = to.origin === from.origin;
      const local = (to.hostname === '127.0.0.1' || to.hostname === 'localhost') && to.port === String(LOCAL_PORT);
      if (sameOrigin || local || !/^https?:$/.test(to.protocol)) return;
      event.preventDefault();
      const js = 'typeof window.fireflyOpenRemoteUrl === "function" ? !!window.fireflyOpenRemoteUrl('
        + JSON.stringify(to.href) + ', "远程游戏") : false';
      mainWindow.webContents.executeJavaScript(js, true).then((handled) => {
        if (!handled) openRemoteWindow(to.href);
      }).catch(() => { openRemoteWindow(to.href); });
    } catch (err) { /* ignore */ }
  });

  mainWindow.webContents.on('did-fail-load', (event, code, desc, validatedURL, isMainFrame) => {
    if (!isMainFrame) return;
    if (code === -3) return; // ERR_ABORTED（跳转/重载打断）
    // 主文档加载失败（地址错误、服务端不可达、证书错误等）→ 一律切到设置页并给出原因，避免黑屏
    if (errorShown) return;
    errorShown = true;
    showSetup('无法连接主机 ' + (validatedURL || '') + '（错误 ' + code + '：' + (desc || '') + '）。'
      + '本机内置服务端地址为 ' + DEFAULT_URL + ' ；若连接其它设备请检查地址与 Tailscale / 内网连接；'
      + '若主机已关机且已开启 Wake-on-LAN，可点「开启主机」发送唤醒包。');
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });
}

// 独立子窗口打开远程页面（主窗口无法内嵌时的兜底）：保留本机页面与内置服务端，不重启客户端
const remoteWindows = new Set();
function openRemoteWindow(url) {
  try {
    if (!url || !/^https?:\/\//i.test(url)) return;
    for (const w of remoteWindows) {
      try {
        if (!w.isDestroyed() && w.__remoteUrl === url) { w.focus(); return; }
      } catch (err) { /* ignore */ }
    }
    const win = new BrowserWindow({
      width: 1280,
      height: 800,
      minWidth: 720,
      minHeight: 480,
      backgroundColor: '#000000',
      title: '远程控制 · 远程游戏',
      autoHideMenuBar: true,
      webPreferences: {
        contextIsolation: true,
        nodeIntegration: false,
        autoplayPolicy: 'no-user-gesture-required',
      },
    });
    win.__remoteUrl = url;
    win.loadURL(url).catch(() => {});
    remoteWindows.add(win);
    win.on('closed', () => { remoteWindows.delete(win); });
  } catch (err) { /* ignore */ }
}

function showSetup(hint) {
  if (!mainWindow) return;
  const setupPath = path.join(__dirname, 'setup.html');
  const q = hint ? '?hint=' + encodeURIComponent(hint) : '';
  mainWindow.loadFile(setupPath, { query: hint ? { hint } : {} }).catch(() => {});
}

// ---------------------------------------------------------------- IPC
ipcMain.handle('get-config', () => {
  const cfg = loadConfig();
  return {
    url: currentUrl || cfg.url, defaultUrl: DEFAULT_URL, wol: cfg.wol,
    connMode: cfg.connMode, publicUrl: cfg.publicUrl,
  };
});

function relaunchSoon() {
  // 新地址需要加入「安全源」列表才能启用 WebCodecs 解码，
  // 而该开关只在启动时生效，所以保存后直接重启应用。
  setTimeout(() => {
    try { app.releaseSingleInstanceLock(); } catch (err) { /* ignore */ }
    app.relaunch();
    app.exit(0);
  }, 300);
}

// 无法连接服务器页：按所选连接方式保存并重启连接
//   mode = auto   使用本机内置服务端 http://127.0.0.1:18768/
//   mode = lan    内网直连：url = 选中的同内网服务器地址
//   mode = public 公网连接：publicUrl = 服务器公网地址（http://公网IP:18768 或 https://域名）
ipcMain.handle('save-connection', (event, payload) => {
  const p = payload && typeof payload === 'object' ? payload : {};
  const mode = p.mode === 'lan' || p.mode === 'public' ? p.mode : 'auto';
  if (mode === 'auto') {
    saveConfig({ url: DEFAULT_URL, connMode: 'auto' });
    relaunchSoon();
    return { ok: true, mode, url: DEFAULT_URL };
  }
  if (mode === 'lan') {
    const url = normalizeUrl(p.url || '');
    if (!url || !/^https?:\/\//i.test(url)) return { ok: false, error: '请选择或填写同内网服务器的地址' };
    const blocked = isBlockedEntryUrl(url);
    if (blocked) return { ok: false, error: blocked };
    saveConfig({ url, connMode: 'lan' });
    relaunchSoon();
    return { ok: true, mode, url };
  }
  // public
  const norm = normalizePublicUrl(p.publicUrl || p.url || '');
  if (!norm) return { ok: false, error: '公网地址格式不正确，请填写例如 http://1.2.3.4:18768 或 https://你的域名' };
  const blocked = isBlockedEntryUrl(norm + '/');
  if (blocked) return { ok: false, error: blocked };
  saveConfig({ url: norm + '/', connMode: 'public', publicUrl: norm });
  relaunchSoon();
  return { ok: true, mode, url: norm + '/', publicUrl: norm };
});

// 内网直连：自动搜索同一内网下的服务器（扫描各网卡所在网段的 18768 / 8765 端口）
ipcMain.handle('scan-lan', async () => {
  try { return await scanLanServers(); }
  catch (err) { return { ok: false, servers: [], error: err.message || '搜索失败' }; }
});

// 测试一个服务器地址是否可达（内网服务器 / 公网地址）
ipcMain.handle('test-server', async (event, payload) => {
  const p = payload && typeof payload === 'object' ? payload : {};
  let base = '';
  if (p.mode === 'public') base = normalizePublicUrl(p.url || '');
  else base = normalizeUrl(p.url || '');
  if (!base) return { ok: false, error: '地址格式不正确' };
  const res = await probeHttpJson(base + '/api/ping', 3500);
  if (res.ok && res.data && res.data.ok) {
    return { ok: true, url: base + '/', name: res.data.name || '远程控制服务端', publicUrl: res.data.publicUrl || '', version: res.data.version || '' };
  }
  return { ok: false, error: res && res.error === 'timeout' ? '连接超时：请检查地址、端口与防火墙' : '无法连接到该地址：请确认服务端已启动且地址正确' };
});

ipcMain.handle('save-url', (event, rawUrl) => {
  const url = normalizeUrl(rawUrl);
  if (!url) return { ok: false, error: '地址不能为空' };
  const blocked = isBlockedEntryUrl(url + '/');
  if (blocked) return { ok: false, error: blocked };
  saveConfig({ url });
  relaunchSoon();
  return { ok: true, url };
});

// 玩家端设置页读到主机 /api/wol 后通过桥接保存到这里，主机离线时「开启主机」可直接使用
ipcMain.handle('save-wol', (event, mac, broadcast, port, extra) => {
  const cur = loadConfig().wol || {};
  const merged = {
    mac, broadcast, port,
    lanIps: (extra && Array.isArray(extra.lanIps)) ? extra.lanIps : cur.lanIps,
    peers: (extra && Array.isArray(extra.peers)) ? extra.peers : cur.peers,
  };
  const wol = sanitizeWol(merged);
  const saved = saveConfig({ wol });
  return { ok: !!saved, wol: saved ? saved.wol : wol };
});

ipcMain.handle('wake-host', async () => {
  return wakeHostSmart();
});

ipcMain.handle('reconnect', () => {
  const url = currentUrl || loadConfig().url;
  if (mainWindow && url) {
    mainWindow.loadURL(url).catch(() => {});
    return { ok: true, url };
  }
  return { ok: false };
});

ipcMain.handle('open-external', (event, url) => {
  if (typeof url === 'string' && /^https?:\/\//i.test(url)) {
    shell.openExternal(url);
  }
});

// ---------------------------------------------------------------- 菜单（保留 F5 刷新、全屏等快捷键）
function buildMenu() {
  const template = [
    {
      label: '文件',
      submenu: [
        { label: '刷新', accelerator: 'F5', click: () => { if (mainWindow) mainWindow.webContents.reloadIgnoringCache(); } },
        { label: '全屏', role: 'togglefullscreen' },
        { type: 'separator' },
        { label: '连接设置', click: () => showSetup('') },
        { type: 'separator' },
        { label: '退出', role: 'quit' },
      ],
    },
    {
      label: '视图',
      submenu: [
        { label: '放大', role: 'zoomIn' },
        { label: '缩小', role: 'zoomOut' },
        { label: '重置缩放', role: 'resetZoom' },
        { type: 'separator' },
        { label: '开发者工具', role: 'toggleDevTools' },
      ],
    },
  ];
  Menu.setApplicationMenu(Menu.buildFromTemplate(template));
}

// 本机服务端的直连 HTTPS 使用自签证书（手机同 Wi-Fi 直连时浏览器会提示信任），
// 桌面端只对本机 / 内网 / Tailscale 地址的自签证书放行，避免跳转到 https 时因证书错误停在空白页。
function configuredTrustedHosts() {
  const set = new Set();
  const addRaw = (raw) => {
    try {
      let s = String(raw || '').trim();
      if (!s) return;
      if (!/^https?:\/\//i.test(s)) s = 'http://' + s;
      const u = new URL(s);
      if (u.hostname) set.add(u.hostname.toLowerCase().replace(/^\[|\]$/g, ''));
    } catch (_) { /* ignore */ }
  };
  try {
    const cfg = loadConfig();
    addRaw(cfg.url);
    addRaw(cfg.publicUrl);
  } catch (_) { /* ignore */ }
  // 本机服务端配置里的公网地址 / 公网服务地址
  const candidates = [
    path.join(__dirname, '..', 'host', 'data', 'config.json'),
    path.join(process.resourcesPath || '', 'host', 'data', 'config.json'),
    path.join(process.resourcesPath || '', 'app.asar.unpacked', 'host', 'data', 'config.json'),
  ];
  for (const p of candidates) {
    try {
      const j = JSON.parse(fs.readFileSync(p, 'utf8'));
      addRaw(j && j.remote && j.remote.publicServer);
      addRaw(j && j.remote && j.remote.publicUrl);
    } catch (_) { /* ignore */ }
  }
  return set;
}
function isTrustedLanHost(hostname) {
  const h = String(hostname || '').toLowerCase().replace(/^\[|\]$/g, '');
  if (!h) return false;
  if (h === 'localhost' || h === '127.0.0.1' || h === '::1') return true;
  if (configuredTrustedHosts().has(h)) return true;
  if (/\.ts\.net$/.test(h) || /\.local$/.test(h)) return true;
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(h);
  if (!m) return false;
  const a = Number(m[1]); const b = Number(m[2]);
  return a === 10 || (a === 192 && b === 168) || (a === 172 && b >= 16 && b <= 31) || (a === 100 && b >= 64 && b <= 127);
}
app.on('certificate-error', (event, webContents, url, error, certificate, callback) => {
  try {
    const u = new URL(url);
    if (/^https?:$/.test(u.protocol) && isTrustedLanHost(u.hostname)) {
      event.preventDefault();
      callback(true);
      return;
    }
  } catch (err) { /* ignore */ }
  callback(false);
});

// ---------------------------------------------------------------- 启动
// 管理员权限：手机控制电脑玩游戏需要内嵌服务端具备管理员权限（键鼠输入注入、切换主屏、UAC 远程协助）。
// 打包清单已声明 requireAdministrator（见 package.json build.win.requestedExecutionLevel），Windows 启动时
// 直接以管理员身份运行；若以普通权限启动（例如开发模式 electron . 或清单未生效），这里通过 UAC 自动重启提权。
const ELEVATE_ATTEMPT_FLAG = '--elevated-attempt';
function isWindowsAdmin() {
  if (process.platform !== 'win32') return true;
  try {
    execFileSync('fltmc.exe', [], { timeout: 3000, windowsHide: true, stdio: 'ignore' });
    return true;
  } catch (err) {
    return false;
  }
}

function relaunchAsAdmin() {
  if (process.platform !== 'win32') return false;
  try {
    const q = (s) => "'" + String(s).replace(/'/g, "''") + "'";
    const qa = (s) => {
      const v = String(s);
      if (!/[\s"]/.test(v)) return v;
      return '"' + v.replace(/(\\*)"/g, '$1$1\\"').replace(/(\\+)$/, '$1$1') + '"';
    };
    const args = process.argv.slice(1).concat(ELEVATE_ATTEMPT_FLAG);
    // 稍等本进程退出后再拉起，避免新进程抢不到单实例锁；UAC 由 -Verb RunAs 弹出
    const ps = `Start-Sleep -Milliseconds 600; Start-Process -FilePath ${q(process.execPath)} -ArgumentList ${q(args.map(qa).join(' '))} -Verb RunAs`;
    const child = spawn('powershell.exe', ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-Command', ps], {
      detached: true, windowsHide: true, stdio: 'ignore',
    });
    child.unref();
    return true;
  } catch (err) {
    return false;
  }
}

const elevateRequested = process.platform === 'win32'
  && process.env.CLOUDPLAY_NO_ELEVATE !== '1'
  && !process.argv.includes(ELEVATE_ATTEMPT_FLAG)
  && !isWindowsAdmin();
const elevated = elevateRequested && relaunchAsAdmin();
if (elevated) {
  app.exit(0);
} else {
  const gotLock = app.requestSingleInstanceLock();
  if (!gotLock) {
    app.quit();
  } else {
    app.on('second-instance', () => {
      if (mainWindow) {
        if (mainWindow.isMinimized()) mainWindow.restore();
        mainWindow.focus();
      }
    });

    app.whenReady().then(async () => {
      buildMenu();
      // 先启动内嵌服务端（host 自己就实现了 /api/wol/relay* 中继接口）；
      // 只有内置服务端无法启动时才由桌面壳兜底监听中继端口，避免抢占 18768 导致 host 启动即退出、窗口黑屏。
      await ensureWindowsFirewallRules();
      const hostOk = await startLocalHost();
      if (!hostOk) startRelayServer();
      const cfg = loadConfig();
      createMainWindow(cfg.url);
    });

    app.on('window-all-closed', () => {
      stopLocalHost();
      app.quit();
    });
    app.on('before-quit', () => { stopLocalHost(); });
  }
}
