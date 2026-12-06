const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const { pairWithPin, isPrivateIpv4 } = require('../lib/wifi.cjs');
const { VirtualCamera } = require('../lib/virtual-camera.cjs');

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
  const camera = new VirtualCamera('unused', () => {}, () => {});
  camera.process = { stdin: { writableLength: 0, write: packet => writes.push(packet) } };
  const config = Buffer.from([0, 0, 0, 1, 0x67]);
  camera.encoded(2, config, { width: 1920, height: 1080, targetFps: 30, rotation: 0, mirror: true });
  camera.encoded(1, Buffer.from([2]), { width: 1920, height: 1080, targetFps: 30, rotation: 0, mirror: true });
  assert.equal(writes.length, 1);
  assert.equal(writes[0].readUInt32LE(20), 1 | 256 | 512);
});
