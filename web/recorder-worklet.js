// Passes the microphone's raw float samples to the page in blocks of 4096 frames, with the
// AudioContext frame index of the first sample, so the page knows exactly where each block sits.
class RawRecorder extends AudioWorkletProcessor {
  constructor() {
    super();
    this.block = 4096;
    this.bufs = null;
    this.n = 0;
    this.first = 0;
    this.on = true;
    this.port.onmessage = (e) => { if (e.data === 'stop') { this.flush(); this.on = false; } };
  }
  flush() {
    if (!this.bufs || !this.n) return;
    const out = this.bufs.map((b) => b.slice(0, this.n));
    this.port.postMessage({ frame: this.first, ch: out }, out.map((b) => b.buffer));
    this.n = 0;
  }
  process(inputs) {
    if (!this.on) return false;
    const inp = inputs[0];
    if (!inp || !inp.length) return true;
    if (!this.bufs || this.bufs.length !== inp.length) {
      this.flush();
      this.bufs = inp.map(() => new Float32Array(this.block));
      this.n = 0;
    }
    if (this.n === 0) this.first = currentFrame;
    const len = inp[0].length;
    for (let c = 0; c < inp.length; c++) this.bufs[c].set(inp[c], this.n);
    this.n += len;
    if (this.n + len > this.block) this.flush();
    return true;
  }
}
registerProcessor('raw-recorder', RawRecorder);
