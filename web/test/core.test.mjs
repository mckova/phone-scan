// node web/test/core.test.mjs : sweep detection, WAV, zip round trip, z-up conversion
import assert from 'node:assert/strict';
import { sweep, findSweep, wav24, zip, crc32, quatToZup, toZup, Voxels, priority, SCHED } from '../core.js';
import { unzipStored } from '../unzip.js';

const sr = SCHED.SR, s = sweep(sr);
for (const delay of [0, 137, 4000, 30000]) {
  const x = new Float32Array(delay + s.length + 5000);
  for (let i = 0; i < x.length; i++) x[i] = (Math.random() - 0.5) * 0.01;
  for (let i = 0; i < s.length; i++) { x[delay + i] += 0.3 * s[i]; if (delay + i + 300 < x.length) x[delay + i + 300] += 0.1 * s[i]; }
  const f = findSweep(x, sr);
  assert.equal(f.index, delay, 'sweep found at ' + delay);
  assert.ok(f.clarity > 8);
}
const w = wav24([new Float32Array([0, 0.5, -0.5, 1])], sr);
assert.equal(w.length, 44 + 12);
assert.deepEqual(Array.from(w.subarray(47, 50)), [0x00, 0x00, 0x40]); // 0.5 -> round(4194303.5) = 0x400000
const e = [{ name: 'a.json', data: new TextEncoder().encode('{"x":1}') }, { name: 'media/סוויפ.bin', data: new Uint8Array([1, 2, 3]) }];
const back = unzipStored(zip(e));
assert.deepEqual(back.map((x) => x.name), e.map((x) => x.name));
assert.deepEqual(Array.from(back[1].data), [1, 2, 3]);
assert.equal(crc32(new TextEncoder().encode('123456789')), 0xcbf43926);
assert.deepEqual(toZup(1, 2, 3), [1, -3, 2]);
// identity orientation in WebXR (looking along -y_xr... i.e. -z) becomes +90 deg about x in z-up
const q = quatToZup([0, 0, 0, 1]);
assert.ok(Math.abs(q[0] - Math.SQRT1_2) < 1e-12 && Math.abs(q[3] - Math.SQRT1_2) < 1e-12);
const v = new Voxels(0.02); v.add(0, 0, 0); v.add(0.001, 0, 0); v.add(1, 0, 0);
assert.equal(v.size_, 2); assert.equal(v.bytes().length, 32);
assert.ok(priority('media/sweeps/sweep_0001.wav') < priority('media/audio/s0_seg_0001.wav'));
assert.ok(priority('media/audio/s0_seg_0001.wav') < priority('media/video/web.mp4'));
console.log('web core: all checks pass');
