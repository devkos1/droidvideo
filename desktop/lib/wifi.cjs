'use strict';
const https = require('node:https');
const tls = require('node:tls');
const dgram = require('node:dgram');
const os = require('node:os');
const crypto = require('node:crypto');
const net = require('node:net');
const { performance } = require('node:perf_hooks');

function isPrivateIpv4(host) {
  if (typeof host !== 'string' || net.isIP(host) !== 4) return false;
  const octets = host.split('.').map(Number);
  return octets[0] === 10 || (octets[0] === 192 && octets[1] === 168) || (octets[0] === 172 && octets[1] >= 16 && octets[1] <= 31);
}

function parsePairing(value) {
  let url;
  try { url = new URL(value); } catch { throw new Error('Invalid pairing link. Copy it from the phone.'); }
  const host = url.hostname, key = url.searchParams.get('key'), fingerprint = url.searchParams.get('fp');
  if (url.protocol !== 'droidvideo:' || net.isIP(host) !== 4 || url.port || url.username || url.password || !/^[a-f0-9]{32}$/.test(key || '') || !/^[a-f0-9]{64}$/.test(fingerprint || '')) throw new Error('Invalid DroidVideo pairing link.');
  // LAN connections only; no hostnames, redirects, or cloud endpoints.
  if (!isPrivateIpv4(host)) throw new Error('Use a private IPv4 Wi-Fi address.');
  return { host, key, fingerprint };
}

function verifyPeer(socket, fingerprint) {
  const raw = socket.getPeerCertificate().raw;
  const actual = raw && crypto.createHash('sha256').update(raw).digest('hex');
  if (!actual || actual.length !== fingerprint.length || !crypto.timingSafeEqual(Buffer.from(actual), Buffer.from(fingerprint))) throw new Error('Phone certificate mismatch. Pair again using the link shown on the phone.');
}

function pinnedSocket(pair, port, ready) {
  const socket = tls.connect({ host: pair.host, port, rejectUnauthorized: false, minVersion: 'TLSv1.2', maxVersion: 'TLSv1.2' });
  // CA verification is replaced by an exact out-of-band certificate pin.
  // No credential or request bytes are sent until the pin has been verified.
  socket.setTimeout(10000, () => socket.destroy(new Error('Wi-Fi connection timed out.')));
  socket.once('secureConnect', () => { try { verifyPeer(socket, pair.fingerprint); ready(socket); } catch (e) { socket.destroy(e); } });
  return socket;
}

class PinnedAgent extends https.Agent {
  constructor(pair) { super({ keepAlive: false }); this.pair = pair; }
  createConnection(options, callback) {
    let finished = false;
    const done = (e, s) => { if (!finished) { finished = true; callback(e, s); } };
    const socket = pinnedSocket(this.pair, 27188, s => done(null, s));
    socket.once('error', e => done(e));
  }
}

/**
 * Channel-bound 6-digit PIN pairing over TLS 1.2.
 * Binds the HMAC proof to the peer's TLS certificate SHA-256 fingerprint so a MITM
 * presenting a different certificate cannot forward or reuse the proof.
 */
function pairWithPin(host, pin, expectedFp = null) {
  const cleanHost = String(host || '').trim();
  const cleanPin = String(pin || '').replace(/\s+/g, '');
  if (!isPrivateIpv4(cleanHost)) return Promise.reject(new Error('Enter the phone’s local Wi-Fi IP address (e.g. 192.168.1.x).'));
  if (!/^\d{6}$/.test(cleanPin)) return Promise.reject(new Error('Enter the 6-digit pairing code shown on your phone.'));
  if (expectedFp && !/^[a-f0-9]{64}$/.test(expectedFp)) return Promise.reject(new Error('Invalid device fingerprint.'));

  return new Promise((resolve, reject) => {
    let settled = false;
    const finish = (err, val) => { if (!settled) { settled = true; err ? reject(err) : resolve(val); } };
    const socket = tls.connect({ host: cleanHost, port: 27188, rejectUnauthorized: false, minVersion: 'TLSv1.2', maxVersion: 'TLSv1.2' });
    socket.setTimeout(10000, () => { socket.destroy(); finish(new Error('Phone did not respond on Wi-Fi. Make sure Wi-Fi camera is enabled on the phone.')); });
    socket.once('error', e => finish(new Error('Wi-Fi connection failed: ' + e.message)));
    socket.once('secureConnect', () => {
      try {
        const raw = socket.getPeerCertificate().raw;
        const actualFp = raw && crypto.createHash('sha256').update(raw).digest('hex');
        if (!actualFp) throw new Error('Phone did not present a valid TLS certificate.');
        if (expectedFp && !crypto.timingSafeEqual(Buffer.from(actualFp), Buffer.from(expectedFp))) {
          throw new Error('Phone certificate changed. Refresh the device list and try again.');
        }
        const nonce = crypto.randomBytes(16).toString('hex');
        const proof = crypto.createHmac('sha256', cleanPin).update(`DroidVideo-Pair|${actualFp}|${nonce}`).digest('hex');
        const payload = JSON.stringify({ nonce, proof });
        socket.write(
          `POST /pair HTTP/1.1\r\nHost: ${cleanHost}:27188\r\nContent-Type: application/json\r\nContent-Length: ${Buffer.byteLength(payload)}\r\nConnection: close\r\n\r\n${payload}`
        );
        const chunks = [];
        let total = 0;
        socket.on('data', chunk => {
          total += chunk.length;
          if (total > 16384) { socket.destroy(); finish(new Error('Unexpected response from phone.')); return; }
          chunks.push(chunk);
        });
        socket.once('end', () => {
          try {
            const text = Buffer.concat(chunks).toString('utf8');
            const split = text.indexOf('\r\n\r\n');
            if (split < 0) throw new Error('Incomplete pairing response from phone.');
            const statusLine = text.slice(0, text.indexOf('\r\n'));
            const statusCode = Number(statusLine.split(' ')[1]);
            const body = JSON.parse(text.slice(split + 4) || '{}');
            if (statusCode === 401) throw new Error('Wrong 6-digit code. Check the code on your phone and try again.');
            if (statusCode !== 200 || !/^[a-f0-9]{32}$/.test(body.token || '')) throw new Error(body.error || 'Pairing failed.');
            finish(null, { host: cleanHost, key: body.token, fingerprint: actualFp, name: body.name || cleanHost });
          } catch (e) { finish(e); }
        });
      } catch (e) {
        socket.destroy();
        finish(e);
      }
    });
  });
}

function subnetTargets() {
  const targets = new Set();
  for (const entries of Object.values(os.networkInterfaces())) {
    for (const iface of entries || []) {
      if (iface.family !== 'IPv4' || iface.internal || !isPrivateIpv4(iface.address)) continue;
      const ip = iface.address.split('.').map(Number);
      const mask = (iface.netmask || '255.255.255.0').split('.').map(Number);
      const bcast = ip.map((o, i) => (o & mask[i]) | (255 ^ mask[i])).join('.');
      const gw1 = [ip[0] & mask[0], ip[1] & mask[1], ip[2] & mask[2], ((ip[3] & mask[3]) | 1)].join('.');
      if (isPrivateIpv4(bcast)) targets.add(bcast);
      if (isPrivateIpv4(gw1) && gw1 !== iface.address) targets.add(gw1);
    }
  }
  return [...targets];
}

class WifiDiscovery {
  constructor(port = 27191) {
    this.port = port;
    this.devices = new Map();
    this.socket = null;
    this.probeSocket = null;
    this.lastProbe = 0;
    if (port < 0) return;
    const onMessage = (buf, remote) => {
      if (buf.length > 1024) return;
      try {
        const msg = JSON.parse(buf.toString('utf8'));
        if (msg?.app !== 'DroidVideo' || !isPrivateIpv4(msg.ip) || remote.address !== msg.ip || !/^[a-f0-9]{64}$/.test(msg.fp || '')) return;
        const name = String(msg.name || msg.ip).replace(/[\x00-\x1f]/g, '').slice(0, 64) || msg.ip;
        this.devices.set(msg.ip, { ip: msg.ip, name, fingerprint: msg.fp, lastSeen: Date.now() });
      } catch {}
    };
    try {
      const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
      sock.on('error', () => { try { sock.close(); } catch {} if (this.socket === sock) this.socket = null; });
      sock.on('message', onMessage);
      sock.bind(port, () => { try { sock.setBroadcast(true); } catch {} });
      this.socket = sock;
    } catch {}
    // Outbound probe socket: Windows Firewall permits unicast replies to outbound UDP probes even on Public hotspot networks.
    try {
      const probe = dgram.createSocket('udp4');
      probe.on('error', () => { try { probe.close(); } catch {} if (this.probeSocket === probe) this.probeSocket = null; });
      probe.on('message', onMessage);
      probe.bind(0, () => { try { probe.setBroadcast(true); } catch {} this.probe(); });
      this.probeSocket = probe;
    } catch {}
  }

  probe() {
    if (!this.probeSocket || this.port < 0) return;
    const now = Date.now();
    if (now - this.lastProbe < 1200) return;
    this.lastProbe = now;
    const msg = Buffer.from('DroidVideoDiscover1');
    for (const target of subnetTargets()) {
      try { this.probeSocket.send(msg, this.port, target, () => {}); } catch {}
    }
  }

  list() {
    this.probe();
    const cutoff = Date.now() - 7000;
    const out = [];
    for (const [ip, item] of this.devices) {
      if (item.lastSeen < cutoff) this.devices.delete(ip);
      else out.push({ ip: item.ip, name: item.name, fingerprint: item.fingerprint });
    }
    return out;
  }

  close() {
    if (this.socket) { try { this.socket.close(); } catch {} this.socket = null; }
    if (this.probeSocket) { try { this.probeSocket.close(); } catch {} this.probeSocket = null; }
    this.devices.clear();
  }
}

function wifiRequest(pair, endpoint, body = {}, binary = false) {
  return new Promise((resolve, reject) => {
    const agent = new PinnedAgent(pair), payload = JSON.stringify(body), started = performance.now();
    const request = https.request({
      host: pair.host, port: 27188, path: endpoint, method: 'POST', agent,
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload), Authorization: 'Bearer ' + pair.key }
    }, response => {
      let count = 0;
      const parts = [];
      response.on('data', chunk => { count += chunk.length; if (count > 3 * 1024 * 1024) request.destroy(new Error('Response too large')); if (!binary) parts.push(chunk); });
      response.on('error', reject);
      response.on('end', () => {
        agent.destroy();
        if (response.statusCode === 401) return reject(new Error('Pairing expired. Check the code on your phone and reconnect.'));
        if (binary) {
          if (response.statusCode !== 200 || count !== body.bytes) return reject(new Error('Incomplete network measurement.'));
          return resolve({ bytes: count, ms: performance.now() - started });
        }
        try { const value = JSON.parse(Buffer.concat(parts)); if (response.statusCode !== 200) throw new Error(value.error || 'Phone error'); resolve(value); } catch (e) { reject(e); }
      });
    });
    request.setTimeout(12000, () => request.destroy(new Error('Wi-Fi request timed out.')));
    request.on('error', e => { agent.destroy(); reject(e); });
    request.end(payload);
  });
}

function modeBitrate(id) {
  const match = /^(\d+)x(\d+)@(\d+)$/.exec(id);
  if (!match) return Infinity;
  const width = Number(match[1]), fps = Number(match[3]);
  return width >= 3840 ? 32 : width >= 1920 ? (fps >= 60 ? 20 : 12) : width >= 1280 ? (fps >= 60 ? 8 : 6) : 3.5;
}

function recommend(samples, rtts, cameras) {
  if (samples.length < 3 || samples.some(s => !(s.bytes > 0 && s.ms > 0)) || rtts.length < 3 || rtts.some(n => !Number.isFinite(n) || n < 0)) throw new Error('Insufficient network samples.');
  const speeds = samples.map(s => s.bytes * 8 / s.ms / 1000), minimumMbps = Math.min(...speeds), jitterMs = Math.max(...rtts) - Math.min(...rtts);
  const usableMbps = minimumMbps * 0.6 * (jitterMs > 30 ? 0.75 : 1);
  const preference = ['3840x2160@30', '1920x1080@60', '1920x1080@30', '1280x720@60', '1280x720@30', '960x540@30', '640x480@30'];
  const recommendedModes = Object.fromEntries(cameras.map(c => [c.id, preference.find(id => c.modes.some(m => m.id === id) && modeBitrate(id) <= usableMbps) || null]));
  return { minimumMbps, averageMbps: speeds.reduce((a, b) => a + b, 0) / speeds.length, usableMbps, latencyMs: rtts.reduce((a, b) => a + b, 0) / rtts.length, jitterMs, recommendedModes, measuredAt: new Date().toISOString(), samples: speeds };
}

async function measureWifi(pair, cameras, request = wifiRequest) {
  const rtts = [];
  for (let i = 0; i < 3; i++) { const start = performance.now(); await request(pair, '/status'); rtts.push(performance.now() - start); }
  await request(pair, '/probe', { bytes: 262144 }, true);
  const samples = [];
  for (let i = 0; i < 3; i++) samples.push(await request(pair, '/probe', { bytes: 2097152 }, true));
  return recommend(samples, rtts, cameras);
}

module.exports = { isPrivateIpv4, parsePairing, verifyPeer, pinnedSocket, pairWithPin, WifiDiscovery, wifiRequest, modeBitrate, recommend, measureWifi };
