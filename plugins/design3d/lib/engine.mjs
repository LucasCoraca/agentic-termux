// The kernel's own process: opens designs, builds them, and answers questions about them.
import { readFileSync } from "node:fs";
import { buildAssembly, setPose, solve } from "./assembly.mjs";
import { bestWay, boxAt, collisions, runChecks } from "./checks.mjs";
import { FORMATS } from "./export.mjs";
import { bulky, fits, meshOfThing } from "./fit.mjs";
import { Fault, parse, round, setParam } from "./lang.mjs";
import { meshOf } from "./mesh.mjs";
import { load, r, reason } from "./occ.mjs";
import { buildPart } from "./part.mjs";
import { printed } from "./printing.mjs";
import { pull } from "./pull.mjs";
import { Project } from "./project.mjs";
import { VIEWS, colorOf, picture } from "./render.mjs";
import { places, stress } from "./stress.mjs";

const cache = new Map();

async function open({ design, file, params = {}, changed = {} }) {
  await load();
  const p = new Project(design);
  p.checkFormats();
  file ??= p.main();
  if (!file) throw new Error(`"${design}" has no .part or .asm file yet`);
  const key = [p.works, file, JSON.stringify([params, changed]), p.stamp()].join("\n");
  if (cache.has(key)) return cache.get(key);
  const imported = new Map();
  for (const f of p.files()) if (/\.(step|stp|stl)$/i.test(f) && usesFile(p, f)) {
    const blob = new Blob([readFileSync(p.file(f))]);
    imported.set(f, await (/stl$/i.test(f) ? r.importSTL(blob) : r.importSTEP(blob)));
  }
  const files = {
    read: name => p.read(name), imported: name => imported.get(name),
    name: (n, ending) => n.endsWith(ending) ? n : n + ending,
  };
  // Settings from the sliders: {"file.part": {width: 60}} in the parameter's own unit.
  const texts = new Map(Object.entries(changed));
  for (const [f, values] of Object.entries(params)) {
    let text = texts.get(f) ?? p.read(f);
    for (const [k, v] of Object.entries(values)) text = setParam(text, f, k, v);
    texts.set(f, text);
  }
  if (texts.size) { const read = files.read; files.read = n => texts.get(n) ?? read(n); }
  const model = file.endsWith(".asm") ? buildAssembly(file, files) : buildPart(file, files);
  model.design = design;
  if (cache.size >= 3) cache.delete(cache.keys().next().value);
  cache.set(key, model);
  return model;
}
const usesFile = (p, f) => p.files().some(x => x.endsWith(".part") && p.read(x).includes(`"${f}"`));
const forPrinting = p => p.role !== "bolt" && (p.made[0] ? p.made[0].process === "print" : !p.materialData || p.materialData.printed);
const partsOf = m => m.kind === "assembly" ? [...new Set(m.instances.map(i => i.part))] : [m];

function posed(model, joints) {
  if (model.kind !== "assembly") return;
  const known = model.joints.filter(j => j.type !== "fixed" && j.type !== "close");
  for (const k of Object.keys(joints ?? {})) if (!known.some(j => j.name === k)) throw new Error(`there is no moving joint "${k}"; there are ${known.map(j => j.name).join(", ") || "none"}`);
  model.last = null;
  const state = solve(model, joints ?? {});
  if (state.open) throw new Error(`the parts cannot reach that position: the loop misses by ${state.open} mm`);
  setPose(model, state);
}
function summary(model) {
  const parts = partsOf(model), notes = [...model.notes, ...(model.kind === "assembly" ? parts.flatMap(p => p.notes) : [])];
  const boxes = model.kind === "assembly" ? model.instances.map(i => boxAt(i)) : [model.box];
  const size = [0, 1, 2].map(k => Math.max(...boxes.map(b => b[1][k])) - Math.min(...boxes.map(b => b[0][k])));
  return {
    file: model.file, title: model.title, kind: model.kind, size: size.map(v => round(v, 2)), volume: model.volume, mass: model.mass,
    things: (model.things ?? []).map(t => ({ name: t.name, room: t.room, mass: t.mass, size: t.size ?? null })),
    names: model.kind === "part" ? model.features.map(f => f.name) : [],
    notes: notes.map(n => ({ ...n })), warnings: [...model.warnings, ...parts.filter(p => p !== model).flatMap(p => p.warnings)],
    parts: parts.map(p => ({ file: p.file, title: p.title, count: model.kind === "assembly" ? model.instances.filter(i => i.part === p).length : 1, material: p.material,
      mass: p.mass, size: p.box[1].map((v, k) => round(v - p.box[0][k], 2)), features: p.features, params: p.params, made: p.made, threads: p.threads, role: p.role })),
    params: model.kind === "assembly" ? model.params : [],
    joints: model.kind === "assembly" ? model.joints.filter(j => j.type !== "close").map(j => ({ name: j.name, type: j.type, between: [j.a.id, j.b.id], limit: j.limit, value: round(model.values[j.name] ?? j.value, 3) })) : [],
  };
}

const ops = {
  async build(q) { const m = await open(q); posed(m, q.joints); return summary(m); },
  async picture(q) {
    const m = await open(q);
    if (typeof q.view === "string" && !VIEWS[q.view]) throw new Error(`there is no view "${q.view}"; there are ${Object.keys(VIEWS).join(", ")}`);
    posed(m, q.joints);
    return picture(m, q);
  },
  async check(q) {
    const m = await open(q), out = [];
    posed(m);
    if (m.kind === "assembly") for (const p of partsOf(m)) if (p.checks.length) out.push(...runChecks(p));
    out.push(...runChecks(m));
    if (m.kind === "part") out.push(...fits(m, { stands: !!q.stands }));
    let drawn = null;
    if (m.kind === "assembly" && !m.checks.some(c => c.text.startsWith("no_collisions"))) drawn = collisions(m).found.map(f => ({ a: f.a, b: f.b, mm: round(f.mm, 2), at: f.at.map(v => round(v, 1)) }));
    return { unmarked: !!m.things?.some(t => !t.room) && !m.things.some(t => t.room), checks: out, collisions: drawn, bulky: partsOf(m).map(p => ({ title: p.title, text: bulky(p) })).filter(b => b.text) };
  },
  async measure(q) {
    const m = await open(q);
    posed(m, q.joints);
    const text = `partdown 3\n${m.kind} "q" {\n${q.what.map(w => `check ${w.replaceAll("\n", " ")} >= 0`).join("\n")}\n}`;
    const asked = parse(text, "question").statements;
    return runChecks({ ...m, names: m.names, checks: asked }).map((x, i) => ({ what: q.what[i], answer: x.detail.replace(/^measured /, "") }));
  },
  async printing(q) {
    const m = await open(q), bed = q.bed ?? [220, 220, 250];
    return partsOf(m).filter(forPrinting).map(p => {
      const ways = bestWay(p), size = p.box[1].map((v, k) => v - p.box[0][k]), s = [...size].sort((a, b) => a - b), b = [...bed].sort((x, y) => x - y);
      return { title: p.title, file: p.file, fits: s.every((v, i) => v <= b[i]), size: size.map(v => round(v, 1)), ways: ways.slice(0, 3).map(w => ({ down: w.down, support: round(w.support / 100, 1), base: round(w.base / 100, 1), height: round(w.height, 1) })) };
    });
  },
  async export(q) {
    if (!Object.hasOwn(FORMATS, q.format)) throw new Error(`the format is one of ${Object.keys(FORMATS).join(", ")}`);
    const m = await open(q);
    posed(m, q.joints);
    return FORMATS[q.format](m, q.down);
  },
  async stress(q) { return stress(await open({ design: q.design, file: q.test.part }), q.test, q.quick); },
  async places(q) { return places(await open({ design: q.design, file: q.test.part }), q.test); },
  /** The file's text after a flat face is pulled. Nothing is written. */
  async pull(q) {
    const m = await open(q), p = new Project(q.design);
    return pull(partsOf(m).filter(x => x.file === q.part), p.read(q.part), q);
  },
  async printed(q) { const m = await open(q); return partsOf(m).map((p, i) => ({ mesh: i, part: p, count: m.kind === "assembly" ? m.instances.filter(x => x.part === p).length : 1 })).filter(x => forPrinting(x.part)).map(({ mesh, part, count }) => ({ mesh, count, ...printed(part) })); },
  /** Everything the viewer draws and moves. */
  async view(q) {
    const m = await open(q);
    posed(m);
    const parts = partsOf(m), asm = m.kind === "assembly";
    return {
      ...summary(m), ground: asm ? m.ground.id : null,
      meshes: parts.map((p, i) => { const g = meshOf(p, 0.08); return { file: p.file, title: p.title, color: colorOf(p, i), material: p.material, density: p.density, volume: p.volume, centre: p.centre, box: p.box, groups: g.groups,
        vertices: Float32Array.from(g.vertices), normals: Float32Array.from(g.normals), triangles: Uint32Array.from(g.triangles), lines: Float32Array.from(g.lines) }; }),
      things: (m.things ?? []).map(t => { const g = meshOfThing(t); return { name: t.name, room: t.room, vertices: [...g.vertices].map(v => round(v, 2)), triangles: [...g.triangles] }; }),
      instances: asm ? m.instances.map(i => ({ id: i.id, mesh: parts.indexOf(i.part), pose: i.pose })) : [{ id: m.title, mesh: 0, pose: [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0] }],
      motion: asm ? m.joints.map(j => ({ name: j.name, type: j.type, a: j.a.id, b: j.b.id, fa: j.fa, fb: j.fb, value: j.value, limit: j.limit, pitch: j.pitch, axis: j.axis, follows: j.follows })) : [],
    };
  },
};

process.on("message", async ({ id, op, q }) => {
  try {
    if (!Object.hasOwn(ops, op)) throw new Error("unknown request");
    process.send({ id, result: await ops[op](q) });
  } catch (err) {
    const known = err instanceof Fault || err?.constructor === Error;
    process.send({ id, error: { message: known ? err.message : reason(err), file: err?.file, line: err?.line, stack: known ? undefined : err?.stack } });
  }
});
process.on("disconnect", () => process.exit(0));
