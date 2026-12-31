// Pictures without a screen or a graphics card: a small software renderer and PNG writer.
import { deflateSync } from "node:zlib";
import { meshOfThing } from "./fit.mjs";
import { meshOf } from "./mesh.mjs";
import * as V from "./vec.mjs";

export const VIEWS = {
  home: [-0.62, -0.72, 0.5], front: [0, -1, 0], back: [0, 1, 0], left: [-1, 0, 0], right: [1, 0, 0], top: [0, 0, 1], bottom: [0, 0, -1],
  behind: [0.62, 0.72, 0.5], under: [-0.62, -0.72, -0.5],
};
const PALETTE = ["#d9793f", "#4f86c6", "#6aa56b", "#c2a83e", "#9a6fb0", "#4fa3a5", "#c25f6b", "#8a8f98"];
const rgb = hex => [1, 3, 5].map(i => parseInt(hex.slice(i, i + 2), 16));
export const colorOf = (part, i) => part.color ?? PALETTE[i % PALETTE.length];

/** What is drawn: every placed part, spread out from the middle by `explode`. */
export function scene(model, { explode = 0, hide = [] } = {}) {
  const list = model.kind === "assembly" ? model.instances.map((i, n) => ({ id: i.id, part: i.part, pose: i.pose, color: colorOf(i.part, [...new Set(model.instances.map(x => x.part))].indexOf(i.part)), n }))
    : [{ id: model.title, part: model, pose: V.IDENTITY, color: colorOf(model, 0) }];
  const middle = x => V.apply(x.pose, V.mul(V.add(x.part.box[0], x.part.box[1]), 0.5));
  if (explode && list.length > 1) {
    const c = V.mul(list.map(middle).reduce(V.add), 1 / list.length);
    for (const x of list) x.pose = V.compose(V.shift(V.mul(V.sub(middle(x), c), explode * 1.4)), x.pose);
  }
  return list.filter(x => !hide.includes(x.id));
}

/** The side to look from first: where the objects on it are seen, not the back of the part. */
export function firstView(model) {
  const t = (model.things ?? []).find(t => t.leans);
  return t && V.dot(t.leans, V.unit(VIEWS.home)) < 0 && t.leans[1] > 0 ? "behind" : "home";
}
/** `both`: from the front and from behind, side by side. */
export function picture(model, q = {}) {
  if (!q.both) { const { width = 900, height = 700 } = q; return png(width, height, drawn(model, { ...q, view: q.view ?? firstView(model), width, height })); }
  const width = 620, height = 560, first = firstView(model), [a, b] = [first, first === "home" ? "behind" : "home"].map(view => drawn(model, { ...q, view, width, height }));
  const row = width * 3 + 1, out = Buffer.alloc((width * 6 + 1) * height);
  for (let y = 0; y < height; y++) { a.copy(out, y * (width * 6 + 1) + 1, y * row + 1, (y + 1) * row); b.copy(out, y * (width * 6 + 1) + 1 + width * 3, y * row + 1, (y + 1) * row); }
  return png(width * 2, height, out);
}
function drawn(model, { view = "home", width = 900, height = 700, explode = 0, section = null, hide = [], zoom = 1 } = {}) {
  const S = 2, W = width * S, H = height * S, items = scene(model, { explode, hide });
  const dir = V.unit(Array.isArray(view) ? view : VIEWS[view] ?? VIEWS.home);
  const right = V.unit(Math.abs(dir[2]) > 0.999 ? [1, 0, 0] : V.cross([0, 0, 1], dir)), up = V.cross(dir, right);
  const meshes = items.map(x => {
    const m = meshOf(x.part, 0.05), p = new Float64Array(m.vertices.length), n = new Float32Array(m.vertices.length);
    for (let i = 0; i < p.length; i += 3) {
      p.set(V.apply(x.pose, [m.vertices[i], m.vertices[i + 1], m.vertices[i + 2]]), i);
      n.set(V.turn(x.pose, [m.normals[i], m.normals[i + 1], m.normals[i + 2]]), i);
    }
    const l = [];
    for (let i = 0; i < m.lines.length; i += 3) l.push(V.apply(x.pose, [m.lines[i], m.lines[i + 1], m.lines[i + 2]]));
    return { p, n, t: m.triangles, l, c: rgb(x.color) };
  });
  const glass = (model.things ?? []).map(t => { const m = meshOfThing(t), p = []; for (let i = 0; i < m.vertices.length; i += 3) p.push([m.vertices[i], m.vertices[i + 1], m.vertices[i + 2]]); return { p, t: m.triangles, c: t.room ? [225, 90, 80] : [70, 80, 95] }; });
  const lo = [1e9, 1e9, 1e9], hi = [-1e9, -1e9, -1e9], axes = [right, up, dir], world = [[1e9, 1e9, 1e9], [-1e9, -1e9, -1e9]];
  for (const m of meshes) for (let i = 0; i < m.p.length; i += 3) {
    const q = [m.p[i], m.p[i + 1], m.p[i + 2]];
    axes.forEach((a, k) => { const v = V.dot(q, a); if (v < lo[k]) lo[k] = v; if (v > hi[k]) hi[k] = v; });
    for (let k = 0; k < 3; k++) { world[0][k] = Math.min(world[0][k], q[k]); world[1][k] = Math.max(world[1][k], q[k]); }
  }
  for (const g of glass) for (const q of g.p) axes.forEach((a, k) => { const v = V.dot(q, a); if (v < lo[k]) lo[k] = v; if (v > hi[k]) hi[k] = v; });
  const scale = Math.min(W / (hi[0] - lo[0] || 1), H / (hi[1] - lo[1] || 1)) * 0.86 * zoom, cx = (lo[0] + hi[0]) / 2, cy = (lo[1] + hi[1]) / 2;
  const to = q => [(V.dot(q, right) - cx) * scale + W / 2, H / 2 - (V.dot(q, up) - cy) * scale, V.dot(q, dir)];
  // The cut away half is the one nearer the viewer.
  let cut = null;
  if (section) {
    const k = "xyz".indexOf(section.axis), at = section.mm ?? world[0][k] + (world[1][k] - world[0][k]) * (section.at ?? 0.5);
    cut = { k, at, side: dir[k] > 0 ? 1 : -1 };
  }
  const color = new Float32Array(W * H * 3).fill(-1), depth = new Float32Array(W * H).fill(-1e30);
  const light = V.unit(V.add(V.add(V.mul(dir, 1), V.mul(up, 0.75)), V.mul(right, -0.45)));
  for (const m of meshes) for (let t = 0; t < m.t.length; t += 3) {
    const ids = [m.t[t] * 3, m.t[t + 1] * 3, m.t[t + 2] * 3], q = ids.map(i => [m.p[i], m.p[i + 1], m.p[i + 2]]), [a, b, c] = q.map(to);
    const area = (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0]);
    if (Math.abs(area) < 1e-9) continue;
    const back = area > 0;
    if (back && !cut) continue;
    const x0 = Math.max(0, Math.ceil(Math.min(a[0], b[0], c[0]))), x1 = Math.min(W - 1, Math.floor(Math.max(a[0], b[0], c[0])));
    const y0 = Math.max(0, Math.ceil(Math.min(a[1], b[1], c[1]))), y1 = Math.min(H - 1, Math.floor(Math.max(a[1], b[1], c[1])));
    for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) {
      const u = ((b[0] - x) * (c[1] - y) - (b[1] - y) * (c[0] - x)) / area, v = ((c[0] - x) * (a[1] - y) - (c[1] - y) * (a[0] - x)) / area, w = 1 - u - v;
      if (u < 0 || v < 0 || w < 0) continue;
      const z = u * a[2] + v * b[2] + w * c[2], i = y * W + x;
      if (z <= depth[i]) continue;
      if (cut && (u * q[0][cut.k] + v * q[1][cut.k] + w * q[2][cut.k] - cut.at) * cut.side > 0) continue;
      depth[i] = z;
      let shade;
      // Seen from inside, a closed solid is cut: painted flat, it looks like the cut face.
      if (back) shade = ((x + y) / S | 0) % 9 < 2 ? 0.62 : 0.78;
      else {
        const n = V.unit([0, 1, 2].map(k => u * m.n[ids[0] + k] + v * m.n[ids[1] + k] + w * m.n[ids[2] + k]));
        shade = 0.42 + 0.62 * Math.max(0, V.dot(n, light));
      }
      for (let k = 0; k < 3; k++) color[i * 3 + k] = Math.min(255, m.c[k] * shade + (back ? 40 : 14));
    }
  }
  // Real objects are like glass, so that the part behind them stays visible; room that must stay empty is reddish.
  for (const g of glass) for (let t = 0; t < g.t.length; t += 3) {
    const [a, b, c] = [0, 1, 2].map(k => to(g.p[g.t[t + k]])), area = (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0]);
    // In a section its far side is drawn over everything, so that it shows where it is inside the material.
    if (cut ? area < 1e-9 : area > -1e-9) continue;
    const x0 = Math.max(0, Math.ceil(Math.min(a[0], b[0], c[0]))), x1 = Math.min(W - 1, Math.floor(Math.max(a[0], b[0], c[0])));
    const y0 = Math.max(0, Math.ceil(Math.min(a[1], b[1], c[1]))), y1 = Math.min(H - 1, Math.floor(Math.max(a[1], b[1], c[1])));
    const deep = cut && [0, 1, 2].map(k => g.p[g.t[t + k]][cut.k]);
    for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) {
      const u = ((b[0] - x) * (c[1] - y) - (b[1] - y) * (c[0] - x)) / area, v = ((c[0] - x) * (a[1] - y) - (c[1] - y) * (a[0] - x)) / area, w = 1 - u - v;
      if (u < 0 || v < 0 || w < 0) continue;
      const i = y * W + x;
      if (cut) { if ((u * deep[0] + v * deep[1] + w * deep[2] - cut.at) * cut.side > 0) continue; } else if (u * a[2] + v * b[2] + w * c[2] <= depth[i]) continue;
      for (let k = 0; k < 3; k++) color[i * 3 + k] = (color[i * 3 + k] < 0 ? 240 : color[i * 3 + k]) * 0.62 + g.c[k] * 0.38;
    }
  }
  const near = 0.45 / scale * S;
  const line = (a, b, ink, over) => {
    const n = Math.ceil(Math.max(Math.abs(b[0] - a[0]), Math.abs(b[1] - a[1]))) || 1;
    for (let k = 0; k <= n; k++) {
      const x = Math.round(a[0] + (b[0] - a[0]) * k / n), y = Math.round(a[1] + (b[1] - a[1]) * k / n), z = a[2] + (b[2] - a[2]) * k / n;
      for (const [dx, dy] of [[0, 0], [1, 0], [0, 1], [1, 1]]) {
        const i = (y + dy) * W + x + dx;
        if (x + dx < 0 || x + dx >= W || y + dy < 0 || y + dy >= H || !over && z < depth[i] - near) continue;
        ink.forEach((v, c) => { color[i * 3 + c] = v; });
      }
    }
  };
  for (const m of meshes) for (let i = 0; i < m.l.length; i += 2) {
    const [p, q] = [m.l[i], m.l[i + 1]];
    if (cut && ((p[cut.k] - cut.at) * cut.side > 0 || (q[cut.k] - cut.at) * cut.side > 0)) continue;
    line(to(p), to(q), m.c.map(v => v * 0.28));
  }
  // Which way x (red), y (green) and z (blue) go.
  const o = [70 * S, H - 70 * S, 0];
  [[1, 0, 0], [0, 1, 0], [0, 0, 1]].forEach((a, k) => line(o, [o[0] + V.dot(a, right) * 45 * S, o[1] - V.dot(a, up) * 45 * S, 0], [[205, 60, 60], [50, 150, 70], [60, 95, 205]][k], true));
  const out = Buffer.alloc((width * 3 + 1) * height);
  for (let y = 0; y < height; y++) for (let x = 0; x < width; x++) for (let k = 0; k < 3; k++) {
    let sum = 0;
    for (let j = 0; j < S * S; j++) { const v = color[((y * S + (j >> 1)) * W + x * S + (j & 1)) * 3 + k]; sum += v < 0 ? 246 - 14 * y / height : v; }
    out[y * (width * 3 + 1) + 1 + x * 3 + k] = sum / (S * S);
  }
  return out;
}

const CRC = Uint32Array.from({ length: 256 }, (_, n) => { for (let k = 0; k < 8; k++) n = n & 1 ? 0xedb88320 ^ n >>> 1 : n >>> 1; return n; });
export const crc32 = b => { let c = ~0; for (const v of b) c = CRC[(c ^ v) & 255] ^ c >>> 8; return ~c >>> 0; };
function png(w, h, rows) {
  const chunk = (type, data) => {
    const b = Buffer.alloc(data.length + 12);
    b.writeUInt32BE(data.length); b.write(type, 4, "latin1"); data.copy(b, 8); b.writeUInt32BE(crc32(b.subarray(4, data.length + 8)), data.length + 8);
    return b;
  };
  const head = Buffer.alloc(13);
  head.writeUInt32BE(w); head.writeUInt32BE(h, 4); head.set([8, 2, 0, 0, 0], 8);
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk("IHDR", head), chunk("IDAT", deflateSync(rows, { level: 6 })), chunk("IEND", Buffer.alloc(0))]);
}
