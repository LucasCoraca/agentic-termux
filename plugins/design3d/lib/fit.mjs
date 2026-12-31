// Whether the part does its work with the real objects it is for: they fit, they rest on it, what must stay free is
// free, and the whole does not fall over.
import { round } from "./lang.mjs";
import { meshOf } from "./mesh.mjs";
import { box, boxesApart, properties, r } from "./occ.mjs";
import { Feature } from "./part.mjs";
import * as V from "./vec.mjs";

/** What it must bear at least, for something that stands by itself: a firm tap, and leaning over a little. */
const TAP = 2, LEAN = 8;
const G = 9.81e-3; // N for a gram
const spot = p => `[${p.map(v => round(v, 1)).join(", ")}]`;

/** The piece two solids share: how deep it is and where, or null. */
function shared(a, b) {
  if (boxesApart(box(a), box(b), -1e-4) || r.measureDistanceBetween(a, b) > 1e-6) return null;
  const c = a.intersect(b);
  let volume = 0;
  try { volume = properties(c).volume; } catch { return null; }
  if (volume < 0.5) return null;
  const [lo, hi] = box(c), size = V.sub(hi, lo);
  return { mm: Math.min(...size), volume, at: V.mul(V.add(lo, hi), 0.5) };
}
/** Which solid of the part is in the way. */
function culprit(part, solid) {
  // Only what is really left of the part there: a solid that was cut away again is not in the way.
  solid = solid.intersect(part.solid);
  const all = [...part.names.values()].filter(f => f instanceof Feature && f.solids.length && !f.removes && !f.modifies && f.name).map(f => ({ n: f.name, v: f.solids.reduce((s, x) => s + (shared(x, solid)?.volume ?? 0), 0) })).filter(x => x.v > 0.5).sort((a, b) => b.v - a.v);
  return all.length ? `, in ${all.slice(0, 2).map(x => `"${x.n}"`).join(" and ")}` : "";
}
export function trianglesOf(m, out = []) {
  for (let t = 0; t < m.triangles.length; t += 3) out.push([0, 1, 2].map(k => { const i = m.triangles[t + k] * 3; return [m.vertices[i], m.vertices[i + 1], m.vertices[i + 2]]; }));
  return out;
}
export const meshOfThing = t => t.mesh ??= t.solid.mesh({ tolerance: 0.1, angularTolerance: 0.3 });
function blocked(o, d, triangles) {
  for (const [a, b, c] of triangles) {
    const e1 = V.sub(b, a), e2 = V.sub(c, a), h = V.cross(d, e2), k = V.dot(e1, h);
    if (Math.abs(k) < 1e-12) continue;
    const s = V.sub(o, a), u = V.dot(s, h) / k; if (u < 0 || u > 1) continue;
    const q = V.cross(s, e1), v = V.dot(d, q) / k; if (v < 0 || u + v > 1) continue;
    if (V.dot(e2, q) / k > 1e-6) return true;
  }
  return false;
}
/** Whether something half as thick as the room can leave it in a straight line somewhere. */
function open(room, walls, floor) {
  const [lo, hi] = box(room.solid), size = V.sub(hi, lo), middle = V.mul(V.add(lo, hi), 0.5), q = Math.min(...size) / 4;
  const ends = room.sides ?? Object.fromEntries(["start", "end"].map(k => [k, room.get(k)]).filter(([, f]) => f));
  const from = [middle, ...Object.values(ends).map(f => f.m ?? f.frame?.()).filter(Boolean).map(m => V.add(V.originOf(m), V.mul(V.sub(middle, V.originOf(m)), 0.15)))];
  for (const o of from) for (let i = -1; i <= 1; i++) for (let j = 0; j < 16; j++) {
    const a = j * Math.PI / 8, d = V.unit([Math.cos(a), Math.sin(a), i]), x = V.square(d), y = V.cross(d, x);
    if (floor !== null && d[2] < -0.1) continue;
    if ([[0, 0], [q, 0], [-q, 0], [0, q], [0, -q]].every(([u, v]) => !blocked(V.add(o, V.add(V.mul(x, u), V.mul(y, v))), d, walls))) return true;
  }
  return false;
}

/** The corners of what stands on the table, in order. */
function footprint(triangles, low) {
  const p = [...new Map(triangles.flat().filter(v => v[2] < low + 0.1).map(v => [`${round(v[0], 2)},${round(v[1], 2)}`, v])).values()].sort((a, b) => a[0] - b[0] || a[1] - b[1]);
  const turn = (o, a, b) => (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
  const half = list => { const h = []; for (const v of list) { while (h.length > 1 && turn(h.at(-2), h.at(-1), v) <= 1e-9) h.pop(); h.push(v); } return h.slice(0, -1); };
  return p.length < 3 ? p : [...half(p), ...half([...p].reverse())];
}
const SIDE = v => Math.abs(v[0]) > Math.abs(v[1]) ? v[0] > 0 ? "right" : "left" : v[1] > 0 ? "back (+y)" : "front (−y)";
/** How the part, with the things on it, stands on a table. */
function standing(part, things, triangles, low) {
  if (!part.mass) return [{ text: "stands on a table", ok: null, detail: "its weight is not known: give the part a material" }];
  const all = [{ m: part.mass, c: part.centre }, ...things.filter(t => t.mass).map(t => ({ m: t.mass, c: properties(t.solid).centre }))], mass = all.reduce((s, x) => s + x.m, 0);
  const c = V.mul(all.map(x => V.mul(x.c, x.m)).reduce(V.add), 1 / mass), hull = footprint(triangles, low), out = [];
  if (hull.length < 3) return [{ text: "stands on a table", ok: false, detail: `it touches the table at a point or a line only, near ${spot(triangles.flat().reduce((a, b) => b[2] < a[2] ? b : a))}: raise that, or give it a flat bottom at that height` }];
  const edges = hull.map((a, i) => { const b = hull[(i + 1) % hull.length], n = V.unit([b[1] - a[1], a[0] - b[0], 0]); return { a, n, room: V.dot(V.sub(a, c), n) }; });
  const least = edges.reduce((x, y) => y.room < x.room ? y : x), angle = Math.atan2(least.room, c[2] - low) * 180 / Math.PI;
  out.push({ text: "stands on a table", ok: angle >= LEAN, detail: angle <= 0 ? `it falls over by itself, to the ${SIDE(least.n)}: the weight is ${round(-least.room, 0)} mm outside of what touches the table. Make the base reach further there`
    : `it falls over when it is tilted by ${round(angle, 0)}° to the ${SIDE(least.n)}${angle < LEAN ? `; ${LEAN}° is the least. Make the base reach further there, or the whole lower` : ""}` });
  for (const t of things) {
    if (!t.leans) continue;
    const at = V.add(V.originOf(t.sides.front.m), V.mul(V.zOf(t.sides.top.m), t.size[1] * 0.3)), push = V.mul(t.leans, -1);
    let force = Infinity, side = null;
    for (const e of edges) {
      // About the edge: the push turns it over it, the weight holds it back.
      const turns = V.dot(push, e.n) * (at[2] - low) - push[2] * V.dot(V.sub(at, e.a), e.n);
      if (turns > 1e-6) { const f = mass * G * e.room / turns; if (f < force) { force = f; side = e; } }
    }
    if (side) out.push({ text: `a tap on ${t.name} does not tip it over`, ok: force >= TAP, detail: `it tips to the ${SIDE(side.n)} when ${t.name} is pushed near its top with ${round(force, 1)} N${force < TAP ? `; a firm tap is ${TAP} N. Make the base reach further there, or put more weight low down` : ""}` });
  }
  return out;
}

/** One row for each thing that was looked at: {text, ok, detail, line}. `stands`: it stands loose on a table. */
export function fits(part, { stands = false } = {}) {
  const triangles = trianglesOf(meshOf(part, 0.1)), low = part.box[0][2], things = part.things.filter(t => !t.room), rooms = part.things.filter(t => t.room), out = [];
  const say = (t, text, ok, detail) => out.push({ text, ok, detail, line: t.line, file: part.file });
  for (const t of things) {
    const hit = shared(t.solid, part.solid);
    if (hit) { say(t, `${t.name} fits`, false, `it is inside the part by ${round(hit.mm, 1)} mm near ${spot(hit.at)}${culprit(part, t.solid)}. Make room there${t.grown ? ` (cut(${t.name}, gap: 0.4 mm) after that solid cuts a pocket of exactly its shape)` : ""}, or move that solid`); continue; }
    const far = r.measureDistanceBetween(t.solid, part.solid);
    if (far > 0.5) { say(t, `${t.name} fits`, false, `it hangs in the air, ${round(far, 1)} mm from the part: nothing holds it`); continue; }
    if (stands && box(t.solid)[0][2] < low - 0.1) { say(t, `${t.name} fits`, false, `it reaches ${round(low - box(t.solid)[0][2], 1)} mm below the table`); continue; }
    // What leans pushes its foot away.
    const away = t.leans && t.floor ? V.unit(V.sub(t.leans, V.mul(t.floor, V.dot(t.leans, t.floor)))) : null;
    if (t.mass && ![1, 3, 6].some(k => shared(t.solid.clone().translate(...(t.leans ? V.mul(V.zOf(t.sides.top.m), -k) : [0, 0, -k])), part.solid))) say(t, `${t.name} is held up`, t.leans ? false : null, `nothing is under it, so it drops down${t.leans ? `: put a ledge at ${t.name}.bottom` : " unless screws or a tight fit hold it"}`);
    else if (away && away[2] < 0.15 && ![2, 5, 9, 14, 20].some(k => shared(t.solid.clone().translate(...V.mul(away, k)), part.solid))) say(t, `${t.name} stays in place`, false, `nothing stops its foot from sliding off to the ${SIDE(away)}: it needs an edge there`);
    else say(t, `${t.name} fits`, true, t.leans ? "it rests on the part and its foot is stopped" : "it touches the part and is not inside it");
  }
  for (const a of rooms) {
    const hit = shared(a.solid, part.solid), other = things.map(t => ({ t, hit: shared(a.solid, t.solid) })).find(x => x.hit), below = low - box(a.solid)[0][2];
    if (hit) say(a, `${a.name} is free`, false, `the part is in the way near ${spot(hit.at)}${culprit(part, a.solid)}, ${round(hit.mm, 1)} mm deep. Cut it away there, for example with cut(${a.name})`);
    else if (other) say(a, `${a.name} is free`, false, `${other.t.name} is in the way near ${spot(other.hit.at)}`);
    else if (stands && below > 0.1) say(a, `${a.name} is free`, false, `it reaches ${round(below, 1)} mm below the table. Raise what is above it by that much`);
    else if (!open(a, [...triangles, ...things.flatMap(t => trianglesOf(meshOfThing(t)))], stands ? low : null)) say(a, `${a.name} is free`, false, "it is closed in: nothing gets in or out of it. Open a way to the outside");
    else say(a, `${a.name} is free`, true, "nothing is in it, and there is a way out");
  }
  if (stands) for (const s of standing(part, things, triangles, low)) out.push({ ...s, line: 1, file: part.file });
  return out;
}
/** Printed thick through and through: grams and hours that do nothing. */
export function bulky(part) {
  if (!part.materialData?.printed || !(part.mass > 60)) return null;
  const thick = 2 * part.volume / r.measureArea(part.solid);
  return thick > 10 ? `it is ${round(part.mass, 0)} g, on average ${round(thick, 0)} mm thick all through. The middle of a thick block carries almost nothing: open it with a window, walls or ribs of 4 to 6 mm, unless the weight is wanted` : null;
}
