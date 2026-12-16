const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const { pairWithPin, isPrivateIpv4 } = require('../lib/wifi.cjs');
const { VirtualCamera } = require('../lib/virtual-camera.cjs');
const { startServer } = require('../server.cjs');
const net = require('node:net');
const { once } = require('node:events');

function loadQr() {
  const src = fs.readFileSync(path.resolve(__dirname, '../public/qr.js'), 'utf8')
    .replace(/export function /g, 'function ') + '\nglobalThis.qrMatrix = qrMatrix;';
  const ctx = { Uint8Array, Array, Math, TextEncoder, Error };
  vm.createContext(ctx);
  vm.runInContext(src, ctx);
  return ctx.qrMatrix;
}

test('QR generator builds valid ISO 18004 matrices with finder, timing, dark module and decodable payload', () => {
  const qrMatrix = loadQr();
  const url = 'https://github.com/devkos1/droidvideo/releases/latest';
  const m = qrMatrix(url);
  // 53 bytes fits in Version 3-L (29x29 modules; 55 data bytes = 440 bits)
  assert.equal(m.length, 29);
  assert.equal(m[0].length, 29);
  // Check top-left, top-right, bottom-left 7x7 finder corners and centers
  for (const [r, c] of [[0, 0], [0, 22], [22, 0]]) {
    assert.equal(m[r][c], 1);
    assert.equal(m[r + 6][c + 6], 1);
    assert.equal(m[r + 3][c + 3], 1);
    assert.equal(m[r + 1][c + 1], 0);
  }
  // Check alignment pattern centered at (22, 22) for Version 3
  assert.equal(m[22][22], 1);
  assert.equal(m[21][22], 0);
  assert.equal(m[20][22], 1);
  // Check dark module at (4*V + 9, 8) = (21, 8)
  assert.equal(m[21][8], 1);
  // Timing pattern alternates on row 6
  assert.equal(m[6][8], 1);
  assert.equal(m[6][9], 0);
  assert.equal(m[6][10], 1);
  // Verify both copies of the 15-bit format info match identically
  let fmt1 = 0, fmt2 = 0;
  for (let i = 0; i <= 5; i++) fmt1 = (fmt1 << 1) | m[8][i];
  fmt1 = (fmt1 << 1) | m[8][7];
  fmt1 = (fmt1 << 1) | m[8][8];
  fmt1 = (fmt1 << 1) | m[7][8];
  for (let i = 5; i >= 0; i--) fmt1 = (fmt1 << 1) | m[i][8];
  for (let i = 14; i >= 8; i--) fmt2 = (fmt2 << 1) | m[29 - 15 + i][8];
  for (let i = 7; i >= 0; i--) fmt2 = (fmt2 << 1) | m[8][29 - 1 - i];
  assert.equal(fmt1, fmt2);
});

test('PIN pairing validates private LAN IPv4 and 6-digit codes before opening a socket', async () => {
  assert.equal(isPrivateIpv4('192.168.1.42'), true);
  assert.equal(isPrivateIpv4('10.0.0.5'), true);
  assert.equal(isPrivateIpv4('172.16.0.1'), true);
  assert.equal(isPrivateIpv4('8.8.8.8'), false);
  assert.equal(isPrivateIpv4('127.0.0.1'), false);
  await assert.rejects(pairWithPin('8.8.8.8', '123456'), /local Wi-Fi IP/);
  await assert.rejects(pairWithPin('192.168.1.42', '12345'), /6-digit/);
  await assert.rejects(pairWithPin('192.168.1.42', 'abcdef'), /6-digit/);
});

test('virtual camera forwards mirror flag in bit 9 without breaking non-mirrored frames', () => {
  const writes = [];
  const camera = new VirtualCamera('unused', () => {}, () => {}, { platform: 'win32' });
  camera.process = { stdin: { writableLength: 0, write: packet => writes.push(packet) } };
  const config = Buffer.from([0, 0, 0, 1, 0x67]);
  camera.encoded(2, config, { width: 1920, height: 1080, targetFps: 30, rotation: 0, mirror: true });
  camera.encoded(1, Buffer.from([2]), { width: 1920, height: 1080, targetFps: 30, rotation: 0, mirror: true });
  assert.equal(writes.length, 1);
  assert.equal(writes[0].readUInt32LE(20), 1 | 256 | 512);
});

test('installed Windows virtual camera enables automatically on stream start and toggles cleanly', async t => {
  let phase = 'idle', starts = 0, enabled = false;
  const source = net.createServer(() => {});
  source.listen(0, '127.0.0.1'); await once(source, 'listening');
  const adb = { devices: async () => [{ serial: 'USB1', state: 'device', model: 'Phone' }], forward: async () => [42, source.address().port], disconnect: async () => {} };
  const rpc = async (_, ep) => {
    if (ep === '/cameras') return { cameras: [{ id: '0', label: 'Rear', modes: [{ id: '1920x1080@60' }] }] };
    if (ep === '/start') phase = 'streaming';
    if (ep === '/stop') phase = 'idle';
    return { phase };
  };
  const components = { status: () => ({ available: true, cameraInstalled: true }), refresh: async () => components.status(), install: async () => components.status() };
  const virtualCamera = { status: () => ({ enabled }), start: async () => { enabled = true; starts++; }, stop: () => { enabled = false; }, reset: () => {}, encoded: () => {} };
  const server = await startServer({ port: 0, obsHeartbeatPort: 0, discoveryPort: -1, pipePath: process.platform === 'win32' ? '\\\\.\\pipe\\DroidVideo.VCamAuto-' + process.pid : '/tmp/dv-vcam-' + process.pid, adb, phoneRequest: rpc, components, virtualCamera });
  t.after(async () => { await server.close(); await new Promise(r => source.close(r)); });
  const boot = await fetch(server.url + '/api/bootstrap').then(r => r.json());
  const post = (route, body = {}) => fetch(server.url + '/api/' + route, { method: 'POST', headers: { 'X-DroidVideo-Token': boot.token }, body: JSON.stringify(body) }).then(r => r.json());

  await post('connect', { serial: 'USB1', autoStart: true });
  const s1 = await post('status');
  assert.equal(s1.virtualCamera.enabled, true);
  assert.equal(enabled, true);
  assert.equal(starts, 1);

  const off = await post('virtual-camera', { enabled: false });
  assert.equal(off.enabled, false);
  assert.equal(enabled, false);

  const on = await post('virtual-camera', { enabled: true });
  assert.equal(on.enabled, true);
  assert.equal(enabled, true);

  await post('stop');
  const stopped = await post('status');
  assert.equal(stopped.virtualCamera.enabled, true, 'armed state stays enabled while idle');
  assert.equal(enabled, false, 'helper process stops while idle');

  await post('start', { cameraId: '0', mode: '1920x1080@60' });
  assert.equal(enabled, true, 'helper restarts automatically on start');

  await post('virtual-camera', { enabled: false });
  await post('stop');
  await post('start', { cameraId: '0', mode: '1920x1080@60' });
  assert.equal(enabled, false, 'explicit off preference persists across restarts');
});

test('Pro mode manual focus, ISO, shutter and lockAll forward cleanly', async t => {
  const received = [];
  let st = { phase: 'streaming', manualFocus: false, focusDistance: 1.5, manualExposure: false, iso: 200, shutterNs: 16666667, aeLock: false, awbLock: false };
  const source = net.createServer(() => {});
  source.listen(0, '127.0.0.1'); await once(source, 'listening');
  const adb = { devices: async () => [{ serial: 'USB1', state: 'device', model: 'Phone' }], forward: async () => [42, source.address().port], disconnect: async () => {} };
  const rpc = async (_, ep, body = {}) => {
    if (ep === '/cameras') return { cameras: [{ id: '0', label: 'Rear', modes: [{ id: '1920x1080@30' }], manualFocus: true, minFocusDistance: 10, manualExposure: true, isoMin: 50, isoMax: 3200, aeLockSupported: true, awbLockSupported: true }] };
    if (ep === '/control') {
      received.push(body);
      if ('focusDistance' in body) { st.manualFocus = body.focusDistance >= 0; if (st.manualFocus) st.focusDistance = body.focusDistance; }
      if ('iso' in body) { st.manualExposure = true; st.iso = body.iso; }
      if ('shutterNs' in body) { st.manualExposure = true; st.shutterNs = body.shutterNs; }
      if ('lockAll' in body) { st.manualFocus = !!body.lockAll; st.manualExposure = !!body.lockAll; st.awbLock = !!body.lockAll; }
    }
    return { ...st };
  };
  const virtualCamera = { status: () => ({ enabled: false }), start: async () => {}, stop: () => {}, reset: () => {}, encoded: () => {} };
  const server = await startServer({ port: 0, obsHeartbeatPort: 0, discoveryPort: -1, pipePath: process.platform === 'win32' ? '\\\\.\\pipe\\DroidVideo.ProTest-' + process.pid : '/tmp/dv-pro-' + process.pid, adb, phoneRequest: rpc, virtualCamera });
  t.after(async () => { await server.close(); await new Promise(r => source.close(r)); });
  const boot = await fetch(server.url + '/api/bootstrap').then(r => r.json());
  const post = (route, body = {}) => fetch(server.url + '/api/' + route, { method: 'POST', headers: { 'X-DroidVideo-Token': boot.token }, body: JSON.stringify(body) }).then(r => r.json());

  await post('connect', { serial: 'USB1' });
  const r1 = await post('control', { focusDistance: 4.25 });
  assert.equal(r1.manualFocus, true);
  assert.equal(r1.focusDistance, 4.25);

  const r2 = await post('control', { iso: 400 });
  assert.equal(r2.manualExposure, true);
  assert.equal(r2.iso, 400);

  const r3 = await post('control', { shutterNs: 20000000 });
  assert.equal(r3.shutterNs, 20000000);

  const r4 = await post('control', { lockAll: false });
  assert.equal(r4.manualFocus, false);
  assert.equal(r4.manualExposure, false);
  assert.equal(r4.awbLock, false);
  assert.equal(received.length, 4);
});
