// Phone-only scanner in the browser. Android Chrome: WebXR AR session gives pose + depth (ARCore).
// iPhone Safari (no WebXR) and other browsers: camera video + motion sensors, no pose or depth.
// Both: the device's sweep train from the phone speaker, raw mic audio, notes, and the same .sscan
// bundle + chunked upload API as the native apps.
import { SCHED, sweepPeriod, findSweep, wav24, peakDbfs, zip, toZup, quatToZup, Voxels, priority, sha256Hex } from './core.js';

const $ = (id) => document.getElementById(id);
const enc = new TextEncoder();
const VERSION = 'web-0.1';
const SEG_S = 60; // one raw audio WAV per minute
const SPEAKER_MIC_M = 0.12;

// ---------------- storage (IndexedDB): heavy files wait here until the cloud verifies them ----------------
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
const putFile = (key, blob) => idb('files', 'readwrite', (s) => s.put(blob, key));
const getFile = (key) => idb('files', 'readonly', (s) => s.get(key));
const delFile = (key) => idb('files', 'readwrite', (s) => s.delete(key));
const putScan = (scan) => idb('scans', 'readwrite', (s) => s.put(scan));
const allScans = () => idb('scans', 'readonly', (s) => s.getAll());
const delScan = (id) => idb('scans', 'readwrite', (s) => s.delete(id));

// ---------------- settings ----------------
const settings = {
  get url() { return localStorage.getItem('cloud_url') || ''; },
  get token() { return localStorage.getItem('cloud_token') || ''; },
  save(url, token) { localStorage.setItem('cloud_url', url.trim().replace(/\/+$/, '')); localStorage.setItem('cloud_token', token.trim()); },
};

// ---------------- what this browser can do ----------------
async function detect() {
  const c = { xr: false, depth: false, mic: !!navigator.mediaDevices?.getUserMedia, worklet: typeof AudioWorkletNode !== 'undefined', motion: 'DeviceMotionEvent' in window };
  try { c.xr = !!navigator.xr && await navigator.xr.isSessionSupported('immersive-ar'); } catch { c.xr = false; }
  c.mode = c.xr ? 'ar' : 'camera';
  c.ios = /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  return c;
}

// ---------------- one scan ----------------
class Scan {
  constructor(caps) {
    this.caps = caps;
    this.id = crypto.randomUUID();
    this.utc0 = new Date().toISOString();
    this.perf0 = performance.now();
    this.traj = [];
    this.vox = new Voxels(0.02);
    this.notes = [];
    this.sensors = [];
    this.frameTimes = [];
    this.sweeps = []; // {k, name, idx(frame in recording), t(scan s), peak[]}
    this.segments = []; // {name, firstFrame, frames}
    this.files = new Map(); // name -> Blob
    this.depthInfo = null;
    this.lastDepthT = -1;
    this.lastPose = null;
    this.noticeT = 0;
  }
  t(perf = performance.now()) { return (perf - this.perf0) / 1000; }

  // ----- audio: mic raw, speaker sweeps -----
  /** Made inside the tap that starts the scan (iPhone allows sound only from a user gesture). */
  makeContext() {
    const C = window.AudioContext || window.webkitAudioContext;
    try { this.ctx = new C({ sampleRate: SCHED.SR, latencyHint: 'interactive' }); } catch { this.ctx = new C(); }
    this.ctx.resume?.();
    return this.ctx;
  }
  async startAudio() {
    const ctx = this.ctx || this.makeContext();
    try { if (navigator.audioSession) navigator.audioSession.type = 'play-and-record'; } catch {}
    this.stream = await navigator.mediaDevices.getUserMedia({
      audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false, channelCount: { ideal: 2 }, sampleRate: SCHED.SR },
      video: false,
    });
    const tr = this.stream.getAudioTracks()[0];
    this.audioSettings = tr.getSettings ? tr.getSettings() : {};
    await ctx.audioWorklet.addModule('recorder-worklet.js');
    const src = ctx.createMediaStreamSource(this.stream);
    const nc = Math.max(1, Math.min(2, this.audioSettings.channelCount || src.channelCount || 1));
    this.nc = nc;
    const node = new AudioWorkletNode(ctx, 'raw-recorder', { numberOfInputs: 1, numberOfOutputs: 0, channelCount: nc, channelCountMode: 'explicit', channelInterpretation: 'discrete' });
    this.node = node;
    src.connect(node);
    this.sr = ctx.sampleRate;
    this.ring = []; // recent blocks {frame, ch}
    this.seg = null;
    this.recFirst = null;
    node.port.onmessage = (e) => this.onAudio(e.data);
    if (ctx.state !== 'running') await ctx.resume();
    // sweep train: loops every 2.000 s on the audio clock, first sweep after the 10 s room-noise period
    const p = sweepPeriod(this.sr, 0.7), buf = ctx.createBuffer(1, p.length, this.sr);
    buf.copyToChannel(p, 0);
    const play = ctx.createBufferSource();
    play.buffer = buf; play.loop = true; play.connect(ctx.destination);
    this.sweepCtx0 = ctx.currentTime + SCHED.AMBIENT_S;
    play.start(this.sweepCtx0);
    this.player = play;
    this.lat = null; // recording frame of the direct sound minus scheduled frame, found on the first sweep
    this.nextK = 0;
  }

  onAudio({ frame, ch }) {
    if (this.recFirst === null) this.recFirst = frame;
    this.ring.push({ frame, ch });
    while (this.ring.length && this.ring[this.ring.length - 1].frame - this.ring[0].frame > this.sr * 8) this.ring.shift();
    // continuous raw stream, one WAV per minute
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
    const out = Array.from({ length: this.nc }, () => new Float32Array(len));
    for (const b of this.ring) {
      const bl = b.ch[0].length, a = Math.max(start, b.frame), z = Math.min(start + len, b.frame + bl);
      if (z <= a) continue;
      for (let c = 0; c < out.length; c++) out[c].set(b.ch[c % b.ch.length].subarray(a - b.frame, z - b.frame), a - start);
    }
    const have = this.ring.length ? this.ring[0].frame <= start : false;
    return have ? out : null;
  }

  cutReadySweeps(endFrame) {
    for (;;) {
      const sched = Math.round((this.sweepCtx0 + this.nextK * SCHED.PERIOD_S) * this.sr);
      const search = this.lat === null ? Math.round(1.0 * this.sr) : Math.round(0.03 * this.sr);
      const guess = sched + (this.lat ?? 0);
      const win = Math.round(SCHED.WINDOW_S * this.sr);
      if (endFrame < guess + search + win) return;
      const k = ++this.nextK;
      const a = guess - search, len = 2 * search + Math.round(SCHED.SWEEP_S * this.sr);
      const raw = this.frames(a, len);
      if (!raw) continue; // fell out of the ring (should not happen)
      const mono = new Float32Array(len);
      for (const c of raw) for (let i = 0; i < len; i++) mono[i] += c[i];
      const f = findSweep(mono, this.sr);
      if (f.clarity < 8) { this.sweeps.push({ k, missed: true }); continue; }
      const idx = a + f.index;
      if (this.lat === null) this.lat = idx - sched;
      const pre = Math.round(SCHED.PRE_ROLL_S * this.sr), w = this.frames(idx - pre, win);
      if (!w) continue;
      const name = `media/sweeps/sweep_${String(k).padStart(4, '0')}.wav`;
      this.addFile(name, new Blob([wav24(w, this.sr)], { type: 'audio/wav' }));
      this.sweeps.push({ k, name, idx, sched, peak: w.map(peakDbfs), clarity: Math.round(f.clarity) });
      ui.sweeps(this.sweeps.filter((s) => !s.missed).length);
    }
  }

  ctxToScanT(ctxT) {
    // audio clock -> page clock (performance.now) -> scan seconds
    const ts = this.ctx.getOutputTimestamp ? this.ctx.getOutputTimestamp() : null;
    if (ts && ts.performanceTime) return this.t(ts.performanceTime + (ctxT - ts.contextTime) * 1000);
    return this.t(performance.now() + (ctxT - this.ctx.currentTime) * 1000);
  }

  addFile(name, blob) { this.files.set(name, blob); putFile(this.id + '/' + name, blob); }

  // ----- camera mode: video + motion sensors -----
  async startCamera(videoEl) {
    const vs = await navigator.mediaDevices.getUserMedia({ video: { facingMode: { ideal: 'environment' }, width: { ideal: 1920 }, height: { ideal: 1080 } }, audio: false });
    this.vstream = vs;
    videoEl.srcObject = vs;
    await videoEl.play().catch(() => {});
    const types = ['video/mp4;codecs=avc1', 'video/mp4', 'video/webm;codecs=vp9', 'video/webm'];
    const mime = types.find((t) => window.MediaRecorder && MediaRecorder.isTypeSupported(t)) || '';
    this.videoName = 'media/video/web.' + (mime.includes('mp4') ? 'mp4' : 'webm');
    this.videoChunks = [];
    this.rec = new MediaRecorder(vs, mime ? { mimeType: mime, videoBitsPerSecond: 6e6 } : {});
    this.rec.ondataavailable = (e) => e.data.size && this.videoChunks.push(e.data);
    this.rec.start(1000);
    const s = vs.getVideoTracks()[0].getSettings();
    this.videoSize = { width: s.width || videoEl.videoWidth, height: s.height || videoEl.videoHeight };
    if (videoEl.requestVideoFrameCallback) {
      const cb = (now, m) => { if (!this.stopped) { this.frameTimes.push(this.t(m.captureTime || m.expectedDisplayTime || now)); videoEl.requestVideoFrameCallback(cb); } };
      videoEl.requestVideoFrameCallback(cb);
    }
    this.onMotion = (e) => { const a = e.accelerationIncludingGravity || {}, r = e.rotationRate || {}; this.sensors.push({ t: +this.t(e.timeStamp).toFixed(4), type: 'motion', ax: a.x, ay: a.y, az: a.z, ra: r.alpha, rb: r.beta, rg: r.gamma }); };
    this.onOrient = (e) => this.sensors.push({ t: +this.t(e.timeStamp).toFixed(4), type: 'orientation', alpha: e.alpha, beta: e.beta, gamma: e.gamma, abs: e.absolute });
    window.addEventListener('devicemotion', this.onMotion);
    window.addEventListener('deviceorientation', this.onOrient);
  }

  // ----- AR mode (WebXR): pose + depth -----
  async startAR(overlay, canvas) {
    const base = { requiredFeatures: ['local-floor'], optionalFeatures: ['depth-sensing', 'dom-overlay', 'hit-test'], domOverlay: { root: overlay } };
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
    this.depthOn = session.enabledFeatures ? session.enabledFeatures.includes('depth-sensing') : !!session.depthUsage;
    const loop = (time, frame) => {
      if (this.stopped) return;
      session.requestAnimationFrame(loop);
      const layer = session.renderState.baseLayer;
      gl.bindFramebuffer(gl.FRAMEBUFFER, layer.framebuffer); gl.clearColor(0, 0, 0, 0); gl.clear(gl.COLOR_BUFFER_BIT);
      const pose = frame.getViewerPose(this.ref);
      if (!pose) return;
      const t = this.t(time), p = pose.transform.position, o = pose.transform.orientation;
      const P = toZup(p.x, p.y, p.z), Q = quatToZup([o.x, o.y, o.z, o.w]);
      this.traj.push(t, P[0], P[1], P[2], Q[0], Q[1], Q[2], Q[3]);
      this.lastPose = P;
      if (this.depthOn && t - this.lastDepthT >= 0.25) {
        const view = pose.views[0];
        let di = null;
        try { di = frame.getDepthInformation(view); } catch {}
        if (di) { this.lastDepthT = t; this.fuseDepth(di, view); }
      }
    };
    session.requestAnimationFrame(loop);
    session.addEventListener('end', () => { if (!this.stopped) ui.xrEnded(); });
  }

  /** Depth at normalised view (u, v) -> world point (z up), using the view's projection and pose. */
  unproject(di, view, u, v) {
    const d = di.getDepthInMeters(u, v);
    if (!(d > 0.1 && d < 8)) return null;
    const m = view.projectionMatrix, x = 2 * u - 1, y = 1 - 2 * v;
    // view-space ray through (x, y) at z = -1, scaled to the measured depth along -z
    const vx = (x + m[8]) / m[0] * d, vy = (y + m[9]) / m[5] * d, vz = -d;
    const T = view.transform.matrix;
    const wx = T[0] * vx + T[4] * vy + T[8] * vz + T[12], wy = T[1] * vx + T[5] * vy + T[9] * vz + T[13], wz = T[2] * vx + T[6] * vy + T[10] * vz + T[14];
    return toZup(wx, wy, wz);
  }

  fuseDepth(di, view) {
    if (!this.depthInfo) this.depthInfo = { width: di.width, height: di.height };
    const N = 40, M = 30;
    for (let j = 0; j < M; j++) for (let i = 0; i < N; i++) {
      let p = null;
      try { p = this.unproject(di, view, (i + 0.5) / N, (j + 0.5) / M); } catch { p = null; }
      if (p) this.vox.add(p[0], p[1], p[2], 1);
    }
    this.lastDi = di; this.lastView = view;
    ui.points(this.vox.size_);
  }

  centrePoint() {
    if (!this.lastDi) return this.lastPose;
    try { return this.unproject(this.lastDi, this.lastView, 0.5, 0.5) || this.lastPose; } catch { return this.lastPose; }
  }

  addNote(text, kind) {
    const pos = this.centrePoint();
    this.notes.push({ id: 'n' + (this.notes.length + 1), position: pos || [0, 0, 0], kind, category: 'other', text, audio: null, photos: [], severity: null,
      t: +this.t().toFixed(3), author_role: null, author_id: null, material: null, tags: pos ? [] : ['no_position'] });
  }

  // ----- stop: close streams, write the light bundle, list the heavy files -----
  async stop() {
    this.stopped = true;
    try { this.player?.stop(); } catch {}
    this.node?.port.postMessage('stop');
    await new Promise((r) => setTimeout(r, 300));
    this.closeSegment();
    this.stream?.getTracks().forEach((t) => t.stop());
    if (this.rec && this.rec.state !== 'inactive') { await new Promise((r) => { this.rec.onstop = r; this.rec.stop(); }); }
    this.vstream?.getTracks().forEach((t) => t.stop());
    window.removeEventListener('devicemotion', this.onMotion);
    window.removeEventListener('deviceorientation', this.onOrient);
    try { await this.xr?.end(); } catch {}
    if (this.videoChunks?.length) this.addFile(this.videoName, new Blob(this.videoChunks, { type: this.rec.mimeType || 'video/mp4' }));
    if (this.frameTimes.length) this.addFile('media/video/frame_times.bin', new Blob([new Float64Array(this.frameTimes)]));
    if (this.sensors.length) this.addFile('media/sensors/phone_sensors.jsonl', new Blob([this.sensors.map((s) => JSON.stringify(s)).join('\n') + '\n']));
    const endCtx = this.ctx ? this.ctx.currentTime : 0;
    const ok = this.sweeps.filter((s) => !s.missed);
    // audio frame -> scan time: frames are on the context clock, shifted by the measured input+output delay
    const lat = this.lat ?? 0;
    const frameToT = (f) => this.ctxToScanT((f - lat) / this.sr);
    const acoustic = ok.map((s) => ({ id: 'sw' + s.k, t: +(frameToT(s.idx) + 0.25).toFixed(4), audio: s.name,
      signal: { type: 'exp_sweep', f0: SCHED.F0, f1: SCHED.F1, duration: SCHED.SWEEP_S, sample_rate: this.sr, gap: SCHED.GAP_S },
      temperature_c: 22.0, temperature_source: 'assumed', speaker_mic_m: SPEAKER_MIC_M, source: 'phone', raw_peak_dbfs: s.peak }));
    const streams = this.segments.map((g) => ({ file: g.name, t_start: +frameToT(g.firstFrame).toFixed(4), sample_rate: this.sr, channels: this.nc,
      sample_format: 'int24', frames: g.frames, stream: 0, format: 'capsules', channel_labels: null }));
    await new Promise((r) => setTimeout(r, 50));
    const files = [];
    for (const [name, blob] of this.files) {
      const u = new Uint8Array(await blob.arrayBuffer());
      files.push({ name, size: u.length, sha256: await sha256Hex(u), tier: name.includes('/sweeps/') ? 1 : 2 });
    }
    const st = this.audioSettings || {};
    const onoff = (v) => (v === false ? 'off' : v === true ? 'on' : 'unknown');
    const manifest = {
      format_version: '0.1',
      device: navigator.userAgent,
      sensor: this.caps.mode === 'ar'
        ? { model: 'WebXR depth (ARCore)', zones: this.depthInfo ? [this.depthInfo.width, this.depthInfo.height] : [0, 0], fov_deg: [65, 50], max_range_m: 8.0 }
        : { model: 'none (browser without depth)', zones: [0, 0], fov_deg: [0, 0], max_range_m: 0 },
      frame: 'world, metres, z up',
      consent: { data_contribution: true, occupant_consent: true, recording_notice: { shown: true, t_shown: +this.noticeT.toFixed(3), text_version: 'he-1', others_present: false, others_informed: false } },
      author: { id: 'web', role: 'other' },
      clock: { utc_t0: this.utc0, source: 'phone', timebase: 'performance.now' },
      app: { name: 'phone-scan web', version: VERSION, mode: this.caps.mode, xr_error: this.xrErr || null, sweep_delay_frames: this.lat },
      audio: { source: 'phone_browser', array: 'phone_builtin', sample_rate: this.sr, channels: this.nc, format: 'capsules', sample_format: 'int24',
        noise_suppression: onoff(st.noiseSuppression), agc: onoff(st.autoGainControl), echo_cancellation: onoff(st.echoCancellation),
        unprocessed_supported: 'unknown', stereo_layout: this.nc === 2 ? 'builtin_stereo' : 'mono', capture_kind: 'phone_only' },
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
      { name: 'manifest.json', data: json(manifest) },
      { name: 'points.bin', data: this.vox.bytes() },
      { name: 'notes.json', data: json(this.notes) },
      { name: 'property.json', data: json({}) },
    ];
    if (this.traj.length) entries.push({ name: 'trajectory.bin', data: new Uint8Array(new Float64Array(this.traj).buffer) });
    if (acoustic.length) entries.push({ name: 'acoustic.json', data: json(acoustic) });
    if (streams.length) entries.push({ name: 'audio_streams.json', data: json(streams) });
    const bundle = new Blob([zip(entries)], { type: 'application/zip' });
    const scan = { id: this.id, utc0: this.utc0, mode: this.caps.mode, bundle, files: files.map((f) => f.name), sizes: files.reduce((a, f) => a + f.size, 0),
      sweeps: acoustic.length, missed: this.sweeps.length - ok.length, points: this.vox.size_, notes: this.notes.length, seconds: +this.t().toFixed(1), cloudId: null, done: [] };
    await putScan(scan);
    try { await this.ctx?.close(); } catch {}
    return scan;
  }
}

// ---------------- cloud upload: same API as the native apps (POST bundle, chunked PUT per file) ----------------
async function upload(scan, progress) {
  const base = settings.url, H = { authorization: 'Bearer ' + settings.token };
  if (!base || !settings.token) throw new Error('חסרים כתובת שרת או מפתח בהגדרות');
  if (!scan.cloudId) {
    const r = await fetch(base + '/v1/scans', { method: 'POST', headers: { ...H, 'content-type': 'application/zip' }, body: scan.bundle });
    if (!r.ok) throw new Error('השרת דחה את הסריקה: ' + r.status + ' ' + (await r.text()).slice(0, 200));
    scan.cloudId = (await r.json()).scan_id;
    await putScan(scan);
  }
  const names = scan.files.filter((n) => !scan.done.includes(n)).sort((a, b) => priority(a) - priority(b) || (a < b ? -1 : 1));
  const CH = 256 * 1024;
  let i = 0;
  for (const name of names) {
    const blob = await getFile(scan.id + '/' + name);
    if (!blob) continue;
    const url = base + '/v1/scans/' + scan.cloudId + '/uploads/' + name;
    let st = await (await fetch(url, { headers: H })).json();
    let off = st.received || 0;
    while (!st.verified && off < blob.size) {
      const r = await fetch(url + '?offset=' + off, { method: 'PUT', headers: H, body: blob.slice(off, off + CH) });
      st = await r.json();
      if (!r.ok) { off = (st.detail && st.detail.received) ?? off; if (r.status !== 409) throw new Error('העלאה נכשלה: ' + name + ' ' + r.status); continue; }
      off = st.received;
      progress(++i / names.length, name, off / blob.size);
    }
    if (st.verified) { await delFile(scan.id + '/' + name); scan.done.push(name); await putScan(scan); }
  }
  if (scan.done.length >= scan.files.length) await delScan(scan.id);
  return scan;
}

/** Whole scan as one zip (bundle files at the top, media/ beside them): for saving without a server. */
async function exportZip(scan) {
  const { unzipStored } = await import('./unzip.js');
  const entries = unzipStored(new Uint8Array(await scan.bundle.arrayBuffer()));
  for (const name of scan.files) {
    const b = await getFile(scan.id + '/' + name);
    if (b) entries.push({ name, data: new Uint8Array(await b.arrayBuffer()) });
  }
  return new Blob([zip(entries)], { type: 'application/zip' });
}

// ---------------- UI ----------------
let caps, scan, timer;
const ui = {
  show(id) { for (const s of document.querySelectorAll('section')) s.hidden = s.id !== id; },
  sweeps(n) { $('st-sweeps').textContent = n; },
  points(n) { $('st-points').textContent = n.toLocaleString('he-IL'); },
  xrEnded() { if (scan && !scan.stopped) finish(); },
  msg(t) { $('home-msg').textContent = t; },
};

async function home() {
  caps = await detect();
  const rows = caps.mode === 'ar'
    ? [['מיקום הטלפון ותנועה', 'כן (WebXR)', true], ['עומק', 'אם הדפדפן מאפשר (ARCore)', true], ['וידאו', 'לא בזמן מצב AR', false], ['סוויפים ומיקרופון', 'כן', true], ['טמפרטורה, לחות, תרמי', 'לא', false]]
    : [['מיקום הטלפון ותנועה', 'לא (הדפדפן לא נותן)', false], ['עומק / LiDAR', 'לא', false], ['וידאו', 'כן', true], ['סוויפים ומיקרופון', 'כן', true], ['חיישני תנועה', 'כן', true], ['טמפרטורה, לחות, תרמי', 'לא', false]];
  $('caps').innerHTML = rows.map(([a, b, ok]) => `<li class="${ok ? 'ok' : 'no'}"><span>${a}</span><b>${b}</b></li>`).join('');
  $('mode-line').textContent = caps.mode === 'ar' ? 'מצב AR: מודדים את החדר תוך כדי הליכה.' : (caps.ios ? 'באייפון הדפדפן לא נותן LiDAR ולא מיקום. נאסף אודיו, וידאו וחיישני תנועה.' : 'הדפדפן הזה לא תומך ב-AR. נאסף אודיו, וידאו וחיישני תנועה.');
  $('url').value = settings.url; $('token').value = settings.token;
  await listPending();
  ui.show('home');
}

async function listPending() {
  const scans = (await allScans()).sort((a, b) => (a.utc0 < b.utc0 ? 1 : -1));
  $('pending').innerHTML = scans.length ? scans.map((s) => `<li data-id="${s.id}"><span>${new Date(s.utc0).toLocaleString('he-IL')} · ${s.seconds} ש' · ${s.sweeps} סוויפים · ${(s.sizes / 1e6).toFixed(1)} MB</span><span><button class="ghost" data-act="up">העלאה</button><button class="ghost" data-act="save">שמירה</button></span></li>`).join('') : '<li class="muted">אין סריקות שמחכות.</li>';
}

async function start() {
  ui.show('notice');
}

async function begin() {
  ui.show('scan');
  $('scan-err').textContent = '';
  scan = new Scan(caps);
  scan.noticeT = -1;
  scan.makeContext();
  try {
    if (caps.mode !== 'ar' && caps.motion && typeof DeviceMotionEvent.requestPermission === 'function') { try { await DeviceMotionEvent.requestPermission(); await DeviceOrientationEvent.requestPermission?.(); } catch {} }
    try { scan.wake = await navigator.wakeLock?.request('screen'); } catch {}
    if (caps.mode === 'ar') await scan.startAR($('scan'), $('gl'));
    else await scan.startCamera($('cam'));
    await scan.startAudio();
  } catch (e) {
    $('scan-err').textContent = 'לא הצלחתי להתחיל: ' + (e.message || e);
    return;
  }
  $('cam').hidden = caps.mode === 'ar';
  $('scan').style.background = caps.mode === 'ar' ? 'transparent' : '#000';
  const t0 = performance.now();
  timer = setInterval(() => {
    const s = (performance.now() - t0) / 1000, amb = SCHED.AMBIENT_S - s;
    $('st-time').textContent = `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, '0')}`;
    $('hint').textContent = amb > 0 ? `שקט בבקשה: מקליטים רעש רקע (${Math.ceil(amb)})` : 'הולכים לאט לאורך הקירות. הטלפון משמיע צפצוף כל 2 שניות.';
    $('hint').className = amb > 0 ? 'hint quiet' : 'hint';
  }, 250);
}

async function finish() {
  clearInterval(timer);
  $('stop').disabled = true;
  $('hint').textContent = 'שומרת...';
  const s = await scan.stop();
  try { scan.wake?.release(); } catch {}
  $('stop').disabled = false;
  $('sum').innerHTML = [['משך', s.seconds + ' שניות'], ['סוויפים שנקלטו', s.sweeps + (s.missed ? ` (${s.missed} לא זוהו)` : '')], ['נקודות עומק', s.points.toLocaleString('he-IL')], ['הערות', s.notes], ['קבצים', s.files.length + ' · ' + (s.sizes / 1e6).toFixed(1) + ' MB']]
    .map(([a, b]) => `<li><span>${a}</span><b>${b}</b></li>`).join('');
  $('sum-id').value = s.id;
  $('up-msg').textContent = settings.url ? '' : 'אין שרת בהגדרות: אפשר לשמור את הסריקה כקובץ.';
  ui.show('done');
}

async function doUpload(id) {
  const s = (await allScans()).find((x) => x.id === id);
  if (!s) return;
  const out = $('up-msg');
  try {
    out.textContent = 'מעלה...';
    await upload(s, (p, name) => { out.textContent = `מעלה ${Math.round(p * 100)}% · ${name.split('/').pop()}`; });
    out.textContent = 'הסריקה בענן. הקבצים נמחקו מהטלפון אחרי אימות.';
  } catch (e) { out.textContent = e.message || String(e); }
  listPending();
}

async function doSave(id) {
  const s = (await allScans()).find((x) => x.id === id);
  if (!s) return;
  const blob = await exportZip(s), a = document.createElement('a');
  a.href = URL.createObjectURL(blob); a.download = `scan-${s.utc0.slice(0, 19).replace(/[:T]/g, '-')}.sscan.zip`;
  document.body.appendChild(a); a.click(); a.remove();
}

function wire() {
  $('go').onclick = start;
  $('agree').onclick = begin;
  $('cancel').onclick = () => ui.show('home');
  $('stop').onclick = finish;
  $('note').onclick = () => { $('note-dlg').hidden = false; $('note-text').value = ''; $('note-text').focus(); };
  $('note-cancel').onclick = () => { $('note-dlg').hidden = true; };
  $('note-ok').onclick = () => { const t = $('note-text').value.trim(); if (t) scan.addNote(t, $('note-kind').value); $('note-dlg').hidden = true; $('st-notes').textContent = scan.notes.length; };
  $('save-set').onclick = () => { settings.save($('url').value, $('token').value); ui.msg('נשמר.'); };
  $('up').onclick = () => doUpload($('sum-id').value);
  $('save').onclick = () => doSave($('sum-id').value);
  $('back').onclick = home;
  $('pending').onclick = (e) => { const b = e.target.closest('button'); if (!b) return; const id = b.closest('li').dataset.id; if (b.dataset.act === 'up') { ui.show('done'); $('sum').innerHTML = ''; $('sum-id').value = id; doUpload(id); } else doSave(id); };
}

wire();
home();
window.__scanner = { get scan() { return scan; }, finish, allScans, exportZip };
