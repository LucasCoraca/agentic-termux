// One .part file -> one solid. Statements run in order: a solid adds material, cut() and hole() take it away.
import { Fault, Q, amount, angle, count, evaluate, format, len, parse, plain, round } from "./lang.mjs";
import { material as findMaterial, materialNames } from "./materials.mjs";
import { box, isFlat, moved, normalAt, properties, r, reason, remarks, samples, touches, valid } from "./occ.mjs";
import { Outline, combine, only, outlines, pieces, point, radius } from "./sketch.mjs";
import { thread, threadNames } from "./standards.mjs";
import * as V from "./vec.mjs";

const WORLD = {
  xy: V.frame([0, 0, 0], [0, 0, 1], [1, 0, 0]),
  yz: V.frame([0, 0, 0], [1, 0, 0], [0, 1, 0]),
  zx: V.frame([0, 0, 0], [0, 1, 0], [0, 0, 1]),
};
export const SIDES = { front: [0, -1, 0], back: [0, 1, 0], left: [-1, 0, 0], right: [1, 0, 0], top: [0, 0, 1], bottom: [0, 0, -1] };
const mm = v => new Q(v, [1, 0, 0, 0, 0]);
const planeOf = m => new r.Plane(V.originOf(m), V.xOf(m), V.zOf(m));

/** A point with directions, in the part's own coordinates. */
export class Frame {
  constructor(m, label = "a frame") { this.m = m; this.label = label; }
  get(name) {
    const o = V.originOf(this.m), i = "xyz".indexOf(name);
    return name.length === 1 && i >= 0 ? mm(o[i]) : undefined;
  }
}
/** Faces chosen by name. They are looked for on the part as it is when used, so later features do not break them. */
export class Faces {
  constructor(sources, label) { this.sources = sources; this.label = label; }
  plus(o) { return new Faces([...this.sources, ...o.sources], `${this.label} + ${o.label}`); }
  on(shape) {
    const out = [];
    for (const face of shape.faces) if (this.sources.some(s => sameSurface(s, face))) out.push(face);
    return out;
  }
  get(name) {
    if (name === "edges") return new Edges([this], {}, `${this.label}.edges`);
    if (name === "center" || name === "frame") return new Frame(this.frame(), this.label);
    return undefined;
  }
  /** Where [0, 0] is on this face, and which way x, y and out are. */
  frame() {
    const s = this.sources[0];
    if (this.sources.length > 1 && !this.sources.every(o => o.flat && s.flat && V.dot(o.normal, s.normal) > 0.9999
      && Math.abs(V.dot(V.sub(o.point, s.point), s.normal)) < 1e-4)) throw new Fault(`${this.label} is more than one face; name a flat one`);
    if (!s.flat) throw new Fault(`${this.label} is not flat`);
    if (s.origin) return V.frame(s.origin, s.normal, s.x);
    const b = box(s.face), c = V.mul(V.add(b[0], b[1]), 0.5);
    return V.frame(V.sub(c, V.mul(s.normal, V.dot(V.sub(c, s.point), s.normal))), s.normal);
  }
}
export class Edges {
  constructor(groups, options, label) { this.groups = groups; this.options = options; this.label = label; }
  on(shape) {
    const [a, b] = this.groups.map(g => g.on(shape));
    const faces = shape.faces, out = [];
    const chosenA = f => a.some(x => x.isSame(f)), chosenB = f => b.some(x => x.isSame(f));
    for (const [edge, owners] of ownersOf(faces)) {
      if (owners.length !== 2) continue;
      const [p, q] = owners;
      if (!(b ? chosenA(p) && chosenB(q) || chosenA(q) && chosenB(p) : chosenA(p) || chosenA(q))) continue;
      const kind = bend(edge, p, q);
      if (kind === "smooth") continue;
      if (this.options.concave !== undefined && this.options.concave !== (kind === "concave")) continue;
      if (this.options.along) {
        const t = V.unit(V.sub(edge.pointAt(0.9).toTuple(), edge.pointAt(0.1).toTuple()));
        if (Math.abs(V.dot(t, this.options.along)) < 0.999) continue;
      }
      out.push(edge);
    }
    return out;
  }
}
/** Each edge with the faces beside it. */
export function ownersOf(faces) {
  const byHash = new Map(), out = [];
  for (const face of faces) for (const edge of face.edges) {
    const list = byHash.get(edge.hashCode) ?? [];
    if (!list.length) byHash.set(edge.hashCode, list);
    let entry = list.find(e => e[0].isSame(edge));
    if (!entry) { entry = [edge, []]; list.push(entry); out.push(entry); }
    if (!entry[1].some(f => f.isSame(face))) entry[1].push(face);
  }
  return out;
}
function bend(edge, p, q) {
  const at = edge.pointAt(0.5).toTuple(), n1 = normalAt(p, at), n2 = normalAt(q, at);
  if (V.dot(n1, n2) > 0.99995) return "smooth";
  const t = V.unit(V.sub(edge.pointAt(0.501).toTuple(), edge.pointAt(0.499).toTuple()));
  let into = V.unit(V.cross(n2, t));
  if (!touches(q, V.add(at, V.mul(into, 0.01)), 1e-3)) into = V.mul(into, -1);
  return V.dot(into, n1) > 0 ? "concave" : "convex";
}

/** Remembers where a face is. */
function remember(face, extra = {}) {
  const flat = isFlat(face), p = samples(face)[0];
  return { face, flat, point: p, normal: flat ? normalAt(face, p) : null, bounds: box(face), ...extra };
}
function sameSurface(source, face) {
  if (source.flat !== isFlat(face)) return false;
  if (source.flat) {
    const p = samples(face)[0];
    if (V.dot(normalAt(face, p), source.normal) < 0.9999 || Math.abs(V.dot(V.sub(p, source.point), source.normal)) > 2e-4) return false;
    return r.measureDistanceBetween(face, source.face) < 2e-4;
  }
  if (face.geomType !== source.face.geomType) return false;
  return samples(face).every(p => touches(source.face, p, 2e-3));
}

/** What a named feature made: its solid in place, and names for its faces. */
export class Feature {
  constructor(kind, solids, more = {}) { Object.assign(this, more, { kind, solids }); }
  get label() { return this.name ?? this.kind; }
  at(i) { return this.copies?.[i]; }
  get(name) {
    if (Object.hasOwn(this.named ?? {}, name)) {
      const v = this.named[name];
      if (v instanceof Faces) v.label = `${this.label}.${name}`;
      return v;
    }
    if (name === "volume") return new Q(this.solids.reduce((a, s) => a + properties(s).volume, 0), [3, 0, 0, 0, 0]);
    const all = this.solids.flatMap(s => s.faces);
    if (name === "faces") return this.pick(all, name);
    if (name === "edges") return new Edges([this.pick(all, "faces")], {}, `${this.label}.edges`);
    const way = SIDES[name];
    if (!way) return undefined;
    // The furthest flat face looking that way.
    let best = null;
    for (const f of all) {
      if (!isFlat(f)) continue;
      const p = samples(f)[0], n = normalAt(f, p);
      if (V.dot(n, way) > 0.9999 && (!best || V.dot(p, way) > V.dot(best.p, way) + 1e-6)) best = { f, p };
    }
    if (best) return this.pick([best.f], name);
    if (name === "front" && this.named?.end) return this.get("end");
    if (name === "back" && this.named?.start) return this.get("start");
    throw new Fault(`"${this.label}" has no flat face on its ${name}`);
  }
  pick(faces, name) {
    const known = Object.values(this.named ?? {}).filter(v => v instanceof Faces).flatMap(v => v.sources);
    return new Faces(faces.map(f => known.find(k => k.face.isSame(f)) ?? remember(f)), `${this.label}.${name}`);
  }
  /** The same feature somewhere else. */
  transformed(m, mirrored) {
    const move = s => mirrored ? s.clone().mirror(mirrored.plane, mirrored.origin) : moved(s, m);
    const named = {};
    for (const [k, v] of Object.entries(this.named ?? {})) {
      if (v instanceof Faces) named[k] = new Faces(v.sources.map(s => remember(move(s.face), !mirrored && s.origin
        ? { origin: V.apply(m, s.origin), x: V.turn(m, s.x) } : {})), v.label);
      else if (v instanceof Frame && !mirrored) named[k] = new Frame(V.compose(m, v.m), v.label);
    }
    return new Feature(this.kind, this.solids.map(move), { ...this, named, copies: undefined });
  }
}

/**
 * A real object that the part must fit, or room that must stay empty. It is drawn and checked, but is never part of the
 * solid. `sides` are frames in the middle of its sides, looking out, so that other things can be placed on it.
 */
export class Thing {
  constructor(solid, more = {}) { Object.assign(this, { mass: null, sides: null, leans: null }, more, { solid }); }
  get(name) { return this.sides?.[name] ?? (Object.hasOwn(SIDES, name) || ["start", "end", "sides", "axis", "frame"].includes(name) ? this.feature?.get(name) : undefined); }
}

/** Which pieces are loose, where they are and how far from the rest. */
function loose(part, known) {
  const all = part.solid.solids.map(s => ({ s, v: properties(s).volume })).sort((a, b) => b.v - a.v).map(x => x.s), made = [...known.values()].filter(f => f instanceof Feature && f.solids.length && !f.removes && !f.modifies);
  const called = piece => made.filter(f => f.solids.some(s => { try { return properties(s.intersect(piece)).volume > 0.01; } catch { return false; } })).map(f => `"${f.name}"`);
  return all.slice(1, 4).map(s => {
    const gap = Math.min(...all.filter(o => o !== s).map(o => r.measureDistanceBetween(s, o))), [lo, hi] = box(s), of = [0, 1, 2].map(k => `${"xyz"[k]} ${round(lo[k], 1)} to ${round(hi[k], 1)}`).join(", ");
    return `: ${called(s).join(" and ") || "a piece"} (${of} mm) is ${gap < 0.01 ? "only touched along an edge or a point; let it go at least 1 mm into the rest" : `${round(gap, 1)} mm away from the rest; move it or make it longer until it goes into the rest`}`;
  }).join("");
}

/** A block [width, height, thickness] with the middle of its foot at a point; `out` is where its front looks. */
function standingThing([w, h, t], foot, up, out, more) {
  const side = V.cross(up, out), pose = V.frame(foot, up, side), ahead = V.turn(V.inverse(pose), V.add(foot, out)), deep = Math.abs(ahead[1]) > 0.5;
  const block = g => moved(r.makeBaseBox((deep ? w : t) + 2 * g, (deep ? t : w) + 2 * g, h + g), pose), solid = block(0), no = v => V.mul(v, -1), c = (o, z, x) => new Frame(V.frame(o, z, x));
  const centre = V.add(foot, V.mul(up, h / 2)), by = (d, l) => V.add(centre, V.mul(d, l / 2));
  // On the front and the back, y goes up along the object; on the bottom and the top it goes to its front.
  return new Thing(solid, { mass: more.mass, size: [w, h, t], grown: block, leans: more.tilted ? out : null, floor: more.floor ?? [0, 0, 1], sides: {
    bottom: c(foot, no(up), side), top: c(by(up, h), up, no(side)), front: c(by(out, t), out, side), back: c(by(out, -t), no(out), no(side)),
    right: c(by(side, w), side, no(out)), left: c(by(side, -w), no(side), out), center: c(centre, up, side) } });
}

const vector = (v, what) => {
  if (v?.axis) return { x: [1, 0, 0], y: [0, 1, 0], z: [0, 0, 1] }[v.axis];
  if (!Array.isArray(v) || v.length !== 3) throw new Fault(`${what} is written [x, y, z]`);
  const n = v.map(x => plain(x, what));
  if (V.norm(n) < 1e-9) throw new Fault(`${what} has no direction`);
  return V.unit(n);
};
export const place3 = (v, what) => {
  if (v === 0) return [0, 0, 0];
  if (v instanceof Frame) return V.originOf(v.m);
  if (!Array.isArray(v) || v.length !== 3) throw new Fault(`${what} is written [x, y, z], like [10 mm, 0, 5 mm]`);
  return v.map((x, i) => len(x, `${"xyz"[i]} of ${what}`));
};

/** Builds a part. `files.read(name)` gives another file's text; `given` replaces parameters. */
export function buildPart(file, files, given = {}, stack = []) {
  if (stack.includes(file)) throw new Fault(`${file} uses itself`);
  if (stack.length > 12) throw new Fault("parts use each other too deeply");
  const doc = parse(files.read(file), file);
  if (doc.kind !== "part") throw new Fault(`${file} is an assembly; a part is needed here`, { file });
  const part = {
    file, title: doc.title, kind: "part", params: [], frames: {}, checks: [], things: [], made: [], warnings: [], notes: [], features: [], threads: [],
    color: null, material: null, density: null, role: null, solid: null,
  };
  const names = new Map([["x", { axis: "x" }], ["y", { axis: "y" }], ["z", { axis: "z" }]]);
  let statement = null;
  const known = new Set(doc.statements.filter(s => s.type === "param").map(s => s.name));
  for (const k of Object.keys(given)) if (!known.has(k)) throw new Fault(`${file} has no parameter "${k}"; it has ${[...known].join(", ") || "none"}`);

  const frameOf = (v, what) => {
    if (v?.plane) return WORLD[v.plane];
    if (v instanceof Frame) return v.m;
    if (v instanceof Faces) return v.frame();
    if (v instanceof Feature && v.named?.frame) return v.named.frame.m;
    if (v instanceof Thing) throw new Fault(`${what} needs one side of that object, like NAME.bottom`);
    throw new Fault(`${what} must be a plane (xy, yz, zx), a flat face like body.top, or a frame`);
  };
  const facesOf = (v, what) => {
    if (v instanceof Faces) return v;
    if (Array.isArray(v) && v.length && v.every(x => x instanceof Faces)) return v.reduce((a, b) => a.plus(b));
    throw new Fault(`${what} must be faces, like body.top`);
  };
  const solidsOf = (v, what) => {
    if (v instanceof Feature && v.solids.length && !v.removes && !v.modifies) return v.solids;
    throw new Fault(`${what} must be a solid, like extrude(…)`);
  };
  const sketched = (v, what) => { if (!(v instanceof Sketched)) throw new Fault(`${what} must be a sketch`); return v; };
  const need = () => part.solid ?? (() => { throw new Fault("there is nothing to change yet: make a solid first"); })();

  const functions = {
    // ---- frames
    place(args, n) {
      only(n, ["origin", "z", "x", "on"], "place()");
      if (n.on || args[0]) {
        const m = frameOf(n.on ?? args[0], "on"), o = n.origin ? (n.origin.length === 2 ? [...point(n.origin, "origin"), 0] : place3(n.origin, "origin")) : [0, 0, 0];
        return new Frame(V.compose(m, V.shift(o)));
      }
      return new Frame(V.frame(place3(n.origin ?? 0, "origin"), n.z ? vector(n.z, "z") : [0, 0, 1], n.x ? vector(n.x, "x") : null));
    },
    /** The middle line of a round face or hole. */
    axis(args) {
      const f = args[0] instanceof Feature ? args[0].named?.axis : null;
      if (f) return f;
      const faces = facesOf(args[0], "what axis() takes").sources.map(s => s.face).filter(f => !isFlat(f));
      if (!faces.length) throw new Fault("axis() needs a round face");
      const m = roundAxis(faces[0]);
      if (!m) throw new Fault("axis() needs a round face");
      return new Frame(m);
    },
    spin(args, n) {
      only(n, ["count", "around", "angle"], "spin()");
      const m = frameOf(args[0], "what spin() copies"), k = count(n.count, "count");
      const about = n.around ? (n.around.axis ? V.frame([0, 0, 0], vector(n.around, "around")) : frameOf(n.around, "around")) : WORLD.xy;
      const step = n.angle ? angle(n.angle, "angle") : 360 / k;
      return Array.from({ length: k }, (_, i) => new Frame(V.compose(V.rotation(V.zOf(about), step * i, V.originOf(about)), m)));
    },
    /** The flat face of a solid that looks most nearly this way; of several, the largest. */
    facing(args, n) {
      only(n, [], "facing()");
      const f = args[0], way = vector(args[1], "the direction");
      if (!(f instanceof Feature) || !f.solids.length) throw new Fault("facing() takes a solid and a direction, like facing(body, [0, -1, 0.5])");
      const all = f.solids.flatMap(s => s.faces).filter(isFlat).map(x => ({ x, dot: V.dot(normalAt(x, samples(x)[0]), way), area: r.measureArea(x) }));
      const most = Math.max(...all.map(a => a.dot));
      if (!(most > 0.5)) throw new Fault(`"${f.label}" has no flat face that looks towards [${way.map(v => +v.toFixed(2)).join(", ")}]`);
      return f.pick([all.filter(a => a.dot > most - 0.002).sort((a, b) => b.area - a.area)[0].x], "facing");
    },
    /** A real object: a solid where it is, or a size [width, height, thickness] that is put against faces of the part. */
    item(args, n) {
      only(n, ["leans", "stands", "mass", "at", "tilt"], "item()");
      const mass = n.mass === undefined ? null : amount(n.mass, "g", "mass");
      if (args[0] instanceof Feature) {
        if (n.leans || n.stands) throw new Fault("leans: and stands: place a size, like item([72 mm, 148 mm, 8 mm], stands: floor); a solid is placed with its own at:");
        return new Thing(solidsOf(args[0], "the object").reduce((a, b) => a.fuse(b)), { mass, feature: args[0] });
      }
      const [w, h, t] = place3(args[0], "the size [width, height, thickness]");
      if (!(w > 0 && h > 0 && t > 0)) throw new Fault("an object needs three sizes above 0: [width, height, thickness]");
      if (n.at !== undefined || n.tilt !== undefined) {
        if (n.stands || n.leans) throw new Fault("place it either with at: and tilt:, or with stands: and leans:");
        const tilt = n.tilt === undefined ? 0 : angle(n.tilt, "tilt"), a = tilt * Math.PI / 180;
        if (Math.abs(tilt) > 90) throw new Fault("tilt: is how far it leans back from upright, at most 90 deg");
        return standingThing([w, h, t], place3(n.at ?? 0, "at"), [0, Math.sin(a), Math.cos(a)], [0, -Math.cos(a), Math.sin(a)], { mass, tilted: tilt > 0 });
      }
      if (!n.stands) throw new Fault("say where the object is: at: [0, 0, 20 mm], tilt: 20 deg (the middle of its foot, and how far it leans back), or which face of the part it stands on: stands: facing(body, [0, 0, 1])");
      const s = frameOf(n.stands, "stands"), m = V.zOf(s), q = V.originOf(s), gap = 0.02;
      if (m[2] < 0.2) throw new Fault("the face it stands on does not look up. The face must look up at the object: stands: facing(body, [0, 0, 1]). Easier: place it with at: and tilt:, like item([72 mm, 148 mm, 8 mm], at: [0, 0, 20 mm], tilt: 20 deg)")
      let out, up, at;
      if (n.leans) {
        const l = frameOf(n.leans, "leans"); out = V.zOf(l); at = V.originOf(l);
        if (out[2] > 0.985) throw new Fault("the face it leans on lies flat; name the steep one, like facing(body, [0, -1, 0.5])");
        if (out[2] < -0.05) throw new Fault("the face it leans on hangs over: the object would fall away from it");
        up = V.unit(V.sub([0, 0, 1], V.mul(out, out[2])));
      } else { up = m; out = V.unit(V.sub([0, -1, 0], V.mul(up, -up[1]))); at = V.sub(q, V.mul(out, t / 2)); }
      const side = V.cross(up, out), lean = V.add(at, V.mul(out, gap));
      // Down along the lean until its lowest corner is on the face.
      const low = Math.max(...[[0, 0], [t, 0]].map(([d]) => V.dot(V.sub(q, V.add(lean, V.mul(out, d))), m) / V.dot(up, m))) + gap;
      const foot = V.add(lean, V.mul(up, low));
      return standingThing([w, h, t], V.add(foot, V.mul(out, t / 2)), up, out, { mass, tilted: !!n.leans, floor: m });
    },
    /** Fills everything under a solid, down to the table at z = 0. */
    drop(args, n) {
      only(n, [], "drop()");
      const out = [];
      for (const s of solidsOf(args[0], "what drop() takes")) {
        const [lo, hi] = box(s), deep = hi[2] + 1;
        if (hi[2] <= 0) throw new Fault("drop() fills down to the table at z = 0, and this solid is below it");
        let all = s;
        for (const f of s.faces) if (Math.abs(normalAt(f, samples(f)[0])[2]) > 1e-6 || !isFlat(f)) all = all.fuse(r.basicFaceExtrusion(f, new r.Vector([0, 0, -deep])));
        out.push(all.intersect(r.makeBaseBox(hi[0] - lo[0] + 2, hi[1] - lo[1] + 2, deep).translate((lo[0] + hi[0]) / 2, (lo[1] + hi[1]) / 2, 0)));
      }
      return new Feature("drop", out);
    },
    // ---- solids
    extrude(args, n) {
      only(n, ["both", "twist", "taper", "back"], "extrude()");
      const s = sketched(args[0], "what extrude() takes"), depth = len(args[1], "the depth");
      if (!depth) throw new Fault("the depth is 0");
      if (depth < 0) throw new Fault("the depth must be more than 0; use back: true to go the other way");
      const down = n.both === true ? depth / 2 : n.back === true ? depth : 0;
      const m = V.compose(s.m, V.shift([0, 0, -down]));
      let solid;
      if (n.twist || n.taper) {
        const taper = n.taper ? angle(n.taper, "taper") : 0;
        if (taper) {
          if (n.twist) throw new Fault("use twist: or taper:, not both");
          const top = s.outline.drawing.offset(-depth * Math.tan(taper * Math.PI / 180));
          solid = r.loft([s.outline.drawing.sketchOnPlane(planeOf(m)).wire, top.sketchOnPlane(planeOf(V.compose(m, V.shift([0, 0, depth])))).wire], { ruled: true });
        } else solid = s.outline.drawing.sketchOnPlane(planeOf(m)).extrude(depth, { twistAngle: angle(n.twist, "twist") });
      } else solid = s.outline.drawing.sketchOnPlane(planeOf(m)).extrude(depth);
      const z = V.zOf(m), start = [], end = [], sides = [];
      const o1 = V.originOf(m), o2 = V.add(o1, V.mul(z, depth));
      for (const f of solid.faces) {
        const p = samples(f)[0], h = V.dot(V.sub(p, o1), z);
        if (isFlat(f) && Math.abs(Math.abs(V.dot(normalAt(f, p), z)) - 1) < 1e-6) {
          if (Math.abs(h) < 1e-5) { start.push(remember(f, { origin: o1, x: V.xOf(m) })); continue; }
          if (Math.abs(h - depth) < 1e-5) { end.push(remember(f, { origin: o2, x: V.xOf(m) })); continue; }
        }
        sides.push(remember(f));
      }
      return new Feature("extrude", [solid], { named: { start: new Faces(start), end: new Faces(end), sides: new Faces(sides), frame: new Frame(s.m) } });
    },
    revolve(args, n) {
      only(n, ["axis", "angle"], "revolve()");
      const s = sketched(args[0], "what revolve() takes"), axis = n.axis?.axis ?? "y";
      if (axis === "z") throw new Fault("revolve() turns around the sketch's x or y");
      const b = s.outline.drawing.boundingBox.bounds, i = axis === "y" ? 0 : 1;
      if (b[0][i] < -1e-6 && b[1][i] > 1e-6) throw new Fault(`the outline crosses the ${axis} axis it turns around`);
      const deg = n.angle ? angle(n.angle, "angle") : 360;
      const solid = s.outline.drawing.sketchOnPlane(planeOf(s.m)).revolve(axis === "y" ? V.turn(s.m, [0, 1, 0]) : V.xOf(s.m), { origin: V.originOf(s.m), angle: deg });
      const line = V.frame(V.originOf(s.m), axis === "y" ? V.turn(s.m, [0, 1, 0]) : V.xOf(s.m), V.zOf(s.m));
      return new Feature("revolve", [solid], { named: { axis: new Frame(line), frame: new Frame(line) } });
    },
    loft(args, n) {
      only(n, ["ruled"], "loft()");
      if (args.length < 2) throw new Fault("loft() needs two sketches or more");
      const wires = args.map(a => { const s = sketched(a, "what loft() joins"); return s.outline.drawing.sketchOnPlane(planeOf(s.m)).wire; });
      return new Feature("loft", [r.loft(wires, { ruled: n.ruled === true })]);
    },
    /** A rod or tube along points in space, with rounded bends. */
    tube(args, n) {
      only(n, ["d", "wall", "bend"], "tube()");
      const pts = args.map(p => place3(p, "a point of the tube")), q = radius(n, "tube()");
      if (pts.length < 2) throw new Fault("tube() needs at least two points");
      const bend = n.bend ? len(n.bend, "bend") : 0;
      const run = q => {
        const spine = bentLine(pts, bend);
        const z = V.unit(V.sub(pts[1], pts[0]));
        const profile = r.drawCircle(q).sketchOnPlane(planeOf(V.frame(pts[0], z))).wire;
        return r.genericSweep(profile, spine, bend ? {} : { transitionMode: "round" });
      };
      let solid = run(q);
      if (n.wall) {
        const inner = q - len(n.wall, "wall");
        if (inner <= 0) throw new Fault("the wall is thicker than the tube");
        solid = solid.cut(run(inner));
      }
      return new Feature("tube", [solid]);
    },
    box(args, n) {
      only(n, ["at", "size", "on"], "box()");
      const [x, y, z] = place3(n.size ?? args[0], "size"), [a, b, c] = place3(n.at ?? 0, "at");
      if (!(x > 0 && y > 0 && z > 0)) throw new Fault("a box needs three sizes above 0");
      const solid = r.makeBaseBox(x, y, z).translate(a, b, c);
      return new Feature("box", [n.on ? moved(solid, frameOf(n.on, "on")) : solid]);
    },
    cylinder(args, n) {
      only(n, ["d", "r", "length", "on", "at"], "cylinder()");
      const m = n.on ? frameOf(n.on, "on") : V.shift(place3(n.at ?? 0, "at")), l = len(n.length, "length"), q = radius(n, "cylinder()");
      if (!(l > 0)) throw new Fault("length must be more than 0");
      const solid = moved(r.makeCylinder(q, l), m), f = solid.faces;
      const caps = f.filter(isFlat).map(x => ({ x, h: V.dot(V.sub(samples(x)[0], V.originOf(m)), V.zOf(m)) }));
      const cap = (h, o) => new Faces(caps.filter(c => Math.abs(c.h - h) < 1e-5).map(c => remember(c.x, { origin: o, x: V.xOf(m) })));
      return new Feature("cylinder", [solid], { named: { start: cap(0, V.originOf(m)), end: cap(l, V.apply(m, [0, 0, l])),
        sides: new Faces(f.filter(x => !isFlat(x)).map(x => remember(x))), axis: new Frame(m), frame: new Frame(m) } });
    },
    sphere(args, n) {
      only(n, ["d", "r", "at"], "sphere()");
      return new Feature("sphere", [r.makeSphere(radius(n, "sphere()")).translate(place3(n.at ?? 0, "at"))]);
    },
    /** A coil spring standing on xy, or on a frame; `length` is its height as drawn. */
    spring(args, n) {
      only(n, ["d", "wire", "turns", "length", "on"], "spring()");
      const D = radius(n, "spring()") * 2, w = len(n.wire, "wire"), turns = plain(n.turns, "turns"), l = len(n.length, "length");
      if (!(w > 0 && turns > 0 && D > w)) throw new Fault("a spring needs wire: thinner than its d:, and turns: above 0");
      const R = (D - w) / 2, pitch = (l - w) / turns;
      if (pitch < w * 1.001) throw new Fault(`the coils would touch: ${turns} turns of ${w} mm wire are at least ${format(mm(w * turns + w))} long`);
      const slope = pitch / (2 * Math.PI * R);
      const spine = r.makeHelix(pitch, l - w, R, [0, 0, w / 2]);
      const profile = r.drawCircle(w / 2).sketchOnPlane(planeOf(V.frame([R, 0, w / 2], [0, 1, slope], [1, 0, 0]))).wire;
      const m = n.on ? frameOf(n.on, "on") : WORLD.xy, solid = moved(r.genericSweep(profile, spine, { frenet: true }), m);
      return new Feature("spring", [solid], { spring: { D, w, turns, length: l },
        named: { start: new Frame(m), end: new Frame(V.compose(m, V.shift([0, 0, l]))), axis: new Frame(m), frame: new Frame(m) } });
    },
    gear(args, n) {
      only(n, ["teeth", "module", "width", "pressure_angle", "backlash", "helix", "on", "bore", "cone"], "gear()");
      const { width, helix, on, bore, cone, ...rest } = n, teeth = count(rest.teeth ?? args[0], "the number of teeth", 300);
      const w = len(width, "width"), m = on ? frameOf(on, "on") : WORLD.xy, module = len(rest.module, "module");
      let d = outlines.gear([teeth], (delete rest.teeth, rest)).drawing;
      const pitchR = teeth * module / 2;
      const holed = bore ? d.cut(r.drawCircle(len(bore, "bore") / 2)) : d;
      let solid;
      if (cone) {
        const k = 1 - w * Math.tan(angle(cone, "cone") * Math.PI / 180) / pitchR;
        if (k <= 0.05) throw new Fault("this cone comes to a point before the gear ends");
        solid = r.loft([d.sketchOnPlane("XY").wire, d.scale(k, [0, 0]).sketchOnPlane("XY", w).wire], { ruled: true });
        if (bore) solid = solid.cut(r.makeCylinder(len(bore, "bore") / 2, w + 2, [0, 0, -1]));
      } else solid = holed.sketchOnPlane("XY").extrude(w, helix ? { twistAngle: w * Math.tan(angle(helix, "helix") * Math.PI / 180) / pitchR * 180 / Math.PI } : {});
      return new Feature("gear", [moved(solid, m)], { gear: { teeth, module, pitchR }, named: { axis: new Frame(m), frame: new Frame(m), start: new Frame(m) } });
    },
    import(args, n) {
      only(n, ["scale"], "import()");
      const s = files.imported?.(args[0]);
      if (!s) throw new Fault(`"${args[0]}" could not be read: import takes a .step or .stl file from this design's folder`);
      return new Feature("import", [n.scale ? s.clone().scale(plain(n.scale, "scale")) : s.clone()]);
    },
    // ---- changes
    cut(args, n) {
      only(n, ["gap"], "cut()");
      if (!args.length) throw new Fault("cut() needs the solid to take away");
      const gap = n.gap === undefined ? 0 : len(n.gap, "gap");
      if (gap && !args.every(a => a instanceof Thing && a.grown)) throw new Fault("gap: is for an object made with item([width, height, thickness], …), like cut(phone, gap: 0.4 mm)");
      return new Feature("cut", args.flatMap(a => a instanceof Thing ? [gap ? a.grown(gap) : a.solid] : solidsOf(a, "what cut() takes away")), { removes: true, named: args[0].named });
    },
    keep: args => new Feature("keep", solidsOf(args[0], "what keep() keeps"), { modifies: s => s.intersect(args[0].solids.reduce((a, b) => a.fuse(b))) }),
    hole(args, n) {
      only(n, ["at", "d", "depth", "thread", "clears", "head", "sink", "sink_depth", "point", "draft", "turn"], "hole()");
      const m0 = frameOf(args[0], "where hole() goes"), [x, y] = n.at ? point(n.at, "at") : [0, 0];
      const m = V.compose(m0, V.shift([x, y, 0]));
      let d, screw = null;
      if (n.thread !== undefined || n.clears !== undefined) {
        const name = n.thread ?? n.clears;
        screw = thread(name);
        if (!screw) throw new Fault(`"${name}" is not a thread I know; for example ${threadNames.slice(0, 8).join(", ")}, 1/4-20, G1/4`);
        d = n.thread !== undefined ? screw.tap : screw.clear;
      } else d = radius(n, "hole()") * 2;
      const through = n.depth === undefined, b = box(need());
      const depth = through ? V.dist(b[0], b[1]) + 1 + Math.abs(V.dot(V.sub(V.originOf(m), b[0]), V.zOf(m))) : len(n.depth, "depth");
      if (!(depth > 0)) throw new Fault("the depth must be more than 0");
      // Drawn as half a section, pointing into the part (−z), then turned around its axis.
      const q = d / 2, draft = n.draft ? Math.tan(angle(n.draft, "draft") * Math.PI / 180) * depth : 0, low = q - draft;
      if (low <= 0) throw new Fault("the draft closes the hole before its end");
      const over = 0.5, line = [[0, over]];
      if (n.head !== undefined) {
        if (n.head === "cap") { need1(screw?.head, "a cap head"); line.push([screw.head / 2 + 0.25, over], [screw.head / 2 + 0.25, -screw.headHeight - 0.2], [q, -screw.headHeight - 0.2]); }
        else if (n.head === "flat") { need1(screw?.sunk, "a flat head"); const h = screw.sunk / 2 + 0.2; line.push([h, over], [h, 0], [q, -(h - q)]); }
        else throw new Fault('head: is "cap" or "flat"');
      } else if (n.sink !== undefined) {
        const h = len(n.sink, "sink") / 2;
        if (h <= q) throw new Fault("sink: must be wider than the hole");
        if (n.sink_depth !== undefined) { const k = len(n.sink_depth, "sink_depth"); line.push([h, over], [h, -k], [q, -k]); }
        else line.push([h, over], [h, 0], [q, -(h - q)]);
      } else line.push([q, over], [q, 0]);
      line.push([low, -depth]);
      const tip = !through && n.point !== undefined ? low / Math.tan(angle(n.point, "point") * Math.PI / 360) : 0;
      line.push([0, -depth - tip]);
      const clean = line.filter((p, i) => !i || Math.hypot(p[0] - line[i - 1][0], p[1] - line[i - 1][1]) > 1e-7);
      const pen = r.draw(clean[0]);
      clean.slice(1).forEach(p => pen.lineTo(p));
      // The section's plane holds the hole's x and its axis.
      const section = V.compose(m, [1, 0, 0, 0, 0, 0, -1, 0, 0, 1, 0, 0]);
      const tool = pen.close().sketchOnPlane(planeOf(section)).revolve(V.zOf(m), { origin: V.originOf(m) });
      const wall = tool.faces.filter(f => !isFlat(f) && samples(f).every(p => Math.abs(radial(m, p) - q) < 1e-4 + Math.abs(draft)));
      const floor = tool.faces.filter(f => isFlat(f) && Math.abs(V.dot(V.sub(samples(f)[0], V.originOf(m)), V.zOf(m)) + depth) < 1e-5);
      const flip = f => new Faces(f.map(x => { const k = remember(x); return k.flat ? { ...k, normal: V.mul(k.normal, -1), origin: V.apply(m, [0, 0, -depth]), x: V.xOf(m) } : k; }));
      if (n.thread !== undefined) part.threads.push({ name: screw.name, at: V.originOf(m), axis: V.zOf(m), depth: through ? null : depth });
      return new Feature("hole", [tool], { removes: true, d, screw,
        named: { wall: flip(wall), sides: flip(wall), ...(floor.length && !tip ? { floor: flip(floor) } : {}), axis: new Frame(m), frame: new Frame(m) } });
    },
    edges(args, n) {
      only(n, ["concave", "along"], "edges()");
      if (!args.length || args.length > 2) throw new Fault("edges() takes the faces, or two groups whose shared edges are meant");
      return new Edges(args.map(a => facesOf(a, "what edges() takes")), { concave: n.concave, along: n.along ? vector(n.along, "along") : null },
        `the edges of ${args.map(a => a.label).join(" with ")}`);
    },
    fillet: (args, n) => { only(n, [], "fillet()"); return soften("fillet", args); },
    chamfer: (args, n) => { only(n, [], "chamfer()"); return soften("chamfer", args); },
    /** Hollows the part, leaving walls; the faces given are left open. */
    shell(args) {
      const open = facesOf(args[0], "the open faces"), wall = len(args[1], "the wall");
      if (!(wall > 0)) throw new Fault("the wall must be more than 0");
      return new Feature("shell", [], { modifies(s) {
        const list = open.on(s);
        if (!list.length) throw new Fault(`${open.label} is no longer on the part`);
        return s.shell(wall, f => f.inList(list));
      } });
    },
    // ---- copies
    row(args, n) {
      only(n, ["count", "step"], "row()");
      const k = count(n.count, "count"), step = place3(n.step, "step");
      return copies(args[0], Array.from({ length: k }, (_, i) => V.shift(V.mul(step, i))));
    },
    ring(args, n) {
      only(n, ["count", "around", "angle"], "ring()");
      const k = count(n.count, "count"), about = !n.around || n.around.axis ? V.frame([0, 0, 0], n.around ? vector(n.around, "around") : [0, 0, 1]) : frameOf(n.around, "around");
      const step = n.angle ? angle(n.angle, "angle") : 360 / k;
      return copies(args[0], Array.from({ length: k }, (_, i) => V.rotation(V.zOf(about), step * i, V.originOf(about))));
    },
    pattern(args) {
      const f = args[0], at = args[1];
      if (!Array.isArray(at) || !at.length) throw new Fault("pattern() takes a feature and a list of frames, or of [x, y, z] distances");
      const base = f?.named?.frame?.m ?? V.IDENTITY;
      return copies(f, at.map(a => a instanceof Frame ? V.compose(a.m, V.inverse(base)) : V.shift(place3(a, "a distance"))));
    },
    move: args => elsewhere(args[0], V.shift(place3(args[1], "the distance"))),
    turn: (args, n) => {
      only(n, ["around"], "turn()");
      const about = !n.around || n.around.axis ? V.frame([0, 0, 0], n.around ? vector(n.around, "around") : [0, 0, 1]) : frameOf(n.around, "around");
      return elsewhere(args[0], V.rotation(V.zOf(about), angle(args[1], "the angle"), V.originOf(about)));
    },
    /** With its mirror image; `only: true` leaves the original out. */
    mirror(args, n) {
      only(n, ["across", "only"], "mirror()");
      const f = args[0], m = frameOf(n.across, "across");
      if (!(f instanceof Feature) || !f.solids.length) throw new Fault("mirror() needs a solid, a cut or a hole");
      const image = f.transformed(null, { plane: planeOf(m), origin: V.originOf(m) });
      if (n.only === true) return image;
      return new Feature(f.kind, [...f.solids, ...image.solids], { ...f, copies: [f, image] });
    },
    // ---- checks and others
    print: (args, n) => ({ process: "print", ...n }), machine: (args, n) => ({ process: "machine", ...n }), laser: (args, n) => ({ process: "laser", ...n }),
    cast: (args, n) => ({ process: "cast", ...n }), buy: (args, n) => ({ process: "buy", from: args[0], ...n }), bend: (args, n) => ({ process: "bend", ...n }),
    part(args, n) {
      if (typeof args[0] !== "string") throw new Fault('part() takes a file name, like part("arm.part")');
      const other = buildPart(files.name(args[0], ".part"), files, n, [...stack, file]);
      other.get = name => name === "body" ? other.feature ??= new Feature("part", [other.solid]) : other.frames[name] ?? other.values[name];
      return other;
    },
  };
  function need1(x, what) { if (!x) throw new Fault(`${what} needs a metric thread: or clears:`); }
  const radial = (m, p) => { const d = V.sub(p, V.originOf(m)), z = V.zOf(m); return V.norm(V.sub(d, V.mul(z, V.dot(d, z)))); };

  function soften(how, args) {
    const target = args[0] instanceof Faces ? new Edges([args[0]], {}, `the edges of ${args[0].label}`) : args[0];
    if (!(target instanceof Edges)) throw new Fault(`${how}() needs edges, like edges(body.top)`);
    const size = len(args[1], how === "fillet" ? "the radius" : "the size");
    if (!(size > 0)) throw new Fault(`the ${how === "fillet" ? "radius" : "size"} must be more than 0`);
    return new Feature(how, [], { size, modifies(s) {
      const list = target.on(s);
      if (!list.length) throw new Fault(`${target.label} are not on the part, or are already smooth`);
      try {
        const out = s[how](size, e => e.inList(list));
        if (!valid(out)) throw new Error("it damages the solid");
        return out;
      } catch (err) {
        throw new Fault(`a ${size} mm ${how} does not fit on ${target.label} (${list.length} edge${list.length > 1 ? "s" : ""}): try a smaller one, or fewer edges`, null, err);
      }
    } });
  }
  /** One copy in another place. A solid that has a name already stays in the part as well, which is seldom meant. */
  function elsewhere(f, m) {
    const out = copies(f, [m]);
    if (f instanceof Feature && out instanceof Feature) out.first = f.first ?? (f.name && !f.removes ? f.name : undefined);
    return out;
  }
  function copies(f, poses) {
    if (Array.isArray(f) && f.every(x => x instanceof Frame)) return f.flatMap(x => poses.map(m => new Frame(V.compose(m, x.m))));
    if (f instanceof Frame) { const list = poses.map(m => new Frame(V.compose(m, f.m))); return list.length === 1 ? list[0] : list; }
    if (!(f instanceof Feature) || !f.solids.length) throw new Fault("only solids, cuts, holes and frames can be copied");
    const all = poses.map(m => f.transformed(m));
    if (all.length === 1) return all[0];
    return new Feature(f.kind, all.flatMap(c => c.solids), { ...f, copies: all, named: f.named });
  }

  const scope = {
    get: name => names.get(name),
    call(name, args, named) {
      if (Object.hasOwn(functions, name)) return functions[name](args, named);
      if (Object.hasOwn(outlines, name) || Object.hasOwn(pieces, name)) throw new Fault(`${name}() draws outlines: use it inside a sketch`);
      throw new Fault(`there is no ${name}()`);
    },
    op(op, a, b) {
      if (a instanceof Faces && b instanceof Faces && op === "+") return a.plus(b);
      if (a instanceof Feature && b instanceof Feature) {
        const one = solidsOf(a, "the left side"), two = solidsOf(b, "the right side");
        if (op === "+") return new Feature("solid", [...one, ...two]);
        if (op === "-") return new Feature("solid", one.map(s => two.reduce((x, t) => x.cut(t), s)), { named: a.named });
      }
      return undefined;
    },
  };
  const inSketch = local => ({
    get: name => local.get(name) ?? names.get(name),
    call(name, args, named) {
      if (Object.hasOwn(outlines, name)) return outlines[name](args, named);
      if (Object.hasOwn(pieces, name)) return pieces[name](args, named);
      throw new Fault(`there is no ${name}() in a sketch`);
    },
    op: combine,
  });

  function add(name, v) {
    if (!(v instanceof Feature)) return;
    v.name = name;
    if (v.first && v.first !== name) part.notes.push({ file, line: statement.line, text: `"${v.first}" also stays where it was: "${name}" is a second solid. If only one is meant, write it in one line: ${name} = move(turn(extrude(…), …), …)` });
    const before = part.solid;
    let out;
    if (v.modifies) out = v.modifies(need());
    else if (v.removes) out = v.solids.reduce((s, t) => s.cut(t), need());
    else out = v.solids.reduce((s, t) => s ? s.fuse(t) : t, before);
    const volume = properties(out).volume, was = before ? properties(before).volume : 0;
    if (!(volume > 1e-6)) throw new Fault(`"${name}" leaves nothing of the part`);
    if (before && Math.abs(volume - was) < 1e-6) part.notes.push({ file, line: statement.line, text: `"${name}" changes nothing: it ${v.removes ? "misses the part" : "is already inside the part"}` });
    part.solid = out;
    part.features.push({ name, kind: v.kind, line: statement.line, volume: volume - was, ...(v.screw ? { thread: v.screw.name } : {}) });
  }

  for (const s of doc.statements) {
    statement = s;
    remarks.length = 0;
    try {
      switch (s.type) {
        case "material": part.material = s.value; part.materialLine = s.line; break;
        case "density": part.density = amount(evaluate(s.expr, scope), "g/cm3", "density") / 1000; break;
        case "color": if (!/^#[0-9a-f]{6}$/i.test(s.value)) throw new Fault('a colour looks like "#e2592b"'); part.color = s.value; break;
        case "kind": part.role = s.value; break;
        case "warning": part.warnings.push(s.value); break;
        case "made": {
          const by = evaluate(s.by, scope);
          if (!by?.process) throw new Fault("made by takes print(…), machine(…), laser(…), cast(…), bend(…) or buy(…)");
          part.made.push({ ...plainValues(by), alternative: s.alternative, material: s.material });
          break;
        }
        case "param": {
          let v = evaluate(s.expr, scope);
          const min = s.min && evaluate(s.min, scope), max = s.max && evaluate(s.max, scope);
          const own = v, unit = v instanceof Q ? v.unit : "";
          if (typeof v !== "number" && !(v instanceof Q)) {
            if (!["string", "boolean"].includes(typeof v)) throw new Fault("a parameter is a number, a text, or true or false");
          }
          if (Object.hasOwn(given, s.name)) v = given[s.name];
          if (typeof v !== typeof own || v instanceof Q && String(v.d) !== String(own.d)) throw new Fault(`"${s.name}" is ${format(own)}; ${format(v)} is another kind of value`);
          const n = x => x instanceof Q ? x.v : x;
          if (min !== undefined && (n(v) < n(min) - 1e-9 || n(v) > n(max) + 1e-9)) throw new Fault(`"${s.name}" is ${format(v)}, outside its range ${format(min)}..${format(max)}`);
          names.set(s.name, v);
          part.params.push({ name: s.name, label: s.label ?? s.name.replaceAll("_", " "), value: n(v), unit, line: s.line,
            ...(min !== undefined ? { min: n(min), max: n(max) } : {}), formula: s.expr.e !== "value" && s.expr.e !== "neg" });
          break;
        }
        case "sketch": {
          const on = evaluate(s.on, scope), m = frameOf(on, "the sketch's plane"), local = new Map();
          let last = null;
          for (const d of s.body) {
            const v = evaluate(d.expr, inSketch(local));
            local.set(d.name, v);
            if (v instanceof Outline) last = v;
          }
          const outline = local.get("outline") ?? last;
          if (!(outline instanceof Outline)) throw new Fault("the sketch draws nothing: give it an outline = …");
          names.set(s.name, new Sketched(m, outline, local));
          break;
        }
        case "use": names.set(s.name, evaluate(s.expr, scope)); break;
        case "frame": {
          const v = evaluate(s.expr, scope);
          if (!(v instanceof Frame) && !(Array.isArray(v) && v.every(x => x instanceof Frame))) throw new Fault("a frame is made with place(…), axis(…) or spin(…)");
          names.set(s.name, v); part.frames[s.name] = v;
          break;
        }
        case "thing": case "free": {
          const v = evaluate(s.expr, scope), t = v instanceof Thing ? v : v instanceof Feature ? functions.item([v], {}) : null;
          if (!t) throw new Fault(`${s.type} takes a solid or item(…), like ${s.type === "free" ? "free plug = cylinder(on: phone.bottom, d: 12 mm, length: 25 mm)" : "thing phone = item([72 mm, 148 mm, 8 mm], leans: rest, stands: floor, mass: 170 g)"}`);
          Object.assign(t, { name: s.name, room: s.type === "free", line: s.line });
          names.set(s.name, t); part.things.push(t);
          break;
        }
        case "check": part.checks.push(s); break;
        case "let": {
          const v = evaluate(s.expr, scope);
          if (v instanceof Thing) throw new Fault(`write thing ${s.name} = item(…)`);
          names.set(s.name, v);
          add(s.name, v);
          break;
        }
        default: throw new Fault(`"${s.type}" belongs in an assembly`);
      }
    } catch (err) {
      if (err instanceof Fault) { err.file ??= s.file; err.line ??= s.line; throw err; }
      if (err instanceof RangeError || !(err instanceof Error) || err.name === "BindingError" || err.name === "RuntimeError" || !err.line) {
        throw new Fault(`the kernel could not make ${s.name ? `"${s.name}"` : "this"}: ${reason(err)}`, { file: s.file, line: s.line });
      }
      throw err;
    }
  }
  if (!part.solid) throw new Fault("this part makes no solid", { file });
  if (!valid(part.solid)) part.notes.push({ file, text: "the finished solid is damaged: change the last feature", fault: true });
  const solids = part.solid.solids?.length ?? 1;
  if (solids > 1) part.notes.push({ file, text: `the part is in ${solids} pieces that do not touch${loose(part, names)}`, fault: true });
  const { volume, centre } = properties(part.solid);
  Object.assign(part, { volume, centre, box: box(part.solid), solids });
  const m = part.material && findMaterial(part.material);
  if (part.material && !m && !part.density) throw new Fault(`"${part.material}" is not a material I know: add a line density … g/cm3, or use one of ${materialNames.join(", ")}`, { file, line: part.materialLine });
  part.density ??= m?.density ?? null;
  part.mass = part.density ? volume * part.density : null;
  part.materialData = m;
  // Any feature of the part can be named from outside, like arm.hub.
  part.values = Object.fromEntries(names);
  part.names = names;
  return part;
}

/** A sketch in its plane. */
class Sketched {
  constructor(m, outline, local) { this.m = m; this.outline = outline; this.local = local; }
  get(name) { return this.local.get(name) instanceof Outline ? new Sketched(this.m, this.local.get(name), this.local) : this.local.get(name); }
}
function plainValues(o) { return Object.fromEntries(Object.entries(o).map(([k, v]) => [k, v instanceof Q ? v.v : v])); }

/** The axis of a cylinder or cone, found from where its normals cross. */
function roundAxis(face) {
  const [u0, v0] = [0.1, 0.5], p = face.pointOnSurface(u0, v0).toTuple(), q = face.pointOnSurface(0.35, v0).toTuple(), s = face.pointOnSurface(u0, 0.9).toTuple();
  const n1 = normalAt(face, p), n2 = normalAt(face, q), z = V.unit(V.sub(s, p));
  const c = V.cross(n1, n2);
  if (V.norm(c) < 1e-9 || face.geomType !== "CYLINDRE") return null;
  // p + a·n1 = q + b·n2 across the axis
  const w = V.sub(q, p), a = V.dot(V.cross(w, n2), c) / V.dot(c, c);
  const b = box(face), mid = V.mul(V.add(b[0], b[1]), 0.5), on = V.add(p, V.mul(n1, a));
  return V.frame(V.add(on, V.mul(z, V.dot(V.sub(mid, on), z))), z);
}

/** A line through points in space whose corners are rounded. */
function bentLine(pts, bend) {
  const edges = [];
  let from = pts[0];
  for (let i = 1; i < pts.length; i++) {
    const p = pts[i];
    if (bend && i < pts.length - 1) {
      const a = V.unit(V.sub(from, p)), b = V.unit(V.sub(pts[i + 1], p)), half = Math.acos(Math.max(-1, Math.min(1, V.dot(a, b)))) / 2;
      if (half < Math.PI / 2 - 1e-4) {
        const back = bend / Math.tan(half);
        if (back >= V.dist(from, p) || back >= V.dist(pts[i + 1], p)) throw new Fault("the bend is too large for these points");
        const s = V.add(p, V.mul(a, back)), e = V.add(p, V.mul(b, back)), middle = V.unit(V.add(a, b));
        const m = V.add(p, V.mul(middle, bend / Math.sin(half) - bend));
        edges.push(r.makeLine(from, s), r.makeThreePointArc(s, m, e));
        from = e;
        continue;
      }
    }
    edges.push(r.makeLine(from, p));
    from = p;
  }
  return r.assembleWire(edges);
}

