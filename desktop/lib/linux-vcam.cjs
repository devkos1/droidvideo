'use strict';
const { spawn, spawnSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const { DEFAULT_ADJUST, sanitizeAdjust, buildFfmpegVideoFilter } = require('./video-adjust.cjs');

function findLoopbackDevice(sysBase = '/sys/devices/virtual/video4linux', devBase = '/dev') {
  try {
    const entries = fs.readdirSync(sysBase).filter(name => /^video\d+$/.test(name)).sort((a, b) => Number(a.slice(5)) - Number(b.slice(5)));
    if (!entries.length) return '';
    // Prefer a device explicitly labeled DroidVideo, otherwise the first v4l2loopback node.
    for (const name of entries) {
      try {
        const label = fs.readFileSync(path.join(sysBase, name, 'name'), 'utf8').trim();
        if (/droidvideo/i.test(label)) return path.join(devBase, name);
      } catch {}
    }
    return path.join(devBase, entries[0]);
  } catch {
    return '';
  }
}

function findFfmpeg(whichFn) {
  if (typeof whichFn === 'function') return whichFn('ffmpeg') || '';
  for (const candidate of ['/usr/bin/ffmpeg', '/usr/local/bin/ffmpeg']) {
    if (fs.existsSync(candidate)) return candidate;
  }
  try {
    const res = spawnSync('which', ['ffmpeg'], { encoding: 'utf8', timeout: 2000 });
    if (res.status === 0 && res.stdout.trim()) return res.stdout.trim();
  } catch {}
  return '';
}

function buildFfmpegArgs({ device, fps = 30, width = 1920, height = 1080, rotation = 0, mirror = false, adjust = DEFAULT_ADJUST }) {
  const vf = buildFfmpegVideoFilter(adjust, { width, height, rotation, mirror });
  return [
    '-hide_banner', '-loglevel', 'error',
    '-fflags', 'nobuffer', '-flags', 'low_delay',
    '-f', 'h264', '-framerate', String(Math.max(1, Math.min(60, Math.round(fps || 30)))),
    '-i', 'pipe:0',
    '-vf', vf,
    '-f', 'v4l2', '-pix_fmt', 'yuv420p',
    device
  ];
}

class LinuxVirtualCamera {
  constructor(onChange = () => {}, requestKey = () => {}, opts = {}) {
    this.onChange = onChange;
    this.requestKey = requestKey;
    this.launch = opts.launch || spawn;
    this.findDevice = opts.findDevice || (() => findLoopbackDevice());
    this.findFfmpeg = opts.findFfmpeg || (() => findFfmpeg());
    this.process = null;
    this.active = false;
    this.device = '';
    this.error = '';
    this.frames = 0;
    this.config = null;
    this.waitingKey = true;
    this.signature = '';
    this.adjust = { ...DEFAULT_ADJUST };
    this.adjustTimer = null;
    this.mode = 'v4l2-h264';
    this.decoder = 'ffmpeg';
  }

  status() {
    const device = this.device || this.findDevice();
    const hasFfmpeg = !!this.findFfmpeg();
    return {
      enabled: this.active,
      available: !!device && hasFfmpeg,
      device,
      mode: this.mode,
      decoder: this.decoder,
      error: this.error,
      frames: this.frames
    };
  }

  async start() {
    if (this.active) return;
    const ffmpeg = this.findFfmpeg();
    if (!ffmpeg) throw new Error('Install ffmpeg on Linux to enable the virtual camera (e.g. sudo apt install ffmpeg).');
    const device = this.findDevice();
    if (!device) throw new Error('No v4l2loopback virtual camera device found. Click Setup virtual camera or run: sudo modprobe v4l2loopback exclusive_caps=1 card_label="DroidVideo Camera"');
    this.device = device;
    this.ffmpegBin = ffmpeg;
    this.error = '';
    this.frames = 0;
    this.active = true;
    this.waitingKey = true;
    this.signature = '';
    this.onChange();
    this.requestKey();
  }

  setAdjustments(next) {
    this.adjust = sanitizeAdjust(next, this.adjust);
    if (this.active && this.process) {
      // Debounce slider drags so ffmpeg restarts cleanly once on the next keyframe.
      clearTimeout(this.adjustTimer);
      this.adjustTimer = setTimeout(() => {
        this.adjustTimer = null;
        if (!this.active) return;
        this.signature = '';
        this.waitingKey = true;
        this.requestKey();
      }, 250);
      this.adjustTimer.unref?.();
    }
  }

  reset() {
    clearTimeout(this.adjustTimer);
    this.adjustTimer = null;
    this.waitingKey = true;
    this.signature = '';
    this.config = null;
    this.stopChild();
  }

  stopChild() {
    const child = this.process;
    this.process = null;
    if (child) {
      try { child.stdin.end(); } catch {}
      const timer = setTimeout(() => { try { child.kill('SIGKILL'); } catch {} }, 1500);
      timer.unref();
      child.once('close', () => clearTimeout(timer));
    }
  }

  spawnChild(w, h, fps, rotation, mirror) {
    this.stopChild();
    const args = buildFfmpegArgs({ device: this.device, fps, width: w, height: h, rotation, mirror, adjust: this.adjust });
    const child = this.launch(this.ffmpegBin, args, { stdio: ['pipe', 'ignore', 'pipe'] });
    this.process = child;
    child.stdin.on('error', e => { if (this.process === child) { this.error = e.message; this.onChange(); } });
    child.stderr.on('data', d => { if (this.process === child) { this.error = d.toString().trim().slice(0, 500); this.onChange(); } });
    child.on('error', e => { if (this.process === child) { this.error = e.message; this.process = null; this.onChange(); } });
    child.on('close', code => {
      if (this.process === child) {
        this.process = null;
        if (code && this.active) this.error ||= `Linux virtual camera exited (${code})`;
        this.onChange();
      }
    });
    return child;
  }

  encoded(flags, data, status) {
    if (flags === 2) {
      this.config = Buffer.from(data);
      this.waitingKey = true;
      return;
    }
    if (!this.active || flags === 3 || !this.config) return;
    const { width: w, height: h, targetFps: fps, rotation = 0, mirror = false } = status || {};
    if (!Number.isInteger(w) || !Number.isInteger(h) || w < 48 || h < 48 || w > 3840 || h > 3840 || (w & 1) || (h & 1) || !Number.isInteger(fps) || fps < 1 || fps > 60 || ![0, 90, 180, 270].includes(rotation)) return;
    const sig = `${w}/${h}/${fps}/${rotation}/${mirror ? 1 : 0}/${JSON.stringify(this.adjust)}`;
    if (sig !== this.signature) this.waitingKey = true;
    if (this.waitingKey && flags !== 1) return;
    let child = this.process;
    if (!child || sig !== this.signature) {
      this.signature = sig;
      child = this.spawnChild(w, h, fps, rotation, !!mirror);
    }
    if (!child || child.stdin.destroyed || child.stdin.writableLength > 4 * 1024 * 1024) {
      if (!this.waitingKey) { this.waitingKey = true; this.requestKey(); }
      return;
    }
    this.waitingKey = false;
    const onErr = err => { if (err && this.process === child) { this.error = err.message; this.stopChild(); this.onChange(); } };
    if (flags === 1) child.stdin.write(this.config, onErr);
    child.stdin.write(data, onErr);
    this.frames++;
  }

  frame() { return Promise.resolve(false); }

  stop() {
    clearTimeout(this.adjustTimer);
    this.adjustTimer = null;
    this.active = false;
    this.waitingKey = true;
    this.signature = '';
    this.stopChild();
    this.onChange();
  }
}

module.exports = { LinuxVirtualCamera, findLoopbackDevice, findFfmpeg, buildFfmpegArgs };
