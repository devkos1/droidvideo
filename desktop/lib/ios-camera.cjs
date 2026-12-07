'use strict';
const https = require('node:https');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');
const { WebSocketServer, WebSocket } = require('ws');
const { createSelfSignedCert } = require('./self-cert.cjs');
const { isPrivateIpv4 } = require('./wifi.cjs');

/** Rank local private IPv4 interfaces (prefer Wi-Fi/Ethernet LAN over virtual VM/VPN adapters). */
function listLocalIps() {
  const scored = [];
  for (const [name, entries] of Object.entries(os.networkInterfaces())) {
    const low = name.toLowerCase();
    const isVirtual = /vmware|vmnet|virtualbox|vbox|vethernet|wsl|docker|nord|wireguard|tailscale|zerotier|openvpn|hamachi|bluetooth|loopback/.test(low);
    const isWifi = /wi-?fi|wlan|wireless/.test(low);
    const isEth = /ethernet|lan/.test(low);
    for (const iface of entries || []) {
      if (iface.family !== 'IPv4' || iface.internal || !isPrivateIpv4(iface.address)) continue;
      let score = 10;
      if (isWifi) score += 30;
      else if (isEth) score += 20;
      if (isVirtual) score -= 25;
      scored.push({ ip: iface.address, name, score });
    }
  }
  scored.sort((a, b) => b.score - a.score);
  const seen = new Set();
  return scored.filter(item => !seen.has(item.ip) && seen.add(item.ip));
}

/** Extract Annex-B SPS/PPS (NAL types 7 & 8) from an encoded H.264 Annex-B buffer. */
function splitAnnexBConfig(buf) {
  const starts = [];
  for (let i = 0; i + 3 < buf.length; i++) {
    if (buf[i] === 0 && buf[i + 1] === 0) {
      if (buf[i + 2] === 1) { starts.push({ pos: i, len: 3 }); i += 2; }
      else if (buf[i + 2] === 0 && buf[i + 3] === 1) { starts.push({ pos: i, len: 4 }); i += 3; }
    }
  }
  if (!starts.length) return { config: null, body: buf };
  const cfgParts = [];
  const bodyParts = [];
  for (let i = 0; i < starts.length; i++) {
    const s = starts[i];
    const end = i + 1 < starts.length ? starts[i + 1].pos : buf.length;
    const nalStart = s.pos + s.len;
    if (nalStart >= end) continue;
    const type = buf[nalStart] & 0x1f;
    const slice = buf.subarray(s.pos, end);
    if (type === 7 || type === 8) cfgParts.push(slice);
    else bodyParts.push(slice);
  }
  return {
    config: cfgParts.length ? Buffer.concat(cfgParts) : null,
    body: bodyParts.length ? Buffer.concat(bodyParts) : buf
  };
}

function makePacket(flags, timestamp, payload) {
  const out = Buffer.allocUnsafe(13 + payload.length);
  out[0] = flags;
  out.writeBigUInt64BE(BigInt(Math.max(0, Math.floor(timestamp))), 1);
  out.writeUInt32BE(payload.length, 9);
  payload.copy(out, 13);
  return out;
}

function sanitizeStatus(raw, current) {
  if (!raw || typeof raw !== 'object') return current;
  const out = { ...current };
  const str = (k, max = 64) => { if (typeof raw[k] === 'string') out[k] = raw[k].replace(/[\x00-\x1f]/g, '').slice(0, max); };
  const bool = k => { if (typeof raw[k] === 'boolean') out[k] = raw[k]; };
  const num = (k, min, max) => { if (typeof raw[k] === 'number' && Number.isFinite(raw[k])) out[k] = Math.max(min, Math.min(max, raw[k])); };
  str('phase', 24); str('error', 200); str('deviceName', 64); str('cameraId', 128); str('mode', 32);
  str('quality', 16); str('whiteBalance', 24); str('audioDevice', 64); str('audioMode', 16);
  bool('mirror'); bool('stabilization'); bool('phonePreviewEnabled'); bool('torch'); bool('autofocus');
  bool('manualFocus'); bool('manualExposure'); bool('aeLock'); bool('awbLock');
  num('width', 0, 3840); num('height', 0, 3840); num('targetFps', 1, 120);
  num('rotation', 0, 270); num('rotationOverride', -1, 270); num('zoom', 0.5, 20); num('exposure', -24, 24);
  num('focusDistance', 0, 100); num('iso', 0, 102400); num('shutterNs', 0, 1000000000);
  num('audioChannels', 1, 2); num('measuredFps', 0, 240); num('mbps', 0, 500); num('batteryPct', -1, 100);
  if (raw.audio && typeof raw.audio === 'object') {
    out.audio = {
      level: typeof raw.audio.level === 'number' && Number.isFinite(raw.audio.level) ? Math.max(0, Math.min(1, raw.audio.level)) : 0,
      routed: typeof raw.audio.routed === 'string' ? raw.audio.routed.replace(/[\x00-\x1f]/g, '').slice(0, 80) : '',
      error: typeof raw.audio.error === 'string' ? raw.audio.error.replace(/[\x00-\x1f]/g, '').slice(0, 160) : ''
    };
  }
  return out;
}

function sanitizeCameras(list) {
  if (!Array.isArray(list)) return [];
  return list.slice(0, 12).filter(c => c && typeof c.id === 'string').map(c => ({
    id: c.id.slice(0, 128),
    label: String(c.label || c.id).replace(/[\x00-\x1f]/g, '').slice(0, 64),
    facing: c.facing === 'front' ? 'front' : 'rear',
    modes: Array.isArray(c.modes) ? c.modes.slice(0, 16).filter(m => m && typeof m.id === 'string').map(m => ({
      id: m.id.slice(0, 32), label: String(m.label || m.id).slice(0, 32),
      width: Number(m.width) || 1920, height: Number(m.height) || 1080, fps: Number(m.fps) || 30
    })) : [],
    minZoom: Number.isFinite(c.minZoom) ? c.minZoom : 1,
    maxZoom: Number.isFinite(c.maxZoom) ? c.maxZoom : 1,
    focus: !!c.focus,
    manualFocus: !!c.manualFocus,
    minFocusDistance: Number.isFinite(c.minFocusDistance) ? Math.max(0, Math.min(100, c.minFocusDistance)) : 0,
    focusCalibrated: !!c.focusCalibrated,
    manualExposure: !!c.manualExposure,
    isoMin: Number.isFinite(c.isoMin) ? c.isoMin : 0,
    isoMax: Number.isFinite(c.isoMax) ? c.isoMax : 0,
    aeLockSupported: !!c.aeLockSupported,
    awbLockSupported: !!c.awbLockSupported,
    torch: !!c.torch, stabilization: !!c.stabilization,
    whiteBalances: ['auto'], exposureMin: 0, exposureMax: 0
  }));
}

/**
 * Zero-install iOS / mobile browser Wi-Fi camera server.
 * Serves a self-signed HTTPS camera page + same-origin WSS binary/control bridge.
 */
class IosCameraBridge {
  constructor({ publicDir, port = 27192, onConnect = () => {}, onDisconnect = () => {}, onStatus = () => {}, onPacket = () => {} } = {}) {
    this.publicDir = publicDir || path.resolve(__dirname, '../public');
    this.requestedPort = port;
    this.onConnect = onConnect;
    this.onDisconnect = onDisconnect;
    this.onStatus = onStatus;
    this.onPacket = onPacket;
    this.server = null;
    this.wss = null;
    this.token = crypto.randomBytes(16).toString('hex');
    this.cert = null;
    this.port = 0;
    this.client = null;
    this.cameras = [];
    this.status = null;
    this.audioDevices = [{ id: 'default', label: 'iPhone microphone' }, { id: 'off', label: 'Off' }];
    this.pending = new Map();
    this.nextReqId = 1;
    this.lastConfig = null;
  }

  info() {
    const ips = listLocalIps();
    const active = !!this.server;
    const primary = ips[0]?.ip || '127.0.0.1';
    return {
      active,
      port: this.port,
      ips,
      url: active ? `https://${primary}:${this.port}/?t=${this.token}` : '',
      token: active ? this.token : '',
      fingerprint: this.cert?.fingerprint || '',
      connected: !!this.client && this.client.readyState === WebSocket.OPEN,
      deviceName: this.status?.deviceName || ''
    };
  }

  async start() {
    if (this.server) return this.info();
    const ips = listLocalIps().map(i => i.ip);
    this.cert = createSelfSignedCert(ips);
    this.token = crypto.randomBytes(16).toString('hex');

    const files = {
      '/': { name: 'ios.html', type: 'text/html; charset=utf-8' },
      '/ios.css': { name: 'ios.css', type: 'text/css; charset=utf-8' },
      '/ios.js': { name: 'ios.js', type: 'text/javascript; charset=utf-8' },
      '/icon.svg': { name: 'icon.svg', type: 'image/svg+xml' }
    };

    const server = https.createServer({ key: this.cert.key, cert: this.cert.cert }, (req, res) => {
      res.setHeader('Cache-Control', 'no-store');
      res.setHeader('X-Content-Type-Options', 'nosniff');
      res.setHeader('Content-Security-Policy', "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self' wss: https:; media-src 'self' mediastream: blob:; img-src 'self' data:; frame-ancestors 'none'");
      let url;
      try { url = new URL(req.url, `https://${req.headers.host || 'localhost'}`); } catch { res.writeHead(400); res.end('Bad request'); return; }
      if (url.pathname === '/') {
        const provided = url.searchParams.get('t') || '';
        const ok = provided.length === this.token.length && crypto.timingSafeEqual(Buffer.from(provided), Buffer.from(this.token));
        if (!ok) {
          res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' });
          res.end('Scan the QR code in DroidVideo on your PC to open this camera.');
          return;
        }
      }
      const entry = files[url.pathname];
      if (!entry || req.method !== 'GET') { res.writeHead(404); res.end('Not found'); return; }
      res.writeHead(200, { 'Content-Type': entry.type });
      fs.createReadStream(path.join(this.publicDir, entry.name)).pipe(res);
    });

    const wss = new WebSocketServer({ noServer: true, maxPayload: 8 * 1024 * 1024, perMessageDeflate: false });
    server.on('upgrade', (req, socket, head) => {
      let url;
      try { url = new URL(req.url, `https://${req.headers.host || 'localhost'}`); } catch { socket.destroy(); return; }
      const provided = url.searchParams.get('t') || '';
      const expectedOrigin = req.headers.host ? `https://${req.headers.host}` : '';
      const originOk = !req.headers.origin || req.headers.origin === expectedOrigin;
      const ok = originOk && url.pathname === '/ios-ws' && provided.length === this.token.length && crypto.timingSafeEqual(Buffer.from(provided), Buffer.from(this.token));
      if (!ok) { socket.destroy(); return; }
      wss.handleUpgrade(req, socket, head, ws => this._attachClient(ws, req.socket.remoteAddress));
    });

    await new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(this.requestedPort, '0.0.0.0', () => {
        server.removeListener('error', reject);
        resolve();
      });
    });

    this.server = server;
    this.wss = wss;
    this.port = server.address().port;
    return this.info();
  }

  _attachClient(ws, remoteAddr) {
    if (this.client && this.client !== ws) {
      try { this.client.close(1000, 'Replaced by new device'); } catch {}
    }
    this.client = ws;
    this.lastConfig = null;
    this.cameras = [];
    this.status = {
      phase: 'idle',
      deviceName: 'iPhone / Safari',
      cameraId: 'back',
      mode: '1920x1080@30',
      width: 1920,
      height: 1080,
      targetFps: 30,
      rotation: 0,
      rotationOverride: -1,
      mirror: false,
      quality: 'balanced',
      stabilization: false,
      whiteBalance: 'auto',
      phonePreviewEnabled: true,
      zoom: 1,
      exposure: 0,
      torch: false,
      autofocus: true,
      audioDevice: 'default',
      audioChannels: 1,
      audioMode: 'voice',
      audio: { level: 0, routed: '' },
      measuredFps: 0,
      mbps: 0,
      batteryPct: -1
    };

    const peerIp = String(remoteAddr || '').replace(/^::ffff:/, '') || 'iOS';
    ws.on('message', (data, isBinary) => {
      if (isBinary) {
        const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
        if (buf.length < 14) return;
        const flags = buf[0];
        const timestamp = Number(buf.readBigUInt64BE(1));
        const length = buf.readUInt32BE(9);
        if (length !== buf.length - 13 || length <= 0 || length > 8 * 1024 * 1024) return;
        const payload = buf.subarray(13);
        if (flags === 1) {
          // WebCodecs Annex-B puts SPS/PPS inline at the start of keyframes; emit flags=2 when new/changed.
          const { config, body } = splitAnnexBConfig(payload);
          if (config && (!this.lastConfig || !this.lastConfig.equals(config))) {
            this.lastConfig = Buffer.from(config);
            const cfgPkt = makePacket(2, 0, this.lastConfig);
            this.onPacket({ flags: 2, timestamp: 0, data: this.lastConfig, packet: cfgPkt });
          }
          const keyPkt = makePacket(1, timestamp, body);
          this.onPacket({ flags: 1, timestamp, data: body, packet: keyPkt });
        } else if (flags === 2) {
          this.lastConfig = Buffer.from(payload);
          this.onPacket({ flags: 2, timestamp: 0, data: this.lastConfig, packet: buf });
        } else if (flags === 0 || flags === 3) {
          this.onPacket({ flags, timestamp, data: payload, packet: buf });
        }
        return;
      }
      if (Buffer.byteLength(data) > 32768) return;
      try {
        const msg = JSON.parse(data.toString('utf8'));
        if (msg.type === 'hello') {
          this.cameras = sanitizeCameras(msg.cameras);
          if (Array.isArray(msg.audioDevices) && msg.audioDevices.length) {
            this.audioDevices = msg.audioDevices.slice(0, 8).filter(d => d && typeof d.id === 'string')
              .map(d => ({ id: d.id.slice(0, 32), label: String(d.label || d.id).replace(/[\x00-\x1f]/g, '').slice(0, 64) }));
          }
          if (msg.status) this.status = sanitizeStatus(msg.status, this.status);
          this.onConnect({ peerIp, cameras: this.cameras, status: this.status });
        } else if (msg.type === 'status' && msg.status) {
          this.status = sanitizeStatus(msg.status, this.status);
          this.onStatus(this.status);
        } else if (msg.type === 'reply' && this.pending.has(msg.id)) {
          const entry = this.pending.get(msg.id);
          this.pending.delete(msg.id);
          clearTimeout(entry.timer);
          if (msg.error) entry.reject(new Error(String(msg.error).slice(0, 200)));
          else {
            if (msg.result?.phase) this.status = sanitizeStatus(msg.result, this.status);
            entry.resolve(msg.result || {});
          }
        }
      } catch {}
    });

    ws.on('close', () => {
      if (this.client !== ws) return;
      this.client = null;
      this.lastConfig = null;
      for (const entry of this.pending.values()) {
        clearTimeout(entry.timer);
        entry.reject(new Error('iPhone disconnected.'));
      }
      this.pending.clear();
      this.onDisconnect();
    });

    ws.on('error', () => {});
  }

  rpc(endpoint, body = {}) {
    if (endpoint === '/cameras') return Promise.resolve({ cameras: this.cameras });
    if (endpoint === '/status') return Promise.resolve(this.status || { phase: 'idle' });
    if (endpoint === '/audio-inputs') return Promise.resolve({ devices: this.audioDevices });
    if (!this.client || this.client.readyState !== WebSocket.OPEN) {
      return Promise.reject(new Error('iPhone is not connected.'));
    }
    if (endpoint === '/keyframe') {
      try { this.client.send(JSON.stringify({ type: 'cmd', id: 0, endpoint, body })); } catch {}
      return Promise.resolve({ ok: true });
    }
    return new Promise((resolve, reject) => {
      const id = this.nextReqId++;
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error('iPhone did not respond in time.'));
      }, 10000);
      this.pending.set(id, { resolve, reject, timer });
      try {
        this.client.send(JSON.stringify({ type: 'cmd', id, endpoint, body }));
      } catch (e) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(e);
      }
    });
  }

  disconnectClient() {
    if (this.client) {
      try { this.client.close(1000, 'Disconnected by PC'); } catch {}
      this.client = null;
    }
    this.lastConfig = null;
  }

  async stop() {
    this.disconnectClient();
    const wss = this.wss;
    const server = this.server;
    this.wss = null;
    this.server = null;
    this.port = 0;
    if (wss) { try { wss.close(); } catch {} }
    if (server) { await new Promise(r => server.close(() => r())); }
  }
}

module.exports = { IosCameraBridge, listLocalIps, splitAnnexBConfig, makePacket };
