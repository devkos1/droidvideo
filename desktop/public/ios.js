const $ = id => document.getElementById(id);
const params = new URLSearchParams(location.search);
const token = params.get('t') || '';

let lang = localStorage.getItem('dv_ios_lang') === 'hu' ? 'hu' : 'en';
const t = (en, hu) => (lang === 'hu' ? hu : en);

function applyLanguage() {
  document.documentElement.lang = lang;
  for (const el of document.querySelectorAll('[data-hu]')) {
    el.dataset.en ??= el.textContent;
    el.textContent = lang === 'hu' ? el.dataset.hu : el.dataset.en;
  }
  $('langBtn').textContent = lang === 'hu' ? 'HU' : 'EN';
}

const STANDARD_MODES = [
  { id: '1920x1080@60', label: '1080p / 60 fps', width: 1920, height: 1080, fps: 60 },
  { id: '1920x1080@30', label: '1080p / 30 fps', width: 1920, height: 1080, fps: 30 },
  { id: '3840x2160@30', label: '4K / 30 fps', width: 3840, height: 2160, fps: 30 },
  { id: '1280x720@60', label: '720p / 60 fps', width: 1280, height: 720, fps: 60 },
  { id: '1280x720@30', label: '720p / 30 fps', width: 1280, height: 720, fps: 30 }
];

let ws = null;
let reconnectTimer = null;
let stream = null;
let videoTrack = null;
let audioTrack = null;
let videoEncoder = null;
let audioEncoder = null;
let audioCtx = null;
let audioAnalyser = null;
let audioProcessor = null;
let wakeLock = null;
let avccFormat = false;
let sentConfig = null;
let streaming = false;
let reconfiguringEncoder = false;
let forceKeyFrame = true;
let motionEnabled = false;
let physicalAngle = 0; // 0 = portrait, 90 = CCW (left edge down), 180 = upside down, 270 = CW (right edge down)
let rvfcHandle = 0;
let rafHandle = 0;
let lastFrameSentMs = 0;
let framesCount = 0;
let bytesCount = 0;
let streamStartMs = 0;
let lastStatusMs = 0;
let vuLevel = 0;

let state = {
  phase: 'idle',
  error: '',
  deviceName: /iPad/i.test(navigator.userAgent) ? 'iPad (Safari)' : /iPhone/i.test(navigator.userAgent) ? 'iPhone (Safari)' : 'Mobile Browser',
  cameraId: 'environment',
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

let cameraCatalog = [
  { id: 'environment', label: 'Rear camera', facing: 'rear', modes: STANDARD_MODES, minZoom: 1, maxZoom: 1, focus: false, torch: false, stabilization: false, whiteBalances: ['auto'], exposureMin: 0, exposureMax: 0 },
  { id: 'user', label: 'Front camera', facing: 'front', modes: STANDARD_MODES, minZoom: 1, maxZoom: 1, focus: false, torch: false, stabilization: false, whiteBalances: ['auto'], exposureMin: 0, exposureMax: 0 }
];

function computeBitrate(w, fps, quality) {
  let base = w >= 3840 ? 24_000_000 : w >= 1920 ? (fps >= 60 ? 14_000_000 : 9_000_000) : (fps >= 60 ? 6_000_000 : 4_500_000);
  const mult = quality === 'eco' ? 0.6 : quality === 'studio' ? 1.4 : 1.0;
  return Math.round(base * mult);
}

/** Parse AVCC decoderConfig.description (avcC box) into Annex-B [00 00 00 01 SPS][00 00 00 01 PPS]. */
function avccDescriptionToAnnexB(desc) {
  const bytes = desc instanceof Uint8Array ? desc : new Uint8Array(desc);
  if (bytes.length < 7 || bytes[0] !== 1) return null;
  const parts = [];
  let offset = 5;
  const numSps = bytes[offset++] & 0x1f;
  for (let i = 0; i < numSps && offset + 2 <= bytes.length; i++) {
    const len = (bytes[offset] << 8) | bytes[offset + 1];
    offset += 2;
    if (offset + len > bytes.length) return null;
    parts.push(new Uint8Array([0, 0, 0, 1]), bytes.subarray(offset, offset + len));
    offset += len;
  }
  if (offset >= bytes.length) return null;
  const numPps = bytes[offset++];
  for (let i = 0; i < numPps && offset + 2 <= bytes.length; i++) {
    const len = (bytes[offset] << 8) | bytes[offset + 1];
    offset += 2;
    if (offset + len > bytes.length) return null;
    parts.push(new Uint8Array([0, 0, 0, 1]), bytes.subarray(offset, offset + len));
    offset += len;
  }
  const total = parts.reduce((n, p) => n + p.length, 0);
  const out = new Uint8Array(total);
  let p = 0;
  for (const part of parts) { out.set(part, p); p += part.length; }
  return out.length ? out : null;
}

/** Convert 4-byte length-prefixed AVCC NALs into Annex-B start codes. */
function avccSampleToAnnexB(src) {
  const out = new Uint8Array(src.length);
  let pos = 0;
  while (pos + 4 <= src.length) {
    const len = ((src[pos] << 24) >>> 0) | (src[pos + 1] << 16) | (src[pos + 2] << 8) | src[pos + 3];
    if (len === 0 || pos + 4 + len > src.length) return src;
    out[pos] = 0; out[pos + 1] = 0; out[pos + 2] = 0; out[pos + 3] = 1;
    out.set(src.subarray(pos + 4, pos + 4 + len), pos + 4);
    pos += 4 + len;
  }
  return out;
}

function adtsPacket(rawAac, sampleRate = 48000, channels = 1) {
  const rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350];
  const freqIdx = Math.max(0, rates.indexOf(sampleRate));
  const frameLen = rawAac.length + 7;
  const out = new Uint8Array(frameLen);
  out[0] = 0xff;
  out[1] = 0xf1;
  out[2] = ((1) << 6) | ((freqIdx & 0x0f) << 2) | ((channels >> 2) & 0x01);
  out[3] = ((channels & 0x03) << 6) | ((frameLen >> 11) & 0x03);
  out[4] = (frameLen >> 3) & 0xff;
  out[5] = ((frameLen & 0x07) << 5) | 0x1f;
  out[6] = 0xfc;
  out.set(rawAac, 7);
  return out;
}

function sendBinary(flags, timestampUs, payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  if (ws.bufferedAmount > 2 * 1024 * 1024) {
    if (flags !== 2 && flags !== 3) forceKeyFrame = true;
    return;
  }
  const packet = new Uint8Array(13 + payload.length);
  const view = new DataView(packet.buffer);
  packet[0] = flags;
  const ts = BigInt(Math.max(0, Math.floor(timestampUs)));
  view.setBigUint64(1, ts, false);
  view.setUint32(9, payload.length, false);
  packet.set(payload, 13);
  ws.send(packet);
  if (flags === 0 || flags === 1) {
    framesCount++;
    bytesCount += payload.length;
  }
}

function sendJson(msg) {
  if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(msg));
}

function updateUi() {
  const live = state.phase === 'streaming';
  $('emptyState').hidden = live;
  $('preview').classList.toggle('mirrored', !!state.mirror);
  $('startBtn').className = 'btn ' + (live ? 'danger' : 'primary');
  $('startBtn').textContent = live ? t('Stop camera', 'Adás leállítása') : t('Start camera', 'Élőkép indítása');
  const badge = $('liveBadge');
  badge.className = 'pill' + (state.error ? ' err' : live ? ' live' : '');
  badge.textContent = state.error
    || (live ? `● LIVE · ${state.width}×${state.height} · ${state.measuredFps.toFixed(0)} fps` : t('Ready', 'Kész'));
  const rotLabel = state.rotationOverride < 0 ? 'Auto' : `${state.rotationOverride}°`;
  $('rotateBtn').textContent = `↻ ${rotLabel}`;
  $('modeSelect').value = state.mode;
  $('qualitySelect').value = state.quality;
  $('mirrorToggle').checked = !!state.mirror;
  $('micToggle').checked = state.audioDevice !== 'off';
  $('torchToggle').checked = !!state.torch;
  $('vuFill').style.setProperty('--vu', `${Math.round(vuLevel * 100)}%`);
  $('vuFill').style.setProperty('--vu-color', vuLevel > 0.88 ? 'var(--danger)' : vuLevel > 0.65 ? 'var(--warn)' : 'var(--accent)');
}

function populateLenses() {
  const select = $('lensSelect');
  const prev = state.cameraId;
  select.replaceChildren();
  for (const cam of cameraCatalog) {
    const opt = document.createElement('option');
    opt.value = cam.id;
    opt.textContent = cam.label;
    select.append(opt);
  }
  if (cameraCatalog.some(c => c.id === prev)) select.value = prev;
}

async function refreshDevices() {
  if (!navigator.mediaDevices?.enumerateDevices) return;
  const devices = await navigator.mediaDevices.enumerateDevices();
  const vids = devices.filter(d => d.kind === 'videoinput' && d.deviceId);
  if (vids.length) {
    cameraCatalog = vids.map((d, i) => {
      const lbl = d.label || (i === 0 ? t('Camera 1', 'Kamera 1') : `Camera ${i + 1}`);
      const front = /front|face|user|selfie/i.test(lbl);
      return {
        id: d.deviceId,
        label: lbl,
        facing: front ? 'front' : 'rear',
        modes: STANDARD_MODES,
        minZoom: 1,
        maxZoom: 1,
        focus: false,
        torch: false,
        stabilization: false,
        whiteBalances: ['auto'],
        exposureMin: 0,
        exposureMax: 0
      };
    });
    if (!cameraCatalog.some(c => c.id === state.cameraId)) {
      const rear = cameraCatalog.find(c => c.facing === 'rear') || cameraCatalog[0];
      state.cameraId = rear.id;
    }
    populateLenses();
  }
}

function updateTrackCapabilities() {
  if (!videoTrack || typeof videoTrack.getCapabilities !== 'function') return;
  const caps = videoTrack.getCapabilities() || {};
  const zoomOk = caps.zoom && caps.zoom.max > caps.zoom.min;
  $('zoomWrap').hidden = !zoomOk;
  if (zoomOk) {
    $('zoomRange').min = String(caps.zoom.min);
    $('zoomRange').max = String(caps.zoom.max);
    $('zoomRange').step = String(caps.zoom.step || 0.1);
    $('zoomRange').value = String(state.zoom);
    $('zoomLabel').textContent = `${Number(state.zoom).toFixed(1)}×`;
  }
  const torchOk = !!caps.torch;
  $('torchRow').hidden = !torchOk;
  const entry = cameraCatalog.find(c => c.id === state.cameraId);
  if (entry) {
    entry.minZoom = zoomOk ? caps.zoom.min : 1;
    entry.maxZoom = zoomOk ? caps.zoom.max : 1;
    entry.torch = torchOk;
    const focusModes = Array.isArray(caps.focusMode) ? caps.focusMode : [];
    const expModes = Array.isArray(caps.exposureMode) ? caps.exposureMode : [];
    const wbModes = Array.isArray(caps.whiteBalanceMode) ? caps.whiteBalanceMode : [];
    entry.focus = focusModes.includes('continuous') || focusModes.includes('single-shot');
    entry.manualFocus = focusModes.includes('manual') && caps.focusDistance && caps.focusDistance.max > caps.focusDistance.min;
    entry.minFocusDistance = entry.manualFocus ? caps.focusDistance.max : 0;
    entry.focusCalibrated = false;
    entry.manualExposure = expModes.includes('manual') && !!caps.iso && caps.iso.max > caps.iso.min;
    entry.isoMin = caps.iso ? caps.iso.min : 0;
    entry.isoMax = caps.iso ? caps.iso.max : 0;
    entry.aeLockSupported = expModes.includes('manual');
    entry.awbLockSupported = wbModes.includes('manual');
  }
}

function currentScreenAngle() {
  if (typeof screen?.orientation?.angle === 'number') return ((screen.orientation.angle % 360) + 360) % 360;
  if (typeof window.orientation === 'number') return ((window.orientation % 360) + 360) % 360;
  return 0;
}

function isFrontCamera() {
  const cam = cameraCatalog.find(c => c.id === state.cameraId);
  return cam ? cam.facing === 'front' : state.cameraId === 'user';
}

function computeAutoRotation() {
  if (state.rotationOverride >= 0) return state.rotationOverride;
  const screenAngle = currentScreenAngle();
  const phys = motionEnabled ? physicalAngle : screenAngle;
  const physLandscape = phys === 90 || phys === 270;
  const streamLandscape = state.width > state.height;
  // If Safari already flipped the video track orientation to match physical orientation, no extra 90/270 turn is needed.
  let angle;
  if (physLandscape && streamLandscape) {
    angle = (screenAngle === phys || screenAngle === 0) ? 0 : 180;
  } else if (physLandscape && !streamLandscape) {
    // Portrait-locked track while phone is held sideways: rotate 1080x1920 into upright 1920x1080 landscape.
    angle = (360 - phys) % 360;
  } else if (!physLandscape && streamLandscape) {
    // Landscape-locked track while phone is held upright portrait.
    angle = (screenAngle - phys + 360) % 360;
  } else {
    angle = (screenAngle - phys + 360) % 360;
  }
  if (isFrontCamera() && (angle === 90 || angle === 270)) return (360 - angle) % 360;
  return angle;
}

function syncRotation() {
  const next = computeAutoRotation();
  if (next !== state.rotation) {
    state.rotation = next;
    sendJson({ type: 'status', status: state });
    updateUi();
  }
}

function onDeviceMotion(ev) {
  const acc = ev.accelerationIncludingGravity;
  if (!acc || typeof acc.x !== 'number' || typeof acc.y !== 'number') return;
  const ax = acc.x, ay = acc.y;
  const absX = Math.abs(ax), absY = Math.abs(ay);
  if (Math.max(absX, absY) < 4.5) return; // Phone is lying flat on a desk; keep last orientation.
  if (Math.max(absX, absY) < Math.min(absX, absY) * 1.45) return; // Diagonal deadband prevents flicker.
  // iOS Safari reports negative gravity along the downward axis (upright portrait: y ~ -9.8).
  // Android/Chrome browsers report positive proper acceleration along the upward axis (upright: y ~ +9.8).
  const isApple = /iPhone|iPad|iPod/i.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  const gx = isApple ? ax : -ax;
  const gy = isApple ? ay : -ay;
  let nextPhys = physicalAngle;
  if (absY > absX) nextPhys = gy < 0 ? 0 : 180;
  else nextPhys = gx < 0 ? 90 : 270;
  if (nextPhys !== physicalAngle) {
    physicalAngle = nextPhys;
    syncRotation();
  }
}

function requestMotionPermission() {
  if (motionEnabled) return;
  const startListening = () => {
    if (motionEnabled) return;
    motionEnabled = true;
    window.addEventListener('devicemotion', onDeviceMotion, { passive: true });
  };
  if (typeof DeviceMotionEvent !== 'undefined' && typeof DeviceMotionEvent.requestPermission === 'function') {
    DeviceMotionEvent.requestPermission().then(res => { if (res === 'granted') startListening(); }).catch(() => {});
  } else if (typeof DeviceMotionEvent !== 'undefined') {
    startListening();
  }
}

async function setupVideoEncoder(w, h, fps) {
  if (videoEncoder) { try { videoEncoder.close(); } catch {} videoEncoder = null; }
  if (typeof VideoEncoder !== 'function') {
    throw new Error(t('This browser does not support WebCodecs H.264 encoding (iOS 16.4+ Safari required).', 'Ez a böngésző nem támogatja a WebCodecs H.264 kódolást (iOS 16.4+ Safari szükséges).'));
  }
  const bitrate = computeBitrate(w, fps, state.quality);
  const codecs = ['avc1.64002a', 'avc1.640028', 'avc1.4d0028', 'avc1.42e01f'];
  let chosen = null;
  avccFormat = false;

  for (const format of ['annexb', 'avc']) {
    for (const codec of codecs) {
      const cfg = {
        codec,
        width: w,
        height: h,
        bitrate,
        framerate: fps,
        latencyMode: 'realtime',
        hardwareAcceleration: 'prefer-hardware',
        avc: { format }
      };
      try {
        const res = await VideoEncoder.isConfigSupported(cfg);
        if (res.supported) {
          chosen = res.config || cfg;
          avccFormat = format === 'avc';
          break;
        }
      } catch {}
    }
    if (chosen) break;
  }
  if (!chosen) throw new Error(t('No supported H.264 configuration for this resolution.', 'Nincs támogatott H.264 beállítás ehhez a felbontáshoz.'));

  sentConfig = null;
  const enc = new VideoEncoder({
    output: (chunk, metadata) => {
      const raw = new Uint8Array(chunk.byteLength);
      chunk.copyTo(raw);
      if (avccFormat && metadata?.decoderConfig?.description) {
        const annexCfg = avccDescriptionToAnnexB(metadata.decoderConfig.description);
        if (annexCfg) {
          sentConfig = annexCfg;
          sendBinary(2, 0, annexCfg);
        }
      }
      const payload = avccFormat ? avccSampleToAnnexB(raw) : raw;
      const flags = chunk.type === 'key' ? 1 : 0;
      if (flags === 1 && avccFormat && sentConfig) {
        sendBinary(2, 0, sentConfig);
      }
      sendBinary(flags, chunk.timestamp, payload);
    },
    error: err => {
      state.error = err?.message || 'Video encoder error';
      stopStream();
    }
  });
  enc.configure(chosen);
  videoEncoder = enc;
}

async function setupAudioCapture() {
  teardownAudio();
  if (state.audioDevice === 'off' || !audioTrack) {
    state.audio = { level: 0, routed: '' };
    $('audioNote').textContent = t('Mic off (faster video)', 'Mikrofon ki (gyorsabb videó)');
    return;
  }
  const AudioCtx = window.AudioContext || window.webkitAudioContext;
  if (!AudioCtx) return;
  audioCtx = new AudioCtx({ sampleRate: 48000 });
  if (audioCtx.state === 'suspended') { try { await audioCtx.resume(); } catch {} }
  const source = audioCtx.createMediaStreamSource(new MediaStream([audioTrack]));
  audioAnalyser = audioCtx.createAnalyser();
  audioAnalyser.fftSize = 256;
  source.connect(audioAnalyser);

  let aacReady = false;
  if (typeof AudioEncoder === 'function' && typeof AudioData === 'function') {
    const ch = state.audioChannels === 2 ? 2 : 1;
    const cfg = { codec: 'mp4a.40.2', sampleRate: audioCtx.sampleRate, numberOfChannels: ch, bitrate: ch === 2 ? 192000 : 128000 };
    try {
      const sup = await AudioEncoder.isConfigSupported(cfg);
      if (sup.supported) {
        audioEncoder = new AudioEncoder({
          output: chunk => {
            const raw = new Uint8Array(chunk.byteLength);
            chunk.copyTo(raw);
            sendBinary(3, chunk.timestamp, adtsPacket(raw, audioCtx.sampleRate, ch));
          },
          error: () => {}
        });
        audioEncoder.configure(cfg);
        audioProcessor = audioCtx.createScriptProcessor(1024, ch, ch);
        let sampleTimeUs = 0;
        audioProcessor.onaudioprocess = ev => {
          if (!audioEncoder || audioEncoder.state !== 'configured' || !streaming) return;
          const frames = ev.inputBuffer.length;
          const buf = new Float32Array(frames * ch);
          for (let c = 0; c < ch; c++) buf.set(ev.inputBuffer.getChannelData(c), c * frames);
          try {
            const ad = new AudioData({
              format: 'f32-planar',
              sampleRate: audioCtx.sampleRate,
              numberOfFrames: frames,
              numberOfChannels: ch,
              timestamp: sampleTimeUs,
              data: buf
            });
            sampleTimeUs += Math.round((frames * 1_000_000) / audioCtx.sampleRate);
            audioEncoder.encode(ad);
            ad.close();
          } catch {}
        };
        source.connect(audioProcessor);
        audioProcessor.connect(audioCtx.destination);
        aacReady = true;
      }
    } catch {}
  }

  state.audio = {
    level: 0,
    routed: aacReady ? t('iPhone mic → OBS', 'iPhone mikrofon → OBS') : '',
    error: aacReady ? '' : t('Browser lacks AAC audio encoder (video works normally)', 'A böngésző nem támogat AAC hangkódolást (a videó ettől még megy)')
  };
  $('audioNote').textContent = aacReady ? t('Mic active (OBS)', 'Mikrofon aktív (OBS)') : t('Video only (Safari)', 'Csak videó (Safari)');
}

function teardownAudio() {
  if (audioProcessor) { try { audioProcessor.disconnect(); } catch {} audioProcessor = null; }
  if (audioEncoder) { try { audioEncoder.close(); } catch {} audioEncoder = null; }
  if (audioCtx) { try { audioCtx.close(); } catch {} audioCtx = null; }
  audioAnalyser = null;
  vuLevel = 0;
}

function parseMode(modeId) {
  const m = /^(\d+)x(\d+)@(\d+)$/.exec(modeId || '');
  return m ? { width: Number(m[1]), height: Number(m[2]), fps: Number(m[3]) } : { width: 1920, height: 1080, fps: 30 };
}

function pumpFrame() {
  if (!streaming) return;
  const video = $('preview');
  const now = performance.now();
  const minInterval = 1000 / (state.targetFps + 2);

  if (audioAnalyser) {
    const bins = new Uint8Array(audioAnalyser.fftSize);
    audioAnalyser.getByteTimeDomainData(bins);
    let peak = 0;
    for (let i = 0; i < bins.length; i++) peak = Math.max(peak, Math.abs(bins[i] - 128) / 128);
    vuLevel = Math.min(1, peak * 1.4);
  }

  if (!reconfiguringEncoder && videoEncoder && videoEncoder.state === 'configured' && video.readyState >= 2 && video.videoWidth >= 48 && now - lastFrameSentMs >= minInterval) {
    if (videoEncoder.encodeQueueSize <= 3) {
      lastFrameSentMs = now;
      const vw = video.videoWidth & ~1;
      const vh = video.videoHeight & ~1;
      if (vw !== state.width || vh !== state.height) {
        // Orientation or resolution changed in Safari; cleanly close & recreate encoder and notify PC first.
        reconfiguringEncoder = true;
        state.width = vw;
        state.height = vh;
        state.rotation = computeAutoRotation();
        sendJson({ type: 'status', status: state });
        setupVideoEncoder(vw, vh, state.targetFps)
          .then(() => { forceKeyFrame = true; sendJson({ type: 'status', status: state }); updateUi(); })
          .catch(e => { state.error = e.message; stopStream(); })
          .finally(() => { reconfiguringEncoder = false; });
        scheduleNextFrame();
        return;
      }
      try {
        const tsUs = Math.round((now - streamStartMs) * 1000);
        const frame = new VideoFrame(video, { timestamp: tsUs });
        const needKey = forceKeyFrame || framesCount % (state.targetFps * 2) === 0;
        forceKeyFrame = false;
        videoEncoder.encode(frame, { keyFrame: needKey });
        frame.close();
      } catch {}
    }
  }

  if (now - lastStatusMs >= 500) {
    lastStatusMs = now;
    const elapsed = Math.max(0.1, (now - streamStartMs) / 1000);
    state.measuredFps = framesCount / elapsed;
    state.mbps = (bytesCount * 8) / elapsed / 1e6;
    state.audio = { ...state.audio, level: vuLevel };
    sendJson({ type: 'status', status: state });
    updateUi();
  }
  scheduleNextFrame();
}

function scheduleNextFrame() {
  if (!streaming) return;
  const video = $('preview');
  if (typeof video.requestVideoFrameCallback === 'function') {
    rvfcHandle = video.requestVideoFrameCallback(() => pumpFrame());
  } else {
    rafHandle = requestAnimationFrame(() => pumpFrame());
  }
}

async function startStream(cameraId = state.cameraId, modeId = state.mode) {
  await stopStream(true);
  state.error = '';
  state.phase = 'starting';
  state.cameraId = cameraId || state.cameraId;
  state.mode = modeId || state.mode;
  const { width, height, fps } = parseMode(state.mode);
  state.targetFps = fps;
  updateUi();

  try {
    const isFacing = state.cameraId === 'environment' || state.cameraId === 'user';
    const videoConstraint = {
      ...(isFacing ? { facingMode: { ideal: state.cameraId } } : { deviceId: { exact: state.cameraId } }),
      width: { ideal: width },
      height: { ideal: height },
      frameRate: { ideal: fps }
    };
    const wantAudio = state.audioDevice !== 'off';
    stream = await navigator.mediaDevices.getUserMedia({
      video: videoConstraint,
      audio: wantAudio ? { echoCancellation: state.audioMode === 'voice', noiseSuppression: state.audioMode === 'voice', autoGainControl: state.audioMode === 'voice' } : false
    });
    await refreshDevices();
    videoTrack = stream.getVideoTracks()[0] || null;
    audioTrack = stream.getAudioTracks()[0] || null;
    if (!videoTrack) throw new Error('No camera track available.');

    const settings = videoTrack.getSettings ? videoTrack.getSettings() : {};
    if (settings.deviceId && cameraCatalog.some(c => c.id === settings.deviceId)) {
      state.cameraId = settings.deviceId;
      populateLenses();
    }
    updateTrackCapabilities();

    const video = $('preview');
    video.srcObject = stream;
    await video.play();

    // Wait briefly until Safari populates actual videoWidth/videoHeight.
    for (let i = 0; i < 30 && (!video.videoWidth || !video.videoHeight); i++) {
      await new Promise(r => setTimeout(r, 30));
    }
    state.width = (video.videoWidth || width) & ~1;
    state.height = (video.videoHeight || height) & ~1;
    state.rotation = computeAutoRotation();

    await setupVideoEncoder(state.width, state.height, state.targetFps);
    await setupAudioCapture();

    if (navigator.wakeLock?.request) {
      try { wakeLock = await navigator.wakeLock.request('screen'); } catch {}
    }

    streaming = true;
    forceKeyFrame = true;
    framesCount = 0;
    bytesCount = 0;
    streamStartMs = performance.now();
    lastFrameSentMs = 0;
    lastStatusMs = 0;
    state.phase = 'streaming';
    sendJson({ type: 'hello', cameras: cameraCatalog, audioDevices: [{ id: 'default', label: t('iPhone microphone', 'iPhone mikrofon') }, { id: 'off', label: t('Off', 'Kikapcsolva') }], status: state });
    sendJson({ type: 'status', status: state });
    updateUi();
    scheduleNextFrame();
  } catch (e) {
    state.error = e?.message || String(e);
    await stopStream(true);
    state.phase = 'error';
    sendJson({ type: 'status', status: state });
    updateUi();
  }
}

async function stopStream(silent = false) {
  streaming = false;
  const video = $('preview');
  if (rvfcHandle && typeof video.cancelVideoFrameCallback === 'function') { try { video.cancelVideoFrameCallback(rvfcHandle); } catch {} }
  if (rafHandle) cancelAnimationFrame(rafHandle);
  rvfcHandle = 0; rafHandle = 0;
  teardownAudio();
  if (videoEncoder) { try { videoEncoder.close(); } catch {} videoEncoder = null; }
  if (stream) { for (const tr of stream.getTracks()) tr.stop(); stream = null; }
  videoTrack = null; audioTrack = null;
  video.srcObject = null;
  if (wakeLock) { try { await wakeLock.release(); } catch {} wakeLock = null; }
  state.phase = 'idle';
  state.measuredFps = 0;
  state.mbps = 0;
  state.torch = false;
  if (!silent) {
    sendJson({ type: 'status', status: state });
    updateUi();
  }
}

async function applyControl(body = {}) {
  if (typeof body.mirror === 'boolean') state.mirror = body.mirror;
  if (Number.isInteger(body.rotationOverride) && [-1, 0, 90, 180, 270].includes(body.rotationOverride)) {
    state.rotationOverride = body.rotationOverride;
    state.rotation = computeAutoRotation();
  }
  if (body.quality && ['eco', 'balanced', 'studio'].includes(body.quality)) {
    state.quality = body.quality;
    if (streaming && videoEncoder && !reconfiguringEncoder) {
      reconfiguringEncoder = true;
      try { await setupVideoEncoder(state.width, state.height, state.targetFps); forceKeyFrame = true; }
      finally { reconfiguringEncoder = false; }
    }
  }
  if (typeof body.zoom === 'number' && videoTrack?.applyConstraints) {
    state.zoom = body.zoom;
    $('zoomRange').value = String(body.zoom);
    $('zoomLabel').textContent = `${body.zoom.toFixed(1)}×`;
    try { await videoTrack.applyConstraints({ advanced: [{ zoom: body.zoom }] }); } catch {}
  }
  if (typeof body.torch === 'boolean' && videoTrack?.applyConstraints) {
    state.torch = body.torch;
    try { await videoTrack.applyConstraints({ advanced: [{ torch: body.torch }] }); } catch {}
  }
  if (videoTrack?.applyConstraints) {
    const caps = videoTrack.getCapabilities ? (videoTrack.getCapabilities() || {}) : {};
    if (body.autofocus === true || (typeof body.focusDistance === 'number' && body.focusDistance < 0)) {
      state.manualFocus = false;
      state.autofocus = true;
      try { await videoTrack.applyConstraints({ advanced: [{ focusMode: 'continuous' }] }); } catch {}
    } else if (typeof body.focusDistance === 'number' && body.focusDistance >= 0 && caps.focusDistance) {
      const clamped = Math.max(caps.focusDistance.min, Math.min(caps.focusDistance.max, body.focusDistance));
      state.manualFocus = true;
      state.autofocus = false;
      state.focusDistance = clamped;
      try { await videoTrack.applyConstraints({ advanced: [{ focusMode: 'manual', focusDistance: clamped }] }); } catch {}
    }
    if (typeof body.iso === 'number' && caps.iso) {
      const clamped = Math.max(caps.iso.min, Math.min(caps.iso.max, body.iso));
      state.manualExposure = true;
      state.iso = clamped;
      try { await videoTrack.applyConstraints({ advanced: [{ exposureMode: 'manual', iso: clamped }] }); } catch {}
    }
    if (typeof body.shutterNs === 'number' && caps.exposureTime) {
      const ms100 = body.shutterNs / 100000; // W3C ImageCapture exposureTime is in 100us units
      const clamped = Math.max(caps.exposureTime.min, Math.min(caps.exposureTime.max, ms100));
      state.manualExposure = true;
      state.shutterNs = body.shutterNs;
      try { await videoTrack.applyConstraints({ advanced: [{ exposureMode: 'manual', exposureTime: clamped }] }); } catch {}
    }
    if (typeof body.manualExposure === 'boolean') {
      state.manualExposure = body.manualExposure;
      try { await videoTrack.applyConstraints({ advanced: [{ exposureMode: body.manualExposure ? 'manual' : 'continuous' }] }); } catch {}
    }
    if (typeof body.awbLock === 'boolean') {
      state.awbLock = body.awbLock;
      try { await videoTrack.applyConstraints({ advanced: [{ whiteBalanceMode: body.awbLock ? 'manual' : 'continuous' }] }); } catch {}
    }
    if (typeof body.lockAll === 'boolean') {
      state.manualFocus = body.lockAll && !!caps.focusDistance;
      state.manualExposure = body.lockAll && !!caps.iso;
      state.awbLock = body.lockAll;
      const adv = {};
      if (caps.focusMode) adv.focusMode = body.lockAll ? 'manual' : 'continuous';
      if (caps.exposureMode) adv.exposureMode = body.lockAll ? 'manual' : 'continuous';
      if (caps.whiteBalanceMode) adv.whiteBalanceMode = body.lockAll ? 'manual' : 'continuous';
      if (Object.keys(adv).length) { try { await videoTrack.applyConstraints({ advanced: [adv] }); } catch {} }
    }
  }
  sendJson({ type: 'status', status: state });
  updateUi();
}

async function handleCommand(msg) {
  const { id, endpoint, body = {} } = msg;
  try {
    let result = state;
    if (endpoint === '/start') {
      await startStream(body.cameraId, body.mode);
      result = state;
    } else if (endpoint === '/stop') {
      await stopStream(false);
      result = state;
    } else if (endpoint === '/control') {
      await applyControl(body);
      result = state;
    } else if (endpoint === '/audio') {
      const prevOff = state.audioDevice === 'off';
      state.audioDevice = body.device || 'default';
      state.audioMode = body.mode || 'voice';
      state.audioChannels = body.channels === 2 ? 2 : 1;
      if (streaming && (prevOff !== (state.audioDevice === 'off'))) {
        await startStream(state.cameraId, state.mode);
      } else if (streaming) {
        await setupAudioCapture();
      }
      sendJson({ type: 'status', status: state });
      updateUi();
      result = { device: state.audioDevice, mode: state.audioMode, channels: state.audioChannels };
    } else if (endpoint === '/keyframe') {
      forceKeyFrame = true;
      return;
    }
    if (id) sendJson({ type: 'reply', id, result });
  } catch (e) {
    if (id) sendJson({ type: 'reply', id, error: e?.message || String(e) });
  }
}

function connectWs() {
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  ws = new WebSocket(`${proto}//${location.host}/ios-ws?t=${encodeURIComponent(token)}`);
  ws.binaryType = 'arraybuffer';
  ws.addEventListener('open', () => {
    $('connState').textContent = t('Connected to Windows PC', 'Csatlakozva a PC-hez');
    sendJson({
      type: 'hello',
      cameras: cameraCatalog,
      audioDevices: [{ id: 'default', label: t('iPhone microphone', 'iPhone mikrofon') }, { id: 'off', label: t('Off', 'Kikapcsolva') }],
      status: state
    });
    if (streaming) forceKeyFrame = true;
  });
  ws.addEventListener('message', ev => {
    if (typeof ev.data !== 'string') return;
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === 'cmd') handleCommand(msg);
    } catch {}
  });
  ws.addEventListener('close', () => {
    $('connState').textContent = t('Reconnecting to PC…', 'Újracsatlakozás a PC-hez…');
    clearTimeout(reconnectTimer);
    reconnectTimer = setTimeout(connectWs, 1500);
  });
  ws.addEventListener('error', () => {});
}

// Wire controls
$('startBtn').addEventListener('click', () => {
  if (streaming) stopStream(false);
  else {
    requestMotionPermission();
    startStream();
  }
});
screen?.orientation?.addEventListener?.('change', syncRotation);
window.addEventListener('orientationchange', syncRotation);
$('lensSelect').addEventListener('change', () => { state.cameraId = $('lensSelect').value; if (streaming) startStream(); });
$('modeSelect').addEventListener('change', () => { state.mode = $('modeSelect').value; if (streaming) startStream(); });
$('qualitySelect').addEventListener('change', () => applyControl({ quality: $('qualitySelect').value }));
$('mirrorToggle').addEventListener('change', () => applyControl({ mirror: $('mirrorToggle').checked }));
$('torchToggle').addEventListener('change', () => applyControl({ torch: $('torchToggle').checked }));
$('micToggle').addEventListener('change', async () => {
  state.audioDevice = $('micToggle').checked ? 'default' : 'off';
  if (streaming) await startStream(state.cameraId, state.mode);
  else { sendJson({ type: 'status', status: state }); updateUi(); }
});
$('zoomRange').addEventListener('input', () => applyControl({ zoom: Number($('zoomRange').value) }));
let rotateHoldTimer = null;
$('rotateBtn').addEventListener('pointerdown', () => {
  clearTimeout(rotateHoldTimer);
  rotateHoldTimer = setTimeout(() => { rotateHoldTimer = 'fired'; applyControl({ rotationOverride: -1 }); }, 600);
});
$('rotateBtn').addEventListener('pointerup', () => {
  if (rotateHoldTimer === 'fired') { rotateHoldTimer = null; return; }
  clearTimeout(rotateHoldTimer);
  rotateHoldTimer = null;
});
$('rotateBtn').addEventListener('click', () => {
  if (rotateHoldTimer === 'fired') return;
  const cur = state.rotationOverride < 0 ? state.rotation : state.rotationOverride;
  applyControl({ rotationOverride: (cur + 90) % 360 });
});
$('flipBtn').addEventListener('click', () => {
  if (cameraCatalog.length >= 2) {
    const idx = cameraCatalog.findIndex(c => c.id === state.cameraId);
    state.cameraId = cameraCatalog[(idx + 1) % cameraCatalog.length].id;
    populateLenses();
    if (streaming) startStream();
  }
});
$('langBtn').addEventListener('click', () => {
  lang = lang === 'hu' ? 'en' : 'hu';
  localStorage.setItem('dv_ios_lang', lang);
  applyLanguage();
  updateUi();
});

// OLED dim screen (hold 1s to wake)
let holdTimer = null;
$('dimBtn').addEventListener('click', () => { $('dimCover').hidden = false; });
$('dimCover').addEventListener('pointerdown', () => {
  clearTimeout(holdTimer);
  holdTimer = setTimeout(() => { $('dimCover').hidden = true; }, 800);
});
for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) {
  $('dimCover').addEventListener(ev, () => clearTimeout(holdTimer));
}

applyLanguage();
populateLenses();
updateUi();
connectWs();
