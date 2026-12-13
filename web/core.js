// Platform-free parts of the web scanner: the device's sweep schedule, sweep detection in the
// recording, 24-bit WAV, STORED zip, point voxels and the .sscan manifest pieces.
// Same numbers as android/phonecore PhoneSweeps.kt (DeviceSchedule) and space-scan core Sweep.kt.

// Phone signal (May 2026-12-12): near-inaudible 18-20 kHz chirp instead of the add-on's audible 150 Hz-15 kHz sweep.
export const SCHED = { F0: 18000, F1: 20000, SWEEP_S: 0.5, PERIOD_S: 2.0, AMBIENT_S: 10, SR: 48000, PRE_ROLL_S: 0.005, WINDOW_S: 2.0, GAP_S: 1.495 };

/** Exponential sweep, 10 ms linear fades (space-scan core Sweep.kt). */
export function sweep(sr = SCHED.SR, f0 = SCHED.F0, f1 = SCHED.F1, dur = SCHED.SWEEP_S) {
  const n = Math.round(dur * sr), r = Math.log(f1 / f0), fade = Math.round(0.01 * sr);
  const s = new Float32Array(n);
  for (let i = 0; i < n; i++) {
    const t = i / sr;
    let x = Math.sin(2 * Math.PI * f0 * dur / r * (Math.exp(t * r / dur) - 1));
    if (i < fade) x *= i / (fade - 1);
    if (i >= n - fade) x *= (n - 1 - i) / (fade - 1);
    s[i] = x;
  }
  return s;
}

/** One loop period: the sweep, then silence up to 2 s (PhoneSweeps.kt sweepPeriod, level 0.7). */
export function sweepPeriod(sr = SCHED.SR, level = 0.35) {
  const p = new Float32Array(Math.round(SCHED.PERIOD_S * sr));
  const s = sweep(sr);
  for (let i = 0; i < s.length; i++) p[i] = s[i] * level;
  return p;
}

// ---------- FFT (radix 2, in place) ----------
export function fft(re, im, inverse = false) {
  const n = re.length;
  for (let i = 1, j = 0; i < n; i++) {
    let bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) { [re[i], re[j]] = [re[j], re[i]]; [im[i], im[j]] = [im[j], im[i]]; }
  }
  for (let len = 2; len <= n; len <<= 1) {
    const ang = (inverse ? 2 : -2) * Math.PI / len, wr = Math.cos(ang), wi = Math.sin(ang);
    for (let i = 0; i < n; i += len) {
      let cr = 1, ci = 0;
      for (let k = 0; k < len / 2; k++) {
        const a = i + k, b = a + len / 2;
        const tr = re[b] * cr - im[b] * ci, ti = re[b] * ci + im[b] * cr;
        re[b] = re[a] - tr; im[b] = im[a] - ti; re[a] += tr; im[a] += ti;
        const ncr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = ncr;
      }
    }
  }
  if (inverse) for (let i = 0; i < n; i++) { re[i] /= n; im[i] /= n; }
}

const tplCache = new Map();
function template(n, sr) {
  const key = n + ':' + sr;
  if (!tplCache.has(key)) {
    const s = sweep(sr), re = new Float64Array(n), im = new Float64Array(n);
    re.set(s);
    fft(re, im);
    tplCache.set(key, { re, im, len: s.length });
  }
  return tplCache.get(key);
}

/** Where the sweep starts in x (mono float): index of the strongest match (the direct sound), and how
 * clearly it stands out (peak over the median absolute correlation). */
export function findSweep(x, sr = SCHED.SR) {
  let n = 1;
  const sl = Math.round(SCHED.SWEEP_S * sr);
  while (n < x.length + sl) n <<= 1;
  const t = template(n, sr), re = new Float64Array(n), im = new Float64Array(n);
  re.set(x);
  fft(re, im);
  for (let i = 0; i < n; i++) {
    const a = re[i], b = im[i], c = t.re[i], d = -t.im[i];
    re[i] = a * c - b * d; im[i] = a * d + b * c;
  }
  fft(re, im, true);
  const last = Math.max(1, x.length - sl + 1);
  let best = 0, bi = 0;
  const mags = new Float64Array(last);
  for (let i = 0; i < last; i++) { const v = Math.abs(re[i]); mags[i] = v; if (v > best) { best = v; bi = i; } }
  const sorted = Array.from(mags).sort((p, q) => p - q);
  const med = sorted[sorted.length >> 1] || 1e-12;
  return { index: bi, clarity: best / med };
}

// ---------- WAV, 24-bit PCM ----------
export function wav24(channels, sr) {
  const nc = channels.length, n = channels[0].length, data = n * nc * 3;
  const buf = new ArrayBuffer(44 + data), v = new DataView(buf), u = new Uint8Array(buf);
  const str = (o, s) => { for (let i = 0; i < s.length; i++) u[o + i] = s.charCodeAt(i); };
  str(0, 'RIFF'); v.setUint32(4, 36 + data, true); str(8, 'WAVE'); str(12, 'fmt ');
  v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, nc, true); v.setUint32(24, sr, true);
  v.setUint32(28, sr * nc * 3, true); v.setUint16(32, nc * 3, true); v.setUint16(34, 24, true);
  str(36, 'data'); v.setUint32(40, data, true);
  let o = 44;
  for (let i = 0; i < n; i++) for (let c = 0; c < nc; c++) {
    let s = Math.round(Math.max(-1, Math.min(1, channels[c][i])) * 8388607);
    if (s < 0) s += 0x1000000;
    u[o++] = s & 255; u[o++] = (s >> 8) & 255; u[o++] = (s >> 16) & 255;
  }
  return u;
}

export function peakDbfs(ch) {
  let p = 0;
  for (let i = 0; i < ch.length; i++) { const a = Math.abs(ch[i]); if (a > p) p = a; }
  return Math.round((p > 0 ? 20 * Math.log10(p) : -120) * 10) / 10;
}

// ---------- zip (STORED, like the iOS ZipWriter) ----------
const CRC = (() => { const t = new Uint32Array(256); for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; } return t; })();
export function crc32(u) { let c = 0xffffffff; for (let i = 0; i < u.length; i++) c = CRC[(c ^ u[i]) & 255] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; }

/** entries: [{name, data: Uint8Array}] -> Uint8Array zip (no compression; names in UTF-8). */
export function zip(entries) {
  const enc = new TextEncoder(), parts = [], central = [];
  let off = 0;
  for (const e of entries) {
    const name = enc.encode(e.name), d = e.data, crc = crc32(d);
    const h = new DataView(new ArrayBuffer(30));
    h.setUint32(0, 0x04034b50, true); h.setUint16(4, 20, true); h.setUint16(6, 0x0800, true);
    h.setUint32(14, crc, true); h.setUint32(18, d.length, true); h.setUint32(22, d.length, true); h.setUint16(26, name.length, true);
    parts.push(new Uint8Array(h.buffer), name, d);
    const c = new DataView(new ArrayBuffer(46));
    c.setUint32(0, 0x02014b50, true); c.setUint16(4, 20, true); c.setUint16(6, 20, true); c.setUint16(8, 0x0800, true);
    c.setUint32(16, crc, true); c.setUint32(20, d.length, true); c.setUint32(24, d.length, true); c.setUint16(28, name.length, true);
    c.setUint32(42, off, true);
    central.push(new Uint8Array(c.buffer), name);
    off += 30 + name.length + d.length;
  }
  const cdSize = central.reduce((s, p) => s + p.length, 0);
  const end = new DataView(new ArrayBuffer(22));
  end.setUint32(0, 0x06054b50, true); end.setUint16(8, entries.length, true); end.setUint16(10, entries.length, true);
  end.setUint32(12, cdSize, true); end.setUint32(16, off, true);
  const all = [...parts, ...central, new Uint8Array(end.buffer)];
  const out = new Uint8Array(all.reduce((s, p) => s + p.length, 0));
  let o = 0;
  for (const p of all) { out.set(p, o); o += p.length; }
  return out;
}

// ---------- geometry ----------
/** WebXR local-floor is y up, -z forward; the bundle is z up (space-scan scanformat). */
export const toZup = (x, y, z) => [x, -z, y];
/** Quaternion of the same rotation expressed in the z-up world: q' = r * q, r = +90 deg about x. */
export function quatToZup(q) {
  const s = Math.SQRT1_2, [x, y, z, w] = q; // r = (s,0,0,s)
  return [s * w + s * x, s * y - s * z, s * z + s * y, s * w - s * x];
}

/** 2 cm voxel set of fused depth points (x, y, z, confidence). */
export class Voxels {
  constructor(size = 0.02) { this.size = size; this.map = new Map(); }
  add(x, y, z, conf = 1) {
    const s = this.size, k = Math.round(x / s) + ',' + Math.round(y / s) + ',' + Math.round(z / s);
    const v = this.map.get(k);
    if (v) { v[0] += x; v[1] += y; v[2] += z; v[3] += conf; v[4]++; } else this.map.set(k, [x, y, z, conf, 1]);
  }
  get size_() { return this.map.size; }
  bytes() {
    const out = new Float32Array(this.map.size * 4);
    let i = 0;
    for (const v of this.map.values()) { const n = v[4]; out[i++] = v[0] / n; out[i++] = v[1] / n; out[i++] = v[2] / n; out[i++] = Math.min(1, v[3] / n); }
    return new Uint8Array(out.buffer);
  }
}

/** Upload order, lower first: the cloud's uploads.priority / RelayUploader.priority rule. */
export function priority(name) {
  const n = name.toLowerCase();
  if (n.includes('/sweeps/sweep_')) return 0;
  if (n.includes('/lidar/') || n.endsWith('.rec')) return 1;
  if (n.includes('ambient') || n.includes('/audio/') || n.includes('aud_')) return 3;
  if (n.includes('/video/') || n.endsWith('.mp4') || n.endsWith('.webm')) return 4;
  return 2;
}

export async function sha256Hex(u) {
  const h = new Uint8Array(await crypto.subtle.digest('SHA-256', u));
  return Array.from(h, (b) => b.toString(16).padStart(2, '0')).join('');
}
