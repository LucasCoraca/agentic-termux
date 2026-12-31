// What the agent and the command line can do with a design. Every answer is text made of figures.
import { existsSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { ask } from "./kernel.mjs";
import { round } from "./lang.mjs";
import { VERDICTS, amountOf, verdict } from "./loads.mjs";
import { libraries } from "./occ.mjs";
import { Project, designs } from "./project.mjs";
import { done, finish, mayExport, mayWrite, next, note, planOf, setPlan, shape, stumble } from "./process.mjs";
import { Machine } from "./sim.mjs";
import { readBuild, readTab, readTry } from "./tabs.mjs";
import { readTest } from "./testfile.mjs";
import * as V from "./vec.mjs";

const grams = g => g == null ? "unknown (no material)" : g >= 1000 ? `${round(g / 1000, 2)} kg` : `${round(g, 1)} g`;
const place = e => e.file ? ` (${e.file}${e.line ? ":" + e.line : ""})` : "";
export const explain = e => `${e.message}${place(e)}`;
const mark = ok => ok === null ? "UNKNOWN" : ok ? "pass" : "FAIL";
export const project = name => { const p = new Project(name); if (!p.exists) throw new Error(`there is no design "${name}"; there are ${designs().map(d => d.name).join(", ") || "none yet"}`); return p; };

function describe(b) {
  const out = [`${b.title}: ${b.size.join(" × ")} mm, ${grams(b.mass)}`];
  for (const p of b.parts) {
    if (b.kind === "assembly") out.push(`- ${p.title}${p.count > 1 ? ` ×${p.count}` : ""} (${p.file}): ${p.size.join(" × ")} mm, ${p.material ?? "no material"}, ${grams(p.mass)} each`);
    out.push(`  steps: ${p.features.map(f => `${f.name} ${f.volume >= 0 ? "+" : "−"}${round(Math.abs(f.volume) / 1000, 2)} cm³`).join(", ")}`);
  }
  for (const t of b.things ?? []) out.push(`${t.room ? "room that must stay empty" : "real object"}: ${t.name}${t.size ? `, ${t.size.join(" × ")} mm` : ""}${t.mass ? `, ${grams(t.mass)}` : ""}`);
  for (const j of b.joints) if (j.type !== "fixed") out.push(`- joint ${j.name}: ${j.type}, ${j.between.join(" to ")}, now ${j.value}${j.limit ? `, from ${j.limit.join(" to ")}` : ", no limit"} ${j.type === "prismatic" ? "mm" : "deg"}`);
  for (const w of b.notes) out.push(`${w.fault ? "FAULT" : "note"}: ${w.text}${place(w)}`);
  return out.join("\n");
}
/** The user's hand edits and remarks the agent has not heard yet. */
export function news(p) {
  const list = p.heard(), copy = p.mirrored ? `\n\nNote: the designs cannot be written from here, so this is a copy in ${p.works}. The user's own design and viewer do not change.` : "";
  return copy + (list.length ? `\n\nThe user, in the viewer:\n${list.map(f => `- ${f.text}`).join("\n")}` : "");
}
/** Runs one stress test and keeps its result beside it. */
export async function runTest(p, name) {
  const file = name + ".test.txt", test = readTest(p.read(file), file), r = await ask("stress", { design: p.name, test }, 600);
  p.put(name + ".stress.txt", JSON.stringify({ format: 1, made: new Date().toISOString(), of: p.mark(file), version: p.versions().at(-1)?.n ?? null, ...r }));
  return r;
}

const WAYS = [["right", "left"], ["back", "front"], ["up", "down"]];
const way = v => { const n = V.norm(v); return v.map((x, i) => Math.abs(x) > 0.3 * n ? WAYS[i][x > 0 ? 0 : 1] : "").filter(Boolean).join(" and "); };
/** What a test really does to the part, in words, so that a wrong place is noticed. */
async function aim(p, file) {
  const test = readTest(p.read(file), file), at = await ask("places", { design: p.name, test }), spot = x => `${x.name || "a face"} at [${x.at.map(v => round(v, 1)).join(", ")}]`;
  const out = [`The test is ready. The part is held on ${at.hold.map(spot).join(", ")}.`];
  test.loads.forEach((l, i) => {
    const x = at.loads[i], pull = l.force && x.out && V.dot(V.unit(l.force), x.out) > 0.5;
    out.push(`- "${l.name ?? "load"}": ${amountOf(l)}${l.force ? ` towards the ${way(l.force)}` : ""}, on ${spot(x)}${pull ? ". This PULLS that face away from the part. If something should push on it, choose another face or turn the force around" : ""}`);
  });
  return out.join("\n");
}
/** Checks a file that is not geometry. */
async function review(p, name) {
  const view = await ask("view", { design: p.name });
  const tab = readTab(p.read(name), name);
  if (tab.steps) { const b = readBuild(tab, view, name); return `${name} is ready: ${b.steps.length} steps.`; }
  const t = readTry(tab, view, name);
  if (!t.simulated) return `${name} is ready. It is an animation, not a simulation: say so to the user.`;
  return simulate(view, t);
}
let physics;
const engine = () => physics ??= (async () => {
  const dir = join(libraries(), "@mujoco/mujoco"), init = (await import(pathToFileURL(join(dir, "mujoco.js")).href)).default;
  return init({ wasmBinary: readFileSync(join(dir, "mujoco.wasm")), print() {}, printErr() {} });
})();
async function simulate(view, tab) {
  const m = new Machine(await engine(), view, tab), out = [];
  for (const s of tab.scenes) {
    m.play(s);
    while (!m.run(0.05));
    out.push(`scene "${s.title}": ${m.joints.map(j => `${j.name} went from ${round(m.seen[j.name].min, 2)} to ${round(m.seen[j.name].max, 2)} ${j.k > 0.01 ? "deg" : "mm"}${m.seen[j.name].force > 1e-3 ? `, pushed with up to ${round(m.seen[j.name].force, 2)} ${j.k > 0.01 ? "Nmm" : "N"}` : ""}`).join("; ")}`);
    for (const v of m.verdict()) out.push(`  ${mark(v.ok)}: ${v.text} (simulated ${round(v.measured, 2)} ${v.unit})`);
  }
  return out.join("\n") || "the tab is ready; it has no scenes";
}

/** Builds after a change; keeps a version when it builds. */
async function settle(p, by, why, changed) {
  let text;
  const main = p.main();
  if (!main) return { text: "Saved. There is no .part or .asm file to build yet." };
  if (changed?.endsWith(".test.txt") && p.files().includes(changed)) {
    try { const text = await aim(p, changed); p.keep(by, why); return { text }; } catch (e) { return { text: `The test is saved, but it cannot run yet: ${explain(e)}`, failed: true }; }
  }
  try {
    // A part that is not in the assembly yet is built by itself first, so its faults are its own.
    if (changed?.endsWith(".part") && changed !== main) {
      const own = await ask("build", { design: p.name, file: changed });
      if (main.endsWith(".part")) {
        p.keep(by, why);
        return { file: changed, text: `${changed} builds, as a second part beside the design, which stays ${main}. check, stress and the user look at ${main}. Remove it when you are done, by writing it with empty content.\n${describe(own)}${own.notes.filter(f => f.fault).map(f => `\nFAULT: ${f.text}`).join("")}` };
      }
    }
    const b = await ask("build", { design: p.name });
    const faults = b.notes.filter(f => f.fault).map(f => f.text + place(f)), n = faults.length ? null : p.keep(by, why), now = shape(p);
    note(p, { built: { shape: now, kind: b.kind, parts: b.parts.length, moving: b.joints.filter(j => j.type !== "fixed").length, faults, things: (b.things ?? []).filter(t => !t.room).length, objects: (b.things ?? []).filter(t => !t.room).map(t => t.name), notes: b.notes.filter(f => !f.fault).length, size: b.size, mass: b.mass } });
    text = `It builds.${n ? ` Saved as version ${n}.` : " Not kept as a version, because of the fault below."}\n${describe(b)}`;
  } catch (e) {
    if (e.inside) process.stderr.write(e.inside + "\n");
    return { text: `It does NOT build: ${explain(e)}\nThe file is saved, but the user still sees the last version that builds.`, failed: true };
  }
  if (changed && /\.tab\.txt$/.test(changed)) {
    try { text = await review(p, changed); p.keep(by, why); } catch (e) { return { text: `The tab has a mistake: ${explain(e)}`, failed: true }; }
  } else {
    const old = [];
    for (const f of p.files().filter(f => f.endsWith(".tab.txt"))) try { await review(p, f); } catch (e) { old.push(`${f}: ${explain(e)}`); }
    if (old.length) text += `\nThese tabs no longer fit the design; correct them:\n${old.map(o => "- " + o).join("\n")}`;
    const tests = p.files().filter(f => f.endsWith(".stress.txt"));
    if (tests.length) text += `\nStress results are from before this change: run them again (${tests.map(t => t.replace(".stress.txt", "")).join(", ")}).`;
  }
  return { text };
}
const pictureOf = async (p, q = {}) => { try { return Buffer.from(await ask("picture", { design: p.name, ...q })); } catch { return null; } };
/** After a file changed: what the agent gets to see, and what that counts for. */
async function shown(p, r, file) {
  const picture = r.failed || /\.txt$/.test(file) ? null : await pictureOf(p, { both: true, ...r.file ? { file: r.file } : {} }), now = shape(p);
  if (picture) note(p, { looked: now, sketched: done(p).sketched ?? now });
  return { ...r, text: r.text + (picture ? "\nThe picture shows it from two sides. x (red) is right, y (green) is back, z (blue) is up." : "") + news(p), picture };
}

/** The designs this conversation works on. */
const known = new Set();
export const trust = name => known.add(name);

const all = {
  async plan({ design, title, ...answers }) {
    const p = new Project(design), fresh = !p.exists;
    // The same words lead to the same name: a new wish must not land in an old design, with its old tests.
    if (!fresh && answers.purpose !== undefined && !known.has(design) && p.main()) {
      let n = 2; while (new Project(`${design}-${n}`).exists) n++;
      return { text: `Not saved: there already is a design "${design}" ("${p.info.title}"), made earlier. For something new, call plan again with "design": "${design}-${n}". Only if the user wants that old one changed: call open first, then plan.`, failed: true, refused: true };
    }
    const now = setPlan(p.exists ? p : (p.create(title), p), answers);
    if (title && !fresh) p.info = { ...p.info, title };
    return { text: `The plan is saved${fresh ? " and the design is started" : ""}. It has ${Object.keys(now).filter(k => k !== "loosened").join(", ")}.${news(p)}` };
  },
  async finish({ design }) { const r = finish(project(design)); if (!r.failed) known.delete(design); return r; },
  async list() {
    const all = designs();
    return { text: all.length ? all.map(d => `- ${d.name}: ${d.title}`).join("\n") : "There are no designs yet." };
  },
  async open({ design, file }) {
    const p = project(design);
    if (file) return { text: p.read(file).slice(0, 60_000) + news(p) };
    let state;
    try { state = describe(await ask("build", { design })); } catch (e) { state = `It does not build: ${explain(e)}`; }
    const v = p.versions().at(-1);
    return { text: `${p.info.title} (${design})${v ? `, version ${v.n}` : ""}\nFiles: ${p.files().join(", ") || "none"}\n${state}${news(p)}` };
  },
  async write({ design, file, content, title }) {
    const p = new Project(design), fresh = !p.exists, no = content === "" ? null : mayWrite(p, file, content);
    if (no) return { ...no, text: no.text + news(p), refused: true };
    if (content === "" && (/\.(test|tab)\.txt$/.test(file) || file.endsWith(".part") && p.main() !== file) && !fresh) { p.read(file); p.remove(file); p.remove(file.replace(".test.txt", ".stress.txt")); return { text: `${file} is removed.${news(p)}` }; }
    p.create(title);
    if (title && !fresh) p.info = { ...p.info, title };
    if (typeof content !== "string") throw new Error("content is missing");
    if (/\.stress\.txt$|^design\.json$/.test(file)) throw new Error(`${file} is written by the plugin itself`);
    // The user may have changed this file in the viewer since the agent last looked.
    if (p.feed().some(f => f.changes) && existsSync(p.file(file))) return { text: `Not written: the user changed the design by hand since you last looked. Read ${file} again and put your change into it.${news(p)}`, failed: true };
    // The first part is the design; one that is only for trying something out does not take its place.
    if (file.endsWith(".part") && !p.info.first) p.info = { ...p.info, first: p.main()?.endsWith(".part") ? p.main() : file };
    p.put(file, content);
    return shown(p, await settle(p, "agent", `wrote ${file}`, file), file);
  },
  async edit({ design, file, old_text, new_text }) {
    const p = project(design), text = p.read(file), n = old_text ? text.split(old_text).length - 1 : 0;
    if (n !== 1) return { text: `Not changed: old_text is ${n ? `in ${file} ${n} times; add a line around it` : `not in ${file}. It now reads:\n${text.slice(0, 12_000)}`}${news(p)}`, failed: true };
    const changed = text.replace(old_text, () => new_text ?? ""), no = mayWrite(p, file, changed);
    if (no) return { ...no, text: no.text + news(p), refused: true };
    p.put(file, changed);
    return shown(p, await settle(p, "agent", `changed ${file}`, file), file);
  },
  async remove({ design, file }) { const p = project(design); p.read(file); p.remove(file); return settle(p, "agent", `removed ${file}`); },
  async look({ design, file, view, section, at, explode, hide, joints, zoom }) {
    const p = project(design), q = { design, file, view, explode, hide, joints, zoom, section: section ? { axis: section, at: at ?? 0.5 } : null };
    const picture = Buffer.from(await ask("picture", q));
    if (!file) note(p, { looked: shape(p) });
    return { text: `${view ?? "home"} view${section ? `, cut across ${section}` : ""}. x is red, y green, z blue. Quote sizes from measure, not from this picture.${news(p)}`, picture };
  },
  async measure({ design, file, what, joints }) {
    const p = project(design);
    if (!Array.isArray(what) || !what.length) throw new Error('what is a list, like ["mass", "size(x)", "clearance(base, lever)"]');
    return { text: (await ask("measure", { design, file, what, joints })).map(m => `${m.what}: ${m.answer}`).join("\n") + news(p) };
  },
  async check({ design, bed }) {
    const p = project(design), out = [], plan = planOf(p), c = await ask("check", { design, stands: plan?.placed === "stands" });
    for (const r of c.checks) out.push(`${mark(r.ok)}: ${r.text}${r.detail ? ` — ${r.detail}` : ""} (${r.file}:${r.line})`);
    if (!c.checks.length) out.push("The design states no checks.");
    if (c.collisions) out.push(c.collisions.length ? `FAIL: parts are inside each other: ${c.collisions.map(f => `${f.a} and ${f.b} by ${f.mm} mm near [${f.at.join(", ")}]`).join("; ")}` : "No parts are inside each other as drawn; the joints were not moved (add check no_collisions()).");
    const printing = await ask("printing", { design, bed }), moving = done(p).built?.moving, bad = c.checks.find(r => r.ok === false);
    const failed = bad ? bad.text + (bad.detail ? ` — ${bad.detail}` : "") : c.collisions?.length ? "parts are inside each other as drawn" : c.collisions && moving ? "the joints were not moved, because the .asm has no line check no_collisions()" : null;
    note(p, { checked: { shape: shape(p), fit: c.checks.filter(r => r.text && /^(a tap on|stands on| )|(fits|is free|stays in place|is held up)$/.test(r.text)).map(r => `${r.text}: ${r.detail}`), ok: !failed, failed, unknown: c.checks.filter(r => r.ok === null).map(r => r.text).join(", "), fits: printing.every(f => f.fits), tooBig: printing.filter(f => !f.fits).map(f => f.title).join(", ") } });
    for (const f of printing) {
      const w = f.ways[0];
      out.push(`printing ${f.title}: ${f.fits ? "fits the bed" : `does NOT fit the bed at ${f.size.join(" × ")} mm`}; best with its ${w.down} down: ${w.height} mm high, ${w.base} cm² on the bed, ${w.support} cm² of overhang past 45°`);
    }
    if (c.unmarked) out.push('NOT CHECKED: whether a cable, plug, hand or tool has the room it needs, because no room is marked. If the purpose needs one, add it, like free plug = cylinder(on: NAME.bottom, d: 12 mm, length: 30 mm), and check again.');
    for (const b of c.bulky ?? []) out.push(`note: ${b.title}: ${b.text}.`);
    return { text: out.join("\n") + news(p), failed: !!failed };
  },
  async stress({ design, test }) {
    const p = project(design), names = test ? [test.replace(/\.test\.txt$/, "")] : p.files().filter(f => f.endsWith(".test.txt")).map(f => f.slice(0, -9)), out = [];
    if (!names.length) throw new Error('there is no test yet: write NAME.test.txt first; help "tests" shows how');
    let failed = false;
    // A shape with faults of its own is not worth the minutes.
    if (done(p).built?.shape === shape(p) && done(p).built.faults?.length) return { text: `Not tested: the design has a fault. ${done(p).built.faults[0]}${news(p)}`, failed: true };
    for (const n of names) {
      let r;
      // One broken test does not hide the results of the others.
      try { r = await runTest(p, n); } catch (e) { failed = true; out.push(`${n}.test.txt did NOT run: ${e.message}${e.file && e.file !== "test" && !String(e.message).includes(e.file) ? place(e) : ""}\n  Write ${n}.test.txt again, or remove it by writing it with empty content if it belongs to an older shape.`); continue; }
      failed ||= !r.pass;
      out.push(`${r.title}: ${VERDICTS[verdict(r.safety, r.target)]}, safety factor ${r.safety} against a target of ${r.target}`,
        `  highest stress ${r.peak} MPa of ${r.allowed} MPa allowed, at [${r.at.join(", ")}]${r.feature ? ` on ${r.feature}` : ""}; bends by up to ${r.deflection} mm`, ...r.guesses.map(g => `  rests on: ${g}`));
    }
    p.keep("agent", "stress test");
    return { text: out.join("\n") + news(p), failed };
  },
  async export({ design, file, format, path, joints, draft }) {
    const p = project(design), no = format === "png" ? null : mayExport(p, draft === true || draft === "true");
    if (no?.failed) return no;
    format = (format ?? "step").toLowerCase();
    const to = path ? (path.startsWith("~/") ? join(homedir(), path.slice(2)) : isAbsolute(path) ? path : resolve(p.works, path)) : join(p.works, `${(file ?? p.main()).replace(/\.\w+$/, "")}.export.${format}`);
    const target = existsSync(to) && statSync(to).isDirectory() ? join(to, `${design}.${format}`) : to;
    if (!existsSync(dirname(target))) throw new Error(`the folder ${dirname(target)} does not exist`);
    if (path && existsSync(target)) throw new Error(`${target} already exists; choose another name`);
    const data = format === "png" ? await pictureOf(p, { file, width: 1600, height: 1200 }) : Buffer.from(await ask("export", { design, file, format, joints }));
    writeFileSync(target, data);
    return { text: `Wrote ${target} (${round(data.length / 1024, 0)} KB). Tell the user to have someone qualified check it before they rely on it.${no?.draft ? ` ${no.draft}` : ""}` };
  },
  async versions({ design, restore }) {
    const p = project(design);
    if (restore !== undefined) { const n = p.restore(Number(restore), "agent"); return { text: `The files are as in version ${restore} again; that is now version ${n}. Nothing was lost.` }; }
    return { text: p.versions().slice(-30).map(v => `${v.n}: ${v.time.slice(0, 16).replace("T", " ")}, ${v.by}: ${v.note}`).join("\n") || "no versions yet" };
  },
  async help({ topic }) {
    const text = readFileSync(new URL("../skills/3d-design/LANGUAGE.md", import.meta.url), "utf8"), parts = text.split(/^## /m).slice(1);
    const hit = topic && parts.find(p => p.toLowerCase().startsWith(topic.toLowerCase()));
    if (topic && !hit) throw new Error(`there is no help on "${topic}"; there is ${parts.map(p => p.split("\n")[0].toLowerCase()).join(", ")}`);
    return { text: hit ? "## " + hit : text };
  },
};
/** The same, with the next step at the end of every answer. */
export const tasks = Object.fromEntries(Object.entries(all).map(([name, run]) => [name, ["list", "help"].includes(name) ? run : async q => {
  const about = () => { try { const p = new Project(q.design); return p.exists ? p : null; } catch { return null; } };
  let r;
  try { r = await run(q); } catch (e) { const p = about(); if (p && /^(write|edit|plan)$/.test(name)) e.message += stumble(p, true); throw e; }
  const p = about();
  if (!p) return r;
  if (!r.refused && name !== "finish") known.add(q.design);
  const stuck = /^(write|edit|plan)$/.test(name) ? stumble(p, !!r.failed) : "";
  // A refusal already ends with what to do.
  return { ...r, text: r.text + stuck + (r.refused || name === "finish" || r.failed && /NEXT|Not exported/.test(r.text) ? "" : next(p)) };
}]));
