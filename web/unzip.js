// Reads a STORED zip written by core.js zip() back into entries.
export function unzipStored(u) {
  const v = new DataView(u.buffer, u.byteOffset, u.byteLength), dec = new TextDecoder(), out = [];
  let o = 0;
  while (o + 30 <= u.length && v.getUint32(o, true) === 0x04034b50) {
    const size = v.getUint32(o + 18, true), nl = v.getUint16(o + 26, true), xl = v.getUint16(o + 28, true);
    const name = dec.decode(u.subarray(o + 30, o + 30 + nl)), start = o + 30 + nl + xl;
    out.push({ name, data: u.slice(start, start + size) });
    o = start + size;
  }
  return out;
}
