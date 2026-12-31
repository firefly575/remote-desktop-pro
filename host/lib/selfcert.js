'use strict';
/**
 * 纯 JS 自签 X.509 v3 证书生成（不依赖 openssl）：
 * 直连 HTTPS（IPv6 / 局域网 / Tailscale IP + WSS）使用自签证书；部分电脑没有安装 openssl 或不在 PATH 中，
 * 旧实现找不到 openssl 就不生成证书、导致直连 HTTPS 端口根本没监听，手机端打开电脑玩家页 / 远程控制全部失败。
 * 这里用 Node 内置 crypto 直接拼 DER 生成 RSA-2048 自签证书（sha256WithRSAEncryption + SAN）。
 */
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

function derLen(n) {
  if (n < 0x80) return Buffer.from([n]);
  const bytes = [];
  let v = n;
  while (v > 0) { bytes.unshift(v & 0xff); v = Math.floor(v / 256); }
  return Buffer.from([0x80 | bytes.length].concat(bytes));
}
function tlv(tag, content) {
  const c = Buffer.isBuffer(content) ? content : Buffer.concat(content);
  return Buffer.concat([Buffer.from([tag]), derLen(c.length), c]);
}
const seq = (...items) => tlv(0x30, items);
const set = (...items) => tlv(0x31, items);
const octet = (buf) => tlv(0x04, buf);
const utf8 = (s) => tlv(0x0c, Buffer.from(String(s), 'utf8'));
function intFromBuf(buf) {
  let b = buf;
  while (b.length > 1 && b[0] === 0) b = b.slice(1);
  if (b[0] & 0x80) b = Buffer.concat([Buffer.from([0x00]), b]);
  return tlv(0x02, b);
}
function intFromNum(n) {
  if (n === 0) return tlv(0x02, Buffer.from([0]));
  const arr = [];
  let v = n;
  while (v > 0) { arr.unshift(v & 0xff); v = Math.floor(v / 256); }
  return intFromBuf(Buffer.from(arr));
}
function oidFromBytes(bytes) {
  return tlv(0x06, Buffer.from(bytes));
}
const OID = {
  sha256WithRSA: oidFromBytes([0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x0b]),
  commonName: oidFromBytes([0x55, 0x04, 0x03]),
  basicConstraints: oidFromBytes([0x55, 0x1d, 0x13]),
  keyUsage: oidFromBytes([0x55, 0x1d, 0x0f]),
  extKeyUsage: oidFromBytes([0x55, 0x1d, 0x25]),
  subjectAltName: oidFromBytes([0x55, 0x1d, 0x11]),
  serverAuth: oidFromBytes([0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01]),
};
function bitString(buf, unusedBits) {
  return tlv(0x03, Buffer.concat([Buffer.from([unusedBits || 0]), buf]));
}
function utcTime(d) {
  const p = (n, w) => String(n).padStart(w || 2, '0');
  const s = p(d.getUTCFullYear() % 100) + p(d.getUTCMonth() + 1) + p(d.getUTCDate())
    + p(d.getUTCHours()) + p(d.getUTCMinutes()) + p(d.getUTCSeconds()) + 'Z';
  return tlv(0x17, Buffer.from(s, 'ascii'));
}
function nameCn(cn) {
  return seq(set(seq(OID.commonName, utf8(cn))));
}
function ipToBuffer(ip) {
  const s = String(ip || '').trim();
  if (/^\d+\.\d+\.\d+\.\d+$/.test(s)) {
    return Buffer.from(s.split('.').map((x) => Number(x) & 0xff));
  }
  // IPv6（支持 :: 缩写）
  const raw = s.replace(/^\[|\]$/g, '').split('%')[0];
  const [head, tail] = raw.split('::');
  const h = head ? head.split(':') : [];
  const t = tail !== undefined && tail ? tail.split(':') : [];
  const missing = 8 - (h.length + t.length);
  if (missing < 0) return null;
  const groups = h.concat(Array(Math.max(0, missing)).fill('0'), t);
  if (groups.length !== 8) return null;
  const buf = Buffer.alloc(16);
  for (let i = 0; i < 8; i++) {
    const n = parseInt(groups[i] || '0', 16);
    if (!Number.isFinite(n) || n < 0 || n > 0xffff) return null;
    buf.writeUInt16BE(n, i * 2);
  }
  return buf;
}
function extension(oid, critical, valueBuf) {
  const items = [oid];
  if (critical) items.push(tlv(0x01, Buffer.from([0xff])));
  items.push(octet(valueBuf));
  return seq(...items);
}
function buildSan(ips, dnsNames) {
  const names = [];
  for (const d of dnsNames) {
    if (!d) continue;
    names.push(tlv(0x82, Buffer.from(String(d), 'ascii'))); // dNSName [2] IMPLICIT IA5String
  }
  for (const ip of ips) {
    const b = ipToBuffer(ip);
    if (b) names.push(tlv(0x87, b)); // iPAddress [7] IMPLICIT OCTET STRING
  }
  return seq(...names);
}

/** 生成自签证书（返回 { cert, key } PEM 字符串） */
function generateSelfSigned(opts) {
  const options = opts || {};
  const cn = options.commonName || 'firefly-direct';
  const ips = Array.from(new Set((options.ips || []).filter(Boolean)));
  const dnsNames = Array.from(new Set(['localhost'].concat(options.dnsNames || []).filter(Boolean)));
  const days = Number(options.days) > 0 ? Number(options.days) : 3650;

  const { publicKey, privateKey } = crypto.generateKeyPairSync('rsa', {
    modulusLength: 2048,
    publicKeyEncoding: { type: 'spki', format: 'der' },
    privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
  });

  const now = new Date();
  const notBefore = new Date(now.getTime() - 24 * 3600 * 1000);
  const notAfter = new Date(now.getTime() + days * 24 * 3600 * 1000);
  const serial = crypto.randomBytes(16);
  serial[0] &= 0x7f;
  if (serial[0] === 0) serial[0] = 1;

  const sigAlg = seq(OID.sha256WithRSA);
  const issuer = nameCn(cn);
  const subject = nameCn(cn);
  const validity = seq(utcTime(notBefore), utcTime(notAfter));
  const spki = publicKey; // 已是 SubjectPublicKeyInfo DER

  const exts = seq(
    // basicConstraints: cA=TRUE（自签根，便于部分客户端当作信任锚）
    extension(OID.basicConstraints, true, seq(tlv(0x01, Buffer.from([0xff])))),
    // keyUsage: digitalSignature + keyEncipherment
    extension(OID.keyUsage, true, bitString(Buffer.from([0xa0]), 5)),
    // extKeyUsage: serverAuth
    extension(OID.extKeyUsage, false, seq(OID.serverAuth)),
    // subjectAltName
    extension(OID.subjectAltName, false, buildSan(ips, dnsNames))
  );

  const tbs = seq(
    tlv(0xa0, intFromNum(2)), // version v3
    intFromBuf(serial),
    sigAlg,
    issuer,
    validity,
    subject,
    spki,
    tlv(0xa3, exts) // extensions [3] EXPLICIT
  );

  const sig = crypto.sign('sha256', tbs, crypto.createPrivateKey(privateKey));
  const certDer = seq(tbs, sigAlg, bitString(sig, 0));
  const certPem = '-----BEGIN CERTIFICATE-----\n'
    + certDer.toString('base64').match(/.{1,64}/g).join('\n')
    + '\n-----END CERTIFICATE-----\n';
  return { cert: certPem, key: privateKey };
}

function collectIps() {
  const ips = ['127.0.0.1', '::1'];
  try {
    const ifaces = os.networkInterfaces();
    for (const name of Object.keys(ifaces)) {
      for (const it of ifaces[name] || []) {
        if (!it || it.internal) continue;
        const a = String(it.address || '').split('%')[0];
        if (!a) continue;
        if ((it.family === 'IPv4' || it.family === 4) && !/^169\.254\./.test(a)) ips.push(a);
        if ((it.family === 'IPv6' || it.family === 6) && !/^fe80:/i.test(a)) ips.push(a);
      }
    }
  } catch (_) { /* ignore */ }
  return Array.from(new Set(ips));
}

/** 现有证书是否仍然可用（未过期、SAN 覆盖当前所有 IPv4 / localhost） */
function certUsable(certPath, keyPath, ips) {
  try {
    if (!fs.existsSync(certPath) || !fs.existsSync(keyPath)) return false;
    const cert = new crypto.X509Certificate(fs.readFileSync(certPath));
    const key = fs.readFileSync(keyPath, 'utf8');
    if (!/PRIVATE KEY/.test(key)) return false;
    const end = new Date(cert.validTo).getTime();
    if (!(end > Date.now() + 7 * 24 * 3600 * 1000)) return false;
    const san = String(cert.subjectAltName || '').toLowerCase();
    if (!san.includes('dns:localhost')) return false;
    for (const ip of ips) {
      if (/^\d+\.\d+\.\d+\.\d+$/.test(ip)) {
        if (!san.includes(ip.toLowerCase())) return false;
      }
    }
    return true;
  } catch (_) {
    return false;
  }
}

/**
 * 确保直连 HTTPS 证书存在且 SAN 覆盖当前网卡地址（缺少或过期时用纯 JS 重新生成）
 * @returns {{ok:boolean, created:boolean, cert?:string, key?:string, error?:string}}
 */
function ensureDirectCert(certPath, keyPath, extra) {
  try {
    const ips = collectIps().concat((extra && extra.ips) || []);
    const dnsNames = ['localhost'];
    try {
      const hn = os.hostname();
      if (hn && /^[a-z0-9.-]+$/i.test(hn)) dnsNames.push(hn, hn + '.local');
    } catch (_) { /* ignore */ }
    if (certUsable(certPath, keyPath, ips)) {
      return { ok: true, created: false, cert: certPath, key: keyPath };
    }
    const pair = generateSelfSigned({ ips, dnsNames, commonName: 'firefly-direct', days: 3650 });
    fs.mkdirSync(path.dirname(certPath), { recursive: true });
    fs.writeFileSync(certPath, pair.cert);
    fs.writeFileSync(keyPath, pair.key);
    return { ok: true, created: true, cert: certPath, key: keyPath, ips };
  } catch (err) {
    return { ok: false, created: false, error: (err && err.message) || String(err) };
  }
}

module.exports = { generateSelfSigned, ensureDirectCert, certUsable, collectIps, ipToBuffer };
