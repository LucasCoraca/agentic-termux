// The "Try it" and "Build it" tabs: JSON files, checked here for both the agent and the viewer.
import { Fault, Q, amount, evaluate, format, parse } from "./lang.mjs";
import { MOVES } from "./motion.mjs";

export const PHYSICS = 1;
const list = x => Array.isArray(x) ? x : [];
export function readTab(text, file) {
  let t;
  try { t = JSON.parse(text); } catch (e) { throw new Fault(`this is not valid JSON: ${e.message}`, { file }); }
  if (typeof t.title !== "string") throw new Fault('a tab needs a "title"', { file });
  return t;
}

/** Works out "2 N/mm * lever * lever" with the tab's own names. */
export function worth(text, names, file) {
  if (typeof text === "number") return text;
  if (typeof text !== "string") throw new Fault("a value is written as text with its unit, like \"0.2 Nm\"", { file });
  const s = parse(`partdown 3\npart "q" { q = ${text.replaceAll("\n", " ")} }`, file).statements;
  if (s.length !== 1) throw new Fault("this is more than one value", { file });
  return evaluate(s[0].expr, { get: n => names[n], call: n => { throw new Fault(`there is no ${n}()`); } });
}

const FORCE = { deg: "Nmm", mm: "N" };
/**
 * Everything the simulation needs, in mm, deg, N, g and s. `view` is what the kernel says about the design.
 * Problems are thrown with the place they are at.
 */
export function readTry(tab, view, file = "try_it.tab.txt") {
  const wrong = m => { throw new Fault(m, { file }); };
  if (tab.physics !== undefined && tab.physics !== PHYSICS) wrong(`this tab is for physics generation ${tab.physics}, but this viewer speaks ${PHYSICS}`);
  if (!["simulated", "animated"].includes(tab.result)) wrong('"result" is "simulated" or "animated"');
  const moving = view.motion.filter(j => MOVES[j.type]), names = {};
  if (!moving.length) wrong("nothing in this design moves: it has no revolute, prismatic or threaded joint");
  const known = n => moving.find(j => j.name === n) ?? wrong(`there is no moving joint "${n}"; there are ${moving.map(j => j.name).join(", ")}`);
  const of = (x, unit, what) => { try { return amount(worth(x, names, file), unit, what); } catch (e) { e.file = file; throw e; } };
  for (const [k, v] of Object.entries(tab.let ?? {})) names[k] = worth(v, names, file);
  // Written as force per speed: "0.01 Nm*s/deg", "0.2 N*s/mm".
  const damping = (x, u, name) => {
    const v = worth(x, names, file), d = u === "deg" ? [1, -1, 1, 0, 1] : [-1, 0, 1, 0, 1];
    if (v !== 0 && !(v instanceof Q && String(v.d) === String(d))) wrong(`the damping of "${name}" is force per speed: "0.01 Nm * 1 s / 1 deg" or "0.2 N * 1 s / 1 mm"`);
    return v.v ?? 0;
  };
  const joints = {};
  for (const [name, j] of Object.entries(tab.joints ?? {})) {
    const u = MOVES[known(name).type];
    for (const k of Object.keys(j)) if (!["spring", "rest", "friction", "damping"].includes(k)) wrong(`joint "${name}" has no "${k}"; it takes spring, rest, friction and damping`);
    joints[name] = {
      spring: j.spring === undefined ? 0 : of(j.spring, u === "deg" ? "Nmm/deg" : "N/mm", `the spring of "${name}"`),
      rest: j.rest === undefined ? 0 : of(j.rest, u, `the rest of "${name}"`),
      friction: j.friction === undefined ? 0 : of(j.friction, FORCE[u], `the friction of "${name}"`),
      damping: j.damping === undefined ? null : damping(j.damping, u, name),
    };
  }
  const ids = view.instances.map(i => i.id);
  const contact = list(tab.contact).map(p => { if (!Array.isArray(p) || p.length !== 2 || !p.every(x => ids.includes(x))) wrong(`"contact" lists pairs of parts, from ${ids.join(", ")}`); return p; });
  const scenes = list(tab.scenes).map((s, n) => {
    if (typeof s.title !== "string" || !list(s.moves).length) wrong(`scene ${n + 1} needs a "title" and "moves"`);
    const moves = s.moves.map(m => {
      const j = known(m.drive), u = MOVES[j.type], to = of(m.to, u, '"to"');
      if (j.limit && (to < j.limit[0] - 1e-6 || to > j.limit[1] + 1e-6)) wrong(`"${s.title}" drives ${j.name} to ${to} ${u}, but it only goes from ${j.limit.join(" to ")}`);
      const start = Number(m.t ?? 0), over = Number(m.over ?? 1), hold = Number(m.hold ?? 0);
      if (![start, over, hold].every(v => v >= 0 && v <= 120)) wrong('"t", "over" and "hold" are seconds');
      if (m.most === undefined && tab.result === "simulated") wrong(`"${s.title}" must say how hard it may push: "most": "${u === "deg" ? "5 Nm" : "50 N"}"`);
      return { t: start, over, hold, joint: j.name, to, by: m.by ?? "hand", most: m.most === undefined ? Infinity : of(m.most, FORCE[u], '"most"') };
    });
    const expect = list(s.expect).map(e => {
      const m = /^(min|max|end|force)\(([a-z0-9_]+)\)\s*(<=|>=|<|>)\s*(.+)$/.exec(e);
      if (!m) wrong(`"${e}" is not an expectation: write max(joint) >= 10 deg, min(…), end(…) or force(…) for the largest push`);
      const u = MOVES[known(m[2]).type];
      return { text: e, what: m[1], joint: m[2], op: m[3], value: of(m[4], m[1] === "force" ? FORCE[u] : u, "the expected value") };
    });
    return { title: s.title, moves, expect, seconds: Math.max(...moves.map(m => m.t + m.over + m.hold)) + 1.2 };
  });
  // Springs and bushings change length with the joints: drawn that way, while their force comes from "joints".
  const at0 = Object.fromEntries(moving.map(j => [j.name, j.value]));
  const flexible = Object.entries(tab.flexible ?? {}).map(([id, f]) => {
    if (!ids.includes(id)) wrong(`"flexible" names "${id}", which is not in the design; there are ${ids.join(", ")}`);
    if (typeof f?.length !== "string") wrong(`"flexible" needs a "length" for "${id}", like "40 mm + slide"`);
    if (!(amount(readout(f.length, names, moving, at0, {}, file), "mm", `the length of "${id}"`) > 0)) wrong(`the length of "${id}" must be more than 0`);
    return { id, length: f.length };
  });
  const props = list(tab.props).map(p => {
    if (!["box", "cylinder", "sphere"].includes(p.shape)) wrong('a prop\'s "shape" is box, cylinder or sphere');
    const v = (x, what) => { if (!Array.isArray(x) || x.length !== 3 || !x.every(Number.isFinite)) wrong(`a prop's "${what}" is three numbers in mm`); return x; };
    return { shape: p.shape, at: v(p.at, "at"), size: v(p.size, "size"), color: /^#[0-9a-f]{6}$/i.test(p.color ?? "") ? p.color : "#9aa0a6", solid: p.solid === true, with: p.with && ids.includes(p.with) ? p.with : null };
  });
  const readouts = list(tab.readouts).map(o => {
    if (typeof o.label !== "string" || typeof o.value !== "string") wrong('a readout needs a "label" and a "value", like "pedal * 4"');
    const zero = readout(o.value, names, moving, Object.fromEntries(moving.map(j => [j.name, j.value])), {}, file);
    return { label: o.label, value: o.value, unit: zero instanceof Q ? zero.unit : "" };
  });
  return { title: tab.title, about: tab.about ?? "", simulated: tab.result === "simulated", gravity: tab.gravity !== false, names, joints, contact, scenes, props, flexible, readouts, camera: tab.camera ?? "home" };
}
/** A readout's figure. Joints are known by name, and how hard they are pushed as NAME_force. */
export function readout(text, names, moving, values, forces, file) {
  const all = { ...names };
  for (const j of moving) {
    const u = MOVES[j.type];
    all[j.name] = new Q(values[j.name] ?? 0, u === "deg" ? [0, 1, 0, 0, 0] : [1, 0, 0, 0, 0]);
    all[j.name + "_force"] = new Q(forces[j.name] ?? 0, u === "deg" ? [1, 0, 1, 0, 0] : [0, 0, 1, 0, 0]);
  }
  return worth(text, all, file);
}
export const shown = v => format(v);

export function readBuild(tab, view, file = "build_it.tab.txt") {
  const wrong = m => { throw new Fault(m, { file }); };
  const ids = view.instances.map(i => i.id);
  // One part has only one name to give, and nothing to put together.
  const only = ids.length === 1 && !list(tab.steps).some(s => list(s.moves).some(m => m.add !== undefined)) ? { add: ids[0], from: "+z" } : null;
  const steps = list(tab.steps).map((s, n) => {
    if (only && !n) s = { ...s, moves: [only] };
    if (ids.length === 1) s = { ...s, moves: list(s.moves).map(m => ({ ...m, add: ids[0] })) };
    if (typeof s.title !== "string") wrong(`step ${n + 1} needs a "title"`);
    const moves = list(s.moves).map(m => {
      if (!ids.includes(m.add)) wrong(`step ${n + 1} adds "${m.add}", which is not in the design; there are ${ids.join(", ")}`);
      const from = { "+x": [1, 0, 0], "-x": [-1, 0, 0], "+y": [0, 1, 0], "-y": [0, -1, 0], "+z": [0, 0, 1], "-z": [0, 0, -1] }[m.from ?? "+z"] ?? wrong('"from" is one of +x -x +y -y +z -z');
      return { add: m.add, from, by: String(m.by ?? ""), with: String(m.with ?? "") };
    });
    return { title: s.title, note: String(s.note ?? ""), moves };
  });
  if (!steps.length) wrong('"steps" is missing');
  const added = steps.flatMap(s => s.moves.map(m => m.add)), twice = added.find((a, i) => added.indexOf(a) !== i), never = ids.filter(i => !added.includes(i));
  if (twice) wrong(`"${twice}" is added twice`);
  if (never.length) wrong(`no step adds ${never.join(", ")}`);
  const text = x => list(x).map(v => typeof v === "string" ? { name: v, note: "", count: "" } : { name: String(v.name ?? ""), note: String(v.note ?? ""), count: String(v.count ?? "") });
  return { title: tab.title, about: String(tab.about ?? ""), buy: text(tab.buy), tools: text(tab.tools), making: text(tab.making), before: text(tab.before), steps };
}
