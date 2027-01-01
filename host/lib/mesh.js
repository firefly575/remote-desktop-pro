'use strict';
/**
 * 多端互联（Mesh）：设备发现 + 远程控制 / 远程游戏协调
 *
 * 每个安装的客户端既是控制端也是被控端：
 *   - PC 端：随应用打包的 Node 主机服务（server.js），本模块负责局域网 UDP 广播发现、
 *     Tailscale 在线节点探测、ADB 数据线手机探测、令牌校验与连接地址生成。
 *   - 手机端：内嵌 RemoteAgent（Android，:18770）同样广播 UDP 信标并提供 /api/device、/api/games、
 *     /api/launch、/controller 等接口。
 *
 * 所有设备令牌默认 "1"（config.remote.controlToken）。
 */
const dgram = require('dgram');
const http = require('http');
const https = require('https');
const net = require('net');
const os = require('os');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { execFile } = require('child_process');
const util = require('./util');

const BEACON_PORT_DEFAULT = 18771;
const AGENT_PORT_DEFAULT = 18770;
const ADB_FORWARD_PORT = 18772;
const BEACON_TTL_MS = 12000;
const ADB_TTL_MS = 9000;
// 内网主动扫描兜底：不依赖 Tailscale / 路由器广播转发，直接探测同一内网网段的电脑主机和手机代理
const LAN_SCAN_INTERVAL_MS = 15000;
const LAN_SCAN_TTL_MS = 45000;
const LAN_SCAN_TIMEOUT_MS = 380;
const LAN_SCAN_CONCURRENCY = 80;
// 公网查找 / 中转服务（与 Tailscale / 内网发现互相独立）
const PUBLIC_POLL_MS = 5000;

let opts = null;
let started = false;
let beaconSock = null;
let beaconTimer = null;
let refreshTimer = null;
let refreshing = false;
let beaconBuf = null;
let identity = null;
let tsCache = { at: 0, data: null };
let adbCache = { at: 0, data: [] };
let adbFwd = new Map(); // serial -> { at, ok }
let devices = []; // 最新一次刷新得到的其它设备（不含本机）
let lastRefreshOkAt = 0; // 最近一次设备刷新成功的时间，用于避免刷新异常时旧在线列表一直残留
let lastLog = '';
let lanScanPeers = new Map(); // key `id|ip` -> 主动扫描 / 单播探测到的设备（比 UDP 信标 TTL 更长）
let lanScanRunning = false;
let lastLanScanAt = 0;
// 公网服务端客户端状态：注册上报、接收同服务下的设备列表、维持反连隧道
let publicPollTimer = null;
let publicPolling = false;
let publicState = {
  configured: '', apiBase: '', host: '', key: '', tunnelPort: 0,
  ports: null, devices: new Map(), controlSock: null, controlReady: false,
  lastOkAt: 0, lastError: '',
};

function cfgRemote() {
  const c = opts && opts.getConfig ? opts.getConfig() : {};
  const r = (c && c.remote && typeof c.remote === 'object') ? c.remote : {};
  return {
    enabled: r.enabled !== false,
    deviceName: String(r.deviceName || '').trim(),
    controlToken: String(r.controlToken == null ? '1' : r.controlToken).trim() || '1',
    agentPort: parseInt(r.agentPort, 10) || AGENT_PORT_DEFAULT,
    adbPath: String(r.adbPath || '').trim(),
    beaconPort: parseInt(r.beaconPort, 10) || BEACON_PORT_DEFAULT,
    publicUrl: util.normalizePublicUrl(r.publicUrl || ''),
    publicServer: util.normalizePublicServerUrl(r.publicServer || ''),
  };
}

function logInfo(msg) {
  try { util.log.info(`[mesh] ${msg}`); } catch (_) { /* ignore */ }
}
function logWarn(msg) {
  try { util.log.warn(`[mesh] ${msg}`); } catch (_) { /* ignore */ }
}

// ---------------------------------------------------------------- 身份

function loadIdentity() {
  const file = path.join(util.DATA_DIR, 'device.json');
  let raw = null;
  try { raw = JSON.parse(fs.readFileSync(file, 'utf8')); } catch (_) { /* first run */ }
  const id = (raw && typeof raw.id === 'string' && /^[A-Za-z0-9_.-]{4,64}$/.test(raw.id))
    ? raw.id
    : 'pc-' + crypto.randomBytes(6).toString('hex');
  const host = (os.hostname() || 'PC').replace(/\.local$/i, '');
  const name = (raw && typeof raw.name === 'string' && raw.name.trim()) || host || '电脑端';
  if (!raw || raw.id !== id || raw.name !== name) {
    try {
      fs.mkdirSync(util.DATA_DIR, { recursive: true });
      util.saveJson(file, { id, name });
    } catch (_) { /* ignore */ }
  }
  return { id, name };
}

function deviceName() {
  const r = cfgRemote();
  return r.deviceName || (identity && identity.name) || os.hostname() || '电脑端';
}

function localToken() {
  return cfgRemote().controlToken || '1';
}

// ---------------------------------------------------------------- 网络工具

function isTailscaleIp(ip) {
  if (!/^\d+\.\d+\.\d+\.\d+$/.test(String(ip || ''))) return false;
  const parts = ip.split('.').map(Number);
  return parts[0] === 100 && parts[1] >= 64 && parts[1] <= 127;
}

// 虚拟网卡（VMware / Hyper-V / WSL / VirtualBox 等）地址其它设备无法直达，不作为内网直连地址广播/探测
const VIRTUAL_IF_RE = /(vmware|vmnet|virtualbox|vbox|hyper-v|vethernet|wsl|docker|loopback|tailscale|zerotier|npcap|bluetooth|蓝牙|vnic|virtual|虚拟)/i;

function selfIps() {
  const real = [];
  const all = [];
  const ts = [];
  try {
    const ifs = os.networkInterfaces();
    for (const name of Object.keys(ifs)) {
      const virtual = VIRTUAL_IF_RE.test(name);
      for (const it of ifs[name] || []) {
        if (it.internal) continue;
        if (it.family !== 'IPv4' && it.family !== 4) continue;
        const ip = String(it.address || '').split('%')[0];
        if (!ip || ip.startsWith('169.254.')) continue;
        if (isTailscaleIp(ip)) ts.push(ip);
        else {
          all.push(ip);
          if (!virtual) real.push(ip);
        }
      }
    }
  } catch (_) { /* ignore */ }
  const uniq = (arr) => Array.from(new Set(arr)).sort();
  // 优先只广播真实物理 / 无线网卡地址；极端情况下一块都识别不到时退回全部非 Tailscale 地址
  return { lan: uniq(real.length ? real : all), tailscale: uniq(ts) };
}

function broadcastOf(ip, netmask) {
  try {
    const a = ip.split('.').map(Number);
    const m = netmask.split('.').map(Number);
    if (a.length !== 4 || m.length !== 4) return '';
    return [0, 1, 2, 3].map((i) => ((a[i] & m[i]) | (~m[i] & 255)) & 255).join('.');
  } catch (_) { return ''; }
}

// 本机可用于内网直连的真实网卡（带子网掩码）；识别不到真实网卡时退回全部非 Tailscale IPv4
function lanInterfaces() {
  const real = [];
  const all = [];
  try {
    const ifs = os.networkInterfaces();
    for (const name of Object.keys(ifs)) {
      const virtual = VIRTUAL_IF_RE.test(name);
      for (const it of ifs[name] || []) {
        if (it.internal || (it.family !== 'IPv4' && it.family !== 4)) continue;
        const ip = String(it.address || '').split('%')[0];
        if (!ip || ip.startsWith('169.254.') || isTailscaleIp(ip)) continue;
        const item = { name, ip, netmask: String(it.netmask || '255.255.255.0') };
        all.push(item);
        if (!virtual) real.push(item);
      }
    }
  } catch (_) { /* ignore */ }
  return real.length ? real : all;
}

// 本机各内网网段的主机地址（默认扫本机所在 /24；掩码小于 /24 时只扫本机 /24，避免 /16 大范围扫描）
function lanScanTargets() {
  const set = new Set();
  for (const it of lanInterfaces()) {
    const a = String(it.ip || '').split('.').map(Number);
    const m = String(it.netmask || '').split('.').map(Number);
    if (a.length !== 4 || m.length !== 4 || a.some((x) => !Number.isFinite(x)) || m.some((x) => !Number.isFinite(x))) continue;
    let size = 1;
    for (let i = 0; i < 4; i++) size *= (256 - m[i]);
    if (size > 2 && size <= 256) {
      const n = ((a[0] & m[0]) << 24 | (a[1] & m[1]) << 16 | (a[2] & m[2]) << 8 | (a[3] & m[3])) >>> 0;
      for (let i = 1; i < size - 1; i++) {
        const v = (n + i) >>> 0;
        const ip = `${(v >>> 24) & 255}.${(v >>> 16) & 255}.${(v >>> 8) & 255}.${v & 255}`;
        if (ip !== it.ip) set.add(ip);
      }
    } else {
      const prefix = `${a[0]}.${a[1]}.${a[2]}.`;
      for (let h = 1; h <= 254; h++) {
        const ip = prefix + h;
        if (ip !== it.ip) set.add(ip);
      }
    }
  }
  return Array.from(set);
}

async function mapWithConcurrency(items, concurrency, worker) {
  let idx = 0;
  const n = Math.max(1, Math.min(concurrency, items.length));
  const runners = [];
  for (let i = 0; i < n; i++) {
    runners.push((async () => {
      while (idx < items.length) {
        const item = items[idx++];
        try { await worker(item); } catch (_) { /* ignore single host */ }
      }
    })());
  }
  await Promise.all(runners);
}

function httpJson(urlStr, o = {}) {
  return new Promise((resolve) => {
    let u;
    try { u = new URL(urlStr); } catch (err) { resolve({ ok: false, error: 'bad url' }); return; }
    const lib = u.protocol === 'https:' ? https : http;
    const body = o.body == null ? null : Buffer.from(typeof o.body === 'string' ? o.body : JSON.stringify(o.body), 'utf8');
    const headers = Object.assign({ Accept: 'application/json' }, o.headers || {});
    if (body) {
      headers['Content-Type'] = 'application/json';
      headers['Content-Length'] = String(body.length);
    }
    const req = lib.request({
      protocol: u.protocol,
      hostname: u.hostname,
      port: u.port || (u.protocol === 'https:' ? 443 : 80),
      path: u.pathname + u.search,
      method: o.method || (body ? 'POST' : 'GET'),
      headers,
      timeout: o.timeout || 1500,
      rejectUnauthorized: false,
    }, (res) => {
      const chunks = [];
      let len = 0;
      res.on('data', (c) => {
        len += c.length;
        if (len > 1024 * 1024) { try { req.destroy(); } catch (_) { /* ignore */ } return; }
        chunks.push(c);
      });
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString('utf8');
        let data = null;
        try { data = JSON.parse(text); } catch (_) { data = null; }
        resolve({ ok: res.statusCode >= 200 && res.statusCode < 300, status: res.statusCode, data, text });
      });
    });
    req.on('timeout', () => { try { req.destroy(new Error('timeout')); } catch (_) { /* ignore */ } });
    req.on('error', (err) => resolve({ ok: false, error: err.message || 'error' }));
    if (body) req.write(body);
    req.end();
  });
}

function runCmd(file, args, timeout = 4000) {
  return new Promise((resolve) => {
    try {
      execFile(file, args, { timeout, windowsHide: true, maxBuffer: 4 * 1024 * 1024 }, (err, stdout) => {
        resolve({ ok: !err, stdout: String(stdout || ''), error: err ? err.message : '', code: err ? String(err.code || '') : '', killed: !!(err && err.killed) });
      });
    } catch (err) {
      resolve({ ok: false, stdout: '', error: err.message });
    }
  });
}

// Tailscale 命令行：安装到 Windows 后不一定在当前进程的 PATH 中（尤其是打包后的客户端），
// 依次尝试 PATH 与各平台常见安装位置，确保能读取“当前使用这一方”的 Tailscale 节点列表。
let tailscaleCliCache = '';
async function runTailscale(args, timeout = 4500) {
  const candidates = [];
  if (tailscaleCliCache) candidates.push(tailscaleCliCache);
  if (process.env.TAILSCALE_CLI) candidates.push(process.env.TAILSCALE_CLI);
  candidates.push('tailscale');
  if (process.platform === 'win32') {
    const pf = process.env.ProgramFiles || 'C:\\Program Files';
    const pf86 = process.env['ProgramFiles(x86)'] || 'C:\\Program Files (x86)';
    const local = process.env.LOCALAPPDATA || '';
    candidates.push(path.join(pf, 'Tailscale', 'tailscale.exe'));
    candidates.push(path.join(pf86, 'Tailscale', 'tailscale.exe'));
    if (local) candidates.push(path.join(local, 'Tailscale', 'tailscale.exe'));
  } else if (process.platform === 'darwin') {
    candidates.push('/Applications/Tailscale.app/Contents/MacOS/Tailscale');
    candidates.push('/usr/local/bin/tailscale');
  } else {
    candidates.push('/usr/bin/tailscale', '/usr/local/bin/tailscale');
  }
  const seen = new Set();
  let last = { ok: false, stdout: '', error: '' };
  for (const file of candidates) {
    if (!file || seen.has(file)) continue;
    seen.add(file);
    const res = await runCmd(file, args, timeout);
    if (res.ok && res.stdout) {
      tailscaleCliCache = file;
      return res;
    }
    last = res;
    // 命令本身存在但执行失败（未登录 / 超时等）时不再尝试其它路径，避免重复等待；
    // 只有 PATH 中找不到该命令（ENOENT）才继续尝试绝对路径。
    if (res.killed || (res.code && res.code !== 'ENOENT')) return res;
  }
  return last;
}

// ---------------------------------------------------------------- UDP 信标

function startBeacon() {
  try {
    const r = cfgRemote();
    beaconSock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    beaconSock.on('error', (err) => {
      logWarn(`beacon socket error: ${err.message}`);
      try { beaconSock.close(); } catch (_) { /* ignore */ }
      beaconSock = null;
    });
    beaconSock.on('message', (msg, rinfo) => {
      try {
        const data = JSON.parse(msg.toString('utf8'));
        if (!data || data.t !== 'cp-beacon') return;
        if (data.id === identity.id) return;
        let store = startBeacon.peers || (startBeacon.peers = new Map());
        const key = `${data.id}|${rinfo.address}`;
        store.set(key, {
          id: String(data.id || ''),
          name: String(data.name || '设备'),
          kind: data.kind === 'android' ? 'android' : 'pc',
          ip: rinfo.address,
          port: parseInt(data.port, 10) || 8765,
          agentPort: parseInt(data.agentPort, 10) || 0,
          at: Date.now(),
        });
      } catch (_) { /* ignore malformed */ }
    });
    beaconSock.bind(r.beaconPort, () => {
      try { beaconSock.setBroadcast(true); } catch (_) { /* ignore */ }
      logInfo(`udp beacon listening on :${r.beaconPort}`);
      sendBeacon();
      beaconTimer = setInterval(sendBeacon, 3000);
      if (beaconTimer.unref) beaconTimer.unref();
    });
  } catch (err) {
    logWarn(`beacon init failed: ${err.message}`);
  }
}

function sendBeacon() {
  if (!beaconSock || !identity) return;
  try {
    const r = cfgRemote();
    // 把“本机这一方正在运行的 Tailscale”看到的全部节点 IP 一并带给接收方：
    // 手机端无法直接执行 tailscale status，但收到电脑信标后可以继续探测这些 IP 上是否运行本软件。
    const tailscaleIps = [];
    try {
      const ts = tsCache && tsCache.data;
      for (const p of (ts && Array.isArray(ts.peers) ? ts.peers : [])) {
        for (const ip of p.ips || []) {
          if (/^\d+\.\d+\.\d+\.\d+$/.test(ip) && !tailscaleIps.includes(ip)) tailscaleIps.push(ip);
        }
      }
    } catch (_) { /* ignore */ }
    const payload = JSON.stringify({
      t: 'cp-beacon',
      id: identity.id,
      name: deviceName(),
      kind: 'pc',
      port: parseInt(opts.getPort ? opts.getPort() : 8765, 10) || 8765,
      agentPort: r.agentPort,
      ver: '2.0.0',
      ts: Date.now(),
      tailscaleIps: tailscaleIps.slice(0, 128),
    });
    beaconBuf = Buffer.from(payload, 'utf8');
    const targets = new Set(['255.255.255.255']);
    try {
      const ifs = os.networkInterfaces();
      for (const name of Object.keys(ifs)) {
        for (const it of ifs[name] || []) {
          if (it.internal || (it.family !== 'IPv4' && it.family !== 4)) continue;
          const ip = String(it.address || '').split('%')[0];
          if (!ip || ip.startsWith('169.254.') || isTailscaleIp(ip)) continue;
          if (VIRTUAL_IF_RE.test(name)) continue;
          const b = broadcastOf(ip, it.netmask);
          if (b) targets.add(b);
        }
      }
    } catch (_) { /* ignore */ }
    // 跨网段 / Tailscale：广播出不了本网段，改为向已知对端逐个单播信标，
    // 让手机 Hub（监听 UDP 18771：0.0.0.0）也能发现电脑并拉取电脑游戏。
    const addUnicast = (ip) => {
      const v = String(ip || '').trim();
      if (!/^\d+\.\d+\.\d+\.\d+$/.test(v)) return;
      if (v.startsWith('0.') || v.startsWith('127.') || v.startsWith('169.254.')) return;
      targets.add(v);
    };
    try {
      const ts = tsCache && tsCache.data;
      if (ts && Array.isArray(ts.peers)) {
        for (const p of ts.peers) {
          for (const ip of p.ips || []) addUnicast(ip);
        }
      }
      for (const d of Array.from(devices || [])) {
        for (const ip of (d.tailscale_ips || [])) addUnicast(ip);
        for (const ip of (d.lan_ips || [])) addUnicast(ip);
      }
    } catch (_) { /* ignore */ }
    for (const t of targets) {
      try { beaconSock.send(beaconBuf, 0, beaconBuf.length, r.beaconPort, t, () => {}); } catch (_) { /* ignore */ }
    }
  } catch (_) { /* ignore */ }
}

// ---------------------------------------------------------------- Tailscale / ADB

function tailscaleStatus(force) {
  const now = Date.now();
  if (!force && tsCache.data && now - tsCache.at < 15000) return Promise.resolve(tsCache.data);
  return runTailscale(['status', '--json'], 4500).then((res) => {
    let data = { self: null, peers: [], peerIps: [], backendState: '' };
    if (res.ok && res.stdout) {
      try {
        const raw = JSON.parse(res.stdout);
        const mapPeer = (p) => ({
          name: String(p.HostName || p.DNSName || '').split('.')[0] || '设备',
          os: String(p.OS || ''),
          // 收集 Tailscale 返回的全部 IPv4 地址；是否运行本软件不依赖 Tailscale 的在线标记，
          // 后面会逐个 IP 实际探测本软件接口来确认。
          ips: Array.isArray(p.TailscaleIPs)
            ? Array.from(new Set(p.TailscaleIPs.filter((x) => /^\d+\.\d+\.\d+\.\d+$/.test(String(x)))))
            : [],
          online: p.Online === true,
        });
        const self = raw.Self ? mapPeer(raw.Self) : null;
        const peers = [];
        const peerIps = [];
        for (const k of Object.keys(raw.Peer || {})) {
          const p = mapPeer(raw.Peer[k]);
          if (!p.ips.length) continue;
          peers.push(p);
          for (const ip of p.ips) if (!peerIps.includes(ip)) peerIps.push(ip);
        }
        data = { self, peers, peerIps, backendState: String(raw.BackendState || '') };
      } catch (_) { /* ignore */ }
    }
    tsCache = { at: now, data };
    return data;
  });
}

function adbDevices(force) {
  const now = Date.now();
  if (!force && now - adbCache.at < 4000) return Promise.resolve(adbCache.data);
  const r = cfgRemote();
  const adb = r.adbPath || 'adb';
  return runCmd(adb, ['devices', '-l'], 4000).then((res) => {
    const out = [];
    if (res.ok && res.stdout) {
      const lines = res.stdout.split(/\r?\n/).slice(1);
      for (const line of lines) {
        const t = line.trim();
        if (!t) continue;
        const m = t.match(/^(\S+)\s+(\S+)(.*)$/);
        if (!m) continue;
        const state = m[2];
        const rest = m[3] || '';
        const modelM = rest.match(/\bmodel:(\S+)/);
        const productM = rest.match(/\bproduct:(\S+)/);
        out.push({
          serial: m[1],
          state,
          model: modelM ? modelM[1].replace(/_/g, ' ') : '',
          product: productM ? productM[1] : '',
        });
      }
    }
    adbCache = { at: now, data: out };
    return out;
  });
}

function ensureAdbForward(serial, force) {
  const now = Date.now();
  const prev = adbFwd.get(serial);
  if (!force && prev && prev.ok && now - prev.at < 5000) return Promise.resolve(prev.ok);
  const adb = cfgRemote().adbPath || 'adb';
  return runCmd(adb, ['-s', serial, 'forward', `tcp:${ADB_FORWARD_PORT}`, 'tcp:' + cfgRemote().agentPort], 4000).then((res) => {
    const ok = res.ok;
    adbFwd.set(serial, { at: now, ok });
    return ok;
  });
}

// ---------------------------------------------------------------- 探测远端设备

async function probePc(base, token, timeout) {
  const res = await httpJson(`${base}/api/remote/info`, { headers: { 'X-Remote-Token': token }, timeout: timeout || 1400 });
  if (res.ok && res.data && res.data.ok && res.data.kind === 'pc') return res.data;
  return null;
}

async function probePhone(base, timeout) {
  const dev = await httpJson(`${base}/api/device`, { timeout: timeout || 1400 });
  if (!dev.ok || !dev.data || !dev.data.id) return null;
  const info = Object.assign({}, dev.data);
  info.kind = info.kind === 'android' ? 'android' : 'pc';
  const games = await httpJson(`${base}/api/games`, { timeout: timeout || 1400 });
  if (games.ok && games.data && Array.isArray(games.data.games)) info.games = games.data.games;
  else info.games = [];
  return info;
}

// 内网主动搜索：直接对同网段每个 IP 探测电脑玩家页（当前端口 / 18768 / 8765）与手机代理端口（18770）。
// 不依赖 Tailscale / tailscale 命令，也不要求路由器转发 UDP 广播；找到后写入 lanScanPeers 供 refreshDevices 合并。
async function probeLanHost(ip, token, pcPorts, agentPort) {
  const found = [];
  for (const port of pcPorts) {
    const info = await probePc(`http://${ip}:${port}`, token, LAN_SCAN_TIMEOUT_MS);
    if (info) {
      found.push({ id: info.id, name: info.name, kind: 'pc', ip, port: info.port || port, agentPort: 0 });
      return found; // 同一 IP 不会同时是电脑主机和手机代理
    }
  }
  const phone = await probePhone(`http://${ip}:${agentPort}`, LAN_SCAN_TIMEOUT_MS);
  if (phone && phone.kind === 'android') {
    found.push({ id: phone.id, name: phone.name, kind: 'android', ip, port: 0, agentPort: phone.port || agentPort });
  } else if (phone && phone.kind === 'pc') {
    // 某些旧版电脑主机也暴露了 /api/device：仍按电脑端记录
    found.push({ id: phone.id, name: phone.name, kind: 'pc', ip, port: agentPort, agentPort: 0 });
  }
  return found;
}

async function scanLanDevices(force) {
  if (!started || lanScanRunning) return;
  const now = Date.now();
  if (!force && now - lastLanScanAt < LAN_SCAN_INTERVAL_MS) return;
  lastLanScanAt = now;
  lanScanRunning = true;
  try {
    const targets = lanScanTargets();
    if (!targets.length) return;
    const token = localToken();
    const localPort = parseInt(opts.getPort ? opts.getPort() : 8765, 10) || 8765;
    const pcPorts = Array.from(new Set([localPort, 18768, 8765])).filter((p) => p > 0 && p <= 65535);
    const agentPort = cfgRemote().agentPort || AGENT_PORT_DEFAULT;
    // 已通过 UDP 信标或上次扫描知道的地址不重复探测，只扫未知主机
    const known = new Set();
    for (const b of Array.from((startBeacon.peers || new Map()).values())) {
      if (b && b.ip && now - b.at <= BEACON_TTL_MS) known.add(b.ip);
    }
    for (const b of Array.from(lanScanPeers.values())) {
      if (b && b.ip && now - b.at <= LAN_SCAN_TTL_MS) known.add(b.ip);
    }
    for (const d of devices || []) {
      for (const ip of (d.reach || []).concat(d.lan_ips || [])) if (ip) known.add(ip);
    }
    const pending = targets.filter((ip) => !known.has(ip));
    if (!pending.length) return;
    logInfo(`LAN scan: probing ${pending.length} hosts on local subnet`);
    await mapWithConcurrency(pending, LAN_SCAN_CONCURRENCY, async (ip) => {
      if (!started) return;
      const list = await probeLanHost(ip, token, pcPorts, agentPort);
      for (const f of list) {
        if (!f || !f.id || (identity && f.id === identity.id)) continue;
        lanScanPeers.set(`${f.id}|${f.ip}`, Object.assign({}, f, { at: Date.now() }));
      }
    });
    const cutoff = Date.now() - LAN_SCAN_TTL_MS;
    for (const [k, v] of Array.from(lanScanPeers.entries())) {
      if (!v || v.at < cutoff) lanScanPeers.delete(k);
    }
  } catch (err) {
    logWarn(`LAN scan failed: ${err.message}`);
  } finally {
    lanScanRunning = false;
  }
}

function appendUniqueIp(list, ip) {
  if (!ip || !/^\d+\.\d+\.\d+\.\d+$/.test(ip)) return;
  if (!list.includes(ip)) list.push(ip);
}

// ---------------------------------------------------------------- 公网查找 / 中转客户端

function parsePublicServer(raw) {
  const norm = util.normalizePublicServerUrl(raw || '');
  if (!norm) return null;
  try {
    const u = new URL(norm);
    return {
      raw: norm,
      apiBase: `${u.origin}${String(u.pathname || '').replace(/\/+$/, '')}`,
      host: u.hostname.replace(/^\[|\]$/g, ''),
      port: parseInt(u.port, 10) || (u.protocol === 'https:' ? 443 : 19000),
      key: String(u.searchParams.get('key') || '').trim(),
    };
  } catch (_) { return null; }
}

function teardownPublicTunnel() {
  const sock = publicState.controlSock;
  publicState.controlSock = null;
  publicState.controlReady = false;
  if (sock) { try { sock.destroy(); } catch (_) { /* ignore */ } }
}

function teardownPublicServer() {
  teardownPublicTunnel();
  publicState.apiBase = '';
  publicState.host = '';
  publicState.key = '';
  publicState.tunnelPort = 0;
  publicState.ports = null;
  publicState.devices = new Map();
  publicState.lastOkAt = 0;
  publicState.lastError = '';
  publicState.configured = '';
}

function publicLocalPort(service) {
  if (service === 'https') return Number(opts && opts.getHttpsPort ? opts.getHttpsPort() : 0) || 0;
  return parseInt(opts && opts.getPort ? opts.getPort() : 8765, 10) || 8765;
}

function handlePublicOpen(connId, service, host, tunnelPort, key) {
  if (!connId) return;
  const localPort = publicLocalPort(service);
  if (!localPort) return;
  const local = net.connect({ host: '127.0.0.1', port: localPort });
  const dataSock = net.connect({ host, port: tunnelPort });
  let localReady = false;
  let dataReady = false;
  let piped = false;
  const closeBoth = () => {
    if (piped) return;
    piped = true;
    try { local.destroy(); } catch (_) { /* ignore */ }
    try { dataSock.destroy(); } catch (_) { /* ignore */ }
  };
  const maybePipe = () => {
    if (piped || !localReady || !dataReady) return;
    piped = true;
    try { local.pipe(dataSock); dataSock.pipe(local); } catch (_) { closeBoth(); }
  };
  local.setNoDelay(true);
  dataSock.setNoDelay(true);
  local.on('connect', () => { localReady = true; maybePipe(); });
  dataSock.on('connect', () => {
    try { dataSock.write(`DATA ${identity.id} ${connId} ${key || ''}\n`); } catch (_) { closeBoth(); return; }
    dataReady = true;
    maybePipe();
  });
  local.on('error', closeBoth);
  dataSock.on('error', closeBoth);
  local.on('close', closeBoth);
  dataSock.on('close', closeBoth);
}

function ensurePublicTunnel(cfg) {
  const s = publicState;
  const tunnelPort = s.tunnelPort || 19001;
  if (s.controlSock && !s.controlSock.destroyed && s.controlReady
    && s.controlHost === cfg.host && s.controlPort === tunnelPort) return;
  teardownPublicTunnel();
  const sock = net.connect({ host: cfg.host, port: tunnelPort });
  s.controlSock = sock;
  s.controlHost = cfg.host;
  s.controlPort = tunnelPort;
  s.controlReady = false;
  let buf = '';
  sock.setNoDelay(true);
  sock.on('connect', () => {
    try { sock.write(`CTRL ${identity.id} ${cfg.key || ''}\n`); } catch (_) { /* ignore */ }
  });
  sock.on('data', (chunk) => {
    buf += chunk.toString('utf8');
    if (buf.length > 65536) { try { sock.destroy(); } catch (_) { /* ignore */ } return; }
    let idx;
    while ((idx = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, idx).replace(/\r$/, '');
      buf = buf.slice(idx + 1);
      if (line === 'OK') {
        s.controlReady = true;
      } else if (line.startsWith('OPEN ')) {
        const parts = line.split(/\s+/);
        handlePublicOpen(parts[1], parts[2] || 'http', cfg.host, tunnelPort, cfg.key);
      } else if (line.startsWith('ERR')) {
        s.lastError = line === 'ERR key' ? '公网服务端访问密钥不正确' : `公网服务端错误: ${line}`;
      }
    }
  });
  sock.on('close', () => {
    if (s.controlSock === sock) { s.controlSock = null; s.controlReady = false; }
  });
  sock.on('error', (err) => {
    s.lastError = (err && err.message) || '公网隧道连接失败';
    if (s.controlSock === sock) { s.controlSock = null; s.controlReady = false; }
  });
}

function publicRegisterOnce() {
  if (publicPolling || !started || !opts) return;
  const cfg = parsePublicServer(cfgRemote().publicServer);
  if (!cfg) {
    if (publicState.configured) teardownPublicServer();
    return;
  }
  if (publicState.configured !== cfg.raw) {
    // 配置变更：清掉旧服务的设备与隧道，重新注册
    teardownPublicServer();
    publicState.configured = cfg.raw;
  }
  publicPolling = true;
  (async () => {
    try {
      const port = parseInt(opts.getPort ? opts.getPort() : 8765, 10) || 8765;
      const httpsPort = Number(opts.getHttpsPort ? opts.getHttpsPort() : 0) || 0;
      const services = { http: port };
      if (httpsPort > 0) services.https = httpsPort;
      const ips = selfIps();
      const body = {
        id: identity.id,
        name: deviceName(),
        kind: 'pc',
        services,
        http_port: port,
        https_port: httpsPort,
        lan_ips: ips.lan || [],
        tailscale_ips: ips.tailscale || [],
        games: localGames(),
        key: cfg.key,
      };
      const res = await httpJson(`${cfg.apiBase}/api/register`, { method: 'POST', body, timeout: 5000 });
      if (!res.ok || !res.data || !res.data.ok) {
        throw new Error((res.data && res.data.error) || '公网服务端不可达');
      }
      const data = res.data;
      publicState.apiBase = cfg.apiBase;
      publicState.host = cfg.host;
      publicState.key = cfg.key;
      publicState.tunnelPort = Number(data.tunnelPort) || publicState.tunnelPort || 19001;
      publicState.ports = (data.self && data.self.ports) || null;
      publicState.lastOkAt = Date.now();
      publicState.lastError = '';
      const next = new Map();
      for (const d of data.devices || []) {
        if (!d || !d.id || d.id === identity.id) continue;
        // 过滤明显离线的设备（服务端 TTL 已经过滤，这里再兜底一次）
        if (d.last_seen && Date.now() - Number(d.last_seen) > 45000) continue;
        next.set(d.id, d);
      }
      publicState.devices = next;
      ensurePublicTunnel(cfg);
    } catch (err) {
      publicState.lastError = (err && err.message) || String(err);
      if (Date.now() - publicState.lastOkAt > 8000) publicState.devices = new Map();
      teardownPublicTunnel();
    } finally {
      publicPolling = false;
    }
  })();
}

function publicServerStatus() {
  const cfg = parsePublicServer(cfgRemote().publicServer);
  return {
    configured: !!cfg,
    address: cfg ? cfg.raw : '',
    apiBase: publicState.apiBase || (cfg ? cfg.apiBase : ''),
    ok: !!(cfg && publicState.lastOkAt && Date.now() - publicState.lastOkAt < 15000),
    last_ok_at: publicState.lastOkAt || 0,
    error: publicState.lastError || '',
    self_ports: publicState.ports || null,
    devices: Array.from(publicState.devices.values()).map((d) => ({
      id: d.id, name: d.name || '设备', kind: d.kind || 'pc', ports: d.ports || {},
      http_port: d.http_port || 0, https_port: d.https_port || 0, agent_port: d.agent_port || 0,
      last_seen: d.last_seen || 0,
    })),
  };
}

// ---------------------------------------------------------------- 设备刷新（UDP + Tailscale + 内网扫描 + ADB + 公网服务）

async function refreshDevices() {
  if (refreshing || !started) return;
  refreshing = true;
  try {
    const r = cfgRemote();
    const token = localToken();
    const port = parseInt(opts.getPort ? opts.getPort() : 8765, 10) || 8765;
    const found = new Map(); // id -> device
    const now = Date.now();

    const put = (d) => {
      if (!d || !d.id || d.id === identity.id) return null;
      let cur = found.get(d.id);
      if (!cur) {
        cur = {
          id: d.id, name: d.name || '设备', kind: d.kind === 'android' ? 'android' : 'pc',
          lan_ips: [], tailscale_ips: [], reach: [], http_port: d.http_port || d.port || port,
          https_port: d.https_port || 0,
          agent_port: d.agent_port || 0, games: [], usb_serial: '', online: true,
          public_url: '',
        };
        found.set(d.id, cur);
      }
      cur.name = cur.name || d.name;
      for (const ip of d.lan_ips || []) appendUniqueIp(cur.lan_ips, ip);
      for (const ip of d.tailscale_ips || []) appendUniqueIp(cur.tailscale_ips, ip);
      if (d.public_url) cur.public_url = util.normalizePublicUrl(d.public_url) || cur.public_url || '';
      if (d.ip) {
        if (isTailscaleIp(d.ip)) appendUniqueIp(cur.tailscale_ips, d.ip);
        else appendUniqueIp(cur.lan_ips, d.ip);
        // 记录本次实际探测成功的地址：overview 的端点排序与前端选路都以它为准（跨网段时优先 Tailscale）
        if (!cur.reach.includes(d.ip)) cur.reach.push(d.ip);
      }
      if (Array.isArray(d.games)) cur.games = d.games;
      if (d.http_port) cur.http_port = d.http_port;
      if (d.https_port) cur.https_port = d.https_port;
      if (d.agent_port) cur.agent_port = d.agent_port;
      if (d.usb_serial) cur.usb_serial = d.usb_serial;
      if (d.control_modes) cur.control_modes = d.control_modes;
      return cur;
    };

    // 1) 局域网 UDP 信标
    const beaconStore = startBeacon.peers || new Map();
    const beacons = [];
    for (const [key, b] of Array.from(beaconStore.entries())) {
      if (now - b.at > BEACON_TTL_MS) { beaconStore.delete(key); continue; }
      beacons.push(b);
    }
    // 1b) 内网主动扫描 / 单播探测到的设备（即使 UDP 广播被防火墙或路由器拦截也能发现）
    for (const [key, b] of Array.from(lanScanPeers.entries())) {
      if (now - b.at > LAN_SCAN_TTL_MS) { lanScanPeers.delete(key); continue; }
      beacons.push(b);
    }
    // 2) Tailscale：读取“当前使用这一方”本机运行的 Tailscale 全部节点 IP，
    //    再逐个 IP 实际探测本软件的电脑主机端口 / 手机代理端口，确认对方确实在运行本软件。
    const tasks = [];
    const seenBase = new Set();
    const ts = await tailscaleStatus(false);
    const tsPeers = ts.peers || [];
    const selfTsIps = new Set((ts.self && ts.self.ips) || []);
    const pcPorts = Array.from(new Set([port, 18768, 8765])).filter((p) => p > 0 && p <= 65535);
    const agentPorts = Array.from(new Set([cfgRemote().agentPort || AGENT_PORT_DEFAULT, AGENT_PORT_DEFAULT]))
      .filter((p) => p > 0 && p <= 65535);
    const tsCandidates = [];
    for (const ip of (ts.peerIps && ts.peerIps.length ? ts.peerIps : tsPeers.flatMap((p) => p.ips || []))) {
      if (!ip || selfTsIps.has(ip)) continue;
      for (const pcPort of pcPorts) tsCandidates.push({ ip, role: 'pc', port: pcPort });
      for (const ap of agentPorts) tsCandidates.push({ ip, role: 'phone', port: ap });
    }
    if (tsCandidates.length) {
      const pcFound = new Set();
      const phoneFound = new Set();
      tasks.push(mapWithConcurrency(tsCandidates, 12, async (cand) => {
        if (cand.role === 'pc' && pcFound.has(cand.ip)) return;
        if (cand.role === 'phone' && phoneFound.has(cand.ip)) return;
        const base = `http://${cand.ip}:${cand.port}`;
        if (seenBase.has(base)) return;
        seenBase.add(base);
        if (cand.role === 'pc') {
          const info = await probePc(base, token, 1200);
          if (info && info.id && info.id !== identity.id) {
            pcFound.add(cand.ip);
            put({
              id: info.id, name: info.name, kind: 'pc', ip: cand.ip,
              lan_ips: info.lan_ips, tailscale_ips: info.tailscale_ips,
              http_port: info.port || cand.port, https_port: info.https_port || 0, games: info.games || [],
              public_url: info.public_url || info.publicUrl || '',
            });
          }
        } else {
          const info = await probePhone(base, 1200);
          if (info && info.id && info.id !== identity.id) {
            phoneFound.add(cand.ip);
            put({
              id: info.id, name: info.name, kind: info.kind === 'android' ? 'android' : 'pc', ip: cand.ip,
              lan_ips: info.lan_ips, tailscale_ips: info.tailscale_ips,
              http_port: info.kind === 'pc' ? (info.port || cand.port) : 0,
              https_port: info.https_port || 0,
              agent_port: info.kind === 'android' ? (info.port || cand.port) : 0,
              games: info.games || [],
            });
          }
        }
      }));
    }
    for (const b of beacons) {
      if (b.kind === 'pc') {
        const base = `http://${b.ip}:${b.port || port}`;
        if (seenBase.has(base)) continue;
        seenBase.add(base);
        tasks.push((async () => {
          const info = await probePc(base, token);
          if (info) {
            put({
              id: info.id, name: info.name, kind: 'pc', ip: b.ip,
              lan_ips: info.lan_ips, tailscale_ips: info.tailscale_ips,
              http_port: info.port || b.port || port, https_port: info.https_port || 0, games: info.games || [],
              public_url: info.public_url || info.publicUrl || '',
            });
          }
        })());
      } else {
        const base = `http://${b.ip}:${b.agentPort || cfgRemote().agentPort}`;
        if (seenBase.has(base)) continue;
        seenBase.add(base);
        tasks.push((async () => {
          const info = await probePhone(base);
          if (info) {
            put({
              id: info.id, name: info.name, kind: 'android', ip: b.ip,
              lan_ips: info.lan_ips, tailscale_ips: info.tailscale_ips,
              agent_port: info.port || cfgRemote().agentPort, games: info.games || [],
            });
          }
        })());
      }
    }
    // 3) ADB 数据线手机
    const adbList = await adbDevices(false);
    const ready = adbList.filter((d) => d.state === 'device');
    for (const a of ready) {
      const fwdOk = await ensureAdbForward(a.serial, false);
      if (!fwdOk) continue;
      const base = `http://127.0.0.1:${ADB_FORWARD_PORT}`;
      tasks.push((async () => {
        const info = await probePhone(base);
        if (info) {
          put({
            id: info.id, name: info.name, kind: 'android', ip: '',
            lan_ips: info.lan_ips, tailscale_ips: info.tailscale_ips,
            agent_port: info.port || cfgRemote().agentPort, games: info.games || [],
            usb_serial: a.serial,
          });
        }
      })());
    }
    await Promise.all(tasks);

    // 补充：对于只知道 LAN/Tailscale IP 的手机设备，探测手机代理端口以补齐以太网地址
    const all = Array.from(found.values());
    await Promise.all(all.map(async (d) => {
      if (d.kind !== 'android') return;
      const ips = []
        .concat(d.lan_ips.map((ip) => ({ ip, tail: false })))
        .concat(d.tailscale_ips.map((ip) => ({ ip, tail: true })));
      const agentPort = d.agent_port || cfgRemote().agentPort;
      for (const { ip, tail } of ips) {
        const base = `http://${ip}:${agentPort}`;
        const info = await probePhone(base);
        if (info) {
          d.games = info.games || d.games;
          for (const x of info.lan_ips || []) appendUniqueIp(d.lan_ips, x);
          for (const x of info.tailscale_ips || []) appendUniqueIp(d.tailscale_ips, x);
          d.agent_port = agentPort;
          if (!d.reach.includes(ip)) d.reach.push(ip);
          if (!d.usb_serial) d.usb_serial = '';
          break;
        }
      }
    }));

    // 公网服务端发现的设备（同一公网服务地址下的所有在线设备，通过公网转发端口连接）
    const publicFresh = publicState.lastOkAt && Date.now() - publicState.lastOkAt <= 12000;
    for (const pd of (publicFresh ? publicState.devices.values() : [])) {
      if (!pd || !pd.id || pd.id === identity.id) continue;
      const pubHost = publicState.host;
      const ports = pd.ports || {};
      const pubHttp = Number(ports.http) || 0;
      const pubHttps = Number(ports.https) || 0;
      if (!pubHost || (!pubHttp && !pubHttps)) continue;
      const cur = put({
        id: pd.id,
        name: pd.name || '设备',
        kind: pd.kind || 'pc',
        http_port: pd.http_port || 0,
        https_port: pd.https_port || 0,
        agent_port: pd.agent_port || 0,
        lan_ips: pd.lan_ips || [],
        tailscale_ips: pd.tailscale_ips || [],
        games: pd.games || [],
      });
      if (cur) {
        cur.pub_host = pubHost;
        cur.pub_http_port = pubHttp;
        cur.pub_https_port = pubHttps;
      }
    }

    // ADB 列表里仍在线但 agent 没响应的，也标记（不加入设备列表）
    devices = Array.from(found.values());
    lastRefreshOkAt = Date.now();
    const sig = devices.map((d) => `${d.id}:${d.kind}:${d.lan_ips.join(',')}:${d.usb_serial}`).join('|');
    if (sig !== lastLog) {
      lastLog = sig;
      logInfo(`devices online: ${devices.length}${devices.length ? ' -> ' + devices.map((d) => `${d.name}(${d.kind})`).join(', ') : ''}`);
    }
    // 定期触发内网主动扫描（不阻塞当前刷新循环；无 Tailscale 时也靠它兜底发现内网设备）
    if (!lanScanRunning && Date.now() - lastLanScanAt >= LAN_SCAN_INTERVAL_MS) {
      scanLanDevices(false).catch(() => {});
    }
  } catch (err) {
    logWarn(`refresh failed: ${err.message}`);
  } finally {
    refreshing = false;
  }
}

// ---------------------------------------------------------------- 对外视图

function publicGame(g) {
  return {
    id: g.id,
    name: g.name || '未命名',
    desc: g.desc || '',
    cover: g.cover || '',
    source: g.source || 'pc',
    running: !!g.running,
  };
}

function localGames() {
  const list = opts.getGames ? opts.getGames() || [] : [];
  return list.filter((g) => g && g.enabled !== false).map((g) => {
    let running = false;
    try {
      const act = opts.getActive ? opts.getActive() : null;
      if (act && String(act.id) === String(g.id)) running = true;
      if (!running && opts.isGameRunning) running = !!opts.isGameRunning(g);
    } catch (_) { /* ignore */ }
    return publicGame({ id: g.id, name: g.name, desc: g.desc, cover: g.cover, source: 'pc', running });
  });
}

function selfInfo(includeGames) {
  const r = cfgRemote();
  const ips = selfIps();
  const tsSelf = tsCache.data && tsCache.data.self ? tsCache.data.self.ips : [];
  for (const ip of tsSelf) appendUniqueIp(ips.tailscale, ip);
  const info = {
    ok: true,
    id: identity ? identity.id : 'pc',
    name: deviceName(),
    kind: 'pc',
    kind_label: '电脑端',
    version: '2.0.0',
    port: parseInt(opts.getPort ? opts.getPort() : 8765, 10) || 8765,
    // 直连 HTTPS 端口（自签证书）：手机端/其它电脑把玩家页嵌入安全上下文播放串流时需要
    https_port: Number(opts.getHttpsPort ? opts.getHttpsPort() : 0) || 0,
    lan_ips: ips.lan,
    tailscale_ips: ips.tailscale,
    // 服务端公网地址（服务端控制台配置；其它设备据此提供「公网连接」端点）
    public_url: r.publicUrl || '',
    control_modes: ['lan', 'tailscale', 'public'],
    token_required: true,
  };
  if (includeGames) info.games = localGames();
  return info;
}

function kindLabel(kind) {
  return kind === 'android' ? '手机端' : '电脑端';
}

function endpointsOf(d) {
  const eps = [];
  const name = d.name || '设备';
  const kindText = kindLabel(d.kind);
  if (d.kind === 'pc') {
    const port = d.http_port || 8765;
    const httpsPort = d.https_port || 0;
    for (const ip of d.lan_ips || []) {
      eps.push({
        type: 'lan', ip, port, httpsPort, mode: 'pc',
        label: `内网 IP ${ip}:${port} · ${kindText} · ${name}`,
        note: `${kindText} · 内网 IP`,
        url: `http://${ip}:${port}/`,
      });
    }
    for (const ip of d.tailscale_ips || []) {
      eps.push({
        type: 'tailscale', ip, port, httpsPort, mode: 'pc',
        label: `Tailscale IP ${ip}:${port} · ${kindText} · ${name}`,
        note: `${kindText} · Tailscale`,
        url: `http://${ip}:${port}/`,
      });
    }
    // 公网服务端中转：同一公网服务地址下发现的设备，通过公网服务端分配的转发端口连接
    if (d.pub_host && (d.pub_http_port || d.pub_https_port)) {
      const hp = Number(d.pub_https_port) || Number(d.pub_http_port) || 0;
      const ep = Number(d.pub_http_port) || hp;
      eps.push({
        type: 'public', ip: d.pub_host, port: ep, httpsPort: Number(d.pub_https_port) || 0, mode: 'pc',
        pubRelay: true,
        label: `公网服务 ${d.pub_host}:${hp || ep} · ${kindText} · ${name}`,
        note: `${kindText} · 公网中转`,
        url: `http://${d.pub_host}:${ep}/`,
      });
    }
    // 公网连接：服务端控制台填写的公网地址（http://公网IP:端口 或 https://域名）
    const pubRaw = util.normalizePublicUrl(d.public_url || d.publicUrl || '');
    if (pubRaw) {
      try {
        const pu = new URL(pubRaw);
        const isHttps = pu.protocol === 'https:';
        const host = pu.hostname.replace(/^\[|\]$/g, '');
        const pport = pu.port ? parseInt(pu.port, 10) : (isHttps ? 443 : port);
        eps.push({
          type: 'public', ip: host, port: pport, httpsPort, mode: 'pc',
          publicUrl: pubRaw,
          label: `公网地址 ${pubRaw.replace(/^https?:\/\//, '')} · ${kindText} · ${name}`,
          note: `${kindText} · 公网连接`,
          url: `${pubRaw}/`,
        });
      } catch (_) { /* ignore invalid public url */ }
    }
  } else {
    const port = d.agent_port || cfgRemote().agentPort;
    for (const ip of d.lan_ips || []) {
      eps.push({
        type: 'lan', ip, port, mode: 'accessibility',
        label: `内网 IP ${ip}:${port} · ${kindText} · ${name}`,
        note: `${kindText} · 内网 IP`,
      });
    }
    for (const ip of d.tailscale_ips || []) {
      eps.push({
        type: 'tailscale', ip, port, mode: 'accessibility',
        label: `Tailscale IP ${ip}:${port} · ${kindText} · ${name}`,
        note: `${kindText} · Tailscale`,
      });
    }
    if (d.usb_serial) {
      eps.push({
        type: 'usb', serial: d.usb_serial, port: ADB_FORWARD_PORT, mode: 'adb',
        ip: '127.0.0.1',
        label: `数据线 ADB · ${kindText} · ${name} (${d.usb_serial})`,
        note: `${kindText} · 数据线（ADB）`,
      });
    }
    // 手机端的公网服务中转端点（经公网服务端转发的手机控制页）
    if (d.pub_host && (d.pub_http_port || d.pub_https_port)) {
      const hp = Number(d.pub_http_port) || Number(d.pub_https_port) || 0;
      eps.push({
        type: 'public', ip: d.pub_host, port: hp, httpsPort: Number(d.pub_https_port) || 0, mode: 'accessibility',
        pubRelay: true,
        label: `公网服务 ${d.pub_host}:${hp} · ${kindText} · ${name}`,
        note: `${kindText} · 公网中转`,
        url: `http://${d.pub_host}:${hp}/`,
      });
    }
  }
  // 探测成功的地址（reach）排在前面：跨网段时设备自报的内网 IP 不可达，应优先 Tailscale
  const reach = new Set(Array.isArray(d.reach) ? d.reach : (Array.isArray(d.reachable_ips) ? d.reachable_ips : []));
  if (reach.size) {
    const rank = (e) => (e.type !== 'usb' && reach.has(e.ip) ? 0 : 1);
    eps.sort((a, b) => rank(a) - rank(b));
  }
  return eps;
}

function overview() {
  const me = selfInfo(true);
  const selfDev = {
    id: me.id, name: me.name, kind: 'pc', kind_label: '电脑端', self: true, online: true,
    lan_ips: me.lan_ips, tailscale_ips: me.tailscale_ips, public_url: me.public_url || '', reachable_ips: [],
    http_port: me.port, https_port: me.https_port || 0, agent_port: 0,
    control_modes: ['lan', 'tailscale', 'public'], games: me.games, usb_serial: '', token_required: true,
  };
  selfDev.endpoints = endpointsOf(selfDev);
  const freshDevices = lastRefreshOkAt && Date.now() - lastRefreshOkAt <= 12000 ? devices : [];
  const others = freshDevices.map((d) => {
    const dev = {
      id: d.id, name: d.name, kind: d.kind, kind_label: kindLabel(d.kind), self: false, online: true,
      lan_ips: d.lan_ips || [], tailscale_ips: d.tailscale_ips || [], public_url: d.public_url || '',
      pub_host: d.pub_host || '', pub_http_port: d.pub_http_port || 0, pub_https_port: d.pub_https_port || 0,
      reachable_ips: (d.reach || []).slice(),
      http_port: d.http_port || 0, https_port: d.https_port || 0, agent_port: d.agent_port || 0,
      control_modes: d.kind === 'android' ? ['accessibility', 'adb'] : ['lan', 'tailscale', 'public'],
      games: (d.games || []).map((g) => publicGame(Object.assign({ source: d.kind === 'android' ? 'android' : 'pc' }, g))),
      usb_serial: d.usb_serial || '', token_required: true,
    };
    dev.endpoints = endpointsOf(dev);
    return dev;
  });
  return {
    ok: true,
    self_id: me.id,
    token_default: localToken(),
    devices: [selfDev].concat(others),
  };
}

function findDevice(deviceId) {
  const ov = overview();
  return ov.devices.find((d) => String(d.id) === String(deviceId)) || null;
}

function pickEndpoint(dev, via, serial) {
  if (!dev) return null;
  const eps = dev.endpoints || [];
  if (via === 'usb' || serial) {
    const e = eps.find((x) => x.type === 'usb' && (!serial || x.serial === serial));
    if (e) return e;
  }
  if (via === 'lan' || via === 'tailscale' || via === 'public') {
    const e = eps.find((x) => x.type === via);
    if (e) return e;
  }
  return eps.find((x) => x.type === 'lan') || eps.find((x) => x.type === 'tailscale')
    || eps.find((x) => x.type === 'public') || eps.find((x) => x.type === 'usb') || null;
}

function baseUrlOfEndpoint(ep) {
  if (!ep) return '';
  if (ep.type === 'usb') return `http://127.0.0.1:${ep.port || ADB_FORWARD_PORT}`;
  if (ep.type === 'public') {
    if (ep.publicUrl) return String(ep.publicUrl).replace(/\/+$/, '');
    if (ep.ip && ep.port) return `http://${ep.ip}:${ep.port}`;
    return String(ep.url || '').replace(/\/+$/, '');
  }
  return `http://${ep.ip}:${ep.port}`;
}

/** 电脑端玩家页的安全上下文地址（直连 HTTPS，自签证书；嵌入 iframe 时 WebCodecs 才能解码） */
function httpsBaseOf(dev, ep) {
  // 公网地址本身是 https（域名反代 / 证书）时直接使用它作为安全上下文地址
  if (ep && ep.type === 'public' && /^https:\/\//i.test(String(ep.publicUrl || ''))) {
    return String(ep.publicUrl).replace(/\/+$/, '');
  }
  let port = Number(ep && ep.httpsPort) || Number(dev && dev.https_port) || 0;
  const ip = ep && ep.ip ? String(ep.ip) : '';
  if (!ip || port <= 0) return '';
  const host = ip.includes(':') && !ip.startsWith('[') ? `[${ip}]` : ip;
  return `https://${host}:${port}`;
}

function pcEmbedUrl(dev, ep, token, gameId, gameName, tab) {
  const hb = httpsBaseOf(dev, ep);
  if (!hb) return '';
  const q = new URLSearchParams();
  q.set('autodesk', token == null ? '' : String(token));
  q.set('embed', '1');
  // 电脑玩家页按参考项目完整展示「远程运行电脑游戏 / 远程控制 / 设置」：tab=desktop 直接打开远程控制页
  if (tab) q.set('tab', String(tab));
  if (gameId) {
    q.set('game_id', String(gameId));
    if (gameName) q.set('game_name', String(gameName));
  }
  return `${hb}/?${q.toString()}`;
}

function withEmbedParam(url) {
  if (!url) return '';
  return url + (url.includes('?') ? '&' : '?') + 'embed=1';
}

async function verifyTokenAt(dev, ep, token) {
  if (dev.self) return { ok: token === localToken(), reachable: true };
  const base = baseUrlOfEndpoint(ep);
  if (!base) return { ok: false, reachable: false };
  let res;
  if (dev.kind === 'pc') {
    res = await httpJson(`${base}/api/remote/verify-token`, { method: 'POST', body: { token }, timeout: 1500 });
  } else {
    res = await httpJson(`${base}/api/verify?token=${encodeURIComponent(token)}`, { timeout: 1500 });
  }
  const reachable = typeof res.status === 'number';
  return { ok: !!(reachable && res.data && res.data.ok), reachable };
}

async function verifyToken(dev, ep, token) {
  return (await verifyTokenAt(dev, ep, token)).ok;
}

/**
 * 端点尝试顺序：
 *   - 指定「内网直连(lan) / Tailscale(tailscale) / 公网连接(public)」时严格只用该类端点，不自动回退到其它线路
 *     （例如选择「内网直连」就完全走内网，不会偷偷绕到 Tailscale；选择「公网连接」只走公网地址）。
 *   - 自动 / 空：指定 via 优先，其余端点依次兜底（跨网段时设备自报的内网 IP 常常不可达，必须自动回退）。
 */
function endpointCandidates(dev, via, serial) {
  const eps = (dev && dev.endpoints) || [];
  const out = [];
  const seen = new Set();
  const add = (e) => {
    if (!e) return;
    const k = `${e.type}|${e.ip || ''}|${e.port || ''}|${e.serial || ''}`;
    if (seen.has(k)) return;
    seen.add(k);
    out.push(e);
  };
  if ((via === 'usb' || serial) && dev.kind === 'android') {
    for (const e of eps) if (e.type === 'usb' && (!serial || e.serial === serial)) add(e);
  }
  const strict = via === 'lan' || via === 'tailscale' || via === 'ts' || via === 'public';
  if (strict) {
    const want = via === 'ts' ? 'tailscale' : via;
    for (const e of eps) if (e.type === want) add(e);
    return out;
  }
  if (via && via !== 'usb') {
    for (const e of eps) if (e.type === via) add(e);
  }
  // eps 已按「实际探测可达 > 其它 IP > 数据线 ADB」排序（overview.endpointsOf）
  for (const e of eps) add(e);
  return out;
}

const UNREACHABLE_ERROR = '目标设备不可达：请确认对方已打开本软件，并检查当前连接方式（同一内网 / Tailscale 在线 / 公网地址）';
const TOKEN_ERROR = '令牌错误（默认令牌为 1）';

async function waitForDevices(deviceId, timeoutMs = 1200) {
  let dev = findDevice(deviceId);
  if (dev) return dev;
  // 首次打开页面时可能还没探测完：触发一次刷新后重试
  try { await refreshDevices(); } catch (_) { /* ignore */ }
  dev = findDevice(deviceId);
  if (dev) return dev;
  const until = Date.now() + timeoutMs;
  while (Date.now() < until) {
    await new Promise((r) => setTimeout(r, 150));
    dev = findDevice(deviceId);
    if (dev) return dev;
  }
  return null;
}

// ---------------------------------------------------------------- 手动输入地址连接

function manualTargets(raw) {
  let s = String(raw || '').trim();
  if (!s) return [];
  if (!/^https?:\/\//i.test(s)) s = 'http://' + s;
  let u;
  try { u = new URL(s); } catch (_) { return []; }
  const isHttps = u.protocol === 'https:';
  const hostname = u.hostname;
  if (!hostname) return [];
  const host = hostname.includes(':') && !hostname.startsWith('[') ? `[${hostname}]` : hostname;
  const wantPhonePath = /^\/controller\b/i.test(u.pathname || '');
  let ports;
  if (u.port) ports = [Number(u.port)];
  else if (isHttps) ports = [443];
  else if (wantPhonePath) ports = [cfgRemote().agentPort, 18768];
  else ports = [18768, cfgRemote().agentPort];
  const seen = new Set();
  const out = [];
  for (const port of ports) {
    if (!Number.isInteger(port) || port <= 0 || port > 65535 || seen.has(port)) continue;
    seen.add(port);
    const hidePort = (isHttps && port === 443) || (!isHttps && port === 80);
    out.push({ protocol: isHttps ? 'https:' : 'http:', host, port, base: `${isHttps ? 'https:' : 'http:'}//${host}${hidePort ? '' : ':' + port}` });
  }
  return out;
}

async function connectManual(raw, token, mode) {
  const targets = manualTargets(raw);
  if (!targets.length) return { ok: false, error: '地址格式不正确，请填写例如 192.168.1.8:18768 或 100.x.y.z:18770' };
  let tokenWrong = false;
  let reachable = false;
  for (const t of targets) {
    // 先按手机代理探测（/api/device）
    const phone = await probePhone(t.base);
    if (phone) {
      reachable = true;
      const res = await httpJson(`${t.base}/api/verify?token=${encodeURIComponent(token)}`, { timeout: 1800 });
      if (res.ok && res.data && res.data.ok) {
        const m = mode === 'adb' ? 'adb' : 'accessibility';
        const url = `${t.base}/controller?token=${encodeURIComponent(token)}&mode=${m}&via=manual`;
        return {
          ok: true,
          url,
          embed_url: withEmbedParam(url),
          via: 'manual',
          mode: m,
          token,
          device: { id: phone.id, name: phone.name, kind: 'android', kind_label: '手机端', self: false },
          message: `已连接 手机端 · ${phone.name || ''}`,
        };
      }
      if (typeof res.status === 'number') tokenWrong = true;
      continue;
    }
    // 再按电脑主机探测（/api/remote/info + 令牌校验）
    const pc = await probePc(t.base, token);
    if (pc) {
      reachable = true;
      const res = await httpJson(`${t.base}/api/remote/verify-token`, { method: 'POST', body: { token }, timeout: 1800 });
      if (res.ok && res.data && res.data.ok) {
        const isHttpsT = t.protocol === 'https:';
        const manualEp = {
          type: 'public', ip: t.host, port: t.port,
          httpsPort: isHttpsT ? t.port : 0,
          publicUrl: isHttpsT ? t.base : '',
        };
        return {
          ok: true,
          url: `${t.base}/?autodesk=${encodeURIComponent(token)}`,
          embed_url: pcEmbedUrl({ https_port: isHttpsT ? t.port : 0 }, manualEp, token, '', '', 'desktop'),
          via: 'manual',
          mode: 'desktop',
          token,
          device: { id: pc.id, name: pc.name, kind: 'pc', kind_label: '电脑端', self: false, https_port: pc.https_port || 0 },
          message: `已连接 电脑端 · ${pc.name || ''}`,
        };
      }
      if (typeof res.status === 'number') tokenWrong = true;
    }
  }
  if (tokenWrong) return { ok: false, error: TOKEN_ERROR };
  if (reachable) return { ok: false, error: '连接失败：目标设备令牌校验未通过（默认令牌为 1）' };
  return { ok: false, error: UNREACHABLE_ERROR };
}

async function connect(body) {
  const deviceId = String(body.device_id || body.deviceId || '').trim();
  const via = String(body.via || '').trim();
  const mode = String(body.mode || '').trim();
  const serial = String(body.serial || '').trim();
  const token = String(body.token == null || body.token === '' ? '1' : body.token).trim();
  const address = String(body.address || '').trim();
  // 手动输入地址：自动识别电脑端 / 手机端并校验令牌
  if (!deviceId && address) return connectManual(address, token, mode);
  let dev = await waitForDevices(deviceId);
  if (!dev) return { ok: false, error: '设备不在线或尚未发现（请确认对方已打开本软件并在同一内网 / Tailscale 在线）' };
  const eps = endpointCandidates(dev, via, serial);
  if (!eps.length) {
    if (via === 'public') return { ok: false, error: '该设备没有可用的公网地址：请先在服务端控制台填写「公网地址」，或改用「自动 / 内网直连 / Tailscale」' };
    if (via === 'lan') return { ok: false, error: '当前连接方式为「内网直连」，该设备没有可用的内网地址：请确认两台设备在同一内网' };
    if (via === 'tailscale') return { ok: false, error: '当前连接方式为「Tailscale」，该设备没有可用的 Tailscale 地址' };
    return { ok: false, error: `该设备没有可用的${via === 'usb' ? '数据线 ADB' : '连接'}地址` };
  }
  let lastErr = '';
  for (const ep of eps) {
    if (ep.type === 'usb') {
      const okFwd = await ensureAdbForward(ep.serial, true);
      if (!okFwd) { lastErr = 'ADB 端口转发失败：请确认数据线已连接并已授权 USB 调试'; continue; }
    }
    const v = await verifyTokenAt(dev, ep, token);
    if (!v.ok) {
      // 已经连上设备但令牌被拒：同一设备的令牌一致，无需再试其它端点
      if (v.reachable) return { ok: false, error: TOKEN_ERROR };
      continue;
    }
    const base = baseUrlOfEndpoint(ep);
    const targetMode = dev.kind === 'android' ? ((mode === 'adb' || ep.type === 'usb') ? 'adb' : 'accessibility') : 'desktop';
    const url = targetMode === 'desktop'
      ? (dev.self ? `/?autodesk=${encodeURIComponent(token)}` : `${base}/?autodesk=${encodeURIComponent(token)}`)
      : `${base}/controller?token=${encodeURIComponent(token)}&mode=${targetMode}&via=${encodeURIComponent(ep.type)}`;
    // 嵌入当前页面的完整地址：手机控制页（普通页面）与电脑玩家页（HTTPS 玩家页 / 仅玩家视图）都可在当前页 iframe 内打开，避免跳转到另一个远程游戏页面或重启客户端
    let embedUrl = '';
    if (dev.kind === 'android') embedUrl = withEmbedParam(url);
    else if (!dev.self) embedUrl = pcEmbedUrl(dev, ep, token, '', '', 'desktop');
    return {
      ok: true,
      url,
      embed_url: embedUrl,
      via: ep.type,
      mode: targetMode,
      token,
      device: { id: dev.id, name: dev.name, kind: dev.kind, kind_label: dev.kind_label, self: dev.self },
      message: dev.self ? '已连接本机' : `已连接 ${dev.kind_label} · ${dev.name}`,
    };
  }
  return { ok: false, error: lastErr || UNREACHABLE_ERROR };
}

async function launch(body) {
  let deviceId = String(body.device_id || body.deviceId || '').trim();
  if (!deviceId || deviceId === 'self') deviceId = identity ? identity.id : 'self';
  const gameId = String(body.game_id || body.gameId || body.id || '').trim();
  const via = String(body.via || '').trim();
  const mode = String(body.mode || '').trim();
  const serial = String(body.serial || '').trim();
  const token = String(body.token == null || body.token === '' ? '1' : body.token).trim();
  const target = body.target === 'virtual' ? 'virtual' : 'physical';
  const dev = await waitForDevices(deviceId);
  if (!dev) return { ok: false, error: '设备不在线或尚未发现' };
  if (dev.self) {
    if (token !== localToken()) return { ok: false, error: TOKEN_ERROR };
    const g = (opts.getGames ? opts.getGames() : []).find((x) => String(x.id) === gameId && x.enabled !== false);
    if (!g) return { ok: false, error: '游戏不在本机白名单中' };
    try {
      const act = await opts.launchLocal(g, target);
      return { ok: true, device_id: dev.id, self: true, url: '/', active: act || null };
    } catch (err) {
      return { ok: false, error: err.message || '启动失败' };
    }
  }
  const eps = endpointCandidates(dev, via, serial);
  if (!eps.length) return { ok: false, error: '目标设备没有可用连接地址' };
  let lastErr = '';
  for (const ep of eps) {
    if (ep.type === 'usb') {
      const okFwd = await ensureAdbForward(ep.serial, true);
      if (!okFwd) { lastErr = 'ADB 端口转发失败：请确认数据线已连接并已授权 USB 调试'; continue; }
    }
    const v = await verifyTokenAt(dev, ep, token);
    if (!v.ok) {
      if (v.reachable) return { ok: false, error: TOKEN_ERROR };
      continue;
    }
    const base = baseUrlOfEndpoint(ep);
    if (dev.kind === 'pc') {
      // 参考项目原理：启动由目标电脑玩家页自己完成（页面按「启动位置」选择物理/虚拟桌面，
      // 调用 /api/session/start 后进入串流）；这里只返回带 game_id 的电脑玩家页地址，在当前页浮层内打开，
      // 不再由协调端调用 /api/remote/launch 绕过玩家页直接拉游戏。
      const gameName = String(body.game_name || body.gameName || '').trim();
      return {
        ok: true, device_id: dev.id, via: ep.type,
        url: `${base}/?autodesk=${encodeURIComponent(token)}`,
        embed_url: pcEmbedUrl(dev, ep, token, gameId, gameName),
        active: null,
        message: `正在 ${dev.name || '电脑'} 打开电脑玩家页启动游戏`,
      };
    }
    const res = await httpJson(`${base}/api/launch`, { method: 'POST', body: { id: gameId, token }, timeout: 6000 });
    if (res.data && res.data.ok) {
      const m = mode === 'adb' || ep.type === 'usb' ? 'adb' : 'accessibility';
      const url = `${base}/controller?token=${encodeURIComponent(token)}&mode=${m}&via=${encodeURIComponent(ep.type)}`;
      return {
        ok: true, device_id: dev.id, via: ep.type,
        url,
        embed_url: withEmbedParam(url),
        message: `已在 ${dev.name || '手机'} 启动游戏`,
      };
    }
    if (res.data && res.data.error && !/令牌错误/.test(String(res.data.error))) return { ok: false, error: res.data.error };
    lastErr = (res.data && res.data.error) || '目标手机启动游戏失败';
  }
  return { ok: false, error: lastErr || UNREACHABLE_ERROR };
}

function addLocalGame(body) {
  const token = String(body.token == null || body.token === '' ? '1' : body.token).trim();
  if (token !== localToken()) return { ok: false, error: '令牌错误（默认令牌为 1）' };
  const name = String(body.name || '').trim();
  const exe = String(body.exe || '').trim().replace(/^"+|"+$/g, '');
  if (!name) return { ok: false, error: '请填写游戏名称' };
  if (!exe) return { ok: false, error: '请填写游戏程序路径' };
  if (!path.isAbsolute(exe)) return { ok: false, error: '游戏程序路径必须是绝对路径（例如 D://Games//xx//game.exe）' };
  const list = opts.getGames ? opts.getGames() || [] : [];
  if (list.some((g) => String(g.exe).toLowerCase() === exe.toLowerCase())) {
    return { ok: false, error: '该路径已经添加过了' };
  }
  const g = util.normalizeGame({
    name, exe, args: body.args || '', cwd: body.cwd || path.dirname(exe), desc: body.desc || '',
    cover: body.cover || '', enabled: true,
  });
  list.push(g);
  opts.setGames(list);
  logInfo(`game added via remote api: ${g.name} (${g.exe})`);
  return { ok: true, game: publicGame(g), games: localGames() };
}

function removeLocalGame(body) {
  const token = String(body.token == null || body.token === '' ? '1' : body.token).trim();
  if (token !== localToken()) return { ok: false, error: '令牌错误（默认令牌为 1）' };
  const id = String(body.id || body.game_id || '').trim();
  if (!id) return { ok: false, error: '缺少游戏 id' };
  const list = opts.getGames ? opts.getGames() || [] : [];
  const next = list.filter((g) => String(g.id) !== id);
  if (next.length === list.length) return { ok: false, error: '未找到该游戏' };
  opts.setGames(next);
  logInfo(`game removed via remote api: ${id}`);
  return { ok: true, games: localGames() };
}

function startMesh(options) {
  opts = options || {};
  if (started) return;
  if (!cfgRemote().enabled) { logInfo('remote disabled by config'); return; }
  identity = loadIdentity();
  started = true;
  startBeacon();
  try { tailscaleStatus(true); } catch (_) { /* ignore */ }
  setTimeout(() => { refreshDevices(); }, 300);
  // 启动后立即做一次内网主动扫描，不等待 Tailscale
  setTimeout(() => { scanLanDevices(true).catch(() => {}); }, 500);
  refreshTimer = setInterval(() => { refreshDevices(); }, 3000);
  if (refreshTimer.unref) refreshTimer.unref();
  // 公网服务端注册 / 设备发现（未配置时为空操作）
  setTimeout(() => { publicRegisterOnce(); }, 200);
  publicPollTimer = setInterval(() => { publicRegisterOnce(); }, PUBLIC_POLL_MS);
  if (publicPollTimer.unref) publicPollTimer.unref();
  logInfo(`mesh started: id=${identity.id} name=${deviceName()} token=${localToken() === '1' ? 'default(1)' : 'custom'}`);
}

function stopMesh() {
  started = false;
  try { if (beaconTimer) clearInterval(beaconTimer); } catch (_) { /* ignore */ }
  try { if (refreshTimer) clearInterval(refreshTimer); } catch (_) { /* ignore */ }
  try { if (publicPollTimer) clearInterval(publicPollTimer); } catch (_) { /* ignore */ }
  try { if (beaconSock) beaconSock.close(); } catch (_) { /* ignore */ }
  beaconSock = null;
  lanScanPeers.clear();
  teardownPublicServer();
}

module.exports = {
  start: startMesh,
  stop: stopMesh,
  refresh: () => refreshDevices(),
  refreshLan: () => scanLanDevices(true),
  refreshPublicServer: () => { publicState.configured = ''; publicRegisterOnce(); },
  publicServerStatus,
  normalizePublicServer: (raw) => util.normalizePublicServerUrl(raw || ''),
  selfInfo,
  info: () => selfInfo(true),
  overview,
  connect,
  launch,
  addLocalGame,
  removeLocalGame,
  localToken,
  verifyTokenBody: (body) => ({ ok: String(body && body.token != null ? body.token : '').trim() === localToken(), id: identity ? identity.id : '', name: deviceName() }),
  BEACON_PORT: BEACON_PORT_DEFAULT,
  AGENT_PORT: AGENT_PORT_DEFAULT,
  ADB_FORWARD_PORT,
};
