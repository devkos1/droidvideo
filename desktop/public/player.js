import { t } from './i18n.js';

export class CameraPlayer {
  constructor(canvas, { token, onState = () => {}, onFrame = () => {}, onVideoFrame = () => {}, onError = () => {} }) {
    this.canvas = canvas;
    this.context = canvas.getContext('2d', { alpha: false });
    this.token = token;
    this.onState = onState;
    this.onFrame = onFrame;
    this.onError = onError;
    this.onVideoFrame = onVideoFrame;
    this.rotation = 0;
    this.mirror = false;
    this.focusPeaking = false;
    this.adjust = { brightness: 0, contrast: 0, gamma: 0, saturation: 0, temperature: 0, tint: 0, sharpness: 0, flipV: false, digitalZoom: 1, panX: 0, panY: 0 };
    this.hasColorFilter = false;
    this.waitingKey = true;
    this.closed = false;
    this.config = null;
    this.peakSrc = document.createElement('canvas');
    this.peakSrcCtx = this.peakSrc.getContext('2d', { willReadFrequently: true, alpha: false });
    this.peakMask = document.createElement('canvas');
    this.peakMaskCtx = this.peakMask.getContext('2d');
    this.peakLuma = null;
    this.peakOutData = null;
    if (!('VideoDecoder' in window)) {
      onError(t('This browser does not support WebCodecs preview. Use the Windows app.', 'Ez a böngésző nem támogatja a WebCodecs előnézetet. Használd a Windows alkalmazást.'));
      return;
    }
    this.connect();
  }

  connect() {
    if (this.closed) return;
    const socket = new WebSocket(`ws://${location.host}/video?token=${this.token}`);
    this.socket = socket;
    socket.binaryType = 'arraybuffer';
    socket.onmessage = event => {
      if (typeof event.data === 'string') {
        const state = JSON.parse(event.data);
        this.rotation = state.status?.rotation || 0;
        this.mirror = !!state.status?.mirror;
        if (state.videoAdjust) this.setAdjustments(state.videoAdjust);
        if (!state.connected || !['streaming', 'starting'].includes(state.status?.phase)) {
          this.clear();
          this.waitingKey = true;
        }
        this.paused = state.previewEnabled === false;
        if (this.paused) {
          this.closeDecoder();
          this.clear();
          this.waitingKey = true;
        }
        this.onState(state);
        return;
      }
      try { this.packet(new Uint8Array(event.data)); } catch (e) { this.onError(e.message); }
    };
    socket.onclose = () => {
      this.clear();
      this.closeDecoder();
      this.waitingKey = true;
      this.onState({ connected: false, status: null });
      if (!this.closed) this.retry = setTimeout(() => this.connect(), 1500);
    };
  }

  closeDecoder() {
    if (this.decoder && this.decoder.state !== 'closed') this.decoder.close();
    this.decoder = null;
  }

  configure(bytes) {
    let codec;
    for (let i = 0; i + 7 < bytes.length; i++) {
      const start = bytes[i] === 0 && bytes[i + 1] === 0 && bytes[i + 2] === 1 ? i + 3
        : bytes[i] === 0 && bytes[i + 1] === 0 && bytes[i + 2] === 0 && bytes[i + 3] === 1 ? i + 4 : -1;
      if (start >= 0 && (bytes[start] & 31) === 7) {
        codec = 'avc1.' + Array.from(bytes.subarray(start + 1, start + 4), n => n.toString(16).padStart(2, '0')).join('');
        break;
      }
    }
    if (!codec) throw new Error(t('H.264 encoder did not send a valid SPS header.', 'A H.264-kódoló nem küldött érvényes SPS-fejlécet.'));
    this.closeDecoder();
    this.config = bytes.slice();
    this.codec = codec;
    this.waitingKey = true;
    this.makeDecoder();
  }

  setFocusPeaking(enabled) {
    this.focusPeaking = !!enabled;
  }

  setAdjustments(next) {
    if (!next) return;
    this.adjust = { ...this.adjust, ...next };
    const a = this.adjust;
    this.hasColorFilter = !!(a.brightness || a.contrast || a.gamma || a.saturation || a.temperature || a.tint || a.sharpness);
    if (!this.hasColorFilter) return;
    const gExp = Math.pow(2, -(a.gamma || 0) / 50);
    const c = (100 + (a.contrast || 0)) / 100;
    const off = 0.5 * (1 - c) + (a.brightness || 0) / 125;
    for (const id of ['dvFuncR', 'dvFuncG', 'dvFuncB']) {
      const el = document.getElementById(id);
      if (el) {
        el.setAttribute('amplitude', c.toFixed(4));
        el.setAttribute('exponent', gExp.toFixed(4));
        el.setAttribute('offset', off.toFixed(4));
      }
    }
    const matEl = document.getElementById('dvColorMatrix');
    if (matEl) {
      const s = (100 + (a.saturation || 0)) / 100;
      const lr = 0.2126, lg = 0.7152, lb = 0.0722;
      const rg = 1 + (a.temperature || 0) * 0.0045 + (a.tint || 0) * 0.0022;
      const gg = 1 - (a.tint || 0) * 0.0036;
      const bg = 1 - (a.temperature || 0) * 0.0045 + (a.tint || 0) * 0.0022;
      const m = [
        rg * (lr * (1 - s) + s), rg * (lg * (1 - s)),     rg * (lb * (1 - s)),     0, 0,
        gg * (lr * (1 - s)),     gg * (lg * (1 - s) + s), gg * (lb * (1 - s)),     0, 0,
        bg * (lr * (1 - s)),     bg * (lg * (1 - s)),     bg * (lb * (1 - s) + s), 0, 0,
        0, 0, 0, 1, 0
      ];
      matEl.setAttribute('values', m.map(v => v.toFixed(4)).join(' '));
    }
    const shEl = document.getElementById('dvSharpenMatrix');
    if (shEl) {
      const k = ((a.sharpness || 0) / 100) * 0.65;
      const center = 1 + 4 * k;
      shEl.setAttribute('kernelMatrix', `0 ${(-k).toFixed(4)} 0 ${(-k).toFixed(4)} ${center.toFixed(4)} ${(-k).toFixed(4)} 0 ${(-k).toFixed(4)} 0`);
    }
  }

  drawFocusPeaking(w, h) {
    const pw = Math.min(360, w);
    const ph = Math.max(90, Math.round(pw * h / Math.max(1, w)));
    if (this.peakSrc.width !== pw || this.peakSrc.height !== ph) {
      this.peakSrc.width = pw;
      this.peakSrc.height = ph;
      this.peakMask.width = pw;
      this.peakMask.height = ph;
      this.peakLuma = new Uint8Array(pw * ph);
      this.peakOutData = this.peakMaskCtx.createImageData(pw, ph);
    }
    this.peakSrcCtx.drawImage(this.canvas, 0, 0, pw, ph);
    const src = this.peakSrcCtx.getImageData(0, 0, pw, ph).data;
    const luma = this.peakLuma;
    const total = pw * ph;
    for (let i = 0, p = 0; i < total; i++, p += 4) {
      luma[i] = (src[p] * 77 + src[p + 1] * 150 + src[p + 2] * 29) >> 8;
    }
    const out32 = new Uint32Array(this.peakOutData.data.buffer);
    out32.fill(0);
    // High-frequency Laplacian peaking highlights only crisp in-focus edges in bright green.
    for (let y = 1; y < ph - 1; y++) {
      const row = y * pw;
      for (let x = 1; x < pw - 1; x++) {
        const idx = row + x;
        const lap = Math.abs((luma[idx] << 2) - luma[idx - 1] - luma[idx + 1] - luma[idx - pw] - luma[idx + pw]);
        if (lap > 36) out32[idx] = 0xeb66ff22; // RGBA: (34, 255, 102, 235)
      }
    }
    this.peakMaskCtx.putImageData(this.peakOutData, 0, 0);
    this.context.save();
    this.context.imageSmoothingEnabled = false;
    this.context.drawImage(this.peakMask, 0, 0, w, h);
    this.context.restore();
  }

  makeDecoder() {
    this.closeDecoder();
    this.decoder = new VideoDecoder({
      output: frame => {
        try {
          const turn = this.rotation % 180 !== 0;
          this.onVideoFrame(frame);
          const now = performance.now();
          if (!document.hidden && (!this.lastDraw || now - this.lastDraw >= 1000 / 62)) {
            this.lastDraw = now;
            const scale = Math.min(1, 1280 / Math.max(frame.displayWidth, frame.displayHeight));
            const dw = Math.round(frame.displayWidth * scale), dh = Math.round(frame.displayHeight * scale);
            const w = turn ? dh : dw, h = turn ? dw : dh;
            if (this.canvas.width !== w || this.canvas.height !== h) {
              this.canvas.width = w;
              this.canvas.height = h;
            }
            const zoom = Math.max(1, Number(this.adjust.digitalZoom) || 1);
            const panX = (Number(this.adjust.panX) || 0) / 100;
            const panY = (Number(this.adjust.panY) || 0) / 100;
            const shiftX = -panX * (w * (zoom - 1) / 2);
            const shiftY = -panY * (h * (zoom - 1) / 2);
            this.context.save();
            this.context.filter = this.hasColorFilter ? 'url(#dvColorFilter)' : 'none';
            this.context.translate(w / 2 + shiftX, h / 2 + shiftY);
            this.context.scale(zoom * (this.mirror ? -1 : 1), zoom * (this.adjust.flipV ? -1 : 1));
            this.context.rotate(this.rotation * Math.PI / 180);
            this.context.drawImage(frame, -dw / 2, -dh / 2, dw, dh);
            this.context.restore();
            if (this.focusPeaking) this.drawFocusPeaking(w, h);
          }
          this.onFrame();
        } finally { frame.close(); }
      },
      error: error => {
        this.waitingKey = true;
        this.onError(t('Preview decoding error: ', 'Előnézeti dekódolási hiba: ') + error.message);
      }
    });
    this.decoder.configure({ codec: this.codec, optimizeForLatency: true, hardwareAcceleration: 'prefer-hardware' });
  }

  packet(bytes) {
    if (this.paused) return;
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    if (bytes.length < 13 || bytes.length !== view.getUint32(9) + 13) throw new Error(t('Invalid video packet', 'Hibás videócsomag'));
    const flags = bytes[0], payload = bytes.subarray(13);
    if (flags === 3) return;
    if (flags === 2) { this.configure(payload); return; }
    if (!this.config) return;
    if (document.hidden && this.lastDraw) { this.waitingKey = true; return; }
    const key = flags === 1;
    if (this.decoder?.state !== 'configured' || this.decoder.decodeQueueSize > 4) {
      this.waitingKey = true;
      this.makeDecoder();
    }
    if (this.waitingKey && !key) return;
    this.waitingKey = false;
    let data = payload;
    if (key) {
      data = new Uint8Array(this.config.length + payload.length);
      data.set(this.config);
      data.set(payload, this.config.length);
    }
    this.decoder.decode(new EncodedVideoChunk({ type: key ? 'key' : 'delta', timestamp: Number(view.getBigUint64(1)), data }));
  }

  clear() {
    this.context.fillStyle = '#0c0d10';
    this.context.fillRect(0, 0, this.canvas.width, this.canvas.height);
  }

  close() {
    this.closed = true;
    clearTimeout(this.retry);
    this.socket?.close();
    this.closeDecoder();
  }
}
