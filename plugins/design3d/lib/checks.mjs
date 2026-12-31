// What `check` lines ask, and the measurements behind them. Every answer is a figure.
import { MOVES, Instance, Place, shapeOf, solve } from "./assembly.mjs";
import { Fault, Q, evaluate, format, round } from "./lang.mjs";
import { box, boxesApart, moved, normalAt, properties, r } from "./occ.mjs";
import { Faces, Feature, Frame, SIDES, Thing } from "./part.mjs";
import { meshOf } from "./mesh.mjs";
import * as V from "./vec.mjs";

const mm = v => new Q(v, [1, 0, 0, 0, 0]);
const IGNORED = 0.03, SMALL = 20;

export function boxAt(i, pose = i.pose) {
  const [a, b] = i.part.box, out = [[1e9, 1e9, 1e9], [-1e9, -1e9, -1e9]];
  for (let k = 0; k < 8; k++) {
    const p = V.apply(pose, [k & 1 ? b[0] : a[0], k & 2 ? b[1] : a[1], k & 4 ? b[2] : a[2]]);
    for (let d = 0; d < 3; d++) { out[0][d] = Math.min(out[0][d], p[d]); out[1][d] = Math.max(out[1][d], p[d]); }
  }
  return out;
}

/** How far two placed parts are inside each other, or null. `mm` is the thickness of the shared piece. */
export function overlap(a, b, pa = a.pose, pb = b.pose) {
  if (boxesApart(boxAt(a, pa), boxAt(b, pb), -1e-4)) return null;
  const s = shapeOf(a, pa), t = shapeOf(b, pb);
  if (r.measureDistanceBetween(s, t) > 1e-6) return null;
  const c = s.intersect(t);
  let volume = 0;
  try { volume = properties(c).volume; } catch { return null; }
  if (volume < 1e-5) return null;
  // Twice the volume over the surface: exact for a thin sheet, less than the true depth for a lump.
  const area = r.measureArea(c), deep = 2 * volume / area, size = box(c);
  if (deep <= IGNORED) return null;
  return { mm: Math.max(deep, Math.min(...V.sub(size[1], size[0]))), volume, at: V.mul(V.add(size[0], size[1]), 0.5) };
}

const pairs = list => list.flatMap((a, i) => list.slice(i + 1).map(b => [a, b]));

/** Collisions as drawn, or through the joints' ranges. */
export function collisions(asm, { sweep = false, until = [], steps = 8 } = {}) {
  const allowed = (a, b) => until.some(([x, y]) => x === a && y === b || x === b && y === a);
  const found = new Map(), all = pairs(asm.instances).filter(([a, b]) => !allowed(a, b));
  const look = (state, where) => {
    for (const [a, b] of all) {
      const pa = state.poses.get(a), pb = state.poses.get(b), key = a.id + "|" + b.id;
      if (found.has(key) && !where) continue;
      const o = overlap(a, b, pa, pb);
      if (o && (!found.has(key) || found.get(key).mm < o.mm)) found.set(key, { a: a.id, b: b.id, ...o, pose: where });
    }
  };
  look(solve(asm), null);
  let poses = 1;
  const missed = [];
  if (sweep) {
    for (const j of asm.joints) {
      if (!MOVES[j.type] || j.follows && asm.joints.some(o => o.type === "close")) continue;
      if (!j.limit) { missed.push(j.name); continue; }
      for (let k = 0; k <= steps; k++) {
        const v = j.limit[0] + (j.limit[1] - j.limit[0]) * k / steps;
        asm.last = null;
        const state = solve(asm, { [j.name]: v });
        poses++;
        if (state.open) { missed.push(`${j.name} at ${format(round(v))} ${MOVES[j.type]} (the loop cannot follow)`); continue; }
        look(state, `${j.name} at ${round(v, 2)} ${MOVES[j.type]}`);
      }
    }
  }
  asm.last = null;
  return { found: [...found.values()], poses, missed };
}

/** The solid of what is named: a part, a face, a feature. */
function shapes(v, model) {
  if (v instanceof Instance) return [shapeOf(v)];
  if (Array.isArray(v)) return v.flatMap(x => shapes(x, model));
  if (v instanceof Place) {
    const x = v.value, p = v.instance.pose;
    if (x instanceof Faces) return x.on(v.instance.part.solid).map(f => moved(f, p));
    if (x instanceof Feature) return x.solids.map(s => moved(s, p));
    if (x instanceof Frame) return [r.makeVertex(V.apply(p, V.originOf(x.m)))];
    return shapes(x, model);
  }
  if (v instanceof Faces) { const f = v.on(model.solid); if (!f.length) throw new Fault(`${v.label} is no longer on the part`); return f; }
  if (v instanceof Feature) return v.solids;
  if (v instanceof Thing) return [v.solid];
  if (v instanceof Frame) return [r.makeVertex(V.originOf(v.m))];
  throw new Fault("this must be a part, a face or a feature");
}
export function distance(a, b, model) {
  const x = shapes(a, model), y = shapes(b, model);
  let best = Infinity;
  for (const s of x) for (const t of y) best = Math.min(best, r.measureDistanceBetween(s, t));
  return best;
}

/** Rays through a triangle mesh, with a grid so that large parts stay quick. */
export class Rays {
  constructor(mesh) {
    this.m = mesh;
    const b = this.b = mesh.box, n = Math.max(4, Math.min(48, Math.round(Math.cbrt(mesh.triangles.length / 3))));
    this.n = n; this.cell = V.sub(b[1], b[0]).map(v => Math.max(v / n, 1e-6)); this.grid = new Map();
    for (let t = 0; t < mesh.triangles.length; t += 3) {
      const p = this.tri(t), lo = [0, 1, 2].map(d => this.idx(Math.min(p[0][d], p[1][d], p[2][d]), d)), hi = [0, 1, 2].map(d => this.idx(Math.max(p[0][d], p[1][d], p[2][d]), d));
      for (let x = lo[0]; x <= hi[0]; x++) for (let y = lo[1]; y <= hi[1]; y++) for (let z = lo[2]; z <= hi[2]; z++) {
        const k = x + n * (y + n * z); let l = this.grid.get(k); if (!l) this.grid.set(k, l = []); l.push(t);
      }
    }
  }
  idx(v, d) { return Math.max(0, Math.min(this.n - 1, Math.floor((v - this.b[0][d]) / this.cell[d]))); }
  tri(t) { return [0, 1, 2].map(k => { const i = this.m.triangles[t + k] * 3, v = this.m.vertices; return [v[i], v[i + 1], v[i + 2]]; }); }
  /** The nearest hit further than `from`, as a distance. */
  hit(o, d, from = 1e-3) {
    const n = this.n, c = o.map((v, k) => this.idx(v, k)), step = d.map(v => v > 0 ? 1 : -1);
    const next = d.map((v, k) => Math.abs(v) < 1e-12 ? Infinity : ((c[k] + (v > 0 ? 1 : 0)) * this.cell[k] + this.b[0][k] - o[k]) / v), by = d.map((v, k) => Math.abs(v) < 1e-12 ? Infinity : this.cell[k] / Math.abs(v));
    let best = Infinity;
    for (;;) {
      for (const t of this.grid.get(c[0] + n * (c[1] + n * c[2])) ?? []) {
        const [p, q, s] = this.tri(t), e1 = V.sub(q, p), e2 = V.sub(s, p), h = V.cross(d, e2), a = V.dot(e1, h);
        if (Math.abs(a) < 1e-12) continue;
        const w = V.sub(o, p), u = V.dot(w, h) / a; if (u < -1e-9 || u > 1 + 1e-9) continue;
        const g = V.cross(w, e1), v = V.dot(d, g) / a; if (v < -1e-9 || u + v > 1 + 1e-9) continue;
        const l = V.dot(e2, g) / a; if (l > from && l < best) best = l;
      }
      const k = next[0] < next[1] ? next[0] < next[2] ? 0 : 2 : next[1] < next[2] ? 1 : 2;
      if (best <= next[k] || next[k] === Infinity) return best;
      c[k] += step[k]; next[k] += by[k];
      if (c[k] < 0 || c[k] >= n) return best;
    }
  }
}

/** The thinnest wall: straight in from many points of the surface to the other side. */
export function thinnest(part) {
  const m = meshOf(part, 0.1), rays = part.rays ??= new Rays(m), best = { mm: Infinity, at: null };
  const total = m.triangles.length / 3, every = Math.max(1, Math.floor(total / 6000));
  for (let t = 0; t < total; t += every) {
    const [a, b, c] = rays.tri(t * 3), n = V.cross(V.sub(b, a), V.sub(c, a)), size = V.norm(n);
    if (size < 1e-9) continue;
    const inward = V.mul(n, -1 / size);
    for (const [u, v] of size > 40 ? [[0.33, 0.33], [0.1, 0.1], [0.8, 0.1], [0.1, 0.8]] : [[0.33, 0.33]]) {
      const p = V.add(a, V.add(V.mul(V.sub(b, a), u), V.mul(V.sub(c, a), v))), l = rays.hit(p, inward);
      if (l < best.mm) {
        // Next to a sharp edge the two sides meet: that is a corner, not a wall.
        const q = V.add(p, V.mul(inward, l)), other = rays.hit(V.add(q, V.mul(inward, -l / 2)), inward);
        if (Math.abs(other - l / 2) < 1e-3 && !corner(rays, p, inward, l)) Object.assign(best, { mm: l, at: p });
      }
    }
  }
  return best;
}
function corner(rays, p, d, l) {
  const s = V.square(d), t = V.cross(d, s), o = V.add(p, V.mul(d, l / 2));
  return [s, t, V.mul(s, -1), V.mul(t, -1)].some(way => rays.hit(o, way, 1e-6) < l * 0.55);
}

/** Faces that would be printed in the air. `up` points away from the bed. */
export function overhangs(part, up = [0, 0, 1]) {
  const m = meshOf(part, 0.1);
  let area = 0, low = Infinity;
  const steep = [];
  const tri = t => [0, 1, 2].map(k => { const i = m.triangles[t + k] * 3; return [m.vertices[i], m.vertices[i + 1], m.vertices[i + 2]]; });
  for (let i = 0; i < m.vertices.length; i += 3) low = Math.min(low, V.dot([m.vertices[i], m.vertices[i + 1], m.vertices[i + 2]], up));
  for (let t = 0; t < m.triangles.length; t += 3) {
    const [a, b, c] = tri(t), n = V.cross(V.sub(b, a), V.sub(c, a)), s = V.norm(n);
    if (s < 1e-9) continue;
    const down = -V.dot(n, up) / s, h = Math.max(V.dot(a, up), V.dot(b, up), V.dot(c, up)) - low;
    if (down <= 1e-6 || h < 0.05) continue;
    const deg = Math.asin(Math.min(1, down)) * 180 / Math.PI;
    steep.push([deg, s / 2, a]);
    if (deg > 45.5) area += s / 2;
  }
  // The steepest angle that matters: printers bridge patches under 0.2 cm², like the top of a small sideways hole.
  steep.sort((x, y) => y[0] - x[0]);
  let sum = 0;
  for (const [deg, size, at] of steep) if ((sum += size) > SMALL) return { deg, area, at };
  return { deg: 0, area, at: null };
}

/** Lowest total of what needs support, over the six ways to lay it down. */
export function bestWay(part) {
  return Object.entries(SIDES).map(([name, n]) => {
    const up = V.mul(n, -1), o = overhangs(part, up);
    const base = r && part.solid.faces.filter(f => f.geomType === "PLANE" && V.dot(normalAt(f, f.pointOnSurface(0.5, 0.5).toTuple()), n) > 0.999)
      .reduce((s, f) => { const b = V.dot(f.pointOnSurface(0.5, 0.5).toTuple(), n); return Math.abs(b - Math.max(V.dot(part.box[0], n), V.dot(part.box[1], n))) < 1e-3 ? s + r.measureArea(f) : s; }, 0);
    const size = V.sub(part.box[1], part.box[0]), axis = n.findIndex(v => v);
    return { down: name, support: o.area, base, height: size[axis] };
  }).sort((a, b) => (a.support - a.base * 0.3 + a.height) - (b.support - b.base * 0.3 + b.height));
}

/** Runs a file's check lines: [{text, line, ok, detail}]; ok is null when it cannot be told. */
export function runChecks(model) {
  const asm = model.kind === "assembly" ? model : null, out = [];
  const every = () => asm ? [...new Set(asm.instances.map(i => i.part))] : [model];
  let detail = "";
  const partArg = a => a instanceof Instance ? [a.part] : Array.isArray(a) && a[0] instanceof Instance ? [a[0].part] : every();
  const functions = {
    no_collisions(args, n) {
      if (!asm) { detail = "one part cannot collide"; return true; }
      const until = (n.until ?? []).map(p => {
        if (!Array.isArray(p) || p.length !== 2 || !p.every(x => x instanceof Instance)) throw new Fault("until: is a list of pairs that may meet, like [[pad, stop]]");
        return p;
      });
      const c = collisions(asm, { sweep: n.sweep !== false, until });
      detail = c.found.length ? c.found.map(f => `${f.a} and ${f.b} overlap by ${round(f.mm, 2)} mm${f.pose ? ` with ${f.pose}` : ""}`).join("; ")
        : `${c.poses} position${c.poses > 1 ? "s" : ""} tried`;
      if (c.missed.length) detail += `; not swept: ${c.missed.join(", ")}`;
      return c.found.length ? false : c.missed.length ? null : true;
    },
    clearance(args) {
      if (args.length !== 2) throw new Fault("clearance() takes two things");
      return mm(distance(args[0], args[1], model));
    },
    min_wall(args) {
      const all = partArg(args[0]).map(p => ({ p, ...thinnest(p) })).sort((a, b) => a.mm - b.mm)[0];
      detail = `${all.p.title}, near [${all.at.map(v => round(v, 1)).join(", ")}]`;
      return mm(all.mm);
    },
    overhang(args, n) {
      const way = n.down ?? "bottom";
      if (!Object.hasOwn(SIDES, way)) throw new Fault(`down: is one of ${Object.keys(SIDES).join(", ")}`);
      const all = partArg(args[0]).map(p => ({ p, ...overhangs(p, V.mul(SIDES[way], -1)) })).sort((a, b) => b.deg - a.deg)[0];
      detail = `${all.p.title}: ${round(all.area / 100, 1)} cm² past 45°`;
      return new Q(all.deg, [0, 1, 0, 0, 0]);
    },
    bolts_on(args) {
      const [a, b] = args;
      if (!asm || !(a instanceof Instance && b instanceof Instance)) throw new Fault("bolts_on() takes two parts of an assembly");
      const touching = asm.instances.filter(i => i.part.role === "bolt" && r.measureDistanceBetween(shapeOf(i), shapeOf(a)) < 0.3 && r.measureDistanceBetween(shapeOf(i), shapeOf(b)) < 0.3);
      detail = touching.map(i => i.id).join(", ") || 'no parts with kind "bolt" reach both';
      return touching.length;
    },
    size(args) {
      const b = asm ? asm.instances.map(i => boxAt(i)).reduce((x, y) => [x[0].map((v, i) => Math.min(v, y[0][i])), x[1].map((v, i) => Math.max(v, y[1][i]))]) : model.box;
      const i = "xyz".indexOf(args[0]?.axis);
      if (i < 0) throw new Fault("size() takes x, y or z");
      return mm(b[1][i] - b[0][i]);
    },
  };
  const scope = {
    get(name) {
      if (name === "mass" && !model.names.has("mass")) {
        if (model.mass == null) throw new Fault("the mass is unknown: a part has no material");
        return new Q(model.mass, [0, 0, 0, 1, 0]);
      }
      if (name === "volume" && !model.names.has("volume")) return new Q(model.volume, [3, 0, 0, 0, 0]);
      // min_wall and overhang may be written without brackets.
      return model.names.get(name) ?? (Object.hasOwn(functions, name) && name !== "clearance" ? functions[name]([], {}) : undefined);
    },
    call(name, args, named) {
      if (!Object.hasOwn(functions, name)) throw new Fault(`there is no check called ${name}()`);
      return functions[name](args, named);
    },
  };
  for (const s of model.checks) {
    detail = "";
    const row = { text: s.text, line: s.line, file: s.file };
    try {
      const left = evaluate(s.left, scope);
      if (!s.op) { row.ok = left === null ? null : left === true; row.detail = detail; if (typeof left !== "boolean" && left !== null) throw new Fault("compare this with a value, like >= 5 mm"); }
      else {
        const right = evaluate(s.right, scope), n = x => x instanceof Q ? x.v : x;
        if (String(left instanceof Q ? left.d : 0) !== String(right instanceof Q ? right.d : 0) && right !== 0 && left !== 0) throw new Fault(`${format(left)} cannot be compared with ${format(right)}`);
        const [a, b] = [n(left), n(right)];
        row.ok = { "<": a < b, ">": a > b, "<=": a <= b + 1e-6, ">=": a >= b - 1e-6, "==": Math.abs(a - b) < 1e-6 }[s.op];
        row.detail = `measured ${format(left)}${detail ? ` (${detail})` : ""}`;
      }
    } catch (err) {
      row.ok = null;
      row.detail = `could not be checked: ${err.message}`;
    }
    out.push(row);
  }
  return out;
}

