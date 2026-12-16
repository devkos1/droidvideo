'use strict';

const MAGIC_ADJUST = 0x43505644; // "DVPC"

const DEFAULT_ADJUST = Object.freeze({
  brightness: 0,    // -50..50
  contrast: 0,      // -50..50
  gamma: 0,         // -50..50
  saturation: 0,    // -100..100
  temperature: 0,   // -50..50
  tint: 0,          // -50..50
  sharpness: 0,     // 0..100
  flipV: false,
  digitalZoom: 1,   // 1.0..4.0
  panX: 0,          // -100..100
  panY: 0           // -100..100
});

const clampInt = (v, min, max, fallback) => {
  const n = Number(v);
  return Number.isFinite(n) ? Math.max(min, Math.min(max, Math.round(n))) : fallback;
};

const clampNum = (v, min, max, fallback) => {
  const n = Number(v);
  return Number.isFinite(n) ? Math.max(min, Math.min(max, n)) : fallback;
};

function sanitizeAdjust(input = {}, base = DEFAULT_ADJUST) {
  const cur = { ...DEFAULT_ADJUST, ...(base || {}) };
  if (!input || typeof input !== 'object') return cur;
  if ('brightness' in input) cur.brightness = clampInt(input.brightness, -50, 50, cur.brightness);
  if ('contrast' in input) cur.contrast = clampInt(input.contrast, -50, 50, cur.contrast);
  if ('gamma' in input) cur.gamma = clampInt(input.gamma, -50, 50, cur.gamma);
  if ('saturation' in input) cur.saturation = clampInt(input.saturation, -100, 100, cur.saturation);
  if ('temperature' in input) cur.temperature = clampInt(input.temperature, -50, 50, cur.temperature);
  if ('tint' in input) cur.tint = clampInt(input.tint, -50, 50, cur.tint);
  if ('sharpness' in input) cur.sharpness = clampInt(input.sharpness, 0, 100, cur.sharpness);
  if ('flipV' in input) cur.flipV = !!input.flipV;
  if ('digitalZoom' in input) cur.digitalZoom = Math.round(clampNum(input.digitalZoom, 1, 4, cur.digitalZoom) * 100) / 100;
  if ('panX' in input) cur.panX = clampInt(input.panX, -100, 100, cur.panX);
  if ('panY' in input) cur.panY = clampInt(input.panY, -100, 100, cur.panY);
  return cur;
}

function isDefaultAdjust(adj) {
  const a = sanitizeAdjust(adj);
  return a.brightness === 0 && a.contrast === 0 && a.gamma === 0 && a.saturation === 0 &&
    a.temperature === 0 && a.tint === 0 && a.sharpness === 0 && !a.flipV &&
    a.digitalZoom <= 1 && a.panX === 0 && a.panY === 0;
}

function encodeAdjustPacket(adj) {
  const a = sanitizeAdjust(adj);
  const buf = Buffer.alloc(32 + 44);
  buf.writeUInt32LE(MAGIC_ADJUST, 0);
  buf.writeUInt32LE(44, 4);
  const fields = [
    a.brightness,
    a.contrast,
    a.gamma,
    a.saturation,
    a.temperature,
    a.tint,
    a.sharpness,
    a.flipV ? 1 : 0,
    Math.round(a.digitalZoom * 1000),
    Math.round(a.panX * 10),
    Math.round(a.panY * 10)
  ];
  fields.forEach((val, idx) => buf.writeInt32LE(val, 32 + idx * 4));
  return buf;
}

function buildFfmpegVideoFilter(adj, { width = 1920, height = 1080, rotation = 0, mirror = false } = {}) {
  const a = sanitizeAdjust(adj);
  const filters = [];
  if (rotation === 90) filters.push('transpose=1');
  else if (rotation === 180) filters.push('hflip,vflip');
  else if (rotation === 270) filters.push('transpose=2');
  if (mirror) filters.push('hflip');
  if (a.flipV) filters.push('vflip');

  const outW = rotation % 180 ? height : width;
  const outH = rotation % 180 ? width : height;
  if (a.digitalZoom > 1.001 && outW >= 64 && outH >= 64) {
    const cropW = Math.max(16, Math.floor(outW / a.digitalZoom) & ~1);
    const cropH = Math.max(16, Math.floor(outH / a.digitalZoom) & ~1);
    const maxX = Math.max(0, outW - cropW);
    const maxY = Math.max(0, outH - cropH);
    const x = Math.max(0, Math.min(maxX, Math.round(((a.panX + 100) / 200) * maxX)));
    const y = Math.max(0, Math.min(maxY, Math.round(((a.panY + 100) / 200) * maxY)));
    filters.push(`crop=${cropW}:${cropH}:${x}:${y}`, `scale=${outW}:${outH}:flags=bilinear`);
  }

  if (a.brightness !== 0 || a.contrast !== 0 || a.gamma !== 0 || a.saturation !== 0) {
    const b = (a.brightness / 125).toFixed(3);
    const c = ((100 + a.contrast) / 100).toFixed(3);
    const g = Math.pow(2, a.gamma / 50).toFixed(3);
    const s = ((100 + a.saturation) / 100).toFixed(3);
    filters.push(`eq=brightness=${b}:contrast=${c}:gamma=${g}:saturation=${s}`);
  }

  if (a.temperature !== 0 || a.tint !== 0) {
    const t = a.temperature / 100;
    const ti = a.tint / 100;
    const rs = Math.max(-0.5, Math.min(0.5, t * 0.4 + ti * 0.2)).toFixed(3);
    const gs = Math.max(-0.5, Math.min(0.5, -ti * 0.35)).toFixed(3);
    const bs = Math.max(-0.5, Math.min(0.5, -t * 0.4 + ti * 0.2)).toFixed(3);
    filters.push(`colorbalance=rm=${rs}:gm=${gs}:bm=${bs}`);
  }

  if (a.sharpness > 0) {
    const amt = (a.sharpness / 66).toFixed(2);
    filters.push(`unsharp=3:3:${amt}:3:3:0.0`);
  }

  filters.push('format=yuv420p');
  return filters.join(',');
}

module.exports = {
  MAGIC_ADJUST,
  DEFAULT_ADJUST,
  sanitizeAdjust,
  isDefaultAdjust,
  encodeAdjustPacket,
  buildFfmpegVideoFilter
};
