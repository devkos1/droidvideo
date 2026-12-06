// Minimal, zero-dependency ISO/IEC 18004 QR Code (Byte mode, ECC-L, versions 1–6) SVG generator.
const EXP = new Uint8Array(512);
const LOG = new Uint8Array(256);
for (let i = 0, x = 1; i < 255; i++) {
  EXP[i] = x;
  EXP[i + 255] = x;
  LOG[x] = i;
  x = (x << 1) ^ (x & 0x80 ? 0x11d : 0);
}

// Version 1..6 ECC-L tables: [totalCodewords, eccPerBlock, alignmentCenters]
const VERSIONS = [
  null,
  { total: 26, ecc: 7, align: [] },
  { total: 44, ecc: 10, align: [6, 18] },
  { total: 70, ecc: 15, align: [6, 22] },
  { total: 100, ecc: 20, align: [6, 26] },
  { total: 134, ecc: 26, align: [6, 30] },
  { total: 172, ecc: 18, blocks: 2, align: [6, 34] }
];

function rsGenerator(degree) {
  let poly = [1];
  for (let i = 0; i < degree; i++) {
    const next = new Array(poly.length + 1).fill(0);
    for (let j = 0; j < poly.length; j++) {
      next[j] ^= poly[j];
      if (poly[j]) next[j + 1] ^= EXP[LOG[poly[j]] + i];
    }
    poly = next;
  }
  return poly;
}

function rsEncode(data, eccLen) {
  const gen = rsGenerator(eccLen);
  const rem = new Uint8Array(eccLen);
  for (const b of data) {
    const factor = b ^ rem[0];
    rem.copyWithin(0, 1);
    rem[eccLen - 1] = 0;
    if (factor) {
      for (let i = 0; i < eccLen; i++) {
        if (gen[i + 1]) rem[i] ^= EXP[LOG[gen[i + 1]] + LOG[factor]];
      }
    }
  }
  return rem;
}

function formatBits(mask) {
  // ECC level L = 01 (bits 14..13), mask = 3 bits (bits 12..10)
  let d = (1 << 3) | mask;
  let rem = d;
  for (let i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
  return ((d << 10) | rem) ^ 0x5412;
}

export function qrMatrix(text) {
  const bytes = new TextEncoder().encode(text);
  let ver = 0;
  for (let v = 1; v < VERSIONS.length; v++) {
    const spec = VERSIONS[v];
    const blocks = spec.blocks || 1;
    const dataCap = spec.total - spec.ecc * blocks;
    if (bytes.length + 2 <= dataCap) { ver = v; break; }
  }
  if (!ver) throw new Error('Text too long for compact QR');
  const spec = VERSIONS[ver];
  const blocks = spec.blocks || 1;
  const dataCap = spec.total - spec.ecc * blocks;
  const size = ver * 4 + 17;

  // Build data bits: mode 0100 (Byte), 8-bit length, payload, terminator, pad bytes
  const bits = [];
  const pushBits = (val, len) => { for (let i = len - 1; i >= 0; i--) bits.push((val >>> i) & 1); };
  pushBits(0b0100, 4);
  pushBits(bytes.length, 8);
  for (const b of bytes) pushBits(b, 8);
  pushBits(0, Math.min(4, dataCap * 8 - bits.length));
  while (bits.length % 8) bits.push(0);
  const data = new Uint8Array(dataCap);
  for (let i = 0; i < bits.length / 8; i++) {
    let v = 0;
    for (let j = 0; j < 8; j++) v = (v << 1) | bits[i * 8 + j];
    data[i] = v;
  }
  const pad = [0xec, 0x11];
  for (let i = bits.length / 8, p = 0; i < dataCap; i++, p ^= 1) data[i] = pad[p];

  // Split into blocks, compute ECC, interleave
  const blockLen = dataCap / blocks;
  const dataBlocks = [], eccBlocks = [];
  for (let b = 0; b < blocks; b++) {
    const slice = data.subarray(b * blockLen, (b + 1) * blockLen);
    dataBlocks.push(slice);
    eccBlocks.push(rsEncode(slice, spec.ecc));
  }
  const codewords = [];
  for (let i = 0; i < blockLen; i++) for (let b = 0; b < blocks; b++) codewords.push(dataBlocks[b][i]);
  for (let i = 0; i < spec.ecc; i++) for (let b = 0; b < blocks; b++) codewords.push(eccBlocks[b][i]);

  // Matrix & function mask
  const grid = Array.from({ length: size }, () => new Uint8Array(size));
  const fn = Array.from({ length: size }, () => new Uint8Array(size));
  const setFn = (r, c, v) => { if (r >= 0 && c >= 0 && r < size && c < size) { grid[r][c] = v ? 1 : 0; fn[r][c] = 1; } };

  // Finder patterns + separators
  for (const [fr, fc] of [[0, 0], [0, size - 7], [size - 7, 0]]) {
    for (let dr = -1; dr <= 7; dr++) {
      for (let dc = -1; dc <= 7; dc++) {
        const inside = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
        const dark = inside && (dr === 0 || dr === 6 || dc === 0 || dc === 6 || (dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4));
        setFn(fr + dr, fc + dc, dark);
      }
    }
  }
  // Timing patterns
  for (let i = 8; i < size - 8; i++) {
    setFn(6, i, (i & 1) === 0);
    setFn(i, 6, (i & 1) === 0);
  }
  // Alignment patterns
  for (const r of spec.align) {
    for (const c of spec.align) {
      if (fn[r][c]) continue;
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) {
          setFn(r + dr, c + dc, Math.max(Math.abs(dr), Math.abs(dc)) !== 1);
        }
      }
    }
  }
  // Reserve format info + dark module
  for (let i = 0; i <= 8; i++) {
    if (!fn[8][i]) setFn(8, i, 0);
    if (!fn[i][8]) setFn(i, 8, 0);
  }
  for (let i = size - 8; i < size; i++) {
    setFn(8, i, 0);
    setFn(i, 8, 0);
  }
  setFn(size - 8, 8, 1);

  // Place data bits in upward/downward 2-column zig-zag
  let bitIdx = 0;
  const totalBits = codewords.length * 8;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    const upward = ((right + 1) & 2) === 0;
    for (let step = 0; step < size; step++) {
      const r = upward ? size - 1 - step : step;
      for (let dx = 0; dx < 2; dx++) {
        const c = right - dx;
        if (fn[r][c]) continue;
        let bit = 0;
        if (bitIdx < totalBits) {
          bit = (codewords[bitIdx >> 3] >>> (7 - (bitIdx & 7))) & 1;
          bitIdx++;
        }
        grid[r][c] = bit;
      }
    }
  }

  // Pick mask 0..7 with lowest run/balance penalty
  const maskFns = [
    (r, c) => (r + c) % 2 === 0,
    (r) => r % 2 === 0,
    (_, c) => c % 3 === 0,
    (r, c) => (r + c) % 3 === 0,
    (r, c) => (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0,
    (r, c) => ((r * c) % 2) + ((r * c) % 3) === 0,
    (r, c) => (((r * c) % 2) + ((r * c) % 3)) % 2 === 0,
    (r, c) => (((r + c) % 2) + ((r * c) % 3)) % 2 === 0
  ];
  let bestGrid = null, bestScore = Infinity;
  for (let m = 0; m < 8; m++) {
    const candidate = grid.map(row => row.slice());
    for (let r = 0; r < size; r++) {
      for (let c = 0; c < size; c++) {
        if (!fn[r][c] && maskFns[m](r, c)) candidate[r][c] ^= 1;
      }
    }
    const fmt = formatBits(m);
    for (let i = 0; i <= 5; i++) candidate[8][i] = (fmt >>> (14 - i)) & 1;
    candidate[8][7] = (fmt >>> 8) & 1;
    candidate[8][8] = (fmt >>> 7) & 1;
    candidate[7][8] = (fmt >>> 6) & 1;
    for (let i = 9; i < 15; i++) candidate[14 - i][8] = (fmt >>> (14 - i)) & 1;
    for (let i = 0; i < 8; i++) candidate[8][size - 1 - i] = (fmt >>> i) & 1;
    for (let i = 8; i < 15; i++) candidate[size - 15 + i][8] = (fmt >>> i) & 1;
    // Simple penalty: runs + 2x2 blocks + dark balance
    let score = 0, dark = 0;
    for (let r = 0; r < size; r++) {
      let run = 1;
      for (let c = 0; c < size; c++) {
        dark += candidate[r][c];
        if (c > 0 && candidate[r][c] === candidate[r][c - 1]) { run++; if (run === 5) score += 3; else if (run > 5) score++; }
        else run = 1;
        if (r > 0 && c > 0 && candidate[r][c] === candidate[r - 1][c] && candidate[r][c] === candidate[r][c - 1] && candidate[r][c] === candidate[r - 1][c - 1]) score += 3;
      }
    }
    for (let c = 0; c < size; c++) {
      let run = 1;
      for (let r = 1; r < size; r++) {
        if (candidate[r][c] === candidate[r - 1][c]) { run++; if (run === 5) score += 3; else if (run > 5) score++; }
        else run = 1;
      }
    }
    score += Math.abs(Math.round((dark * 100) / (size * size)) - 50) * 2;
    if (score < bestScore) { bestScore = score; bestGrid = candidate; }
  }
  return bestGrid;
}

export function renderQrSvg(container, text, ariaLabel = 'QR code') {
  const m = qrMatrix(text);
  const quiet = 3;
  const total = m.length + quiet * 2;
  let pathData = '';
  for (let r = 0; r < m.length; r++) {
    for (let c = 0; c < m.length; c++) {
      if (m[r][c]) pathData += `M${c + quiet},${r + quiet}h1v1h-1z`;
    }
  }
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', `0 0 ${total} ${total}`);
  svg.setAttribute('role', 'img');
  svg.setAttribute('aria-label', ariaLabel);
  svg.setAttribute('shape-rendering', 'crispEdges');
  const bg = document.createElementNS(ns, 'rect');
  bg.setAttribute('width', String(total));
  bg.setAttribute('height', String(total));
  bg.setAttribute('fill', '#ffffff');
  const path = document.createElementNS(ns, 'path');
  path.setAttribute('d', pathData);
  path.setAttribute('fill', '#111316');
  svg.append(bg, path);
  container.replaceChildren(svg);
}
