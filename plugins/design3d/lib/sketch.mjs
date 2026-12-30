// Outlines: flat shapes in a sketch's own x and y, in mm.
import { Fault, angle, count, len } from "./lang.mjs";
import { r, remarks } from "./occ.mjs";

export class Outline {
  constructor(drawing) { this.drawing = drawing; }
  get label() { return "an outline"; }
}
/** A piece of a path. */
class Piece { constructor(kind, data) { this.kind = kind; Object.assign(this, data); } }

export function point(v, what = "a point") {
  if (!Array.isArray(v) || v.length !== 2) throw new Fault(`${what} is written [x, y], like [10 mm, 0]`);
  return [len(v[0], "x of " + what), len(v[1], "y of " + what)];
}
const shape = (v, what) => { if (!(v instanceof Outline)) throw new Fault(`${what} must be an outline`); return v.drawing; };
const positive = (x, what) => { if (!(x > 0)) throw new Fault(`${what} must be more than 0`); return x; };
export function radius(named, what) {
  if (named.d !== undefined) return positive(len(named.d, "d"), "d") / 2;
  if (named.r !== undefined) return positive(len(named.r, "r"), "r");
  throw new Fault(`${what} needs d: (diameter) or r: (radius)`);
}
export function only(named, allowed, what) {
  for (const k of Object.keys(named)) {
    if (!allowed.includes(k)) throw new Fault(`${what} has no "${k}:"${allowed.length ? `; it takes ${allowed.map(a => a + ":").join(" ")}` : ""}`);
  }
}
const area = d => { const f = d.sketchOnPlane("XY"); const faces = f.faces ? f.faces() : f.face(); return r.measureArea(faces); };

function corners(d, amountMm, how) {
  const before = area(d);
  let out;
  try { out = d[how](amountMm); } catch { out = null; }
  if (!out || Math.abs(area(out) - before) < 1e-6) {
    throw new Fault(`no corner here can be ${how === "fillet" ? "rounded" : "cut off"} by ${amountMm} mm: it is too large, or there are no corners`);
  }
  remarks.length = 0;
  return new Outline(out);
}

/** An involute gear outline; all sizes in mm and degrees. */
export function gearPoints(teeth, module, pressure, backlash, shiftBy = 0) {
  const a = pressure * Math.PI / 180, rp = teeth * module / 2, rb = rp * Math.cos(a);
  const ra = rp + module * (1 + shiftBy), rf = rp - module * (1.25 - shiftBy);
  const inv = x => Math.tan(x) - x;
  const half = (Math.PI / 2 + 2 * shiftBy * Math.tan(a)) / teeth - backlash / (2 * rp) + inv(a);
  const at = radius => half - inv(Math.acos(Math.min(1, rb / radius)));
  if (at(ra) <= 0) throw new Fault("these teeth come to a point: use a smaller pressure angle, or fewer mm of module");
  const from = Math.max(rb, rf), flank = [];
  for (let i = 0; i <= 8; i++) { const q = from + (ra - from) * (i / 8) ** 1.5; flank.push([q, at(q)]); }
  return { flank, rf, ra, rp, pitch: 2 * Math.PI / teeth };
}
function gear(teeth, module, pressure, backlash) {
  const { flank, rf, pitch } = gearPoints(teeth, module, pressure, backlash);
  const polar = (q, t) => [q * Math.cos(t), q * Math.sin(t)];
  const start = -flank[0][1];
  const pen = r.draw(polar(rf, start));
  for (let i = 0; i < teeth; i++) {
    const c = i * pitch;
    if (flank[0][0] > rf + 1e-6) pen.lineTo(polar(flank[0][0], c - flank[0][1]));
    // Rising flank, tip, falling flank, root.
    for (const [q, t] of flank.slice(1)) pen.lineTo(polar(q, c - t));
    const [tip, t] = flank.at(-1);
    pen.threePointsArcTo(polar(tip, c + t), polar(tip, c));
    for (const [q, t] of flank.slice(0, -1).reverse()) pen.lineTo(polar(q, c + t));
    if (flank[0][0] > rf + 1e-6) pen.lineTo(polar(rf, c + flank[0][1]));
    const next = c + pitch + start;
    const mid = polar(rf, (c + flank[0][1] + next) / 2);
    if (i < teeth - 1) pen.threePointsArcTo(polar(rf, next), mid);
    else pen.threePointsArcTo(polar(rf, start), mid);
  }
  return new Outline(pen.close());
}

export const pieces = {
  line(args) { return new Piece("line", { to: point(args[0], "the end of the line") }); },
  arc(args, n) {
    only(n, ["through", "bulge"], "arc()");
    const to = point(args[0], "the end of the arc");
    if (n.through) return new Piece("arc", { to, through: point(n.through, "through") });
    if (n.bulge !== undefined) return new Piece("bulge", { to, by: len(n.bulge, "bulge") });
    return new Piece("tangent", { to });
  },
  spline(args) {
    if (!args.length) throw new Fault("spline() needs the points it passes");
    return new Piece("spline", { points: args.map(p => point(p, "a point of the spline")) });
  },
};
export function follow(pen, list) {
  for (const x of list) {
    if (Array.isArray(x)) pen.lineTo(point(x));
    else if (!(x instanceof Piece)) throw new Fault("a path is made of points, line(), arc() and spline()");
    else if (x.kind === "line") pen.lineTo(x.to);
    else if (x.kind === "arc") pen.threePointsArcTo(x.to, x.through);
    else if (x.kind === "bulge") pen.sagittaArcTo(x.to, x.by);
    else if (x.kind === "tangent") pen.tangentArcTo(x.to);
    else for (const p of x.points) pen.smoothSplineTo(p);
  }
  return pen;
}

const at = (n, d) => { const [x, y] = n.at ? point(n.at, "at") : [0, 0]; return new Outline(x || y ? d.translate(x, y) : d); };

export const outlines = {
  circle(args, n) {
    only(n, ["at", "d", "r"], "circle()");
    if (args[0]) n = { ...n, at: args[0] };
    return at(n, r.drawCircle(radius(n, "circle()")));
  },
  ellipse(args, n) {
    only(n, ["at", "size"], "ellipse()");
    const [w, h] = point(n.size, "size");
    const d = w >= h ? r.drawEllipse(w / 2, h / 2) : r.drawEllipse(h / 2, w / 2).rotate(90);
    return at(n, d);
  },
  rect(args, n) {
    only(n, ["at", "size", "round", "from"], "rect()");
    const [w, h] = point(n.size ?? args[0], "size");
    positive(w, "the width"); positive(h, "the height");
    const round = n.round ? len(n.round, "round") : 0;
    if (round * 2 > Math.min(w, h) + 1e-9) throw new Fault("round is more than half the smaller side");
    let d = r.drawRoundedRectangle(w, h, Math.min(round, Math.min(w, h) / 2 - 1e-6));
    if (n.from) { const [x, y] = point(n.from, "from"); d = d.translate(x + w / 2, y + h / 2); }
    return at(n, d);
  },
  slot(args, n) {
    only(n, ["d"], "slot()");
    const a = point(args[0], "the start"), b = point(args[1], "the end"), q = radius(n, "slot()");
    const l = Math.hypot(b[0] - a[0], b[1] - a[1]);
    if (l < 1e-6) throw new Fault("the slot's two ends are the same point");
    const [nx, ny] = [-(b[1] - a[1]) / l * q, (b[0] - a[0]) / l * q], [ux, uy] = [(b[0] - a[0]) / l * q, (b[1] - a[1]) / l * q];
    return new Outline(r.draw([a[0] - nx, a[1] - ny]).lineTo([b[0] - nx, b[1] - ny])
      .threePointsArcTo([b[0] + nx, b[1] + ny], [b[0] + ux, b[1] + uy]).lineTo([a[0] + nx, a[1] + ny])
      .threePointsArcTo([a[0] - nx, a[1] - ny], [a[0] - ux, a[1] - uy]).close());
  },
  polygon(args, n) {
    only(n, ["at", "sides", "across", "d"], "polygon()");
    if (n.sides !== undefined) {
      const sides = count(n.sides, "sides", 360);
      if (sides < 3) throw new Fault("a polygon has at least 3 sides");
      const q = n.across !== undefined ? positive(len(n.across, "across"), "across") / 2 / Math.cos(Math.PI / sides) : radius(n, "polygon()");
      return at(n, r.drawPolysides(q, sides));
    }
    const pts = (args.length === 1 && Array.isArray(args[0]?.[0]) ? args[0] : args).map(p => point(p, "a corner"));
    if (pts.length < 3) throw new Fault("polygon() needs at least 3 corners, or sides: and across:");
    const pen = r.draw(pts[0]);
    pts.slice(1).forEach(p => pen.lineTo(p));
    return at(n, pen.close());
  },
  path(args) {
    if (args.length < 3) throw new Fault("path() needs a starting point and at least two pieces");
    return new Outline(follow(r.draw(point(args[0], "the start")), args.slice(1)).close());
  },
  gear(args, n) {
    only(n, ["module", "pressure_angle", "backlash"], "gear()");
    const teeth = count(args[0] ?? n.teeth, "the number of teeth", 300);
    if (teeth < 6) throw new Fault("a gear needs at least 6 teeth");
    return gear(teeth, positive(len(n.module, "module"), "module"), n.pressure_angle ? angle(n.pressure_angle, "pressure_angle") : 20,
      n.backlash ? len(n.backlash, "backlash") : 0.1);
  },
  round: args => corners(shape(args[0], "what round() rounds"), len(args[1], "the radius"), "fillet"),
  bevel: args => corners(shape(args[0], "what bevel() cuts"), len(args[1], "the size"), "chamfer"),
  offset: args => new Outline(shape(args[0], "what offset() grows").offset(len(args[1], "the distance"))),
  move: args => { const [x, y] = point(args[1], "the distance"); return new Outline(shape(args[0], "what move() moves").translate(x, y)); },
  turn: (args, n) => new Outline(shape(args[0], "what turn() turns").rotate(angle(args[1], "the angle"), n.around ? point(n.around) : [0, 0])),
  mirror(args, n) {
    const d = shape(args[0], "what mirror() mirrors");
    const axis = n.across?.axis ?? "y";
    return new Outline(d.mirror(axis === "x" ? [1, 0] : [0, 1], [0, 0], "plane"));
  },
  row(args, n) {
    only(n, ["count", "step"], "row()");
    const d = shape(args[0], "what row() repeats"), [x, y] = point(n.step, "step");
    return join(Array.from({ length: count(n.count, "count") }, (_, i) => d.translate(x * i, y * i)));
  },
  ring(args, n) {
    only(n, ["count", "around", "angle"], "ring()");
    const d = shape(args[0], "what ring() repeats"), k = count(n.count, "count");
    const step = n.angle ? angle(n.angle, "angle") : 360 / k;
    return join(Array.from({ length: k }, (_, i) => d.rotate(step * i, n.around ? point(n.around) : [0, 0])));
  },
};
const join = list => new Outline(list.reduce((a, b) => a.fuse(b)));

export function combine(op, a, b) {
  if (!(a instanceof Outline && b instanceof Outline)) return undefined;
  if (op === "+") return new Outline(a.drawing.fuse(b.drawing));
  if (op === "-") return new Outline(a.drawing.cut(b.drawing));
  if (op === "*") return new Outline(a.drawing.intersect(b.drawing));
  return undefined;
}

