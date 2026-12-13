// Lossless before/after check for the ISS runtime asset (issue #12).
// Usage: node art/scripts/compare_iss_glb.cjs <before.glb> [after.glb] [--json out.json]
// Exit 1 if the "after" asset lost geometry, material slots, slot-3 UV content or
// bound textures, or if its triangle/dimension budget changed. No dependencies.
const fs = require('fs'), path = require('path'), crypto = require('crypto');
const args = process.argv.slice(2);
const jsonIdx = args.indexOf('--json');
const jsonOut = jsonIdx >= 0 ? args.splice(jsonIdx, 2)[1] : null;
const root = path.resolve(__dirname, '../..');
const beforePath = args[0];
const afterPath = args[1] || path.join(root, 'app/src/main/assets/iss.glb');
if (!beforePath) { console.error('usage: compare_iss_glb.cjs before.glb [after.glb] [--json out]'); process.exit(2); }

function load(p) {
  const b = fs.readFileSync(p);
  if (b.toString('ascii', 0, 4) !== 'glTF') throw new Error(p + ' is not a GLB (LFS pointer?)');
  const jl = b.readUInt32LE(12);
  const json = JSON.parse(b.subarray(20, 20 + jl).toString());
  const bin = b.subarray(20 + jl + 8, 20 + jl + 8 + b.readUInt32LE(20 + jl));
  return { bytes: b.length, json, bin };
}
const COMP = { 5120: [1, Int8Array], 5121: [1, Uint8Array], 5122: [2, Int16Array], 5123: [2, Uint16Array], 5125: [4, Uint32Array], 5126: [4, Float32Array] };
const NCOMP = { SCALAR: 1, VEC2: 2, VEC3: 3, VEC4: 4 };
function read(g, idx) {
  const a = g.json.accessors[idx], bv = g.json.bufferViews[a.bufferView];
  const [size, T] = COMP[a.componentType], n = NCOMP[a.type];
  const stride = bv.byteStride || size * n, base = (bv.byteOffset || 0) + (a.byteOffset || 0);
  const out = new T(a.count * n);
  const dv = new DataView(g.bin.buffer, g.bin.byteOffset, g.bin.byteLength);
  for (let i = 0; i < a.count; i++) for (let c = 0; c < n; c++) {
    const o = base + i * stride + c * size;
    out[i * n + c] = T === Float32Array ? dv.getFloat32(o, true) : size === 4 ? dv.getUint32(o, true) : size === 2 ? (T === Int16Array ? dv.getInt16(o, true) : dv.getUint16(o, true)) : (T === Int8Array ? dv.getInt8(o) : dv.getUint8(o));
  }
  return out;
}
const q = v => Math.round(v * 1e5);
const sha = s => crypto.createHash('sha256').update(s).digest('hex').slice(0, 16);
function summarize(g) {
  const slots = g.json.materials.map((m, i) => ({
    slot: i, name: m.name, factors: JSON.stringify(m.pbrMetallicRoughness?.baseColorFactor || null),
    textures: ['baseColorTexture', 'metallicRoughnessTexture'].filter(k => m.pbrMetallicRoughness?.[k]).concat(['normalTexture', 'occlusionTexture', 'emissiveTexture'].filter(k => m[k])),
  }));
  const prims = g.json.meshes.flatMap(m => m.primitives);
  const per = prims.map(p => {
    const pos = read(g, p.attributes.POSITION), uv = p.attributes.TEXCOORD_0 !== undefined ? read(g, p.attributes.TEXCOORD_0) : null;
    const idx = p.indices !== undefined ? read(g, p.indices) : Uint32Array.from({ length: pos.length / 3 }, (_, i) => i);
    const geo = [], geoUv = [];
    for (let t = 0; t < idx.length; t += 3) {
      const corners = [0, 1, 2].map(k => { const v = idx[t + k]; return [q(pos[3 * v]), q(pos[3 * v + 1]), q(pos[3 * v + 2])].join(','); });
      const cu = uv ? [0, 1, 2].map(k => { const v = idx[t + k]; return corners[k] + '|' + q(uv[2 * v]) + ',' + q(uv[2 * v + 1]); }) : null;
      geo.push(corners.slice().sort().join(';')); if (cu) geoUv.push(cu.sort().join(';'));
    }
    geo.sort(); geoUv.sort();
    let mn = [1e9, 1e9, 1e9], mx = [-1e9, -1e9, -1e9];
    for (let i = 0; i < pos.length; i += 3) for (let c = 0; c < 3; c++) { mn[c] = Math.min(mn[c], pos[i + c]); mx[c] = Math.max(mx[c], pos[i + c]); }
    return { material: p.material, triangles: idx.length / 3, vertices: pos.length / 3, hasUv: !!uv, hasTangent: p.attributes.TANGENT !== undefined, geoHash: sha(geo.join('\n')), uvHash: uv ? sha(geoUv.join('\n')) : null, min: mn, max: mx };
  });
  const dim = [0, 1, 2].map(c => +(Math.max(...per.map(p => p.max[c])) - Math.min(...per.map(p => p.min[c]))).toFixed(4));
  return { bytes: g.bytes, images: (g.json.images || []).length, textures: (g.json.textures || []).length, slots, primitives: per, triangles: per.reduce((s, p) => s + p.triangles, 0), dimensions: dim };
}
const B = summarize(load(beforePath)), A = summarize(load(afterPath));
const failures = [];
const must = (ok, msg) => { if (!ok) failures.push(msg); };
must(A.triangles === B.triangles, `triangle count ${B.triangles} -> ${A.triangles}`);
must(JSON.stringify(A.dimensions) === JSON.stringify(B.dimensions), `dimensions ${B.dimensions} -> ${A.dimensions}`);
must(A.slots.length === B.slots.length, `material slots ${B.slots.length} -> ${A.slots.length}`);
must(A.primitives.length === B.primitives.length, `draw calls ${B.primitives.length} -> ${A.primitives.length}`);
B.slots.forEach((s, i) => {
  const a = A.slots[i]; if (!a) return;
  must(a.name === s.name, `slot ${i} name ${s.name} -> ${a.name}`);
  must(s.textures.every(t => a.textures.includes(t)), `slot ${i} lost texture binding(s): ${s.textures.filter(t => !a.textures.includes(t))}`);
});
B.primitives.forEach((p, i) => {
  const a = A.primitives[i]; if (!a) return;
  must(a.material === p.material, `primitive ${i} material ${p.material} -> ${a.material}`);
  must(a.triangles === p.triangles, `primitive ${i} triangles ${p.triangles} -> ${a.triangles}`);
  must(a.geoHash === p.geoHash, `primitive ${i} triangle geometry changed`);
  must(!p.hasUv || a.hasUv, `primitive ${i} lost UVs`);
});
// Photovoltaic slot (3) keeps its original UV layout; slots 0-2 were re-projected on purpose.
const pvB = B.primitives.find(p => p.material === 3), pvA = A.primitives.find(p => p.material === 3);
must(pvB && pvA && pvB.uvHash === pvA.uvHash, 'photovoltaic (slot 3) UV content changed');
must(A.images >= B.images, `images ${B.images} -> ${A.images}`);
const report = { before: B, after: A, ok: failures.length === 0, failures };
if (jsonOut) fs.writeFileSync(jsonOut, JSON.stringify(report, null, 2));
const row = (s) => `bytes=${s.bytes} triangles=${s.triangles} dims=${s.dimensions.join('x')} slots=${s.slots.length} images=${s.images} primitives=${s.primitives.length} vertices=${s.primitives.map(p => p.vertices).join('/')}`;
console.log('before:', row(B)); console.log('after: ', row(A));
B.primitives.forEach((p, i) => console.log(` prim ${i} slot ${p.material}: tris ${p.triangles}->${A.primitives[i]?.triangles} geo ${p.geoHash}->${A.primitives[i]?.geoHash} uv ${p.uvHash}->${A.primitives[i]?.uvHash}`));
if (failures.length) { console.error('FAIL\n' + failures.join('\n')); process.exit(1); }
console.log('OK: geometry, slots, draw calls, slot-3 UVs and texture bindings preserved');
