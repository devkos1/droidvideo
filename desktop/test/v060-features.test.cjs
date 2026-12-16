const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { startServer } = require('../server.cjs');
const { MAGIC_ADJUST, DEFAULT_ADJUST, sanitizeAdjust, encodeAdjustPacket, buildFfmpegVideoFilter } = require('../lib/video-adjust.cjs');
const { findLoopbackDevice, buildFfmpegArgs } = require('../lib/linux-vcam.cjs');

test('video-adjust sanitizes bounds and encodes 76-byte DVPC binary packet accurately', () => {
  const adj = sanitizeAdjust({
    brightness: 999,
    contrast: -999,
    gamma: 25,
    saturation: -100,
    temperature: 30,
    tint: -15,
    sharpness: 60,
    flipV: true,
    digitalZoom: 2.5,
    panX: -40,
    panY: 80
  });
  assert.deepEqual(adj, {
    brightness: 50,
    contrast: -50,
    gamma: 25,
    saturation: -100,
    temperature: 30,
    tint: -15,
    sharpness: 60,
    flipV: true,
    digitalZoom: 2.5,
    panX: -40,
    panY: 80
  });
  const pkt = encodeAdjustPacket(adj);
  assert.equal(pkt.length, 76);
  assert.equal(pkt.readUInt32LE(0), MAGIC_ADJUST);
  assert.equal(pkt.readUInt32LE(4), 44);
  assert.equal(pkt.readInt32LE(32), 50);
  assert.equal(pkt.readInt32LE(36), -50);
  assert.equal(pkt.readInt32LE(40), 25);
  assert.equal(pkt.readInt32LE(44), -100);
  assert.equal(pkt.readInt32LE(48), 30);
  assert.equal(pkt.readInt32LE(52), -15);
  assert.equal(pkt.readInt32LE(56), 60);
  assert.equal(pkt.readInt32LE(60), 1);
  assert.equal(pkt.readInt32LE(64), 2500);
  assert.equal(pkt.readInt32LE(68), -400);
  assert.equal(pkt.readInt32LE(72), 800);
});

test('/api/video-adjust forwards Camo image & framing adjustments live to virtual camera and resets cleanly', async t => {
  let receivedAdjust = null;
  const virtualCamera = {
    status: () => ({ enabled: false, available: true, frames: 0, error: '' }),
    start: async () => {},
    stop: () => {},
    reset: () => {},
    encoded: () => {},
    setAdjustments: adj => { receivedAdjust = { ...adj }; }
  };
  const adb = { devices: async () => [], disconnect: async () => {} };
  const server = await startServer({
    port: 0, obsHeartbeatPort: 0, discoveryPort: -1,
    pipePath: process.platform === 'win32' ? '\\\\.\\pipe\\DroidVideo.AdjTest-' + process.pid : '/tmp/dv-adj-' + process.pid,
    adb, virtualCamera
  });
  t.after(() => server.close());
  const boot = await fetch(server.url + '/api/bootstrap').then(r => r.json());
  assert.equal(boot.version, '0.6.0');
  assert.equal(boot.platform, process.platform);
  const post = (ep, body = {}) => fetch(server.url + '/api/' + ep, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-DroidVideo-Token': boot.token },
    body: JSON.stringify(body)
  }).then(r => r.json());

  const updated = await post('video-adjust', { brightness: 12, saturation: -100, temperature: 15, sharpness: 40, flipV: true, digitalZoom: 1.75, panX: 25 });
  assert.equal(updated.brightness, 12);
  assert.equal(updated.saturation, -100);
  assert.equal(updated.flipV, true);
  assert.equal(updated.digitalZoom, 1.75);
  assert.deepEqual(receivedAdjust, updated);

  const st = await post('status');
  assert.deepEqual(st.videoAdjust, updated);

  const reset = await post('video-adjust', { reset: true });
  assert.deepEqual(reset, DEFAULT_ADJUST);
  assert.deepEqual(receivedAdjust, DEFAULT_ADJUST);
});

test('Linux v4l2loopback discovery prefers DroidVideo label and FFmpeg filtergraph executes cleanly', t => {
  const sysDir = fs.mkdtempSync(path.join(os.tmpdir(), 'dv-v4l2-'));
  t.after(() => fs.rmSync(sysDir, { recursive: true, force: true }));
  fs.mkdirSync(path.join(sysDir, 'video0'));
  fs.writeFileSync(path.join(sysDir, 'video0', 'name'), 'Dummy Loopback\n');
  fs.mkdirSync(path.join(sysDir, 'video10'));
  fs.writeFileSync(path.join(sysDir, 'video10', 'name'), 'DroidVideo Camera\n');
  assert.equal(findLoopbackDevice(sysDir, '/dev'), path.join('/dev', 'video10'));

  const adj = sanitizeAdjust({ brightness: 8, contrast: 12, gamma: 5, saturation: 20, temperature: 14, tint: -6, sharpness: 35, flipV: true, digitalZoom: 1.5, panX: 20, panY: -10 });
  const vf = buildFfmpegVideoFilter(adj, { width: 1920, height: 1080, rotation: 90, mirror: true });
  assert.match(vf, /transpose=1/);
  assert.match(vf, /hflip/);
  assert.match(vf, /vflip/);
  assert.match(vf, /crop=\d+:\d+:\d+:\d+/);
  assert.match(vf, /eq=brightness=/);
  assert.match(vf, /colorbalance=/);
  assert.match(vf, /unsharp=/);
  assert.match(vf, /format=yuv420p$/);

  const args = buildFfmpegArgs({ device: '/dev/video10', fps: 60, width: 1920, height: 1080, rotation: 0, mirror: false, adjust: adj });
  assert.ok(args.includes('/dev/video10'));
  assert.ok(args.includes('v4l2'));

  // If ffmpeg is installed on this host, execute the generated filtergraph on a real synthetic frame.
  const ff = spawnSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=320x180:duration=0.1:rate=30', '-vf', buildFfmpegVideoFilter(adj, { width: 320, height: 180, rotation: 0, mirror: true }), '-f', 'null', '-'], { encoding: 'utf8', timeout: 10000 });
  if (!ff.error) {
    assert.equal(ff.status, 0, ff.stderr);
  }
});
