// Pulling a flat face by hand. It becomes two ordinary lines at the end of the .part file, which the agent can read and change.
import { Fault, round } from "./lang.mjs";
import { faceNames } from "./mesh.mjs";
import { isFlat, normalAt, touches } from "./occ.mjs";
import { Faces, Feature } from "./part.mjs";
import * as V from "./vec.mjs";

const n = v => String(round(v, 5)), pair = p => `[${n(p[0])} mm, ${n(p[1])} mm]`, triple = p => `[${p.map(v => n(v) + " mm").join(", ")}]`;

/** `parts`: the variants of the file in this design. Gives {text, said}. */
export function pull(parts, text, { at, out, mm }) {
  if (!parts.length) throw new Fault("this part is not in the design");
  if (![at, out].every(v => Array.isArray(v) && v.length === 3 && v.every(Number.isFinite)) || !Number.isFinite(mm) || Math.abs(mm) < 0.01 || Math.abs(mm) > 1000) throw new Fault("a face is pulled by 0.01 to 1000 mm");
  const found = parts.map(part => ({ part, i: part.solid.faces.findIndex(f => isFlat(f) && V.dot(normalAt(f, at), out) > 0.999 && touches(f, at, 0.02)) })).find(x => x.i >= 0);
  if (!found) throw new Fault("only a flat face can be pulled; leave a comment on this one for the agent");
  const { part, i } = found, face = part.solid.faces[i], by = `${n(Math.abs(mm))} mm`, name = faceNames(part)[i];

  // Pulled before by hand: the same step, longer or shorter.
  const again = /^(hand\d+)\.end$/.exec(name ?? "")?.[1], step = again && new RegExp(`^(\\s*${again} = extrude\\(${again}_outline, )([\\d.]+)( mm\\))$`, "m").exec(text);
  if (step && +step[2] + mm > 0.01) return { text: text.slice(0, step.index) + step[1] + n(+step[2] + mm) + step[3] + text.slice(step.index + step[0].length), said: `${name} by ${n(mm)} mm more` };

  // A name keeps the new piece on its face when a size changes; without one the place is written down.
  let on = null, m = null;
  const [feature, side] = (name ?? "").split("."), owner = side && part.names.get(feature);
  if (owner instanceof Feature) try { const f = owner.get(side); if (f instanceof Faces && f.on(part.solid).length === 1) { m = f.frame(); on = name; } } catch { /* it has no plane of its own */ }
  if (!on) {
    const x = V.square(out);
    m = V.frame(at, out, x);
    on = `place(origin: ${triple(at)}, z: [${out.map(n).join(", ")}], x: [${x.map(n).join(", ")}])`;
  }
  const inside = V.inverse(m), flat = p => V.apply(inside, p.toTuple()).slice(0, 2), loops = [face.clone().outerWire(), ...face.clone().innerWires()].map(w => loop(w, flat));
  let k = 1;
  while (new RegExp(`\\bhand${k}\\b`).test(text)) k++;
  const facing = V.dot(V.zOf(m), out) > 0, away = mm > 0;
  const lines = [
    `// by hand: pulled ${name || "a face"} ${away ? "out" : "in"} by ${by}`,
    `sketch hand${k}_outline on ${on} { outline = ${loops.join(" - ")} }`,
    away ? `hand${k} = extrude(hand${k}_outline, ${by}${facing ? "" : ", back: true"})` : `hand${k} = cut(extrude(hand${k}_outline, ${by}${facing ? ", back: true" : ""}))`,
  ];
  const all = text.split("\n"), last = all.findLastIndex(l => !l.trim().startsWith("//") && l.includes("}")), cut = all[last].lastIndexOf("}"), before = all[last].slice(0, cut);
  all.splice(last, 1, ...(before.trim() ? [before.trimEnd()] : []), ...lines.map(l => "  " + l), all[last].slice(cut));
  return { text: all.join("\n"), said: `${name || "a face"} pulled ${away ? "out" : "in"} by ${by}` };
}
/** A wire as the language writes it. */
function loop(wire, flat) {
  const left = wire.edges.map(e => ({ type: e.geomType, a: flat(e.pointAt(0)), m: flat(e.pointAt(0.5)), b: flat(e.pointAt(1)) }));
  if (left.some(e => !["LINE", "CIRCLE"].includes(e.type))) throw new Fault("the edge of this face is neither straight nor round, so it cannot be pulled by hand; leave a comment for the agent");
  const d = (p, q) => Math.hypot(p[0] - q[0], p[1] - q[1]);
  if (left.length === 1) { const { a, m } = left[0]; return `circle(${pair([(a[0] + m[0]) / 2, (a[1] + m[1]) / 2])}, d: ${n(d(a, m))} mm)`; }
  const first = left.shift(), chain = [first];
  let end = first.b;
  while (left.length) {
    let i = left.findIndex(e => d(e.a, end) < 1e-3 || d(e.b, end) < 1e-3);
    if (i < 0) throw new Fault("the outline of this face could not be followed");
    const [e] = left.splice(i, 1);
    if (d(e.a, end) >= 1e-3) [e.a, e.b] = [e.b, e.a];
    chain.push(e); end = e.b;
  }
  if (chain.every(e => e.type === "LINE")) return `polygon(${chain.map(e => pair(e.a)).join(", ")})`;
  return `path(${pair(first.a)}, ${chain.map((e, i) => { const to = pair(i === chain.length - 1 ? first.a : e.b); return e.type === "LINE" ? `line(${to})` : `arc(${to}, through: ${pair(e.m)})`; }).join(", ")})`;
}
