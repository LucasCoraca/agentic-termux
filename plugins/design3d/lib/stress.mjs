// Stress by finite elements: small blocks with 8 corners and added bending modes, whose outer
// corners are moved onto the true surface. Linear and elastic.
import { Rays } from "./checks.mjs";
import { Fault, evaluate, parse, round } from "./lang.mjs";
import { material as findMaterial } from "./materials.mjs";
import { faceNames, meshOf } from "./mesh.mjs";
import { box } from "./occ.mjs";
import { Edges, Faces, Feature, Thing } from "./part.mjs";
import { TOO_EASY, about, amountOf, verdict } from "./loads.mjs";
import { meshOfThing, trianglesOf } from "./fit.mjs";
import { list } from "./testfile.mjs";
import * as V from "./vec.mjs";

const FINE = Number(process.env.DESIGN3D_CELLS || 16_000);

// ---------------------------------------------------------------- one element

function gauss() {
  const g = 1 / Math.sqrt(3), out = [];
  for (const x of [-g, g]) for (const y of [-g, g]) for (const z of [-g, g]) out.push([x, y, z]);
  return out;
}
const CORNERS = [0, 1, 2, 3, 4, 5, 6, 7].map(i => [i & 1 ? 1 : -1, i & 2 ? 1 : -1, i & 4 ? 1 : -1]);
function elastic(E, nu) {
  const l = E * nu / ((1 + nu) * (1 - 2 * nu)), m = E / (2 * (1 + nu)), D = Array.from({ length: 6 }, () => new Array(6).fill(0));
  for (let i = 0; i < 3; i++) { for (let j = 0; j < 3; j++) D[i][j] = l; D[i][i] += 2 * m; D[i + 3][i + 3] = m; }
  return D;
}
const POINTS = gauss();
/** How the 8 corner functions change along the block's own three directions, at a point of it. */
const slopes = p => CORNERS.map(c => [c[0] * (1 + p[1] * c[1]) * (1 + p[2] * c[2]) / 8, c[1] * (1 + p[0] * c[0]) * (1 + p[2] * c[2]) / 8, c[2] * (1 + p[0] * c[0]) * (1 + p[1] * c[1]) / 8]);
const SLOPES = POINTS.map(slopes), MIDDLE = slopes([0, 0, 0]), AT_CORNERS = CORNERS, CORNER_SLOPES = AT_CORNERS.map(slopes);
const ENDS = CORNERS.map(slopes);
function jacobian(x, d) {
  const J = [0, 0, 0, 0, 0, 0, 0, 0, 0];
  for (let c = 0; c < 8; c++) for (let i = 0; i < 3; i++) for (let j = 0; j < 3; j++) J[i * 3 + j] += d[c][i] * x[c * 3 + j];
  const c0 = J[4] * J[8] - J[5] * J[7], c1 = J[5] * J[6] - J[3] * J[8], c2 = J[3] * J[7] - J[4] * J[6], det = J[0] * c0 + J[1] * c1 + J[2] * c2;
  return { det, inv: [c0, J[2] * J[7] - J[1] * J[8], J[1] * J[5] - J[2] * J[4], c1, J[0] * J[8] - J[2] * J[6], J[2] * J[3] - J[0] * J[5], c2, J[1] * J[6] - J[0] * J[7], J[0] * J[4] - J[1] * J[3]].map(v => v / det) };
}
const squashed = (x, least) => ENDS.some(d => jacobian(x, d).det < least);
/** Strain from the 24 corner movements and 9 inner modes: 33 columns of 3 slopes each, as (gx, gy, gz). */
function gradients(x, p, d, mid) {
  const J = jacobian(x, d), g = new Float64Array(33);
  for (let c = 0; c < 8; c++) for (let j = 0; j < 3; j++) g[c * 3 + j] = J.inv[j * 3] * d[c][0] + J.inv[j * 3 + 1] * d[c][1] + J.inv[j * 3 + 2] * d[c][2];
  // Taken at the middle, so that a skewed block still carries an even pull exactly.
  for (let m = 0; m < 3; m++) for (let j = 0; j < 3; j++) g[24 + m * 3 + j] = -2 * p[m] * mid.inv[j * 3 + m] * mid.det / J.det;
  return { g, det: J.det };
}
const N33 = 33, B = new Float64Array(33 * 6), DB = new Float64Array(33 * 6);
function columns(g) {
  B.fill(0);
  for (let c = 0; c < 11; c++) {
    const x = g[c * 3], y = g[c * 3 + 1], z = g[c * 3 + 2], o = c * 18;
    B[o] = x; B[o + 3] = y; B[o + 5] = z; B[o + 6 + 1] = y; B[o + 6 + 3] = x; B[o + 6 + 4] = z; B[o + 12 + 2] = z; B[o + 12 + 4] = y; B[o + 12 + 5] = x;
  }
}
/** The stiffness of one block with corners `x`, and the rows that give its inner modes back. */
function element(D, x) {
  const K = new Float64Array(N33 * N33), mid = jacobian(x, MIDDLE);
  POINTS.forEach((p, q) => {
    const { g, det } = gradients(x, p, SLOPES[q], mid);
    columns(g);
    for (let i = 0; i < N33; i++) for (let k = 0; k < 6; k++) { let v = 0; for (let l = 0; l < 6; l++) v += D[k][l] * B[i * 6 + l]; DB[i * 6 + k] = v * det; }
    for (let i = 0; i < N33; i++) for (let j = 0; j < N33; j++) { let v = 0; for (let k = 0; k < 6; k++) v += B[i * 6 + k] * DB[j * 6 + k]; K[i * N33 + j] += v; }
  });
  for (let c = N33 - 1; c >= 24; c--) for (let i = 0; i < c; i++) { const f = K[i * N33 + c] / K[c * N33 + c]; if (f) for (let j = 0; j <= c; j++) K[i * N33 + j] -= f * K[c * N33 + j]; }
  const Ke = new Float64Array(576);
  for (let i = 0; i < 24; i++) for (let j = 0; j < 24; j++) Ke[i * 24 + j] = K[i * N33 + j];
  return { Ke, inner: K.slice(24 * N33) };
}
function cornerStress(D, x, inner, u) {
  const a = new Float64Array(33), mid = jacobian(x, MIDDLE);
  a.set(u);
  for (let c = 0; c < 9; c++) { let v = 0; for (let j = 0; j < 24 + c; j++) v += inner[c * N33 + j] * a[j]; a[24 + c] = -v / inner[c * N33 + 24 + c]; }
  return AT_CORNERS.map((p, q) => {
    columns(gradients(x, p, CORNER_SLOPES[q], mid).g);
    const e = [0, 0, 0, 0, 0, 0];
    for (let i = 0; i < N33; i++) for (let k = 0; k < 6; k++) e[k] += B[i * 6 + k] * a[i];
    return D.map(r => r.reduce((s, v, i) => s + v * e[i], 0));
  });
}
const mises = s => Math.sqrt(0.5 * ((s[0] - s[1]) ** 2 + (s[1] - s[2]) ** 2 + (s[2] - s[0]) ** 2) + 3 * (s[3] ** 2 + s[4] ** 2 + s[5] ** 2));

// ---------------------------------------------------------------- the grid

function voxels(mesh, rays, cells) {
  const size = V.sub(mesh.box[1], mesh.box[0]), even = Math.cbrt(mesh.volume / cells);
  // A whole number of blocks each way keeps the part at its true size.
  const n = size.map(v => Math.max(1, Math.round(v / even))), h = size.map((v, k) => v / n[k]), o = mesh.box[0];
  const solid = new Uint8Array(n[0] * n[1] * n[2]);
  for (let y = 0; y < n[1]; y++) for (let x = 0; x < n[0]; x++) {
    const p = [o[0] + (x + 0.5) * h[0] + 1.3e-5, o[1] + (y + 0.5) * h[1] + 2.1e-5, mesh.box[0][2] - 1], hits = [];
    for (let from = 0; ;) { const l = rays.hit(p, [0, 0, 1], from + 1e-7); if (l === Infinity || hits.length > 400) break; hits.push(l); from = l; }
    for (let i = 0; i + 1 < hits.length; i += 2) {
      const a = Math.ceil((p[2] + hits[i] - o[2]) / h[2] - 0.5), b = Math.floor((p[2] + hits[i + 1] - o[2]) / h[2] - 0.5);
      for (let z = Math.max(0, a); z <= Math.min(n[2] - 1, b); z++) solid[x + n[0] * (y + n[1] * z)] = 1;
    }
  }
  return { h, n, o, solid };
}

function solveOnce(mesh, rays, cells, spec, mat) {
  const { h, n, o, solid } = voxels(mesh, rays, cells), H = Math.min(...h), N = n.map(v => v + 1);
  const id = new Int32Array(N[0] * N[1] * N[2]).fill(-1), at = (x, y, z) => x + N[0] * (y + N[1] * z), elements = [];
  let nodes = 0;
  const where = [];
  for (let z = 0; z < n[2]; z++) for (let y = 0; y < n[1]; y++) for (let x = 0; x < n[0]; x++) {
    if (!solid[x + n[0] * (y + n[1] * z)]) continue;
    for (let c = 0; c < 8; c++) {
      const k = at(x + (c & 1), y + (c >> 1 & 1), z + (c >> 2));
      if (id[k] < 0) { id[k] = nodes++; where.push([o[0] + (x + (c & 1)) * h[0], o[1] + (y + (c >> 1 & 1)) * h[1], o[2] + (z + (c >> 2)) * h[2]]); }
      elements.push(id[k]);
    }
  }
  const count = elements.length / 8;
  if (count < 8) throw new Fault("the part is too thin for this test");
  const E32 = Int32Array.from(elements);
  // Outer corners go onto the real surface, unless that would squash a block.
  const uses = new Uint8Array(nodes), around = Array.from({ length: nodes }, () => []);
  for (let i = 0; i < E32.length; i++) { uses[E32[i]]++; around[E32[i]].push(i >> 3); }
  const corners = e => { const x = new Float64Array(24); for (let c = 0; c < 8; c++) x.set(where[E32[e * 8 + c]], c * 3); return x; };
  const least = h[0] * h[1] * h[2] / 8 * 0.12, bent = new Uint8Array(count);
  for (let i = 0; i < nodes; i++) {
    if (uses[i] === 8) continue;
    const from = where[i], to = nearest(rays, from, Math.max(...h) * 0.9);
    if (!to || V.dist(from, to) < H * 1e-4) continue;
    for (const part of [1, 0.6, 0.3]) {
      where[i] = V.add(from, V.mul(V.sub(to, from), part));
      if (!around[i].some(e => squashed(corners(e), least))) { for (const e of around[i]) bent[e] = 1; break; }
      where[i] = from;
    }
  }
  const near = (p, reach = 2) => {
    const c = p.map((v, k) => (v - o[k]) / h[k]), b = c.map(Math.round);
    let best = -1, d = Infinity;
    for (let x = b[0] - reach; x <= b[0] + reach; x++) for (let y = b[1] - reach; y <= b[1] + reach; y++) for (let z = b[2] - reach; z <= b[2] + reach; z++) {
      if (x < 0 || y < 0 || z < 0 || x >= N[0] || y >= N[1] || z >= N[2]) continue;
      const i = id[at(x, y, z)]; if (i < 0) continue;
      const l = V.dist(where[i], p); if (l < d) { d = l; best = i; }
    }
    return best;
  };
  const F = new Float64Array(nodes * 3), held = new Uint8Array(nodes), touched = new Uint8Array(nodes);
  for (const region of spec.hold) for (const [p] of spread(region.triangles, H * 0.5)) { const i = near(p); if (i >= 0) held[i] = touched[i] = 1; }
  for (const load of spec.loads) {
    const points = spread(load.triangles, H * 0.5).map(([p, a, n]) => [near(p), a, n]).filter(([i]) => i >= 0), total = points.reduce((s, [, a]) => s + a, 0);
    if (!total) throw new Fault(`the load "${load.name}" is on nothing`);
    const push = (i, f) => { touched[i] = 1; for (let k = 0; k < 3; k++) F[i * 3 + k] += f[k]; };
    if (load.pressure !== undefined) for (const [i, a, n] of points) push(i, V.mul(n, -load.pressure * a * load.region.area / total));
    else if (load.twist !== undefined) {
      // Pushes sideways, more the further out, that add up to the wanted moment (Nm to Nmm).
      const middle = V.mul(points.reduce((s, [i, a]) => V.add(s, V.mul(where[i], a)), [0, 0, 0]), 1 / total), side = i => V.cross(load.region.axis, V.sub(where[i], middle));
      const lever = points.reduce((s, [i, a]) => s + a * V.dot(side(i), side(i)), 0);
      if (!(lever > 1e-9)) throw new Fault(`"${load.name}" twists too small a spot`);
      for (const [i, a] of points) push(i, V.mul(side(i), load.twist * 1000 * a / lever));
    } else for (const [i, a] of points) push(i, V.mul(load.force, a / total));
  }
  if (!held.some(v => v)) throw new Fault("nothing holds the part");
  // Pieces the cubes left hanging have no support: they are taken out, not solved.
  const reach = held.slice(), joined = () => { let grew = false; for (let e = 0; e < count; e++) { let any = 0, all = 1; for (let c = 0; c < 8; c++) { const r = reach[elements[e * 8 + c]]; any |= r; all &= r; } if (any && !all) { for (let c = 0; c < 8; c++) reach[elements[e * 8 + c]] = 1; grew = true; } } return grew; };
  while (joined());
  for (let i = 0; i < nodes; i++) if (!reach[i]) { if (F[i * 3] || F[i * 3 + 1] || F[i * 3 + 2]) throw new Fault("a load is on a piece that nothing holds: the wall between is too thin for this test"); held[i] = 1; }

  const D = elastic(mat.E, mat.nu), size = nodes * 3, diagonal = new Float64Array(size), u = new Float64Array(size);
  // Blocks that kept their shape share one matrix.
  let plainOne = null;
  const own = Array.from({ length: count }, (_, e) => bent[e] ? element(D, corners(e)) : plainOne ??= element(D, corners(e)));
  for (let e = 0; e < count; e++) for (let c = 0; c < 8; c++) for (let k = 0; k < 3; k++) diagonal[E32[e * 8 + c] * 3 + k] += own[e].Ke[(c * 3 + k) * 25];
  const local = new Float64Array(24);
  const kinds = new Map(), which = own.map(o => { if (!kinds.has(o)) kinds.set(o, kinds.size * 576); return kinds.get(o); }), all = new Float64Array(kinds.size * 576);
  for (const [o, i] of kinds) all.set(o.Ke, i);
  const times = (x, y) => {
    y.fill(0);
    for (let e = 0; e < count; e++) {
      const b = e * 8;
      for (let c = 0; c < 8; c++) { const i = E32[b + c] * 3; local[c * 3] = x[i]; local[c * 3 + 1] = x[i + 1]; local[c * 3 + 2] = x[i + 2]; }
      for (let c = 0, r = which[e]; c < 8; c++) {
        const i = E32[b + c] * 3;
        for (let k = 0; k < 3; k++) { let s = 0; for (let j = 0; j < 24; j += 4, r += 4) s += all[r] * local[j] + all[r + 1] * local[j + 1] + all[r + 2] * local[j + 2] + all[r + 3] * local[j + 3]; y[i + k] += s; }
      }
    }
    for (let i = 0; i < nodes; i++) if (held[i]) y[i * 3] = y[i * 3 + 1] = y[i * 3 + 2] = 0;
  };
  for (let i = 0; i < nodes; i++) if (held[i]) F[i * 3] = F[i * 3 + 1] = F[i * 3 + 2] = 0;
  const R = F.slice(), P = new Float64Array(size), Z = new Float64Array(size), Q = new Float64Array(size);
  const dotp = (a, b) => { let s = 0; for (let i = 0; i < size; i++) s += a[i] * b[i]; return s; };
  for (let i = 0; i < size; i++) P[i] = Z[i] = R[i] / diagonal[i];
  let rz = dotp(R, Z), first = Math.sqrt(dotp(R, R)), done = first === 0, turns = 0;
  for (; !done && turns < 6000; turns++) {
    times(P, Q);
    const a = rz / dotp(P, Q);
    for (let i = 0; i < size; i++) { u[i] += a * P[i]; R[i] -= a * Q[i]; }
    if (Math.sqrt(dotp(R, R)) < first * 1e-4) { done = true; break; }
    for (let i = 0; i < size; i++) Z[i] = R[i] / diagonal[i];
    const next = dotp(R, Z), b = next / rz; rz = next;
    for (let i = 0; i < size; i++) P[i] = Z[i] + b * P[i];
  }
  if (!done) throw new Fault("the stress calculation did not settle: the part may be barely held");

  // Stress in the corners of every cube, averaged where cubes meet.
  const sum = new Float64Array(nodes * 6), times2 = new Uint8Array(nodes), move = new Array(24);
  for (let e = 0; e < count; e++) {
    for (let c = 0; c < 8; c++) { const i = E32[e * 8 + c] * 3; move[c * 3] = u[i]; move[c * 3 + 1] = u[i + 1]; move[c * 3 + 2] = u[i + 2]; }
    cornerStress(D, corners(e), own[e].inner, move).forEach((s, c) => { const i = E32[e * 8 + c]; times2[i]++; for (let k = 0; k < 6; k++) sum[i * 6 + k] += s[k]; });
  }
  // Where it is held or loaded, a model like this shows false peaks; those spots are left out of the maximum.
  const skip = touched.slice();
  for (let round = 0; round < 1; round++) { const was = skip.slice(); for (let e = 0; e < count; e++) { let any = 0; for (let c = 0; c < 8; c++) any |= was[E32[e * 8 + c]]; if (any) for (let c = 0; c < 8; c++) skip[E32[e * 8 + c]] = 1; } }
  const value = new Float64Array(nodes);
  let peak = 0, spot = 0, deepest = 0, edgePeak = 0;
  for (let i = 0; i < nodes; i++) {
    if (!reach[i]) continue;
    value[i] = mises([0, 1, 2, 3, 4, 5].map(k => sum[i * 6 + k] / times2[i]));
    deepest = Math.max(deepest, Math.hypot(u[i * 3], u[i * 3 + 1], u[i * 3 + 2]));
    if (skip[i]) edgePeak = Math.max(edgePeak, value[i]); else if (value[i] > peak) { peak = value[i]; spot = i; }
  }
  if (!peak) { peak = edgePeak; }
  return { h: H, count, turns, peak, edgePeak, at: where[spot], deflection: deepest, sample: p => { const i = near(p, 3); return i < 0 ? [0, 0, 0, 0] : [value[i], u[i * 3], u[i * 3 + 1], u[i * 3 + 2]]; } };
}
/** The closest point of the surface within `reach`. */
function nearest(rays, p, reach) {
  const lo = p.map((v, k) => rays.idx(v - reach, k)), hi = p.map((v, k) => rays.idx(v + reach, k)), n = rays.n, seen = new Set();
  let best = null, d = reach;
  for (let x = lo[0]; x <= hi[0]; x++) for (let y = lo[1]; y <= hi[1]; y++) for (let z = lo[2]; z <= hi[2]; z++) for (const t of rays.grid.get(x + n * (y + n * z)) ?? []) {
    if (seen.has(t)) continue;
    seen.add(t);
    const q = onTriangle(p, ...rays.tri(t)), l = V.dist(p, q);
    if (l < d) { d = l; best = q; }
  }
  return best;
}
function onTriangle(p, a, b, c) {
  const ab = V.sub(b, a), ac = V.sub(c, a), ap = V.sub(p, a), d1 = V.dot(ab, ap), d2 = V.dot(ac, ap);
  if (d1 <= 0 && d2 <= 0) return a;
  const bp = V.sub(p, b), d3 = V.dot(ab, bp), d4 = V.dot(ac, bp);
  if (d3 >= 0 && d4 <= d3) return b;
  const vc = d1 * d4 - d3 * d2;
  if (vc <= 0 && d1 >= 0 && d3 <= 0) return V.add(a, V.mul(ab, d1 / (d1 - d3)));
  const cp = V.sub(p, c), d5 = V.dot(ab, cp), d6 = V.dot(ac, cp);
  if (d6 >= 0 && d5 <= d6) return c;
  const vb = d5 * d2 - d1 * d6;
  if (vb <= 0 && d2 >= 0 && d6 <= 0) return V.add(a, V.mul(ac, d2 / (d2 - d6)));
  const va = d3 * d6 - d5 * d4;
  if (va <= 0 && d4 - d3 >= 0 && d5 - d6 >= 0) return V.add(b, V.mul(V.sub(c, b), (d4 - d3) / (d4 - d3 + d5 - d6)));
  const k = 1 / (va + vb + vc);
  return V.add(a, V.add(V.mul(ab, vb * k), V.mul(ac, vc * k)));
}
/** Points over triangles, each with its share of the area and the way it looks. */
function spread(triangles, step) {
  const out = [];
  for (const [a, b, c] of triangles) {
    const e = V.sub(b, a), f = V.sub(c, a), x = V.cross(e, f), area = V.norm(x) / 2, out1 = V.unit(x), n = Math.min(400, Math.max(1, Math.ceil(Math.max(V.norm(e), V.norm(f), V.dist(b, c)) / step)));
    for (let i = 0; i < n; i++) for (let j = 0; j < n - i; j++) for (const s of j < n - i - 1 ? [1 / 3, 2 / 3] : [1 / 3]) out.push([V.add(a, V.add(V.mul(e, (i + s) / n), V.mul(f, (j + s) / n))), area / (n * n), out1]);
  }
  return out;
}

// ---------------------------------------------------------------- the test

function region(part, what, mesh) {
  const tris = pick => { const out = []; for (let t = 0; t < mesh.triangles.length; t += 3) { const p = [0, 1, 2].map(k => { const i = mesh.triangles[t + k] * 3; return [mesh.vertices[i], mesh.vertices[i + 1], mesh.vertices[i + 2]]; }); if (pick(t, p)) out.push(p); } return out; };
  if (what && typeof what === "object" && what.face) {
    // The one face that goes through this point.
    if (!Array.isArray(what.face) || what.face.length !== 3 || !what.face.every(Number.isFinite)) throw new Fault('a face by a point of it is {"face": [x, y, z]}, in mm');
    let best = Infinity, at = -1, q = null;
    tris((t, p) => { const x = onTriangle(what.face, ...p), d = V.dist(what.face, x); if (d < best) { best = d; at = t; q = x; } return false; });
    const g = mesh.groups.find(g => at >= g.start && at < g.start + g.count);
    if (best > 0.5) throw new Fault(`there is no face at [${what.face.map(v => round(v, 1)).join(", ")}]. The nearest point of the surface is [${q.map(v => round(v, 1)).join(", ")}]${g.name ? `, on ${g.name}` : ""}: use {"face": [${q.map(v => round(v, 1)).join(", ")}]} if that is the face you mean`);
    return tris(t => t >= g.start && t < g.start + g.count);
  }
  if (what && typeof what === "object") {
    if (!Array.isArray(what.at) || !(what.within > 0)) throw new Fault('a spot is {"at": [x, y, z], "within": 8}, in mm');
    // Large triangles are cut down first, so that a spot in the middle of a face is found.
    const out = tris(() => true).flatMap(t => split(t, what.within / 3, what)).filter(p => V.dist(V.mul(p.reduce(V.add), 1 / 3), what.at) <= what.within);
    if (!out.length) throw new Fault(`no surface is within ${what.within} mm of [${what.at.join(", ")}]`);
    return out;
  }
  // What stands on the table.
  if (what === "table") return tris((t, p) => p.every(v => v[2] < part.box[0][2] + 0.05));
  const choice = () => `there are ${part.features.map(f => f.name).join(", ")}${part.things.length ? `, the objects ${part.things.filter(t => !t.room).map(t => t.name).join(", ")}` : ""}, and "table" for what it stands on. A face is a name with .top .bottom .left .right .front .back, or {"face": [x, y, z]}`;
  let v;
  try {
    const e = parse(`partdown 3\npart "q" { x = ${what} }`, "test").statements[0].expr;
    v = evaluate(e, { get: n => part.names.get(n), call: () => { throw new Fault("a test names faces, like body.top"); } });
  } catch (err) { throw new Fault(`"${what}" cannot be found on ${part.file} (${err.message}); ${choice()}`); }
  if (v instanceof Thing) return contact(part, v, mesh, tris);
  if (v instanceof Feature) v = v.get("faces");
  if (!(v instanceof Faces) || v instanceof Edges) throw new Fault(`"${what}" is not a face; ${choice()}`);
  const faces = part.solid.faces, chosen = v.on(part.solid).map(f => faces.findIndex(x => x.isSame(f)));
  if (!chosen.length) throw new Fault(`"${what}" is no longer on the part`);
  const spans = mesh.groups.filter((_, i) => chosen.includes(i));
  return tris(t => spans.some(g => t >= g.start && t < g.start + g.count));
}
/** Where a real object touches the part. */
function contact(part, thing, mesh, tris) {
  const [lo, hi] = box(thing.solid), middle = V.mul(V.add(lo, hi), 0.5), spot = { at: middle, within: V.dist(lo, hi) / 2 + 1 };
  // Its surface as triangles: asking the kernel for every spot takes half a minute.
  const skin = trianglesOf(meshOfThing(thing));
  const near = p => p.every((v, i) => v > lo[i] - 0.5 && v < hi[i] + 0.5);
  const out = tris((t, p) => [0, 1, 2].every(k => Math.min(...p.map(v => v[k])) < hi[k] + 0.5 && Math.max(...p.map(v => v[k])) > lo[k] - 0.5))
    .flatMap(t => split(t, Math.max(3, V.dist(lo, hi) / 40), spot)).filter(p => { const m = V.mul(p.reduce(V.add), 1 / 3); return near(m) && skin.some(q => V.dist(m, onTriangle(m, ...q)) <= 0.4); });
  if (!out.length) throw new Fault(`${thing.name} does not touch the part`);
  return out;
}
/** Of what an object touches, only what this force pushes into. */
function pushed(triangles, force) {
  const f = V.unit(force), out = triangles.filter(t => V.dot(V.unit(V.cross(V.sub(t[1], t[0]), V.sub(t[2], t[0]))), f) < -0.2);
  return out.length ? out : triangles;
}
function split(t, size, spot) {
  const [a, b, c] = t, l = Math.max(V.dist(a, b), V.dist(b, c), V.dist(c, a)), m = V.mul(t.reduce(V.add), 1 / 3);
  if (l <= size || V.dist(m, spot.at) > spot.within + l) return [t];
  const ab = V.mul(V.add(a, b), 0.5), bc = V.mul(V.add(b, c), 0.5), ca = V.mul(V.add(c, a), 0.5);
  return [[a, ab, ca], [ab, b, bc], [ca, bc, c], [ab, bc, ca]].flatMap(x => split(x, size, spot));
}

function regions(part, test, mesh) {
  return {
    hold: list(test.hold).map(w => { const triangles = region(part, w, mesh); return { triangles, region: about(triangles) }; }),
    loads: test.loads.map(l => { const all = region(part, l.on, mesh), triangles = l.force && part.names.get(l.on) instanceof Thing ? pushed(all, l.force) : all; return { name: l.name ?? "load", force: l.force, pressure: l.pressure, twist: l.twist, triangles, region: about(triangles) }; }),
  };
}
/** Where a test's holds and loads are, for drawing them: a point of the surface, the way out of it, and a twist's axis. */
export function places(part, test) {
  const mesh = meshOf(part, 0.1), spec = regions(part, { ...test, loads: list(test.loads) }, mesh);
  const one = ({ triangles, region }) => {
    let best = Infinity, at = region.middle, out = region.out;
    for (const t of triangles) { const q = onTriangle(region.middle, ...t), d = V.dist(q, region.middle); if (d < best - 1e-9) { best = d; at = q; out = V.unit(V.cross(V.sub(t[1], t[0]), V.sub(t[2], t[0]))); } }
    let near = Infinity, name = "";
    for (const g of mesh.groups) for (let t = g.start; t < g.start + g.count; t += 3) { const p = [0, 1, 2].map(k => { const i = mesh.triangles[t + k] * 3; return [mesh.vertices[i], mesh.vertices[i + 1], mesh.vertices[i + 2]]; }), d = V.dist(onTriangle(at, ...p), at); if (d < near - 1e-6) { near = d; name = g.name; } }
    return { at, out, middle: region.middle, axis: region.axis, area: region.area, name };
  };
  return { hold: spec.hold.map(one), loads: spec.loads.map(one) };
}
/** `quick`: one coarse calculation, for trying things out. It is not a test result. */
export function stress(part, test, quick = false) {
  if (part.kind !== "part") throw new Fault("a stress test is of one part");
  const mat = findMaterial(test.material ?? part.material ?? "");
  if (!mat) throw new Fault(`the strength of "${test.material ?? part.material ?? "no material"}" is not known: name a material from the list in "material"`);
  const mesh = { ...meshOf(part, 0.1), volume: part.volume }, rays = part.rays ??= new Rays(mesh);
  const spec = regions(part, test, mesh);
  const coarse = solveOnce(mesh, rays, FINE / 3, spec, mat), weakest = mat.yield * (mat.printed ? mat.layers : 1) * (mat.yield < 120 ? 0.35 : 0.5);
  // A load that is hopelessly small for this part does not need the long calculation.
  const far = !quick && weakest / coarse.peak > TOO_EASY * test.target, fine = quick || far ? coarse : solveOnce(mesh, rays, FINE, spec, mat);
  const change = Math.abs(fine.peak - coarse.peak) / fine.peak;
  // What the verdict rests on, worst case first.
  const guesses = [`${mat.name}: typical strength ${mat.yield} MPa from data sheets, not measured on this print or stock`];
  let strength = mat.yield;
  if (mat.printed) { strength *= mat.layers; guesses.push(`printed solid, and pulled across its layers, where about ${Math.round(mat.layers * 100)} % of the strength is left`); }
  if (test.duration === "long" && mat.yield < 120) { strength *= 0.5; guesses.push("held for a long time: plastic creeps, so half the strength is counted"); }
  if (test.duration === "repeated") { strength *= mat.yield < 120 ? 0.35 : 0.5; guesses.push("loaded many times: a rough allowance for fatigue"); }
  guesses.push(`the loads as given: ${test.loads.map(l => `${l.name ?? "load"} ${amountOf(l)}`).join(", ")}`);
  if (quick) guesses.push("a quick, coarse calculation: run the full test before relying on any figure");
  if (far) guesses.push("a coarse calculation, which is enough this far from the target");
  if (change > 0.15) guesses.push(`the peak still changes by ${Math.round(change * 100)} % with a finer model: take it as rough, leave more margin, and round any sharp inner corner there`);
  if (fine.edgePeak > fine.peak * 1.1) guesses.push(`right at the held and loaded faces the model shows up to ${round(fine.edgePeak, 1)} MPa; that depends on how the real parts touch, so it is not counted`);
  const safety = strength / fine.peak, names = faceNames(part);
  // A verdict this far above its target says more about the load than about the part: an easy load case
  // hides the geometry that actually breaks, so it is reported as suspect rather than as comfort.
  const suspect = verdict(safety, test.target) === "inconclusive";
  if (suspect) guesses.push(`the safety factor is ${round(safety, 0)} against a target of ${test.target}, more than ${TOO_EASY} times as much: this load is far below what the part could carry, so the test does not show the geometry that would break. Put the real load in, or a load that could actually reach this part`);
  let feature = "", best = Infinity;
  mesh.groups.forEach((g, i) => { for (let t = g.start; t < g.start + g.count; t += 3) { const k = mesh.triangles[t] * 3, d = V.dist([mesh.vertices[k], mesh.vertices[k + 1], mesh.vertices[k + 2]], fine.at); if (d < best) { best = d; feature = names[i]; } } });
  const skin = new Float32Array(mesh.vertices.length / 3), bend = new Float32Array(mesh.vertices.length);
  for (let i = 0; i < skin.length; i++) { const s = fine.sample([mesh.vertices[i * 3], mesh.vertices[i * 3 + 1], mesh.vertices[i * 3 + 2]]); skin[i] = s[0]; bend.set(s.slice(1), i * 3); }
  const b64 = a => Buffer.from(a.buffer, a.byteOffset, a.byteLength).toString("base64");
  return {
    title: test.title, quick, part: part.file, material: mat.name, target: test.target, pass: safety >= test.target && !suspect, suspect, safety: round(safety, 2), peak: round(fine.peak, 2),
    allowed: round(strength, 1), at: fine.at.map(v => round(v, 1)), feature, deflection: round(fine.deflection, 3), change: round(change, 2), guesses,
    solver: { cells: fine.count, cell: round(fine.h, 3), steps: fine.turns, coarsePeak: round(coarse.peak, 2), atSupports: round(fine.edgePeak, 2) },
    skin: { vertices: b64(Float32Array.from(mesh.vertices)), triangles: b64(Uint32Array.from(mesh.triangles)), stress: b64(skin), move: b64(bend) },
  };
}
