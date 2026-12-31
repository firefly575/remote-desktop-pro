/* 多端互联：在线设备 / 远程游戏 / 新增连接 / 设置页内嵌控制台 */
(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  if (!$('meshRemoteBlock') && !$('remoteConnectCard')) return;

  const STORE_TOKEN = 'cp_remote_token';
  const STORE_DEV_TOKENS = 'cp_mesh_device_tokens';
  const STORE_CONN = 'cp_conn_mode';
  let overview = { self_id: '', devices: [] };
  let lastSig = '';
  let connectSel = new Map(); // option value -> { device, endpoint }
  let selectedMode = 'accessibility';
  let loading = false;

  function accessKey() {
    try { return localStorage.getItem('cp_access_key') || ''; } catch (_) { return ''; }
  }
  function savedToken() {
    try { return localStorage.getItem(STORE_TOKEN) || '1'; } catch (_) { return '1'; }
  }
  function saveToken(t) {
    try { localStorage.setItem(STORE_TOKEN, t || '1'); } catch (_) { /* ignore */ }
  }
  function deviceTokens() {
    try { return JSON.parse(localStorage.getItem(STORE_DEV_TOKENS) || '{}') || {}; } catch (_) { return {}; }
  }
  function tokenForDevice(dev) {
    const map = deviceTokens();
    if (dev && dev.id && map[dev.id]) return map[dev.id];
    return savedToken();
  }
  function rememberDeviceToken(dev, token) {
    if (!dev || !dev.id || !token) return;
    try {
      const map = deviceTokens();
      map[dev.id] = token;
      localStorage.setItem(STORE_DEV_TOKENS, JSON.stringify(map));
    } catch (_) { /* ignore */ }
  }

  async function api(path, opts = {}) {
    const headers = Object.assign({ 'Content-Type': 'application/json' }, opts.headers || {});
    const key = accessKey();
    if (key) headers['X-Access-Key'] = key;
    let res;
    try {
      res = await fetch(path, Object.assign({ cache: 'no-store' }, opts, { headers }));
    } catch (err) {
      throw new Error('无法连接到本机服务');
    }
    let data = {};
    try { data = await res.json(); } catch (_) { /* ignore */ }
    if (!res.ok) throw new Error(data.error || `请求失败（${res.status}）`);
    return data;
  }

  function el(tag, cls, text) {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text != null) n.textContent = text;
    return n;
  }

  function kindBadge(dev) {
    const cls = dev.kind === 'android' ? 'mesh-badge android' : 'mesh-badge pc';
    return el('span', cls, dev.kind_label || (dev.kind === 'android' ? '手机端' : '电脑端'));
  }

  // 连接方式：与玩家页「设置 → 连接方式」（app.js）同一套取值与 localStorage 键：
  // auto=内网优先自动切换；lan=只用内网直连（不经过 Tailscale）；ts=只用 Tailscale；public=只用服务端公网地址。
  // URL 上的 ?conn= 优先（跨源切换时由玩家页带过来）。
  function connMode() {
    try {
      const fromUrl = new URLSearchParams(location.search).get('conn') || '';
      if (fromUrl === 'auto' || fromUrl === 'lan' || fromUrl === 'ts' || fromUrl === 'public') return fromUrl;
    } catch (_) { /* ignore */ }
    try {
      const v = localStorage.getItem(STORE_CONN);
      if (v === 'lan' || v === 'ts' || v === 'public') return v;
    } catch (_) { /* ignore */ }
    return 'auto';
  }
  function connModeLabel(m) {
    return m === 'lan' ? '内网直连' : m === 'ts' ? 'Tailscale' : m === 'public' ? '公网连接' : '自动';
  }
  function viaName(via) {
    return via === 'lan' ? '内网直连' : via === 'tailscale' ? 'Tailscale' : via === 'public' ? '公网连接' : via === 'usb' ? '数据线 ADB'
      : via === 'manual' ? '手动地址' : via === 'saved' ? '已保存地址' : '';
  }
  function epTypeLabel(type) {
    return type === 'usb' ? '数据线 ADB' : type === 'tailscale' ? 'Tailscale' : type === 'public' ? '公网连接' : type === 'lan' ? '内网 IP' : '已保存地址';
  }
  function hostOfUrl(url) {
    try {
      const u = new URL(url || '', location.href);
      return { host: u.host, hostname: u.hostname || '' };
    } catch (_) { return { host: '', hostname: '' }; }
  }
  // 浮层右上角显示本次远程控制实际使用的链路（与连接结果里的 via 一致，而不是设置里选了什么就写什么）
  function viaBadge(r) {
    const via = (r && r.via) || '';
    const target = (r && (r.embed_url || r.url)) || '';
    const { host, hostname } = hostOfUrl(target);
    let name = viaName(via);
    if (!name && host) {
      if (/^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(hostname)) name = 'Tailscale';
      else if (/^(192\.168\.|10\.|172\.(1[6-9]|2\d|3[01])\.)/.test(hostname)) name = '内网直连';
      else if (hostname === '127.0.0.1' || hostname === 'localhost') name = '本机';
      else if (!/\.ts\.net$/.test(hostname)) name = '公网连接';
    }
    if (via === 'manual' && host) {
      if (/^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(hostname)) name = 'Tailscale（手动地址）';
      else if (/^(192\.168\.|10\.|172\.(1[6-9]|2\d|3[01])\.)/.test(hostname)) name = '内网直连（手动地址）';
    }
    if (!name) return host;
    return host ? `${name} · ${host}` : name;
  }

  function ipText(dev) {
    const parts = [];
    if (dev.lan_ips && dev.lan_ips.length) parts.push('内网 ' + dev.lan_ips.join(' / '));
    if (dev.tailscale_ips && dev.tailscale_ips.length) parts.push('Tailscale ' + dev.tailscale_ips.join(' / '));
    if (dev.usb_serial) parts.push('数据线 ' + dev.usb_serial);
    return parts.join(' · ') || '未获取到地址';
  }

  function statusLine(msg, isErr) {
    const n = $('remoteConnectMsg');
    if (!n) return;
    n.textContent = msg || '';
    n.style.color = isErr ? 'var(--red)' : 'var(--green)';
  }

  // ---------------- 统一远程游戏浮层（当前页 iframe 内嵌，不再整页跳转到其它设备页面） ----------------
  let embedEls = null;
  let embedOpen = false;
  let embedUrl = '';
  let embedTimer = null;
  let embedReady = false;

  function canEmbed(url) {
    if (!url) return false;
    // HTTPS 页面不能嵌入普通 HTTP 子页（混合内容会被浏览器拦截）
    if (location.protocol === 'https:' && /^http:\/\//i.test(url)) return false;
    return true;
  }

  function ensureEmbed() {
    if (embedEls) return embedEls;
    const ov = document.createElement('div');
    ov.id = 'embedOverlay';
    ov.className = 'embed-overlay';
    ov.hidden = true;
    ov.innerHTML = ''
      + '<div class="embed-bar">'
      + '<button type="button" class="embed-back" id="embedBackBtn">‹ 返回</button>'
      + '<button type="button" class="embed-reload" id="embedReloadBtn" title="重新加载">⟳ 刷新</button>'
      + '<span class="embed-via" id="embedVia" hidden></span>'
      + '<span class="embed-title" id="embedTitle">远程游戏</span>'
      + '</div>'
      + '<div class="embed-stage">'
      + '<iframe id="embedFrame" class="embed-frame" allow="fullscreen; autoplay; gamepad; pointer-lock; encrypted-media" allowfullscreen></iframe>'
      + '<div class="embed-status" id="embedStatus" hidden></div>'
      + '</div>';
    document.body.appendChild(ov);
    const frame = ov.querySelector('#embedFrame');
    const status = ov.querySelector('#embedStatus');
    frame.addEventListener('load', () => {
      if (!embedOpen) return;
      embedReady = true;
      clearTimeout(embedTimer);
      status.hidden = true;
    });
    ov.querySelector('#embedBackBtn').addEventListener('click', () => closeEmbed());
    ov.querySelector('#embedReloadBtn').addEventListener('click', () => reloadEmbed());
    window.addEventListener('message', (ev) => {
      const d = ev && ev.data;
      if (!d || typeof d !== 'object') return;
      if (ev.source !== frame.contentWindow) return;
      if (d.type === 'firefly:embed-close') {
        closeEmbed();
      } else if (d.type === 'firefly:embed-error') {
        closeEmbed();
        window.alert(d.message || '远程游戏连接失败');
      } else if (d.type === 'firefly:embed-ready') {
        embedReady = true;
        clearTimeout(embedTimer);
        status.hidden = true;
      } else if (d.type === 'firefly:embed-fullscreen') {
        try {
          if (d.on) {
            if (!document.fullscreenElement && document.documentElement.requestFullscreen) {
              document.documentElement.requestFullscreen().catch(() => {});
            }
          } else if (document.fullscreenElement && document.exitFullscreen) {
            document.exitFullscreen().catch(() => {});
          }
        } catch (_) { /* ignore */ }
      }
    });
    window.addEventListener('keydown', (e) => {
      if (embedOpen && e.key === 'Escape') { e.preventDefault(); closeEmbed(); }
    });
    embedEls = { ov, frame, status, title: ov.querySelector('#embedTitle'), via: ov.querySelector('#embedVia') };
    return embedEls;
  }

  function openEmbed(url, title, via) {
    if (!url) return;
    const els = ensureEmbed();
    embedUrl = url;
    embedReady = false;
    embedOpen = true;
    els.title.textContent = title || '远程游戏';
    if (els.via) {
      els.via.textContent = via || '';
      els.via.hidden = !via;
    }
    els.status.hidden = false;
    els.status.textContent = '正在进入远程游戏…';
    clearTimeout(embedTimer);
    embedTimer = setTimeout(() => {
      if (!embedOpen || embedReady) return;
      els.status.hidden = false;
      els.status.textContent = '页面加载较慢…请确认对方设备在线、网络互通；可点上方「刷新」重试，或点「返回」。';
    }, 9000);
    els.ov.hidden = false;
    document.body.classList.add('embed-open');
    els.frame.src = url;
  }

  function reloadEmbed() {
    if (!embedOpen || !embedUrl || !embedEls) return;
    embedReady = false;
    embedEls.status.hidden = false;
    embedEls.status.textContent = '正在重新加载…';
    clearTimeout(embedTimer);
    embedTimer = setTimeout(() => {
      if (!embedOpen || embedReady) return;
      embedEls.status.hidden = false;
      embedEls.status.textContent = '页面加载较慢…可点「刷新」重试，或点「返回」。';
    }, 9000);
    embedEls.frame.src = embedUrl + (embedUrl.includes('?') ? '&' : '?') + '_r=' + Date.now();
  }

  function closeEmbed() {
    if (!embedOpen) return;
    embedOpen = false;
    embedReady = false;
    clearTimeout(embedTimer);
    if (embedEls) {
      try { embedEls.frame.src = 'about:blank'; } catch (_) { /* ignore */ }
      embedEls.ov.hidden = true;
      embedEls.status.hidden = true;
    }
    document.body.classList.remove('embed-open');
    // 回到列表后立即刷新在线设备与运行状态
    lastSig = '';
    refresh();
  }

  function openRemoteResult(r, title) {
    const embed = r && r.embed_url ? r.embed_url : '';
    const via = viaBadge(r);
    if (embed && canEmbed(embed)) {
      openEmbed(embed, title || r.message || '远程游戏', via);
      return true;
    }
    if (r && r.url) {
      let inFrame = false;
      try { inFrame = window.top !== window.self; } catch (_) { inFrame = true; }
      // 当前页本身在浮层 iframe 内（如电脑端切到内网 HTTPS 页面后）：HTTPS iframe 内不能跳转到 HTTP 手机控制页
      // （混合内容会被浏览器拦截），改为独立窗口打开，保证仍能进入控制页
      if (inFrame && !canEmbed(r.url)) {
        try {
          const w = window.open(r.url, '_blank');
          if (w) return true;
        } catch (_) { /* ignore */ }
      }
      window.location.href = r.url;
      return true;
    }
    return false;
  }

  // 供桌面壳拦截顶层跨源跳转（旧页面 / 兜底路径）时改为当前页浮层内打开，避免客户端重启闪退
  window.fireflyOpenRemoteUrl = function (url, title) {
    try {
      if (!url || !canEmbed(url)) return false;
      openEmbed(url, title || '远程游戏', viaBadge({ url }));
      return true;
    } catch (_) { return false; }
  };

  // ---------------- 远程游戏：按设备分组 ----------------
  // 按玩家页「设置 → 连接方式」选路（与手机端 Hub 的 preferredVia 保持一致）：
  //   lan    → 严格只用内网端点（完全内网，不经过 Tailscale；没有内网地址时提示不可用，不偷偷回退）
  //   ts     → 严格只用 Tailscale 端点
  //   public → 严格只用服务端配置的公网地址端点
  //   auto   → 探测可达优先：内网 > Tailscale > 公网 > 数据线
  function preferredVia(dev) {
    const eps = dev.endpoints || [];
    const reach = new Set(dev.reachable_ips || []);
    const mode = connMode();
    const has = (t) => eps.some((e) => e.type === t);
    const reachHit = (t) => eps.some((e) => e.type === t && reach.has(e.ip));
    if (mode === 'lan') return has('lan') ? 'lan' : '';
    if (mode === 'ts') return has('tailscale') ? 'tailscale' : '';
    if (mode === 'public') return has('public') ? 'public' : '';
    // 自动：优先走发现时实际探测成功的地址（跨网段时设备自报的内网 IP 不可达，Tailscale 可达）
    for (const t of ['lan', 'tailscale', 'public']) {
      if (reachHit(t)) return t;
    }
    if (!reach.size && eps.some((e) => e.type === 'usb')) return 'usb';
    for (const t of ['lan', 'tailscale', 'public']) {
      if (has(t)) return t;
    }
    if (eps.some((e) => e.type === 'usb')) return 'usb';
    return '';
  }

  function preferredEndpoint(dev, via) {
    const eps = dev.endpoints || [];
    const reach = new Set(dev.reachable_ips || []);
    return eps.find((e) => e.type === via && reach.has(e.ip)) || eps.find((e) => e.type === via) || null;
  }

  async function playRemoteGame(dev, game, btn) {
    const token = tokenForDevice(dev);
    btn.disabled = true;
    const old = btn.textContent;
    btn.textContent = '启动中…';
    try {
      const r = await api('/api/remote/launch', {
        method: 'POST',
        body: JSON.stringify({ device_id: dev.id, game_id: game.id, game_name: game.name || '', via: preferredVia(dev), token }),
      });
      if (!r.ok) throw new Error(r.error || '启动失败');
      rememberDeviceToken(dev, token);
      if (r.embed_url || (r.url && r.url !== '/')) {
        // 统一在当前页浮层内嵌打开：对方电脑玩家页 / 手机控制页，不再整页跳转触发客户端重启
        if (!openRemoteResult(r, `${dev.name || '设备'} · ${game.name || '远程游戏'}`)) {
          throw new Error('无法打开远程游戏页面');
        }
        btn.disabled = false;
        btn.textContent = old;
        return;
      }
      // 本机启动：刷新首页显示「主机正在运行」横幅，可从横幅进入游戏
      btn.disabled = false;
      btn.textContent = '进入游戏';
      window.location.reload();
    } catch (err) {
      alert(err.message || '启动失败');
      btn.disabled = false;
      btn.textContent = old;
    }
  }

  function gameCard(dev, game, idx) {
    const card = el('article', 'game-card');
    const cover = el('div', 'game-cover g' + (idx % 6));
    const coverSrc = String(game.cover || '').trim();
    if (/^(https?:\/\/|\/)/.test(coverSrc)) {
      const img = document.createElement('img');
      img.className = 'cover-img';
      img.src = dev.self ? coverSrc : coverSrc;
      img.alt = game.name || '';
      img.loading = 'lazy';
      cover.appendChild(img);
    } else {
      cover.appendChild(el('span', 'glyph', Array.from(game.name || '游')[0]));
    }
    if (game.running) {
      const badge = el('span', 'badge-running');
      badge.innerHTML = '<i></i>运行中';
      cover.appendChild(badge);
    }
    const body = el('div', 'game-body');
    body.appendChild(el('h3', 'game-name', game.name || '未命名游戏'));
    body.appendChild(el('p', 'game-desc', game.desc || (dev.kind === 'android' ? '手机游戏 · 远程操控' : '电脑游戏 · 远程串流')));
    const foot = el('div', 'game-foot');
    const meta = el('span', 'game-meta', `${dev.kind_label || (dev.kind === 'android' ? '手机端' : '电脑端')} · ${dev.name}`);
    const btn = el('button', 'btn primary sm' + (game.running ? ' glow' : ''), game.running ? '进入游戏' : '开始游戏');
    btn.type = 'button';
    btn.addEventListener('click', (e) => { e.stopPropagation(); playRemoteGame(dev, game, btn); });
    foot.appendChild(meta);
    foot.appendChild(btn);
    body.appendChild(foot);
    card.appendChild(cover);
    card.appendChild(body);
    card.addEventListener('click', () => playRemoteGame(dev, game, btn));
    return card;
  }

  function signOf(ov) {
    return 'conn=' + connMode() + '§' + (ov.devices || []).map((d) => [
      d.id, d.name, d.kind, d.self ? 1 : 0,
      (d.lan_ips || []).join(','), (d.tailscale_ips || []).join(','), (d.reachable_ips || []).join(','),
      (d.endpoints || []).map((e) => `${e.type}:${e.ip || ''}:${e.port || ''}:${e.serial || ''}`).join(','),
      (d.games || []).map((g) => `${g.id}:${g.name}:${g.running ? 1 : 0}`).join(','),
    ].join('|')).join('§');
  }

  function renderGames() {
    const wrap = $('meshDeviceGroups');
    const empty = $('meshEmpty');
    const hint = $('meshRemoteHint');
    if (!wrap) return;
    const sig = signOf(overview);
    if (sig === lastSig) return;
    lastSig = sig;
    wrap.innerHTML = '';
    const self = (overview.devices || []).find((d) => d.self);
    // 本机设备信息回填到本机白名单标题
    const label = $('localDeviceLabel');
    const meta = $('localDeviceMeta');
    if (label && self) label.textContent = `${self.kind_label} · ${self.name}（本机）· 游戏白名单`;
    if (meta && self) meta.textContent = ipText(self);
    const others = (overview.devices || []).filter((d) => !d.self);
    if (hint) hint.textContent = `${others.length} 台其它在线设备 · 共 ${(overview.devices || []).reduce((n, d) => n + (d.games || []).length, 0)} 款游戏`;
    if (empty) empty.hidden = others.length > 0;
    others.forEach((dev, di) => {
      const sec = el('section', 'mesh-device');
      const head = el('div', 'mesh-device-head');
      const left = el('div', 'mesh-device-title');
      left.appendChild(kindBadge(dev));
      left.appendChild(el('b', '', dev.name || '设备'));
      left.appendChild(el('span', 'mesh-device-ip', ipText(dev)));
      // 当前线路：与设置页「连接方式」一致，并显示按该设置将使用的地址
      {
        const mode = connMode();
        const pv = preferredVia(dev);
        const pe = preferredEndpoint(dev, pv);
        const target = pe ? (pe.type === 'usb' ? '数据线 ADB' : pe.type === 'public' ? (pe.publicUrl || pe.ip || '') : (pe.ip || '')) : '';
        const route = viaName(pv) || '无可用地址';
        const tail = target ? ' · ' + target : '';
        let text;
        if (mode === 'auto') text = '线路：自动 → ' + route + tail;
        else if ((mode === 'lan' && pv === 'lan') || (mode === 'ts' && pv === 'tailscale') || (mode === 'public' && pv === 'public')) text = '线路：' + route + tail;
        else text = '线路：' + connModeLabel(mode) + '不可用 → ' + route + tail;
        left.appendChild(el('span', 'mesh-device-via', text));
      }
      head.appendChild(left);
      head.appendChild(el('span', 'mesh-online', '● 在线'));
      sec.appendChild(head);
      const games = dev.games || [];
      if (!games.length) {
        sec.appendChild(el('div', 'mesh-no-games', dev.kind === 'android' ? '该手机暂未扫描到游戏（需在手机上允许应用列表读取并保持本软件运行）' : '该电脑尚未添加游戏路径'));
      } else {
        const grid = el('div', 'game-grid');
        games.forEach((g, i) => grid.appendChild(gameCard(dev, g, i + di)));
        sec.appendChild(grid);
      }
      wrap.appendChild(sec);
    });
  }

  // ---------------- 新增连接 ----------------
  function renderConnectOptions() {
    const sel = $('remoteConnectSelect');
    if (!sel) return;
    const prev = sel.value;
    sel.innerHTML = '';
    connectSel = new Map();
    const devices = overview.devices || [];
    for (const dev of devices) {
      const group = document.createElement('optgroup');
      group.label = `${dev.kind_label} · ${dev.name}${dev.self ? '（本机）' : ''}`;
      for (const ep of dev.endpoints || []) {
        const val = `${dev.id}|${ep.type}|${ep.serial || ''}`;
        const opt = document.createElement('option');
        opt.value = val;
        opt.textContent = (dev.self ? '【本机】' : '') + ep.label;
        group.appendChild(opt);
        connectSel.set(val, { device: dev, endpoint: ep });
      }
      if (group.children.length) sel.appendChild(group);
    }
    const man = document.createElement('option');
    man.value = '__manual__';
    man.textContent = '手动输入地址…';
    sel.appendChild(man);
    if (prev && Array.from(sel.options).some((o) => o.value === prev)) sel.value = prev;
    else {
      // 默认选中与「设置 → 连接方式」一致的首个其它设备端点，避免默认落在本机或与设置不符的线路上
      const first = devices.find((d) => !d.self) || devices[0];
      if (first) {
        const pv = preferredVia(first);
        const pe = preferredEndpoint(first, pv);
        if (pe) {
          const val = `${first.id}|${pe.type}|${pe.serial || ''}`;
          if (Array.from(sel.options).some((o) => o.value === val)) sel.value = val;
        }
      }
    }
    updateModeRow();
    const msg = $('remoteConnectMsg');
    if (msg && devices.length > 1) msg.textContent = `已发现在线设备 ${devices.length} 台（含本机）`;
  }

  function currentSel() {
    const sel = $('remoteConnectSelect');
    if (!sel) return null;
    return connectSel.get(sel.value) || null;
  }

  function updateModeRow() {
    const row = $('remoteConnectModeRow');
    const cur = currentSel();
    if (!row) return;
    // 仅手机目标显示「无障碍 / ADB」选择
    row.hidden = !(cur && cur.device.kind === 'android');
    if (cur && cur.device.kind === 'android' && cur.endpoint.type === 'usb') {
      setMode('adb');
    }
  }

  function setMode(mode) {
    selectedMode = mode === 'adb' ? 'adb' : 'accessibility';
    const box = $('remoteConnectModes');
    if (!box) return;
    box.querySelectorAll('.target-opt').forEach((b) => b.classList.toggle('active', b.dataset.mode === selectedMode));
  }

  async function doConnect() {
    const sel = $('remoteConnectSelect');
    const tokenInput = $('remoteConnectToken');
    const token = (tokenInput && tokenInput.value.trim()) || '1';
    if (tokenInput) tokenInput.value = token;
    saveToken(token);
    if (!sel) return;
    const btn = $('remoteConnectBtn');
    if (sel.value === '__manual__') {
      const raw = ($('remoteConnectManual') && $('remoteConnectManual').value.trim()) || '';
      if (!raw) { statusLine('请填写手动地址', true); return; }
      if (btn) btn.disabled = true;
      statusLine('正在探测 ' + raw + ' …');
      try {
        const r = await api('/api/remote/connect', {
          method: 'POST',
          body: JSON.stringify({ address: raw, token, mode: selectedMode }),
        });
        if (!r.ok) throw new Error(r.error || '连接失败');
        if (r.device) rememberDeviceToken(r.device, token);
        statusLine(r.message || '连接成功，正在打开…');
        if (!openRemoteResult(r, r.message || '远程游戏')) throw new Error('无法打开远程页面');
      } catch (err) {
        statusLine(err.message || '连接失败', true);
      } finally {
        if (btn) btn.disabled = false;
      }
      return;
    }
    const cur = currentSel();
    if (!cur) { statusLine('请选择要连接的设备', true); return; }
    if (btn) btn.disabled = true;
    statusLine(`正在连接 ${cur.device.kind_label} · ${cur.device.name}（${epTypeLabel(cur.endpoint.type)}）…`);
    try {
      const r = await api('/api/remote/connect', {
        method: 'POST',
        body: JSON.stringify({
          device_id: cur.device.id,
          via: cur.endpoint.type,
          serial: cur.endpoint.serial || '',
          token,
          mode: selectedMode,
        }),
      });
      if (!r.ok) throw new Error(r.error || '连接失败');
      rememberDeviceToken(cur.device, token);
      statusLine(r.message || '连接成功，正在打开…');
      if (!openRemoteResult(r, r.message || ((cur.device.name || '设备') + ' · 远程游戏'))) {
        throw new Error('无法打开远程页面');
      }
    } catch (err) {
      statusLine(err.message || '连接失败', true);
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  async function refresh() {
    if (loading || document.hidden) return;
    loading = true;
    try {
      const ov = await api('/api/remote/overview');
      overview = ov || { self_id: '', devices: [] };
      renderGames();
      renderConnectOptions();
    } catch (err) {
      const hint = $('meshRemoteHint');
      if (hint) hint.textContent = err.message || '设备发现失败';
    } finally {
      loading = false;
    }
  }

  // ---------------- 添加电脑游戏路径 ----------------
  async function addGame() {
    const name = ($('meshAddName') && $('meshAddName').value.trim()) || '';
    const exe = ($('meshAddExe') && $('meshAddExe').value.trim()) || '';
    const args = ($('meshAddArgs') && $('meshAddArgs').value.trim()) || '';
    const token = ($('meshAddToken') && $('meshAddToken').value.trim()) || '1';
    const msg = $('meshAddMsg');
    if (!name) { if (msg) { msg.textContent = '请填写游戏名称'; msg.style.color = 'var(--red)'; } return; }
    if (!exe) { if (msg) { msg.textContent = '请填写程序路径'; msg.style.color = 'var(--red)'; } return; }
    const btn = $('meshAddBtn');
    if (btn) btn.disabled = true;
    try {
      const r = await api('/api/remote/games/add', { method: 'POST', body: JSON.stringify({ name, exe, args, token }) });
      if (msg) { msg.textContent = `已添加「${r.game.name}」，稍后自动刷新列表`; msg.style.color = 'var(--green)'; }
      if ($('meshAddName')) $('meshAddName').value = '';
      if ($('meshAddExe')) $('meshAddExe').value = '';
      if ($('meshAddArgs')) $('meshAddArgs').value = '';
      lastSig = '';
      setTimeout(refresh, 600);
    } catch (err) {
      if (msg) { msg.textContent = err.message || '添加失败'; msg.style.color = 'var(--red)'; }
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  // ---------------- 设置页内嵌服务端控制台 ----------------
  function loadConsole() {
    const frame = $('consoleFrame');
    if (!frame) return;
    const src = frame.getAttribute('data-src');
    if (src && !frame.getAttribute('src')) {
      // 只有本机访问才能打开 admin（远程手机连到电脑时会被 403），先探测再加载
      fetch('/admin.html?embed=1', { method: 'HEAD', cache: 'no-store' }).then((r) => {
        if (r.ok) frame.setAttribute('src', '/admin.html?embed=1');
        else frame.setAttribute('src', 'about:blank');
      }).catch(() => { frame.setAttribute('src', '/admin.html?embed=1'); });
    }
  }

  function bind() {
    const sel = $('remoteConnectSelect');
    if (sel) sel.addEventListener('change', () => {
      updateModeRow();
      const cur = currentSel();
      const tokenInput = $('remoteConnectToken');
      if (cur && tokenInput) tokenInput.value = tokenForDevice(cur.device);
    });
    const modes = $('remoteConnectModes');
    if (modes) modes.addEventListener('click', (e) => {
      const b = e.target.closest('.target-opt');
      if (b) setMode(b.dataset.mode);
    });
    const cbtn = $('remoteConnectBtn');
    if (cbtn) cbtn.addEventListener('click', doConnect);
    const rbtn = $('remoteConnectRefresh');
    if (rbtn) rbtn.addEventListener('click', () => { lastSig = ''; refresh(); });
    const addBtn = $('meshAddBtn');
    if (addBtn) addBtn.addEventListener('click', addGame);
    const tabSettings = $('tabBtnSettings');
    if (tabSettings) tabSettings.addEventListener('click', () => setTimeout(loadConsole, 50));
    const frame = $('consoleFrame');
    const openNew = $('consoleOpenNew');
    if (openNew) openNew.addEventListener('click', () => window.open('/admin.html', '_blank'));
    const tokenSel = $('remoteConnectToken');
    if (tokenSel && !tokenSel.dataset.init) {
      tokenSel.dataset.init = '1';
      if (savedToken() && savedToken() !== '1') tokenSel.value = savedToken();
    }
    if (frame && !$('tabSettings').hidden) loadConsole();
  }

  bind();
  refresh();
  setInterval(() => {
    const home = $('home');
    if (home && !home.hidden) refresh();
  }, 5000);
})();
