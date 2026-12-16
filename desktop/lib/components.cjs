'use strict';
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');
const { execFile } = require('node:child_process');
const { promisify } = require('node:util');
const { findLoopbackDevice, findFfmpeg } = require('./linux-vcam.cjs');
const exec = promisify(execFile);

// Clean static -File arguments (no Base64 -EncodedCommand, no -WindowStyle Hidden, no policy tampering).
function elevationArgs(directory, component, obsRoot, resultFile) {
  if (!['Camera', 'OBS', 'Microphone'].includes(component)) throw new Error('Unknown component');
  const script = path.join(directory, 'Elevate-Setup.ps1');
  return [
    '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'RemoteSigned',
    '-File', script,
    '-Component', component,
    '-ObsRoot', obsRoot,
    '-ErrorFile', resultFile
  ];
}

function sameFile(a, b) {
  try { return crypto.createHash('sha256').update(fs.readFileSync(a)).digest('hex') === crypto.createHash('sha256').update(fs.readFileSync(b)).digest('hex'); }
  catch { return false; }
}

function peMajorVersion(filePath) {
  try {
    const buf = fs.readFileSync(filePath);
    const idx = buf.indexOf(Buffer.from([0xbd, 0x04, 0xef, 0xfe]));
    if (idx >= 0 && idx + 12 <= buf.length) return buf.readUInt16LE(idx + 10);
  } catch {}
  return 0;
}

class Components {
  constructor(directory, { chooseObsRoot = async () => null, run = exec, obsPluginsRoot, platform = process.platform, findLoopback, checkFfmpeg, linuxScript } = {}) {
    this.directory = directory;
    this.platform = platform;
    this.chooseObsRoot = chooseObsRoot;
    this.run = run;
    this.findLoopback = findLoopback || (() => findLoopbackDevice());
    this.checkFfmpeg = checkFfmpeg || (() => findFfmpeg());
    this.linuxScript = linuxScript || path.resolve(directory, '../linux/install-v4l2loopback.sh');
    this.obsRoot = path.join(process.env.ProgramFiles || 'C:\\Program Files', 'obs-studio');
    this.obsPluginsRoot = obsPluginsRoot || path.join(process.env.ProgramData || 'C:\\ProgramData', 'obs-studio', 'plugins', 'droidvideo-obs');
    this.current = {
      platform,
      available: platform === 'linux' ? true : (fs.existsSync(path.join(directory, 'Install-Components.ps1')) && fs.existsSync(path.join(directory, 'Elevate-Setup.ps1'))),
      cameraInstalled: false,
      obsInstalled: false
    };
    this.installing = false;
  }

  status() { return { ...this.current, installing: this.installing }; }

  async registry(key, value) {
    try {
      const { stdout } = await this.run(path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'reg.exe'), ['query', key, ...(value ? ['/v', value] : ['/ve']), '/reg:64'], { windowsHide: true, timeout: 5000 });
      return stdout.match(/REG_(?:EXPAND_)?SZ\s+(.+)/)?.[1]?.trim() || '';
    } catch { return ''; }
  }

  async refreshLinux() {
    const device = this.findLoopback();
    const ffmpegPath = this.checkFfmpeg();
    this.current.platform = 'linux';
    this.current.available = true;
    this.current.cameraDevice = device;
    this.current.ffmpegAvailable = !!ffmpegPath;
    this.current.cameraInstalled = !!device && !!ffmpegPath;
    this.current.cameraUpdateAvailable = false;
    // On Linux, OBS uses the standard Video Capture Device (V4L2) source directly.
    this.current.obsPresent = !!device;
    this.current.obsInstalled = !!device;
    this.current.obsUpdateRequired = false;
    this.current.microphoneInstalled = false;
    this.current.microphoneAvailable = false;
    return this.status();
  }

  async refresh() {
    if (this.platform === 'linux') return this.refreshLinux();
    const obsExe = () => path.join(this.obsRoot, 'bin', '64bit', 'obs64.exe');
    if (!fs.existsSync(obsExe())) {
      const registered = await this.registry('HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\OBS Studio', 'InstallLocation');
      if (registered && fs.existsSync(path.join(registered, 'bin', '64bit', 'obs64.exe'))) this.obsRoot = registered;
    }
    const camera = await this.registry('HKCR\\CLSID\\{7B9F2D13-E481-4EA5-A853-4D706FE1A299}\\InprocServer32');
    const bundledCam = path.join(this.directory, 'droidvideo-camera.dll');
    this.current.cameraInstalled = !!camera && path.basename(camera).toLowerCase() === 'droidvideo-camera.dll' && fs.existsSync(camera);
    this.current.cameraUpdateAvailable = this.current.cameraInstalled && fs.existsSync(bundledCam) && !sameFile(camera, bundledCam);

    const obsMajor = peMajorVersion(obsExe()) || 33;
    const bundledObs = path.join(this.directory, 'droidvideo-obs.dll');
    const modernObs = path.join(this.obsPluginsRoot, 'droidvideo-obs.dll');
    const legacyProgramDataObs = path.join(this.obsPluginsRoot, 'bin', '64bit', 'droidvideo-obs.dll');
    const legacyProgramFilesObs = path.join(this.obsRoot, 'obs-plugins', '64bit', 'droidvideo-obs.dll');
    const expectedObs = obsMajor >= 33 ? modernObs : legacyProgramDataObs;
    const otherProgramDataObs = obsMajor >= 33 ? legacyProgramDataObs : modernObs;
    const hasLegacy = fs.existsSync(legacyProgramFilesObs) || fs.existsSync(otherProgramDataObs);

    this.current.obsPresent = fs.existsSync(expectedObs) || hasLegacy;
    this.current.obsInstalled = sameFile(expectedObs, bundledObs) && !hasLegacy;
    this.current.obsUpdateRequired = this.current.obsPresent && !this.current.obsInstalled;
    this.current.microphoneInstalled = false;
    this.current.microphoneAvailable = false;
    return this.status();
  }

  async install(component) {
    if (!['Camera', 'OBS', 'Microphone'].includes(component)) throw new Error('Unknown component');
    if (component === 'Microphone') throw new Error('The external microphone driver has been removed. The native DroidVideo driver is not available yet.');
    if (this.platform === 'linux') {
      if (component === 'OBS') {
        await this.refreshLinux();
        return this.status();
      }
      if (this.installing) throw new Error('Setup is already running.');
      this.installing = true;
      try {
        await this.refreshLinux();
        if (!this.current.ffmpegAvailable) throw new Error('Install ffmpeg first (e.g. sudo apt install ffmpeg v4l2loopback-dkms adb).');
        if (this.current.cameraInstalled) return this.status();
        const script = fs.existsSync(this.linuxScript) ? this.linuxScript : path.resolve(__dirname, '../../linux/install-v4l2loopback.sh');
        try {
          await this.run('pkexec', ['bash', script], { timeout: 120000, maxBuffer: 65536 });
        } catch (error) {
          throw new Error((error.stderr || error.stdout || error.message || 'Could not load v4l2loopback. Run: sudo modprobe v4l2loopback exclusive_caps=1 card_label="DroidVideo Camera"').trim());
        }
        await this.refreshLinux();
        if (!this.current.cameraInstalled) throw new Error('v4l2loopback did not create a /dev/video device. Install v4l2loopback-dkms and try again.');
        return this.status();
      } finally { this.installing = false; }
    }
    if (!this.current.available) throw new Error('Open the bundled DroidVideo Windows app to run setup.');
    if (this.installing) throw new Error('Setup is already running.');
    this.installing = true;
    let temporary;
    try {
      await this.refresh();
      if (component === 'Camera' && this.current.cameraInstalled && !this.current.cameraUpdateAvailable) return this.status();
      if (component === 'OBS' && !fs.existsSync(path.join(this.obsRoot, 'bin', '64bit', 'obs64.exe'))) {
        const selected = await this.chooseObsRoot();
        if (!selected) throw new Error('Install OBS Studio first, then try again.');
        if (!fs.existsSync(path.join(selected, 'bin', '64bit', 'obs64.exe'))) throw new Error('Choose the OBS Studio installation folder.');
        this.obsRoot = selected;
      }
      temporary = fs.mkdtempSync(path.join(os.tmpdir(), 'droidvideo-setup-'));
      const result = path.join(temporary, 'error.txt');
      const psExe = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe');
      try {
        await this.run(psExe, elevationArgs(this.directory, component, this.obsRoot, result), { windowsHide: true, timeout: 600000, maxBuffer: 65536 });
      } catch (error) {
        throw new Error(fs.existsSync(result) ? fs.readFileSync(result, 'utf8') : (error.stderr?.trim() || 'Setup was not completed. Accept the Windows permission prompt to continue.'));
      }
      await this.refresh();
      if (!this.current[component === 'Camera' ? 'cameraInstalled' : 'obsInstalled']) {
        throw new Error('Setup finished, but the component could not be verified. Restart Windows if requested, then try setup again.');
      }
      return this.status();
    } finally {
      this.installing = false;
      if (temporary) {
        const result = path.join(temporary, 'error.txt');
        try { fs.unlinkSync(result); } catch {}
        try { fs.rmdirSync(temporary); } catch {}
      }
    }
  }
}

module.exports = { Components, elevationArgs, sameFile, peMajorVersion };
