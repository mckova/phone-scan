// Apartment scanner in the browser, room by room.
// Android Chrome: WebXR AR session (ARCore) gives phone pose, depth points and camera keyframes; the
// scanned surfaces stay drawn on the camera view, coverage and a guidance arrow come from RoomTracker.
// iPhone Safari (no WebXR) and other browsers: camera video + keyframes + motion sensors, no geometry.
// Both: near-inaudible 18-20 kHz chirps every 2 s with raw mic audio, voice notes, and the same
// .sscan bundle + chunked upload API as the native apps (upload only when a server is configured).
import { SCHED, sweepPeriod, findSweep, wav24, peakDbfs, zip, toZup, quatToZup, Voxels, priority, sha256Hex } from './core.js';
import { RoomTracker } from './room.js';

const $ = (id) => document.getElementById(id);
const enc = new TextEncoder();
const VERSION = 'web-0.2';
const SEG_S = 60;
const SPEAKER_MIC_M = 0.12;
const ROOMS = ['סלון', 'חדר שינה', 'מטבח', 'אמבטיה', 'שירותים', 'מסדרון', 'מרפסת', 'חדר עבודה', 'ממ״ד'];
const END_PCT = 90;

// ---------------- IndexedDB: heavy files wait here until the cloud verifies them ----------------
const db = new Promise((ok, bad) => {
  const r = indexedDB.open('phonescan', 1);
  r.onupgradeneeded = () => { r.result.createObjectStore('files'); r.result.createObjectStore('scans', { keyPath: 'id' }); };
  r.onsuccess = () => ok(r.result);
  r.onerror = () => bad(r.error);
});
async function idb(store, mode, fn) {
  const d = await db;
  return new Promise((ok, bad) => {
    const tx = d.transaction(store, mode), req = fn(tx.objectStore(store));
    tx.oncomplete = () => ok(req && req.result);
    tx.onerror = () => bad(tx.error);
  });
}
const putFile = (k, b) => idb('files', 'readwrite', (s) => s.put(b, k));
const getFile = (k) => idb('files', 'readonly', (s) => s.get(k));
const delFile = (k) => idb('files', 'readwrite', (s) => s.delete(k));
const putScan = (x) => idb('scans', 'readwrite', (s) => s.put(x));
const allScans = () => idb('scans', 'readonly', (s) => s.getAll());

const settings = {
  get url() { try { return localStorage.getItem('cloud_url') || ''; } catch { return ''; } },
  get token() { try { return localStorage.getItem('cloud_token') || ''; } catch { return ''; } },
  save(u, t) { localStorage.setItem('cloud_url', u.trim().replace(/\/+$/, '')); localStorage.setItem('cloud_token', t.trim()); },
};

async function detect() {
  const c = { xr: false, motion: 'DeviceMotionEvent' in window };
  try { c.xr = !!navigator.xr && await navigator.xr.isSessionSupported('immersive-ar'); } catch { c.xr = false; }
  c.mode = c.xr ? 'ar' : 'camera';
  c.ios = /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  return c;
}

// ---------------- point drawing over the camera (WebGL) ----------------
class PointLayer {
  constructor(gl) {
    this.gl = gl;
    const vs = 'attribute vec3 p;uniform mat4 vp;void main(){gl_Position=vp*vec4(p,1.0);gl_PointSize=clamp(9.0/gl_Position.w,2.0,9.0);}';
    const fs = 'precision mediump float;void main(){gl_FragColor=vec4(0.31,0.52,1.0,0.55);}';
    const sh = (t, s) => { const o = gl.createShader(t); gl.shaderSource(o, s); gl.compileShader(o); return o; };
    const pr = gl.createProgram();
    gl.attachShader(pr, sh(gl.VERTEX_SHADER, vs)); gl.attachShader(pr, sh(gl.FRAGMENT_SHADER, fs)); gl.linkProgram(pr);
    this.pr = pr; this.loc = gl.getAttribLocation(pr, 'p'); this.vp = gl.getUniformLocation(pr, 'vp');
    this.buf = gl.createBuffer(); this.cap = 0; this.n = 0; this.pending = []; this.keys = new Set();
  }
  /** Points in WebXR coordinates (y up); one per 5 cm cell so the view stays light. */
  add(x, y, z) {
    const k = Math.round(x * 20) + ',' + Math.round(y * 20) + ',' + Math.round(z * 20);
    if (this.keys.has(k)) return;
    this.keys.add(k); this.pending.push(x, y, z);
  }
  draw(view) {
    const gl = this.gl;
    gl.bindBuffer(gl.ARRAY_BUFFER, this.buf);
    if (this.pending.length) {
      const need = this.n + this.pending.length / 3;
      if (need > this.cap) {
        const old = this.data || new Float32Array(0);
        this.cap = Math.max(need, this.cap * 2, 65536);
        this.data = new Float32Array(this.cap * 3); this.data.set(old.subarray(0, this.n * 3));
        this.data.set(this.pending, this.n * 3);
        gl.bufferData(gl.ARRAY_BUFFER, this.data, gl.DYNAMIC_DRAW);
      } else {
        this.data.set(this.pending, this.n * 3);
        gl.bufferSubData(gl.ARRAY_BUFFER, this.n * 12, new Float32Array(this.pending));
      }
      this.n = need; this.pending = [];
    }
    if (!this.n) return;
    const P = view.projectionMatrix, V = view.transform.inverse.matrix, M = new Float32Array(16);
    for (let i = 0; i < 4; i++) for (let j = 0; j < 4; j++) { let s = 0; for (let k = 0; k < 4; k++) s += P[k * 4 + j] * V[i * 4 + k]; M[i * 4 + j] = s; }
    gl.useProgram(this.pr);
    gl.uniformMatrix4fv(this.vp, false, M);
    gl.enableVertexAttribArray(this.loc);
    gl.vertexAttribPointer(this.loc, 3, gl.FLOAT, false, 0, 0);
    gl.enable(gl.BLEND); gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
    gl.drawArrays(gl.POINTS, 0, this.n);
  }
}

// ---------------- one apartment scan ----------------
class Scan {
  constructor(caps, label) {
    this.caps = caps; this.label = label;
    this.id = crypto.randomUUID();
    this.utc0 = new Date().toISOString();
    this.perf0 = performance.now();
    this.traj = []; this.vox = new Voxels(0.02); this.notes = []; this.sensors = []; this.frameTimes = [];
    this.sweeps = []; this.segments = []; this.files = new Map();
    this.rooms = []; this.room = null; this.keyframes = []; this.lastKf = null;
    this.depthInfo = null; this.lastDepthT = -1; this.lastPose = null; this.yaw = 0;
  }
  t(perf = performance.now()) { return (perf - this.perf0) / 1000; }
  addFile(name, blob) { this.files.set(name, blob); putFile(this.id + '/' + name, blob); }

  startRoom(name) {
    this.room = { id: 'r' + (this.rooms.length + 1), name, t0: this.t(), tracker: new RoomTracker(), notes: 0 };
    this.rooms.push(this.room);
  }
  endRoom() {
    const r = this.room; if (!r) return null;
    r.t1 = this.t(); r.plan = r.tracker.plan(); r.cov = r.tracker.coverage().pct;
    r.sweeps = this.sweeps.filter((s) => !s.missed && s.t >= r.t0 && s.t <= r.t1).length;
    this.room = null;
    return r;
  }

  // ----- audio -----
  makeContext() {
    const C = window.AudioContext || window.webkitAudioContext;
    try { this.ctx = new C({ sampleRate: SCHED.SR, latencyHint: 'interactive' }); } catch { this.ctx = new C(); }
    this.ctx.resume?.();
  }
  async startAudio() {
    const ctx = this.ctx;
    try { if (navigator.audioSession) navigator.audioSession.type = 'play-and-record'; } catch {}
    this.stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false, channelCount: { ideal: 2 }, sampleRate: SCHED.SR }, video: false });
    const tr = this.stream.getAudioTracks()[0];
    this.audioSettings = tr.getSettings ? tr.getSettings() : {};
    await ctx.audioWorklet.addModule('recorder-worklet.js');
    const src = ctx.createMediaStreamSource(this.stream);
    this.nc = Math.max(1, Math.min(2, this.audioSettings.channelCount || src.channelCount || 1));
    const node = new AudioWorkletNode(ctx, 'raw-recorder', { numberOfInputs: 1, numberOfOutputs: 0, channelCount: this.nc, channelCountMode: 'explicit', channelInterpretation: 'discrete' });
    this.node = node; src.connect(node);
    this.sr = ctx.sampleRate; this.ring = []; this.seg = null;
    node.port.onmessage = (e) => this.onAudio(e.data);
    if (ctx.state !== 'running') await ctx.resume();
    const p = sweepPeriod(this.sr), buf = ctx.createBuffer(1, p.length, this.sr);
    buf.copyToChannel(p, 0);
    const play = ctx.createBufferSource();
    play.buffer = buf; play.loop = true; play.connect(ctx.destination);
    this.sweepCtx0 = ctx.currentTime + SCHED.AMBIENT_S;
    play.start(this.sweepCtx0);
    this.player = play; this.lat = null; this.nextK = 0;
  }
  onAudio({ frame, ch }) {
    this.ring.push({ frame, ch });
    while (this.ring.length && this.ring[this.ring.length - 1].frame - this.ring[0].frame > this.sr * 8) this.ring.shift();
    if (!this.seg) this.seg = { firstFrame: frame, blocks: [], frames: 0 };
    this.seg.blocks.push(ch); this.seg.frames += ch[0].length;
    if (this.seg.frames >= SEG_S * this.sr) this.closeSegment();
    this.cutReadySweeps(frame + ch[0].length);
  }
  closeSegment() {
    const s = this.seg; if (!s) return;
    this.seg = null;
    const n = s.frames, chans = Array.from({ length: s.blocks[0].length }, () => new Float32Array(n));
    let o = 0;
    for (const b of s.blocks) { for (let c = 0; c < chans.length; c++) chans[c].set(b[c], o); o += b[0].length; }
    const name = `media/audio/s0_seg_${String(this.segments.length + 1).padStart(4, '0')}.wav`;
    this.segments.push({ name, firstFrame: s.firstFrame, frames: n });
    this.addFile(name, new Blob([wav24(chans, this.sr)], { type: 'audio/wav' }));
  }
  frames(start, len) {
    if (!this.ring.length || this.ring[0].frame > start) return null;
    const out = Array.from({ length: this.nc }, () => new Float32Array(len));
    for (const b of this.ring) {
      const bl = b.ch[0].length, a = Math.max(start, b.frame), z = Math.min(start + len, b.frame + bl);
      if (z <= a) continue;
      for (let c = 0; c < out.length; c++) out[c].set(b.ch[c % b.ch.length].subarray(a - b.frame, z - b.frame), a - start);
    }
    return out;
  }
  cutReadySweeps(endFrame) {
    for (;;) {
      const sched = Math.round((this.sweepCtx0 + this.nextK * SCHED.PERIOD_S) * this.sr);
      const search = this.lat === null ? Math.round(1.0 * this.sr) : Math.round(0.03 * this.sr);
      const guess = sched + (this.lat ?? 0), win = Math.round(SCHED.WINDOW_S * this.sr);
      if (endFrame < guess + search + win) return;
      const k = ++this.nextK, a = guess - search, len = 2 * search + Math.round(SCHED.SWEEP_S * this.sr);
      const raw = this.frames(a, len);
      if (!raw) continue;
      const mono = new Float32Array(len);
      for (const c of raw) for (let i = 0; i < len; i++) mono[i] += c[i];
      const f = findSweep(mono, this.sr);
      const tNow = this.t();
      if (f.clarity < 8) { this.sweeps.push({ k, missed: true, t: tNow }); continue; }
      const idx = a + f.index;
      if (this.lat === null) this.lat = idx - sched;
      const w = this.frames(idx - Math.round(SCHED.PRE_ROLL_S * this.sr), win);
      if (!w) continue;
      const name = `media/sweeps/sweep_${String(k).padStart(4, '0')}.wav`;
      this.addFile(name, new Blob([wav24(w, this.sr)], { type: 'audio/wav' }));
      this.sweeps.push({ k, name, idx, t: tNow, peak: w.map(peakDbfs) });
    }
  }
  ctxToScanT(ctxT) {
    const ts = this.ctx.getOutputTimestamp ? this.ctx.getOutputTimestamp() : null;
    if (ts && ts.performanceTime) return this.t(ts.performanceTime + (ctxT - ts.contextTime) * 1000);
    return this.t(performance.now() + (ctxT - this.ctx.currentTime) * 1000);
  }

  // ----- voice notes (same mic stream; note audio is compressed, it is a label, not acoustic data) -----
  toggleNote() {
    if (this.noteRec) { this.noteRec.stop(); return false; }
    const types = ['audio/mp4', 'audio/webm;codecs=opus', 'audio/webm'];
    const mime = types.find((x) => window.MediaRecorder && MediaRecorder.isTypeSupported(x)) || '';
    const rec = new MediaRecorder(this.stream, mime ? { mimeType: mime } : {}), chunks = [];
    const pos = this.centrePoint(), t = this.t(), n = this.notes.length + 1, room = this.room;
    rec.ondataavailable = (e) => e.data.size && chunks.push(e.data);
    rec.onstop = () => {
      const name = `media/notes/n${n}.${(rec.mimeType || mime).includes('mp4') ? 'm4a' : 'webm'}`;
      this.addFile(name, new Blob(chunks, { type: rec.mimeType || mime }));
      this.notes.push({ id: 'n' + n, position: pos, kind: 'note', category: 'other', text: '', audio: name, photos: [], severity: null, t: +t.toFixed(3),
        author_role: null, author_id: null, material: null, tags: [room ? 'room:' + room.id : 'room:none'].concat(pos ? [] : ['no_position']) });
      if (room) room.notes++;
      this.noteRec = null; ui.notes();
    };
    rec.start(); this.noteRec = rec;
    return true;
  }

  // ----- camera mode (no WebXR) -----
  async startCamera(videoEl) {
    const vs = await navigator.mediaDevices.getUserMedia({ video: { facingMode: { ideal: 'environment' }, width: { ideal: 1920 }, height: { ideal: 1080 } }, audio: false });
    this.vstream = vs; videoEl.srcObject = vs; await videoEl.play().catch(() => {});
    const types = ['video/mp4;codecs=avc1', 'video/mp4', 'video/webm;codecs=vp9', 'video/webm'];
    const mime = types.find((x) => window.MediaRecorder && MediaRecorder.isTypeSupported(x)) || '';
    this.videoName = 'media/video/web.' + (mime.includes('mp4') ? 'mp4' : 'webm');
    this.videoChunks = [];
    this.rec = new MediaRecorder(vs, mime ? { mimeType: mime, videoBitsPerSecond: 6e6 } : {});
    this.rec.ondataavailable = (e) => e.data.size && this.videoChunks.push(e.data);
    this.rec.start(1000);
    const st = vs.getVideoTracks()[0].getSettings();
    this.videoSize = { width: st.width || videoEl.videoWidth, height: st.height || videoEl.videoHeight };
    if (videoEl.requestVideoFrameCallback) {
      const cb = (now, m) => { if (!this.stopped) { this.frameTimes.push(this.t(m.captureTime || m.expectedDisplayTime || now)); videoEl.requestVideoFrameCallback(cb); } };
      videoEl.requestVideoFrameCallback(cb);
    }
    this.kfTimer = setInterval(() => this.videoKeyframe(videoEl), 1000);
    this.onMotion = (e) => { const a = e.accelerationIncludingGravity || {}, r = e.rotationRate || {}; this.sensors.push({ t: +this.t(e.timeStamp).toFixed(4), type: 'motion', ax: a.x, ay: a.y, az: a.z, ra: r.alpha, rb: r.beta, rg: r.gamma }); };
    this.onOrient = (e) => this.sensors.push({ t: +this.t(e.timeStamp).toFixed(4), type: 'orientation', alpha: e.alpha, beta: e.beta, gamma: e.gamma });
    window.addEventListener('devicemotion', this.onMotion);
    window.addEventListener('deviceorientation', this.onOrient);
  }
  videoKeyframe(v) {
    if (!v.videoWidth || this.stopped) return;
    const c = document.createElement('canvas'); c.width = v.videoWidth; c.height = v.videoHeight;
    c.getContext('2d').drawImage(v, 0, 0);
    const n = this.keyframes.length + 1, t = this.t(), name = `media/keyframes/kf_${String(n).padStart(5, '0')}.jpg`;
    this.keyframes.push({ file: name, t: +t.toFixed(4), width: c.width, height: c.height, pose: null, room: this.room?.id ?? null });
    c.toBlob((b) => b && this.addFile(name, b), 'image/jpeg', 0.9);
  }

  // ----- AR mode (WebXR): pose, depth, camera keyframes -----
  async startAR(root, canvas) {
    const base = { requiredFeatures: ['local-floor'], optionalFeatures: ['depth-sensing', 'dom-overlay', 'camera-access'], domOverlay: { root } };
    let session;
    for (const fmt of [['luminance-alpha', 'float32'], ['float32'], ['unsigned-short', 'float32']]) {
      try { session = await navigator.xr.requestSession('immersive-ar', { ...base, depthSensing: { usagePreference: ['cpu-optimized'], dataFormatPreference: fmt } }); break; } catch (e) { this.xrErr = String(e); }
    }
    if (!session) session = await navigator.xr.requestSession('immersive-ar', base);
    this.xr = session;
    const gl = canvas.getContext('webgl', { xrCompatible: true, alpha: true });
    await gl.makeXRCompatible?.();
    session.updateRenderState({ baseLayer: new XRWebGLLayer(session, gl) });
    this.ref = await session.requestReferenceSpace('local-floor');
    const feats = session.enabledFeatures || [];
    this.depthOn = feats.includes('depth-sensing') || !!session.depthUsage;
    this.camOn = feats.includes('camera-access');
    this.gl = gl; this.layer = new PointLayer(gl);
    if (this.camOn && window.XRWebGLBinding) { try { this.binding = new XRWebGLBinding(session, gl); this.kfFb = gl.createFramebuffer(); } catch { this.camOn = false; } }
    const loop = (time, frame) => {
      if (this.stopped) return;
      session.requestAnimationFrame(loop);
      const lay = session.renderState.baseLayer;
      const pose = frame.getViewerPose(this.ref);
      if (pose && this.camOn) { try { this.maybeKeyframe(pose, frame, time); } catch {} }
      gl.bindFramebuffer(gl.FRAMEBUFFER, lay.framebuffer); gl.clearColor(0, 0, 0, 0); gl.clear(gl.COLOR_BUFFER_BIT | gl.DEPTH_BUFFER_BIT);
      if (!pose) { ui.tracking(false); return; }
      ui.tracking(!pose.emulatedPosition);
      const view = pose.views[0], vpt = lay.getViewport(view);
      gl.viewport(vpt.x, vpt.y, vpt.width, vpt.height);
      const t = this.t(time), p = pose.transform.position, o = pose.transform.orientation;
      const P = toZup(p.x, p.y, p.z), Q = quatToZup([o.x, o.y, o.z, o.w]);
      this.traj.push(t, P[0], P[1], P[2], Q[0], Q[1], Q[2], Q[3]);
      this.lastPose = P;
      const m = pose.transform.matrix, fz = toZup(-m[8], -m[9], -m[10]);
      this.yaw = Math.atan2(fz[1], fz[0]);
      this.room?.tracker.addPose(P[0], P[1]);
      if (this.depthOn && t - this.lastDepthT >= 0.2) {
        let di = null;
        try { di = frame.getDepthInformation(view); } catch {}
        if (di) { this.lastDepthT = t; this.fuseDepth(di, view); }
      }
      this.layer.draw(view);
    };
    session.requestAnimationFrame(loop);
    session.addEventListener('end', () => { if (!this.stopped) ui.xrEnded(); });
  }
  unprojectXR(di, view, u, v) {
    const d = di.getDepthInMeters(u, v);
    if (!(d > 0.15 && d < 6)) return null;
    const m = view.projectionMatrix, x = 2 * u - 1, y = 1 - 2 * v;
    const vx = (x + m[8]) / m[0] * d, vy = (y + m[9]) / m[5] * d, vz = -d, T = view.transform.matrix;
    return [T[0] * vx + T[4] * vy + T[8] * vz + T[12], T[1] * vx + T[5] * vy + T[9] * vz + T[13], T[2] * vx + T[6] * vy + T[10] * vz + T[14]];
  }
  fuseDepth(di, view) {
    if (!this.depthInfo) this.depthInfo = { width: di.width, height: di.height };
    const N = 48, M = 36;
    for (let j = 0; j < M; j++) for (let i = 0; i < N; i++) {
      let w = null;
      try { w = this.unprojectXR(di, view, (i + 0.5) / N, (j + 0.5) / M); } catch { w = null; }
      if (!w) continue;
      const p = toZup(w[0], w[1], w[2]);
      this.vox.add(p[0], p[1], p[2], 1);
      this.layer.add(w[0], w[1], w[2]);
      this.room?.tracker.add(p[0], p[1], p[2]);
    }
    this.lastDi = di; this.lastView = view;
  }
  /** A sharp camera image with its pose, projection and a depth grid, whenever the phone moved 15 cm or turned 12 deg. */
  maybeKeyframe(pose, frame, time) {
    const t = this.t(time), P = pose.transform.position;
    const m = pose.transform.matrix, f = [-m[8], -m[9], -m[10]], l = this.lastKf;
    if (l) {
      const moved = Math.hypot(P.x - l.p[0], P.y - l.p[1], P.z - l.p[2]), dot = f[0] * l.f[0] + f[1] * l.f[1] + f[2] * l.f[2];
      if (t - l.t < 0.4 || (moved < 0.15 && dot > Math.cos(12 * Math.PI / 180) && t - l.t < 3)) return;
    }
    if (this.kfBusy) return;
    const view = pose.views[0], cam = view.camera;
    if (!cam) return;
    const tex = this.binding.getCameraImage(cam);
    if (!tex) return;
    const gl = this.gl, w = cam.width, h = cam.height;
    gl.bindFramebuffer(gl.FRAMEBUFFER, this.kfFb);
    gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, tex, 0);
    const px = new Uint8Array(w * h * 4);
    gl.readPixels(0, 0, w, h, gl.RGBA, gl.UNSIGNED_BYTE, px);
    gl.bindFramebuffer(gl.FRAMEBUFFER, null);
    this.lastKf = { t, p: [P.x, P.y, P.z], f };
    let depth = null;
    try {
      const di = frame.getDepthInformation(view);
      if (di) { const GW = 96, GH = 72; depth = new Float32Array(GW * GH); for (let j = 0; j < GH; j++) for (let i = 0; i < GW; i++) { let d = 0; try { d = di.getDepthInMeters((i + 0.5) / GW, (j + 0.5) / GH); } catch {} depth[j * GW + i] = d; } }
    } catch {}
    const n = this.keyframes.length + 1, base = `media/keyframes/kf_${String(n).padStart(5, '0')}`;
    this.keyframes.push({ file: base + '.jpg', depth: depth ? base + '_depth96x72.f32' : null, t: +t.toFixed(4), width: w, height: h,
      view_matrix_xr: Array.from(view.transform.matrix), projection: Array.from(view.projectionMatrix), image_rows: 'top_down', room: this.room?.id ?? null });
    if (depth) this.addFile(base + '_depth96x72.f32', new Blob([depth.buffer]));
    this.kfBusy = true;
    const c = document.createElement('canvas'); c.width = w; c.height = h;
    const ctx = c.getContext('2d'), img = ctx.createImageData(w, h);
    for (let y = 0; y < h; y++) img.data.set(px.subarray((h - 1 - y) * w * 4, (h - y) * w * 4), y * w * 4); // GL rows are bottom-up
    ctx.putImageData(img, 0, 0);
    c.toBlob((b) => { if (b) this.addFile(base + '.jpg', b); this.kfBusy = false; }, 'image/jpeg', 0.92);
  }
  centrePoint() {
    if (this.lastDi) { try { const w = this.unprojectXR(this.lastDi, this.lastView, 0.5, 0.5); if (w) return toZup(w[0], w[1], w[2]); } catch {} }
    return this.lastPose;
  }

  // ----- finish: close streams, write the light bundle, list the heavy files -----
  async stop() {
    this.stopped = true;
    if (this.room) this.endRoom();
    if (this.noteRec) { this.noteRec.stop(); await new Promise((r) => setTimeout(r, 200)); }
    try { this.player?.stop(); } catch {}
    this.node?.port.postMessage('stop');
    await new Promise((r) => setTimeout(r, 300));
    this.closeSegment();
    clearInterval(this.kfTimer);
    if (this.rec && this.rec.state !== 'inactive') await new Promise((r) => { this.rec.onstop = r; this.rec.stop(); });
    this.stream?.getTracks().forEach((x) => x.stop());
    this.vstream?.getTracks().forEach((x) => x.stop());
    window.removeEventListener('devicemotion', this.onMotion);
    window.removeEventListener('deviceorientation', this.onOrient);
    try { await this.xr?.end(); } catch {}
    await new Promise((r) => setTimeout(r, 300)); // last keyframe JPEG
    if (this.videoChunks?.length) this.addFile(this.videoName, new Blob(this.videoChunks, { type: this.rec.mimeType || 'video/mp4' }));
    if (this.frameTimes.length) this.addFile('media/video/frame_times.bin', new Blob([new Float64Array(this.frameTimes)]));
    if (this.sensors.length) this.addFile('media/sensors/phone_sensors.jsonl', new Blob([this.sensors.map((s) => JSON.stringify(s)).join('\n') + '\n']));
    if (this.keyframes.length) this.addFile('media/keyframes/keyframes.jsonl', new Blob([this.keyframes.map((k) => JSON.stringify(k)).join('\n') + '\n']));
    const ok = this.sweeps.filter((s) => !s.missed), lat = this.lat ?? 0;
    const frameToT = (f) => this.ctxToScanT((f - lat) / this.sr);
    const acoustic = ok.map((s) => ({ id: 'sw' + s.k, t: +(frameToT(s.idx) + 0.25).toFixed(4), audio: s.name,
      signal: { type: 'exp_sweep', f0: SCHED.F0, f1: SCHED.F1, duration: SCHED.SWEEP_S, sample_rate: this.sr, gap: SCHED.GAP_S },
      temperature_c: 22.0, temperature_source: 'assumed', speaker_mic_m: SPEAKER_MIC_M, source: 'phone', raw_peak_dbfs: s.peak }));
    const streams = this.segments.map((g) => ({ file: g.name, t_start: +frameToT(g.firstFrame).toFixed(4), sample_rate: this.sr, channels: this.nc,
      sample_format: 'int24', frames: g.frames, stream: 0, format: 'capsules', channel_labels: null }));
    const files = [];
    for (const [name, blob] of this.files) {
      const u = new Uint8Array(await blob.arrayBuffer());
      files.push({ name, size: u.length, sha256: await sha256Hex(u), tier: name.includes('/sweeps/') ? 1 : 2 });
    }
    const st = this.audioSettings || {}, onoff = (v) => (v === false ? 'off' : v === true ? 'on' : 'unknown');
    const rooms = this.rooms.map((r) => ({ id: r.id, name: r.name, t0: +r.t0.toFixed(2), t1: +(r.t1 ?? this.t()).toFixed(2), coverage_pct: r.cov ?? null,
      area_m2: r.plan?.area ?? null, sides_m: r.plan?.w ? [r.plan.w, r.plan.l] : null, height_m: r.plan?.height ?? null,
      outline_xy: (r.plan?.hull || []).map(([x, y]) => [+x.toFixed(2), +y.toFixed(2)]) }));
    const manifest = {
      format_version: '0.1', device: navigator.userAgent,
      sensor: this.caps.mode === 'ar'
        ? { model: 'WebXR depth (ARCore)', zones: this.depthInfo ? [this.depthInfo.width, this.depthInfo.height] : [0, 0], fov_deg: [65, 50], max_range_m: 6.0 }
        : { model: 'none (browser without depth)', zones: [0, 0], fov_deg: [0, 0], max_range_m: 0 },
      frame: 'world, metres, z up',
      consent: { data_contribution: true, occupant_consent: true, recording_notice: { shown: true, t_shown: -1, text_version: 'he-2', others_present: false, others_informed: false } },
      author: { id: 'web', role: 'other' },
      clock: { utc_t0: this.utc0, source: 'phone', timebase: 'performance.now' },
      app: { name: 'phone-scan web', version: VERSION, mode: this.caps.mode, xr_error: this.xrErr || null, sweep_delay_frames: this.lat, rooms,
        keyframes: this.keyframes.length ? { index: 'media/keyframes/keyframes.jsonl', count: this.keyframes.length, frame: this.caps.mode === 'ar' ? 'webxr local-floor, y up (to z up: x, -z, y)' : 'no pose' } : null },
      audio: { source: 'phone_browser', array: 'phone_builtin', sample_rate: this.sr, channels: this.nc, format: 'capsules', sample_format: 'int24',
        noise_suppression: onoff(st.noiseSuppression), agc: onoff(st.autoGainControl), echo_cancellation: onoff(st.echoCancellation),
        unprocessed_supported: 'unknown', stereo_layout: this.nc === 2 ? 'builtin_stereo' : 'mono', capture_kind: 'phone_only', signal_band_hz: [SCHED.F0, SCHED.F1] },
      device_files: files,
    };
    if (this.videoChunks?.length) manifest.video = { file: this.videoName, t0_scan_s: this.frameTimes[0] ?? 0, clock: 'performance.now', frame_times: this.frameTimes.length ? 'media/video/frame_times.bin' : null, size: this.videoSize };
    if (this.segments.length) {
      const first = ok[0] ? (ok[0].idx - this.segments[0].firstFrame) / this.sr : this.segments[0].frames / this.sr;
      manifest.ambient_audio = this.segments[0].name;
      manifest.ambient_audio_span = [0, +Math.max(0, Math.min(SCHED.AMBIENT_S, first - 0.05)).toFixed(3)];
    }
    const json = (o) => enc.encode(JSON.stringify(o, null, 1));
    const entries = [
      { name: 'manifest.json', data: json(manifest) }, { name: 'points.bin', data: this.vox.bytes() },
      { name: 'notes.json', data: json(this.notes) }, { name: 'property.json', data: json({}) },
    ];
    if (this.traj.length) entries.push({ name: 'trajectory.bin', data: new Uint8Array(new Float64Array(this.traj).buffer) });
    if (acoustic.length) entries.push({ name: 'acoustic.json', data: json(acoustic) });
    if (streams.length) entries.push({ name: 'audio_streams.json', data: json(streams) });
    const scan = { id: this.id, label: this.label, utc0: this.utc0, mode: this.caps.mode, bundle: new Blob([zip(entries)], { type: 'application/zip' }),
      files: files.map((f) => f.name), sizes: files.reduce((a, f) => a + f.size, 0), rooms,
      sweeps: acoustic.length, notes: this.notes.length, keyframes: this.keyframes.length, seconds: +this.t().toFixed(1), cloudId: null, done: [] };
    await putScan(scan);
    try { await this.ctx?.close(); } catch {}
    return scan;
  }
}

// ---------------- cloud upload (only when a server is configured) ----------------
async function upload(scan, progress) {
  const base = settings.url, H = { authorization: 'Bearer ' + settings.token };
  if (!scan.cloudId) {
    const r = await fetch(base + '/v1/scans', { method: 'POST', headers: { ...H, 'content-type': 'application/zip' }, body: scan.bundle });
    if (!r.ok) throw new Error('השרת דחה את הסריקה (' + r.status + ')');
    scan.cloudId = (await r.json()).scan_id; await putScan(scan);
  }
  const names = scan.files.filter((n) => !scan.done.includes(n)).sort((a, b) => priority(a) - priority(b) || (a < b ? -1 : 1));
  let i = 0;
  for (const name of names) {
    const blob = await getFile(scan.id + '/' + name);
    if (!blob) continue;
    const url = base + '/v1/scans/' + scan.cloudId + '/uploads/' + name;
    let st = await (await fetch(url, { headers: H })).json(), off = st.received || 0;
    while (!st.verified && off < blob.size) {
      const r = await fetch(url + '?offset=' + off, { method: 'PUT', headers: H, body: blob.slice(off, off + 262144) });
      st = await r.json();
      if (!r.ok) { off = (st.detail && st.detail.received) ?? off; if (r.status !== 409) throw new Error('העלאה נכשלה (' + r.status + ')'); continue; }
      off = st.received;
    }
    if (st.verified) { await delFile(scan.id + '/' + name); scan.done.push(name); await putScan(scan); }
    progress(++i / names.length);
  }
  if (scan.done.length >= scan.files.length) { scan.uploaded = true; scan.bundle = null; await putScan(scan); }
}
let uploading = false;
async function uploadPending() {
  if (!settings.url || !settings.token || !navigator.onLine || uploading) return;
  uploading = true;
  try { for (const s of await allScans()) if (!s.uploaded) { try { await upload(s, (p) => ui.uploadProgress(s.id, p)); } catch (e) { ui.uploadError(s.id, e.message); } } }
  finally { uploading = false; listScans(); }
}

async function exportZip(scan) {
  const { unzipStored } = await import('./unzip.js');
  const entries = scan.bundle ? unzipStored(new Uint8Array(await scan.bundle.arrayBuffer())) : [];
  for (const name of scan.files) { const b = await getFile(scan.id + '/' + name); if (b) entries.push({ name, data: new Uint8Array(await b.arrayBuffer()) }); }
  return new Blob([zip(entries)], { type: 'application/zip' });
}

// ---------------- plans (SVG from room outlines) ----------------
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
function planSvg(rooms, big) {
  const outline = (r) => r.outline_xy || r.plan?.hull || [];
  const all = rooms.flatMap(outline);
  if (all.length < 3) return '<p class="muted" style="text-align:center">אין תוכנית: הדפדפן הזה לא מודד עומק.</p>';
  let x0 = Infinity, x1 = -Infinity, y0 = Infinity, y1 = -Infinity;
  for (const [x, y] of all) { x0 = Math.min(x0, x); x1 = Math.max(x1, x); y0 = Math.min(y0, y); y1 = Math.max(y1, y); }
  const W = 330, H = big ? 250 : 230, pad = 24, s = Math.min((W - 2 * pad) / Math.max(0.5, x1 - x0), (H - 2 * pad) / Math.max(0.5, y1 - y0));
  const X = (x) => pad + (x - x0) * s, Y = (y) => H - pad - (y - y0) * s;
  const fills = ['#dbe3ff', '#eef2ff', '#c9d5ff', '#f6f7fb'];
  const polys = rooms.map((r, i) => {
    const h = outline(r);
    if (h.length < 3) return '';
    const pts = h.map(([x, y]) => X(x).toFixed(1) + ',' + Y(y).toFixed(1)).join(' ');
    const cx = h.reduce((a, p) => a + X(p[0]), 0) / h.length, cy = h.reduce((a, p) => a + Y(p[1]), 0) / h.length;
    const area = r.area_m2 ?? r.plan?.area;
    return `<polygon points="${pts}" fill="${fills[i % 4]}" stroke="#1240e0" stroke-width="4" stroke-linejoin="round"/><text x="${cx.toFixed(1)}" y="${cy.toFixed(1)}" text-anchor="middle" font-size="${big ? 15 : 22}" font-weight="600" fill="#0b1020">${esc(big ? r.name + ' ' : '')}${area != null ? area + ' מ״ר' : ''}</text>`;
  }).join('');
  return `<svg viewBox="0 0 ${W} ${H}" role="img" aria-label="תוכנית">${polys}</svg>`;
}

// ---------------- UI ----------------
let caps, scan, hudTimer, chosenRoom = ROOMS[0];
const ui = {
  show(id) { for (const s of document.querySelectorAll('section')) s.hidden = s.id !== id; window.scrollTo(0, 0); },
  toast(t, ms = 2500) { const e = $('toast'); e.textContent = t; e.hidden = false; clearTimeout(ui.tt); ui.tt = setTimeout(() => (e.hidden = true), ms); },
  notes() { if (scan) $('f-notes').textContent = scan.notes.length + ' הערות'; },
  tracking(ok) { ui.trackOk = ok; },
  xrEnded() { if (scan && !scan.stopped) { ui.toast('מצב AR נסגר: שומרת את מה שנסרק'); finishApartment(); } },
  uploadProgress(id, p) { if (!$('summary').hidden && $('u-st').dataset.id === id) { $('u-st').textContent = 'עולה לענן'; $('u-pct').textContent = Math.round(p * 100) + '%'; $('u-bar').style.width = p * 100 + '%'; } },
  uploadError(id, m) { if ($('u-st').dataset.id === id) $('u-msg').textContent = m + '. ננסה שוב אוטומטית.'; },
};

async function home() {
  caps = caps || await detect();
  $('cap-line').textContent = caps.mode === 'ar' ? '' : (caps.ios ? 'באייפון הדפדפן לא נותן מדידת חדר (LiDAR). נשמרים וידאו, תמונות וצליל, בלי תוכנית.' : 'בדפדפן הזה אין מצב AR: נשמרים וידאו, תמונות וצליל, בלי תוכנית.');
  await listScans();
  ui.show('home');
  uploadPending();
}
async function listScans() {
  const scans = (await allScans()).sort((a, b) => (a.utc0 < b.utc0 ? 1 : -1));
  const areaOf = (s) => (s.rooms || []).reduce((b, r) => b + (r.area_m2 || 0), 0);
  const total = scans.reduce((a, s) => a + areaOf(s), 0);
  $('home-sum').textContent = scans.length ? `${scans.length} דירות${total ? ' · ' + Math.round(total) + ' מ״ר נסרקו' : ''}` : 'עוד אין סריקות';
  $('list').innerHTML = scans.length ? scans.map((s) => {
    const a = areaOf(s);
    const chip = s.uploaded ? '<span class="chip c-ok">בענן</span>' : (settings.url ? '<span class="chip c-up">ממתין להעלאה</span>' : '<span class="chip c-wait">שמור בטלפון</span>');
    return `<button type="button" class="card" style="text-align:start;color:inherit;font:inherit" data-id="${esc(s.id)}"><span class="t"><b>${esc(s.label || 'דירה')}</b><span class="muted">${new Date(s.utc0).toLocaleString('he-IL', { dateStyle: 'short', timeStyle: 'short' })} · ${(s.rooms || []).length} חדרים${a ? ' · ' + Math.round(a) + ' מ״ר' : ''}</span></span>${chip}</button>`;
  }).join('') : '<p class="muted">כאן יופיעו הדירות שסרקת.</p>';
}

function renderChips() {
  $('chips').innerHTML = ROOMS.map((r) => `<button type="button" aria-pressed="${r === chosenRoom}">${esc(r)}</button>`).join('');
}

function roomScreen() {
  const n = scan ? scan.rooms.length + 1 : 1;
  $('room-ctx').textContent = (scan?.label || 'דירה חדשה') + ' · חדר ' + n;
  $('addr-wrap').hidden = !!scan;
  $('room-finish').hidden = !scan || !scan.rooms.length;
  $('room-cancel').hidden = !!scan;
  $('cam-note').hidden = caps.mode === 'ar';
  $('cam-note').textContent = 'בטלפון הזה אין מדידת חדר בדפדפן: לא יהיו אחוזים וחץ, רק צילום וצליל.';
  if (scan) { const used = scan.rooms.map((r) => r.name); chosenRoom = ROOMS.find((r) => !used.includes(r)) || chosenRoom; }
  renderChips();
  ui.show('room');
}

async function goRoom() {
  if (!scan) {
    scan = new Scan(caps, $('addr').value.trim());
    scan.makeContext(); // inside the tap: iPhone allows sound only from a gesture
    $('room-go').disabled = true;
    try {
      if (caps.mode !== 'ar' && caps.motion && typeof DeviceMotionEvent.requestPermission === 'function') { try { await DeviceMotionEvent.requestPermission(); } catch {} }
      try { scan.wake = await navigator.wakeLock?.request('screen'); } catch {}
      if (caps.mode === 'ar') await scan.startAR($('app'), $('gl'));
      else await scan.startCamera($('cam'));
      await scan.startAudio();
    } catch (e) {
      ui.toast('לא הצלחתי להתחיל: ' + (e.message || e), 6000);
      try { scan.xr?.end(); } catch {}
      scan = null; return;
    } finally { $('room-go').disabled = false; }
    $('scan').classList.toggle('ar', caps.mode === 'ar');
    $('cam').hidden = caps.mode === 'ar';
    $('map').hidden = caps.mode !== 'ar';
  }
  scan.startRoom(chosenRoom);
  $('s-idx').textContent = 'חדר ' + scan.rooms.length;
  $('s-name').textContent = chosenRoom;
  ui.notes();
  ui.show('scan');
  clearInterval(hudTimer);
  hudTimer = setInterval(hud, 300);
}

function hud() {
  if (!scan || !scan.room) return;
  const r = scan.room, tr = r.tracker, quiet = scan.t() < SCHED.AMBIENT_S, ar = caps.mode === 'ar';
  const cov = ar ? tr.coverage() : null, pct = cov ? cov.pct : 0, roomSecs = scan.t() - r.t0;
  $('pct').textContent = ar ? pct + '%' : '—';
  $('ring').setAttribute('stroke-dasharray', `${pct * 1.83} 183`);
  const canEnd = !ar || pct >= END_PCT || roomSecs > 240;
  $('room-end').disabled = !canEnd;
  $('room-end').textContent = canEnd ? 'סיום חדר' : `סיום חדר · עוד ${END_PCT - pct}%`;
  let t1, t2, cls = '', rot = 0;
  if (quiet) { t1 = 'רגע של שקט'; t2 = `מקליטים רעש רקע (${Math.ceil(SCHED.AMBIENT_S - scan.t())})`; cls = 'quiet'; }
  else if (!ar) { t1 = 'הולכים לאט לאורך הקירות'; t2 = 'מצלמים כל קיר, רצפה ותקרה'; }
  else if (!ui.trackOk) { t1 = 'זזים לאט'; t2 = 'הטלפון מחפש את המקום. מכוונים לקיר עם פרטים.'; }
  else if (tr.floorZ() === null) { t1 = 'מכוונים מטה לרצפה'; t2 = 'ואז לקיר הראשון'; rot = 180; }
  else if (pct >= END_PCT) { t1 = 'החדר גמור'; t2 = 'לוחצים על סיום חדר'; cls = 'ok'; }
  else {
    const gb = tr.gapBearing();
    if (gb === null) { t1 = 'מכוונים לתקרה'; t2 = 'כמעט סיימנו'; }
    else {
      let d = gb - scan.yaw; while (d > Math.PI) d -= 2 * Math.PI; while (d < -Math.PI) d += 2 * Math.PI;
      const deg = d * 180 / Math.PI;
      rot = -deg; // arrow up = straight ahead; a positive world angle is to the left
      if (Math.abs(deg) < 25) { t1 = 'ממשיכים ישר'; t2 = 'סורקים את הקיר שמולך'; }
      else if (Math.abs(deg) > 140) { t1 = 'מסתובבים לאחור'; t2 = 'יש קיר מאחור שעוד לא נסרק'; }
      else if (deg > 0) { t1 = 'פונים שמאלה'; t2 = 'שם יש קיר שעוד לא נסרק'; }
      else { t1 = 'פונים ימינה'; t2 = 'שם יש קיר שעוד לא נסרק'; }
    }
  }
  $('guide').className = 'guide ' + cls; $('g1').textContent = t1; $('g2').textContent = t2;
  $('arrow').style.transform = `rotate(${rot}deg)`;
  if (ar) {
    $('f-walls').textContent = `קירות ${Math.round(cov.bins.filter(Boolean).length / 36 * 100)}%`;
    $('f-fc').textContent = `רצפה ${cov.floor ? '✓' : '…'} · תקרה ${cov.ceiling ? '✓' : '…'}`;
    drawMap(tr);
  } else { $('f-walls').textContent = 'צילום בלבד'; $('f-fc').textContent = `${scan.keyframes.length} תמונות`; }
}

function drawMap(tr) {
  const c = $('map'), g = c.getContext('2d'), W = c.width;
  g.clearRect(0, 0, W, W);
  const walls = tr.walls(2), [cx, cy] = tr.centre(), P = scan.lastPose;
  let ext = 2;
  for (const [x, y] of walls) ext = Math.max(ext, Math.abs(x - cx) + 0.3, Math.abs(y - cy) + 0.3);
  const s = (W / 2 - 14) / ext, X = (x) => W / 2 + (x - cx) * s, Y = (y) => W / 2 - (y - cy) * s;
  g.fillStyle = '#8aa6ff';
  for (const [x, y] of walls) g.fillRect(X(x) - s * 0.05, Y(y) - s * 0.05, Math.max(3, s * 0.1), Math.max(3, s * 0.1));
  const b = tr.bins();
  g.strokeStyle = '#ff7a1a'; g.lineWidth = 6; g.setLineDash([10, 8]);
  for (let i = 0; i < 36; i++) if (!b[i]) { const a0 = -Math.PI + i * Math.PI / 18; g.beginPath(); g.arc(W / 2, W / 2, W / 2 - 8, -(a0 + Math.PI / 18), -a0); g.stroke(); }
  g.setLineDash([]);
  if (P) {
    const x = X(P[0]), y = Y(P[1]), a = -scan.yaw;
    g.fillStyle = 'rgba(79,209,139,.35)'; g.beginPath(); g.moveTo(x, y); g.arc(x, y, 44, a - 0.5, a + 0.5); g.closePath(); g.fill();
    g.fillStyle = '#4fd18b'; g.strokeStyle = '#fff'; g.lineWidth = 3; g.beginPath(); g.arc(x, y, 9, 0, 7); g.fill(); g.stroke();
  }
}

function endRoom() {
  clearInterval(hudTimer);
  const r = scan.endRoom(), p = r.plan || {};
  $('d-title').textContent = r.name + ' גמור';
  const secs = Math.round(r.t1 - r.t0);
  $('d-time').textContent = `נסרק ב-${Math.floor(secs / 60)}:${String(secs % 60).padStart(2, '0')} דקות`;
  $('d-plan').innerHTML = planSvg([r], false);
  const kv = caps.mode === 'ar'
    ? [['שטח', p.area != null ? p.area + ' מ״ר' : 'לא נמדד'], ['מידות', p.w ? `${p.w.toFixed(2)} × ${p.l.toFixed(2)} מ׳` : '—'], ['גובה תקרה', p.height ? p.height.toFixed(2) + ' מ׳' : '—'], ['כיסוי', r.cov + '%']]
    : [['תמונות', String(scan.keyframes.filter((k) => k.room === r.id).length)], ['מדידות צליל', String(r.sweeps)], ['הערות', String(r.notes)], ['תוכנית', 'אין בדפדפן הזה']];
  $('d-kv').innerHTML = kv.map(([a, b]) => `<div><span>${a}</span><b>${esc(b)}</b></div>`).join('');
  $('d-notes').textContent = `${r.notes} הערות · ${r.sweeps} מדידות צליל בחדר.`;
  ui.show('done');
}

async function finishApartment() {
  clearInterval(hudTimer);
  ui.show('summary');
  $('u-title').textContent = 'שומרת...';
  $('u-plan').innerHTML = ''; $('u-rooms').innerHTML = '';
  const s = await scan.stop();
  try { scan.wake?.release(); } catch {}
  scan = null;
  showSummary(s);
  uploadPending();
}

function showSummary(s) {
  const area = (s.rooms || []).reduce((a, r) => a + (r.area_m2 || 0), 0);
  $('u-name').textContent = s.label || 'דירה';
  $('u-title').textContent = (area ? Math.round(area) + ' מ״ר · ' : '') + (s.rooms || []).length + ' חדרים';
  $('u-plan').innerHTML = planSvg(s.rooms || [], true);
  $('u-rooms').innerHTML = (s.rooms || []).map((r) => `<div class="card" style="padding:10px 12px"><span class="t"><b>${esc(r.name)}</b></span><span>${r.area_m2 != null ? r.area_m2 + ' מ״ר' : ''}</span></div>`).join('')
    + `<div class="muted">${Math.max(1, Math.round(s.seconds / 60))} דקות · ${s.notes} הערות · ${s.sweeps} מדידות צליל · ${s.keyframes} תמונות</div>`;
  $('u-st').dataset.id = s.id;
  $('u-st').textContent = s.uploaded ? 'בענן' : settings.url ? 'ממתין להעלאה' : 'שמור בטלפון';
  $('u-pct').textContent = ''; $('u-bar').style.width = s.uploaded ? '100%' : '0';
  $('u-msg').textContent = s.uploaded ? 'הקבצים נמחקו מהטלפון אחרי אימות.' : settings.url ? 'ההעלאה תמשיך לבד כשיש אינטרנט.' : `הסריקה שמורה בטלפון (${(s.sizes / 1e6).toFixed(0)} MB) ותעלה לענן כשיופעל השרת.`;
}

function wire() {
  $('new').onclick = () => { scan = null; roomScreen(); };
  $('chips').onclick = (e) => { const b = e.target.closest('button'); if (!b) return; chosenRoom = b.textContent; renderChips(); };
  $('room-go').onclick = goRoom;
  $('room-cancel').onclick = home;
  $('room-finish').onclick = finishApartment;
  $('room-end').onclick = endRoom;
  $('note').onclick = () => { if (!scan) return; const on = scan.toggleNote(); $('note').classList.toggle('rec', on); $('note-l').textContent = on ? 'עצירת ההקלטה' : 'הערה קולית'; if (on) ui.toast('מקליטה הערה על מה שבמרכז המסך'); };
  $('d-next').onclick = roomScreen;
  $('d-finish').onclick = finishApartment;
  $('d-redo').onclick = () => { const r = scan.rooms.pop(); chosenRoom = r.name; goRoom(); };
  $('u-home').onclick = home;
  $('u-save').onclick = async () => {
    const id = $('u-st').dataset.id, s = (await allScans()).find((x) => x.id === id); if (!s) return;
    const a = document.createElement('a'); a.href = URL.createObjectURL(await exportZip(s)); a.download = `scan-${s.utc0.slice(0, 16).replace(/[:T]/g, '-')}.sscan.zip`;
    document.body.appendChild(a); a.click(); a.remove();
  };
  $('list').onclick = async (e) => { const c = e.target.closest('.card'); if (!c) return; const s = (await allScans()).find((x) => x.id === c.dataset.id); if (s) { ui.show('summary'); showSummary(s); } };
  $('tab-set').onclick = () => { $('url').value = settings.url; $('token').value = settings.token; ui.show('settings'); };
  $('set-back').onclick = home;
  $('save-set').onclick = () => { settings.save($('url').value, $('token').value); ui.toast('נשמר'); uploadPending(); };
  window.addEventListener('online', uploadPending);
}

wire();
home();
window.__scanner = { get scan() { return scan; }, allScans, exportZip, RoomTracker, goRoom, endRoom, finishApartment };
