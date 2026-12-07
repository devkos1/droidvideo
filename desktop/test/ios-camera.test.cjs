'use strict';
const { test } = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const https = require('node:https');
const { once } = require('node:events');
const { WebSocket } = require('ws');
const { createSelfSignedCert } = require('../lib/self-cert.cjs');
const { splitAnnexBConfig, makePacket } = require('../lib/ios-camera.cjs');
const { startServer } = require('../server.cjs');

test('pure-JS X.509 ECDSA P-256 self-signed certificate verifies with IP SANs', () => {
  const created = createSelfSignedCert(['192.168.1.25', '10.0.0.42']);
  const cert = new crypto.X509Certificate(created.cert);
  assert.equal(cert.verify(cert.publicKey), true);
  assert.match(cert.subject, /CN=DroidVideo Local Camera/);
  assert.match(cert.subjectAltName, /IP Address:192\.168\.1\.25/);
  assert.match(cert.subjectAltName, /IP Address:10\.0\.0\.42/);
  assert.match(created.fingerprint, /^[a-f0-9]{64}$/);
});

test('splitAnnexBConfig extracts inline SPS and PPS from WebCodecs Annex-B keyframes', () => {
  const sps = Buffer.from([0, 0, 0, 1, 0x67, 0x64, 0x00, 0x28]);
  const pps = Buffer.from([0, 0, 0, 1, 0x68, 0xee, 0x3c, 0x80]);
  const idr = Buffer.from([0, 0, 0, 1, 0x65, 0x88, 0x84, 0x21]);
  const { config, body } = splitAnnexBConfig(Buffer.concat([sps, pps, idr]));
  assert.deepEqual(config, Buffer.concat([sps, pps]));
  assert.deepEqual(body, idr);
});

test('iOS HTTPS/WSS bridge authenticates token, routes H.264 to virtual camera and stops on Windows lock', async t => {
  const encodedCalls = [];
  let vcamRunning = false;
  const components = { status: () => ({ available: true, cameraInstalled: true }), refresh: async () => components.status(), install: async () => components.status() };
  const virtualCamera = {
    status: () => ({ enabled: vcamRunning, mode: 'native-h264' }),
    start: async () => { vcamRunning = true; },
    stop: () => { vcamRunning = false; },
    reset: () => {},
    encoded: (flags, data) => encodedCalls.push({ flags, len: data.length })
  };
  const adb = { devices: async () => [], forward: async () => [0, 0], disconnect: async () => {} };
  const server = await startServer({
    port: 0,
    iosPort: 0,
    obsHeartbeatPort: 0,
    discoveryPort: -1,
    pipePath: process.platform === 'win32' ? '\\\\.\\pipe\\DroidVideo.iOSTest-' + process.pid : '/tmp/dv-ios-' + process.pid,
    adb,
    components,
    virtualCamera
  });
  t.after(async () => { await server.close(); });

  const boot = await fetch(server.url + '/api/bootstrap').then(r => r.json());
  const post = (route, body = {}) => fetch(server.url + '/api/' + route, {
    method: 'POST',
    headers: { 'X-DroidVideo-Token': boot.token },
    body: JSON.stringify(body)
  }).then(r => r.json());

  const iosInfo = await post('ios-start');
  assert.equal(iosInfo.active, true);
  assert.ok(iosInfo.port > 0);

  // Reject HTTP requests without valid session token.
  const badStatus = await new Promise((resolve, reject) => {
    const req = https.get(`https://127.0.0.1:${iosInfo.port}/?t=wrong`, { rejectUnauthorized: false }, res => { res.resume(); resolve(res.statusCode); });
    req.on('error', reject);
  });
  assert.equal(badStatus, 403);

  const okStatus = await new Promise((resolve, reject) => {
    const req = https.get(`https://127.0.0.1:${iosInfo.port}/?t=${iosInfo.token}`, { rejectUnauthorized: false }, res => { res.resume(); resolve(res.statusCode); });
    req.on('error', reject);
  });
  assert.equal(okStatus, 200);

  // Reject cross-origin WebSocket upgrades even with a valid token.
  await assert.rejects(new Promise((resolve, reject) => {
    const badWs = new WebSocket(`wss://127.0.0.1:${iosInfo.port}/ios-ws?t=${iosInfo.token}`, {
      rejectUnauthorized: false,
      headers: { Origin: 'https://evil.invalid' }
    });
    badWs.once('open', () => { badWs.terminate(); resolve(); });
    badWs.once('error', reject);
  }));

  // Connect authenticated WSS client simulating iPhone Safari.
  const phoneWs = new WebSocket(`wss://127.0.0.1:${iosInfo.port}/ios-ws?t=${iosInfo.token}`, { rejectUnauthorized: false });
  t.after(() => phoneWs.terminate());
  await once(phoneWs, 'open');

  let receivedStop = false;
  phoneWs.on('message', msg => {
    const parsed = JSON.parse(msg.toString('utf8'));
    if (parsed.type === 'cmd' && parsed.endpoint === '/stop') {
      receivedStop = true;
      phoneWs.send(JSON.stringify({ type: 'reply', id: parsed.id, result: { phase: 'idle' } }));
    }
  });

  phoneWs.send(JSON.stringify({
    type: 'hello',
    cameras: [{ id: 'back', label: 'Back Camera', modes: [{ id: '1920x1080@30', width: 1920, height: 1080, fps: 30 }] }],
    status: { phase: 'streaming', deviceName: 'iPhone (Safari)', width: 1920, height: 1080, targetFps: 30, rotation: 0 }
  }));
  await new Promise(r => setTimeout(r, 60));

  const s1 = await post('status');
  assert.equal(s1.connected, true);
  assert.equal(s1.transport, 'ios');
  assert.equal(vcamRunning, true, 'virtual camera auto-starts for iOS stream');

  // Send Annex-B keyframe with inline SPS + PPS + IDR.
  const combined = Buffer.concat([
    Buffer.from([0, 0, 0, 1, 0x67, 0x64, 0, 0x28]),
    Buffer.from([0, 0, 0, 1, 0x68, 0xee, 0x3c, 0x80]),
    Buffer.from([0, 0, 0, 1, 0x65, 0x88, 0x84])
  ]);
  phoneWs.send(makePacket(1, 1000, combined));
  await new Promise(r => setTimeout(r, 60));

  assert.ok(encodedCalls.some(c => c.flags === 2), 'extracted SPS/PPS config forwarded');
  assert.ok(encodedCalls.some(c => c.flags === 1), 'IDR keyframe forwarded');

  // Verify Windows lock-screen auto-stop privacy guard.
  const stopped = await server.stopStreamingOnLock();
  assert.equal(stopped, true);
  assert.equal(receivedStop, true);
  assert.equal(vcamRunning, false);
});
