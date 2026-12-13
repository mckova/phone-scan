// node web/test/room.test.mjs : coverage, guidance gap and plan of a simulated 4 x 3 m room, 2.6 m high
import assert from 'node:assert/strict';
import { RoomTracker } from '../room.js';
const tr = new RoomTracker();
for (let i = 0; i < 400; i++) tr.add(Math.random() * 4, Math.random() * 3, 0.0); // floor first
tr.addPose(2, 1.5); tr.addPose(1.8, 1.4);
const wall = (side) => { for (let i = 0; i < 1500; i++) { const u = Math.random(), z = Math.random() * 2.6;
  const p = side === 0 ? [u * 4, 0] : side === 1 ? [4, u * 3] : side === 2 ? [u * 4, 3] : [0, u * 3]; tr.add(p[0], p[1], z); } };
wall(0); wall(1); wall(2);
let c = tr.coverage();
assert.ok(c.pct > 50 && c.pct < 90, 'three walls: ' + c.pct);
const g = tr.gapBearing(); // the missing wall is x = 0, i.e. bearing ~ pi (west)
assert.ok(Math.abs(Math.abs(g) - Math.PI) < 0.6, 'gap bearing ' + g);
wall(3);
for (let i = 0; i < 300; i++) tr.add(Math.random() * 4, Math.random() * 3, 2.6);
c = tr.coverage();
assert.ok(c.pct >= 90, 'closed room: ' + c.pct);
assert.equal(tr.gapBearing(), null);
const p = tr.plan();
assert.ok(Math.abs(p.area - 12) < 1.2, 'area ' + p.area);
assert.ok(Math.abs(p.w - 4) < 0.25 && Math.abs(p.l - 3) < 0.25, 'sides ' + p.w + ' x ' + p.l);
assert.ok(Math.abs(p.height - 2.6) < 0.1, 'height ' + p.height);
console.log('room tracker: all checks pass', { pct: c.pct, area: p.area, w: p.w, l: p.l, h: p.height });
