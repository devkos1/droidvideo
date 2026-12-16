const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), os = require('node:os');
const { Components, elevationArgs } = require('../lib/components.cjs');
const { Adb } = require('../lib/adb.cjs');

test('bundled ADB wins over SDK paths, with an explicit override available', t => {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'dv-adb-test-'));
  const name = process.platform === 'win32' ? 'adb.exe' : 'adb';
  t.after(() => { fs.unlinkSync(path.join(directory, name)); fs.rmdirSync(directory); });
  const binary = path.join(directory, name); fs.writeFileSync(binary, 'fixture');
  const adb = new Adb(binary); assert.equal(adb.executable(), binary); adb.customPath = 'custom-adb'; assert.equal(adb.executable(), 'custom-adb');
});

test('setup validates component, updates outdated camera DLL, and rejects cancelled elevation', async t => {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'dv-setup-test-'));
  const names = ['Install-Components.ps1', 'Elevate-Setup.ps1', 'droidvideo-camera.dll', 'installed/droidvideo-camera.dll'];
  fs.mkdirSync(path.join(directory, 'installed'));
  names.forEach(n => fs.writeFileSync(path.join(directory, n), 'fixture'));
  t.after(() => { fs.rmSync(directory, { recursive: true, force: true }); });
  let elevate = 0;
  const manager = new Components(directory, {
    platform: 'win32',
    run: async (exe, args) => {
      if (exe.endsWith('reg.exe')) return { stdout: args[1].includes('InprocServer32') ? `(Default) REG_SZ ${path.join(directory, 'installed/droidvideo-camera.dll')}` : '' };
      elevate++; throw { stderr: 'Windows setup permission was cancelled or could not be requested.' };
    }
  });
  assert.equal((await manager.refresh()).cameraInstalled, true);
  assert.equal(manager.status().cameraUpdateAvailable, false);
  // Up-to-date camera does not re-prompt elevation.
  await manager.install('Camera');
  assert.equal(elevate, 0);
  // Outdated camera DLL triggers update elevation cleanly.
  fs.writeFileSync(path.join(directory, 'installed/droidvideo-camera.dll'), 'older version');
  assert.equal((await manager.refresh()).cameraUpdateAvailable, true);
  await assert.rejects(manager.install('Camera'), /cancelled/);
  assert.equal(elevate, 1);
  assert.equal(manager.status().installing, false);
  // Missing camera DLL also triggers elevation cleanly.
  fs.unlinkSync(path.join(directory, 'installed/droidvideo-camera.dll'));
  await assert.rejects(manager.install('Camera'), /cancelled/);
  assert.equal(elevate, 2);
  await assert.rejects(manager.install('arbitrary'), /Unknown component/);
  assert.equal(elevate, 2);
});

test('installer uses clean static -File arguments with zero EncodedCommand or WindowStyle Hidden', () => {
  const args = elevationArgs("C:\\O'Brien $stuff", 'OBS', 'C:\\OBS Studio', 'C:\\result.txt');
  const joined = args.join(' ');
  assert.ok(args.includes('-File'));
  assert.ok(args.includes(path.join("C:\\O'Brien $stuff", 'Elevate-Setup.ps1')));
  assert.ok(args.includes('-Component') && args.includes('OBS'));
  assert.ok(args.includes('-ObsRoot') && args.includes('C:\\OBS Studio'));
  assert.ok(args.includes('-ErrorFile') && args.includes('C:\\result.txt'));
  assert.ok(!/EncodedCommand/i.test(joined), 'Must never use Base64 -EncodedCommand');
  assert.ok(!/WindowStyle\s+Hidden/i.test(joined), 'Must never use -WindowStyle Hidden');
  assert.ok(!/Set-ExecutionPolicy/i.test(joined));
  assert.throws(() => elevationArgs('dir', 'command', 'dir', 'result'), /Unknown component/);
  const scriptSrc = fs.readFileSync(path.resolve(__dirname, '../../native/Elevate-Setup.ps1'), 'utf8');
  assert.match(scriptSrc, /function Quote-Arg/, 'Elevate-Setup.ps1 must quote spaced paths for PowerShell 5.1 Start-Process');
  assert.ok(!/EncodedCommand/i.test(scriptSrc));
});

test('microphone setup is unavailable and never launches an installer', async () => {
  let calls = 0;
  const manager = new Components(__dirname, { platform: 'win32', run: async () => { calls++; return { stdout: '' }; } });
  await assert.rejects(manager.install('Microphone'), /not available yet/);
  assert.equal(calls, 0);
  assert.equal(manager.status().installing, false);
});

test('OBS status distinguishes a missing, outdated, legacy-location and matching plugin', async t => {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'dv-obs-version-'));
  const legacyDirectory = path.join(directory, 'obs-plugins', '64bit');
  const modernDirectory = path.join(directory, 'programdata-obs', 'droidvideo-obs');
  fs.mkdirSync(legacyDirectory, { recursive: true });
  fs.mkdirSync(modernDirectory, { recursive: true });
  const bundled = path.join(directory, 'droidvideo-obs.dll');
  const legacy = path.join(legacyDirectory, 'droidvideo-obs.dll');
  const installed = path.join(modernDirectory, 'droidvideo-obs.dll');
  fs.writeFileSync(bundled, 'current');
  t.after(() => { fs.rmSync(directory, { recursive: true, force: true }); });
  const manager = new Components(directory, { platform: 'win32', run: async () => ({ stdout: '' }), obsPluginsRoot: modernDirectory });
  manager.obsRoot = directory;
  let state = await manager.refresh();
  assert.equal(state.obsPresent, false); assert.equal(state.obsUpdateRequired, false);
  fs.writeFileSync(legacy, 'current'); state = await manager.refresh();
  assert.equal(state.obsPresent, true); assert.equal(state.obsInstalled, false); assert.equal(state.obsUpdateRequired, true);
  fs.unlinkSync(legacy);
  fs.writeFileSync(installed, 'old'); state = await manager.refresh();
  assert.equal(state.obsInstalled, false); assert.equal(state.obsUpdateRequired, true);
  fs.writeFileSync(installed, 'current'); state = await manager.refresh();
  assert.equal(state.obsInstalled, true); assert.equal(state.obsUpdateRequired, false);
  assert.equal(state.microphoneAvailable, false);
});

test('Linux components detect v4l2loopback + ffmpeg and invoke pkexec script cleanly', async () => {
  let activeDevice = '';
  let pkexecCalls = [];
  const manager = new Components(__dirname, {
    platform: 'linux',
    findLoopback: () => activeDevice,
    checkFfmpeg: () => '/usr/bin/ffmpeg',
    linuxScript: '/opt/droidvideo/linux/install-v4l2loopback.sh',
    run: async (exe, args) => {
      pkexecCalls.push({ exe, args });
      activeDevice = '/dev/video10';
      return { stdout: 'ok' };
    }
  });
  let st = await manager.refresh();
  assert.equal(st.platform, 'linux');
  assert.equal(st.cameraInstalled, false);
  assert.equal(st.ffmpegAvailable, true);
  st = await manager.install('Camera');
  assert.equal(pkexecCalls.length, 1);
  assert.equal(pkexecCalls[0].exe, 'pkexec');
  assert.equal(pkexecCalls[0].args[0], 'bash');
  assert.equal(st.cameraInstalled, true);
  assert.equal(st.cameraDevice, '/dev/video10');
  assert.equal(st.obsInstalled, true);
});
