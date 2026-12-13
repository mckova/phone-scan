// Live room geometry from fused depth points (z up, metres): floor/ceiling height, how much of the
// room's wall ring has been seen (36 bearings of 10 deg around the room centre), a 10 cm occupancy
// grid for the mini map, and the room's plan (area, two side lengths, ceiling height) when it ends.

export class RoomTracker {
  constructor() {
    this.cell = 0.1;
    this.grid = new Map(); // "i,j" -> count of wall-height points
    this.zs = [];
    this.n = 0;
    this.path = []; // phone positions (x, y)
  }
  addPose(x, y) {
    const p = this.path[this.path.length - 1];
    if (!p || Math.hypot(p[0] - x, p[1] - y) > 0.1) this.path.push([x, y]);
  }
  add(x, y, z) {
    this.n++;
    if (this.n % 4 === 0 && this.zs.length < 40000) this.zs.push(z);
    const f = this.floorZ();
    if (f === null || z < f + 0.4 || z > f + 2.0) return; // walls only (not floor, ceiling, low furniture tops)
    const k = Math.floor(x / this.cell) + ',' + Math.floor(y / this.cell);
    this.grid.set(k, (this.grid.get(k) || 0) + 1);
  }
  pct(q) {
    if (this.zs.length < 50) return null;
    const s = this.zs.slice().sort((a, b) => a - b);
    return s[Math.min(s.length - 1, Math.floor(q * s.length))];
  }
  floorZ() { return this.floorCache ?? (this.zs.length >= 200 ? (this.floorCache = this.pct(0.03)) : this.pct(0.03)); }
  ceilingZ() { return this.pct(0.985); }
  /** Wall cells with enough points: [x, y] centres. */
  walls(min = 3) {
    const out = [];
    for (const [k, c] of this.grid) if (c >= min) { const [i, j] = k.split(',').map(Number); out.push([(i + 0.5) * this.cell, (j + 0.5) * this.cell]); }
    return out;
  }
  centre() {
    const p = this.path;
    if (!p.length) return [0, 0];
    let x = 0, y = 0;
    for (const q of p) { x += q[0]; y += q[1]; }
    return [x / p.length, y / p.length];
  }
  /** Which of 36 bearings (10 deg each) around the room centre have wall cells. */
  bins() {
    const [cx, cy] = this.centre(), b = new Array(36).fill(false);
    for (const [x, y] of this.walls()) {
      const d = Math.hypot(x - cx, y - cy);
      if (d < 0.5 || d > 8) continue;
      let a = Math.atan2(y - cy, x - cx);
      b[((Math.floor((a + Math.PI) / (Math.PI / 18)) % 36) + 36) % 36] = true;
    }
    return b;
  }
  coverage() {
    const b = this.bins(), f = this.floorZ() !== null, c = this.ceilingZ() !== null && this.ceilingZ() - this.floorZ() > 1.8;
    const ring = b.filter(Boolean).length / 36;
    return { pct: Math.round(100 * (0.9 * ring + (f ? 0.05 : 0) + (c ? 0.05 : 0))), bins: b, floor: f, ceiling: c };
  }
  /** Bearing (radians, world) of the middle of the largest gap in the wall ring, or null when closed. */
  gapBearing() {
    const b = this.bins();
    if (b.every(Boolean)) return null;
    let best = -1, bestLen = 0;
    for (let s = 0; s < 36; s++) {
      if (b[s] || !b[(s + 35) % 36] && b.some(Boolean)) continue;
      let len = 0;
      while (len < 36 && !b[(s + len) % 36]) len++;
      if (len > bestLen) { bestLen = len; best = s; }
    }
    if (best < 0) best = 0, bestLen = 36;
    const mid = best + bestLen / 2;
    return -Math.PI + mid * (Math.PI / 18);
  }
  /** Room plan from the wall cells: convex hull area and the minimum-area rectangle's sides. */
  plan() {
    const pts = this.walls();
    const f = this.floorZ(), c = this.ceilingZ();
    const height = f !== null && c !== null ? +(c - f).toFixed(2) : null;
    if (pts.length < 8) return { area: null, w: null, l: null, height, hull: [] };
    const hull = convexHull(pts);
    let area = 0;
    for (let i = 0; i < hull.length; i++) { const [a, b] = hull[i], [p, q] = hull[(i + 1) % hull.length]; area += a * q - p * b; }
    area = Math.abs(area) / 2;
    let best = null;
    for (let i = 0; i < hull.length; i++) {
      const [a, b] = hull[i], [p, q] = hull[(i + 1) % hull.length];
      const ang = Math.atan2(q - b, p - a), co = Math.cos(-ang), si = Math.sin(-ang);
      let x0 = Infinity, x1 = -Infinity, y0 = Infinity, y1 = -Infinity;
      for (const [x, y] of hull) { const u = x * co - y * si, v = x * si + y * co; x0 = Math.min(x0, u); x1 = Math.max(x1, u); y0 = Math.min(y0, v); y1 = Math.max(y1, v); }
      const r = (x1 - x0) * (y1 - y0);
      if (!best || r < best.r) best = { r, w: x1 - x0, l: y1 - y0, ang };
    }
    const w = Math.max(best.w, best.l), l = Math.min(best.w, best.l);
    return { area: +area.toFixed(1), w: +w.toFixed(2), l: +l.toFixed(2), height, hull, angle: best.ang };
  }
}

export function convexHull(pts) {
  const p = pts.slice().sort((a, b) => a[0] - b[0] || a[1] - b[1]);
  if (p.length < 3) return p;
  const cr = (o, a, b) => (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
  const lo = [], up = [];
  for (const q of p) { while (lo.length >= 2 && cr(lo[lo.length - 2], lo[lo.length - 1], q) <= 0) lo.pop(); lo.push(q); }
  for (let i = p.length - 1; i >= 0; i--) { const q = p[i]; while (up.length >= 2 && cr(up[up.length - 2], up[up.length - 1], q) <= 0) up.pop(); up.push(q); }
  return lo.slice(0, -1).concat(up.slice(0, -1));
}
