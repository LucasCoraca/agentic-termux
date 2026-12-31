// The way a design is made, in 19 steps. The tools hold the agent to it: what it must know first is asked for before a
// shape can be written, and every answer ends with the one thing to do next. Small models need that most.
import { createHash } from "node:crypto";
import { readFileSync, renameSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { TOO_EASY } from "./loads.mjs";
import { readTest } from "./testfile.mjs";

export const STAGES = ["Understand", "Design", "Build and correct", "Prove", "Finish"];
const PLACED = ["stands", "fastened", "hangs", "held"];
/** Small things that go into holes, not onto the part. */
const FASTENER = /screw|bolt|\bnut|washer|insert|rivet|nail|anchor|plug|glue|tape|magnet|filament|printer|spool/i;
const HARM = ["nothing", "damage", "injury"], SOURCES = ["standard", "measured", "looked up", "user", "guess"];
/** The lowest pass mark for what happens when it breaks. */
const LOWEST = { nothing: 1.5, damage: 2, injury: 4 };
const words = x => typeof x === "string" && x.trim().length > 1, number = x => typeof x === "number" && Number.isFinite(x) && x > 0;
const wrong = m => { throw new Error(m); };
const same = (a, b) => String(a ?? "").trim().toLowerCase() === String(b ?? "").trim().toLowerCase();

// ---------------------------------------------------------------- the plan

const list = (v, what, check) => {
  if (!Array.isArray(v)) wrong(`"${what}" is a list`);
  return v.map((x, i) => check(x, `${what} ${i + 1}`));
};
const texts = (x, at, need, may = []) => {
  if (!x || typeof x !== "object") wrong(`${at} is an object with ${need.join(", ")}`);
  for (const k of need) if (!words(String(x[k] ?? ""))) wrong(`${at} needs "${k}"`);
  return Object.fromEntries([...need, ...may].filter(k => x[k] !== undefined).map(k => [k, String(x[k]).slice(0, 400)]));
};
const FIELDS = {
  purpose: v => words(v) ? v.slice(0, 600) : wrong('"purpose" says in a sentence what it must do'),
  moves: v => typeof v === "boolean" ? v : wrong('"moves" is true or false'),
  carries_load: v => typeof v === "boolean" ? v : wrong('"carries_load" is true or false'),
  placed: v => PLACED.includes(v) ? v : wrong(`"placed" is one of ${PLACED.join(", ")}: "stands" loose on a table or floor, "fastened" with screws, a clamp or glue, "hangs" from something, or "held" in the hand`),
  if_it_breaks: v => HARM.includes(v) ? v : wrong(`"if_it_breaks" is one of ${HARM.join(", ")}`),
  guesses: v => list(v, "guesses", (x, at) => words(x) ? x.slice(0, 300) : wrong(`${at} is a sentence`)),
  loads: v => {
    const all = list(v, "loads", (x, at) => {
      const o = texts(x, at, ["name", "toward", "from"], ["breaks"]);
      if (!number(x.newtons) && !number(x.newton_metres)) wrong(`${at} ("${o.name}") needs "newtons", a number more than 0 (1 kg pulls with 9.8), or "newton_metres" for a twist`);
      return { ...o, ...(number(x.newtons) ? { newtons: x.newtons } : { newton_metres: x.newton_metres }) };
    });
    const twice = all.find((l, i) => all.findIndex(o => same(o.name, l.name)) !== i);
    if (twice) wrong(`two loads are called "${twice.name}"`);
    return all;
  },
  bought: v => list(v, "bought", (x, at) => { const o = texts(x, at, ["name", "size", "source"]); if (!SOURCES.includes(o.source)) wrong(`${at}: "source" is one of ${SOURCES.join(", ")}`); return o; }),
  holds: v => list(v, "holds", (x, at) => { const o = texts(x, at, ["name", "size", "source"]); if (!SOURCES.includes(o.source)) wrong(`${at}: "source" is one of ${SOURCES.join(", ")}`); return o; }),
  numbers: v => list(v, "numbers", (x, at) => texts(x, at, ["what", "value", "how"])),
  material: v => words(v) ? v.slice(0, 200) : wrong('"material" is a name like PETG'),
  print_side: v => words(v) ? v.slice(0, 300) : wrong('"print_side" says which side is down on the printer and why'),
  target: v => number(v) && v >= 1 ? v : wrong('"target" is the safety factor to reach'),
  review: v => list(v, "review", (x, at) => texts(x, at, ["risk", "answer"])),
  reviewer: v => ["sub-agent", "self"].includes(v) ? v : wrong('"reviewer" is "sub-agent" or "self"'),
};
export const PLAN_FIELDS = Object.keys(FIELDS);
export function planOf(p) { if (!p.files().includes("plan.json")) return null; try { return JSON.parse(p.read("plan.json")); } catch { return null; } }

/** What a change of the plan makes easier to pass. */
function easier(old, now) {
  const out = [];
  if (old.target && now.target < old.target) out.push(`the target from ${old.target} to ${now.target}`);
  if (HARM.indexOf(now.if_it_breaks) < HARM.indexOf(old.if_it_breaks)) out.push(`what happens if it breaks from "${old.if_it_breaks}" to "${now.if_it_breaks}"`);
  if (old.carries_load && now.carries_load === false) out.push("that it carries a load");
  for (const l of old.loads ?? []) {
    const n = (now.loads ?? []).find(x => same(x.name, l.name));
    if (!n) out.push(`the load "${l.name}" (taken out)`);
    else if ((n.newtons ?? 0) < (l.newtons ?? 0) || (n.newton_metres ?? 0) < (l.newton_metres ?? 0)) out.push(`the load "${l.name}" from ${amount(l)} to ${amount(n)}`);
  }
  return out;
}
const amount = l => l.newtons ? `${l.newtons} N` : `${l.newton_metres} Nm`;

/** Puts new answers into the plan. What makes the design easier to pass needs a reason, which the user gets to see. */
export function setPlan(p, fields) {
  const old = planOf(p) ?? {}, now = { ...old };
  // Small models tend to send lists and numbers as text.
  for (const [k, v] of Object.entries(fields)) {
    if (!Object.hasOwn(FIELDS, k)) continue;
    let x = v;
    if (typeof v === "string" && !["purpose", "material", "print_side", "if_it_breaks", "reviewer", "placed"].includes(k)) try { x = JSON.parse(v); } catch { /* said below */ }
    now[k] = FIELDS[k](x);
  }
  if (now.target !== undefined && now.if_it_breaks && now.target < LOWEST[now.if_it_breaks]) wrong(`the target must be at least ${LOWEST[now.if_it_breaks]} when breaking means "${now.if_it_breaks}"`);
  const less = p.versions().length ? easier(old, now) : [];
  if (less.length && !words(fields.reason)) wrong(`this makes the design easier to pass: ${less.join("; ")}. If the design is too weak, make it stronger instead. If the plan was wrong, send the same again with "reason"; the user will see it`);
  if (less.length) now.loosened = [...old.loosened ?? [], `${less.join("; ")}: ${fields.reason.slice(0, 300)}`];
  p.put("plan.json", JSON.stringify(now, null, 1) + "\n");
  return now;
}

// ---------------------------------------------------------------- what has been done, for which state of the shape

const FILE = ".progress.json";
export function done(p) { try { return JSON.parse(readFileSync(join(p.works, FILE), "utf8")); } catch { return {}; } }
export function note(p, what) {
  const path = join(p.works, FILE);
  writeFileSync(path + "~", JSON.stringify({ ...done(p), ...what }));
  renameSync(path + "~", path);
}
/** The shape as it is: parts and how they are joined. */
export function shape(p) {
  const h = createHash("sha256");
  for (const f of p.files()) if (/\.(part|asm)$/.test(f) || /\.(step|stp|stl)$/i.test(f) && !f.includes(".export.")) h.update(f + "\0").update(readFileSync(p.file(f))).update("\0");
  return h.digest("hex").slice(0, 16);
}
/** Counts how often the same tool failed in a row, and says to step back in time. */
export function stumble(p, failed) {
  const n = failed ? (done(p).fails ?? 0) + 1 : 0;
  if (n || done(p).fails) note(p, { fails: n });
  if (n < 3) return "";
  const v = p.versions().at(-1);
  return `\n\nThis is failure number ${n} in a row. Stop changing small things. Call help with topic "example" and compare it line by line with your file${v ? `, or go back to what worked: versions with restore ${v.n}` : ""}.`;
}

// ---------------------------------------------------------------- the steps

const read = (p, f) => { try { return JSON.parse(p.read(f)); } catch { return null; } };
const listOf = x => Array.isArray(x) ? x : [];
/** The loads of the plan that no test puts on in full. */
function untested(plan, tests) {
  const all = tests.flatMap(t => listOf(t.test?.loads));
  return listOf(plan.loads).filter(l => !all.some(x => same(x.name, l.name) && (!l.newtons || !Array.isArray(x.force) || Math.hypot(...x.force) >= 0.95 * l.newtons) && (!l.newton_metres || x.twist === undefined || Math.abs(x.twist) >= 0.95 * l.newton_metres)));
}
const example = { loads: '[{"name": "bag", "newtons": 50, "toward": "down", "from": "a 5 kg shopping bag", "breaks": "the bag falls"}, {"name": "knock", "newtons": 30, "toward": "sideways", "from": "somebody walks into it"}]' };

/**
 * Every step with whether it is done, and what to do when it is not. `todo` is one instruction, small enough to follow.
 * `soft` steps are said, but do not hold up the finish.
 */
export function steps(p) {
  const plan = planOf(p);
  if (!plan) return null;
  const d = done(p), files = p.files(), now = shape(p), parts = files.filter(f => f.endsWith(".part")), built = d.built?.shape === now ? d.built : null, checked = d.checked?.shape === now ? d.checked : null;
  const tests = files.filter(f => f.endsWith(".test.txt")).map(f => { const name = f.slice(0, -9), r = files.includes(name + ".stress.txt") ? read(p, name + ".stress.txt") : null; return { name, test: read(p, f), result: r && r.of === p.mark(f) ? r : null }; });
  const missing = plan.carries_load ? untested(plan, tests) : [], harm = plan.if_it_breaks, fewest = harm === "injury" ? 3 : 2, risks = harm === "injury" ? 3 : 1;
  const weak = tests.find(t => t.result && t.result.safety < Math.max(t.result.target, plan.target ?? 0)), stale = tests.find(t => !t.result), easy = tests.filter(t => t.result && t.result.safety > TOO_EASY * t.result.target);
  const many = (built?.parts ?? parts.length) > 1, bolts = listOf(plan.bought).some(b => FASTENER.test(b.name)), real = listOf(plan.holds ?? plan.bought).filter(b => !FASTENER.test(b.name)), alone = parts.length === 1 && !files.some(f => f.endsWith(".asm"));
  const s = (stage, title, ok, todo, more = {}) => ({ stage, title, ok: !!ok, todo, ...more });
  const no = (stage, title) => ({ stage, title, ok: true, skip: true });
  return [
    s(0, "Say what it must do", plan.purpose && plan.moves !== undefined && plan.carries_load !== undefined && harm && (plan.placed || d.sketched), // Designs from before that question stay as they are.
      `Call plan with ${[['purpose', '(one sentence)', plan.purpose], ['moves', '(true when a part must turn or slide, else false)', plan.moves !== undefined], ['carries_load', '(true when anything rests on, hangs from, pulls or pushes it)', plan.carries_load !== undefined], ['placed', '("stands" loose on a table, "fastened", "hangs" or "held")', plan.placed], ['if_it_breaks', '("nothing", "damage" or "injury")', harm]].filter(x => !x[2]).map(([k, v]) => `"${k}" ${v}`).join(", ")}. Nothing else is missing here.`),
    s(0, "Note every guess", listOf(plan.guesses).length, 'Call plan with "guesses": a list of everything the user did not say and you decided, like "the table is 25 mm thick". Ask the user only what cannot be guessed safely, at most one question.'),
    plan.carries_load === false ? no(0, "List the loads") : s(0, "List the loads", listOf(plan.loads).length >= fewest, `Call plan with "loads": at least ${fewest}, the ones nobody mentions too (a knock from the side, a push off the centre). Like ${example.loads}`),
    s(0, "Look up the sizes of real things", Array.isArray(plan.bought) && (plan.holds || d.sketched), `Call plan with ${[!plan.holds && `"holds": the real things it holds, carries or goes onto, like the phone, the bottle or the rail, with their full size as "width x height x thickness"`, !Array.isArray(plan.bought) && '"bought": what must be bought for it, like screws, bearings and springs'].filter(Boolean).join(", and ")}. Each with "name", "size" and "source" (${SOURCES.join(", ")}). Send [] when there are none.`),
    s(1, "Make a rough sketch", parts.length && (built || d.sketched), `Call help with topic "language", then "features"${real.length ? ', then "objects"' : ""}. ${real.length ? `Then call write with the main .part: first ${real[0].name} as a thing, where it should be and tilted as you want it, then the basic solids against its sides, like box([80 mm, 100 mm, 5 mm], on: NAME.back). That way no slanted position has to be calculated.` : "Then call write with the main .part: only the basic solid"} with its real sizes as param lines with ranges. No holes, ribs or rounds yet. Write a first guess soon and do not work out positions or slanted coordinates in your head: writing is free, the picture shows what you made, and check measures what does not fit.`),
    plan.moves === false ? no(1, "Work out the mechanism") : s(1, "Work out the mechanism", listOf(plan.numbers).length, 'The sketch is there. Before you shape it, choose the mechanism and do the sums. Call plan with "numbers": lever ratios, spring force, travel, each with "what", "value" with its unit, and "how" you got it.'),
    s(1, "Choose material and print side", plan.material && plan.print_side, 'Call plan with "material" and "print_side": which side lies on the printer, so that the main bending runs along the layers and there is little overhang. For bought or cut parts say so.'),
    s(1, "Write the part", built && (built.shape !== d.sketched || !plan.carries_load && !plan.moves), 'Now shape it with edit, one or two features at a time: holes, then ribs, then rounds on inner corners. Look at the picture after each change.'),
    !many && !plan.moves && real.length && alone ? s(1, "Put the real thing in", built?.things, `Put ${real.map(b => `"${b.name}" (${b.size})`).join(", ")} into the .part, so that check can see whether it fits. Help topic "objects" shows how; it is placed against faces you name, so there is nothing to calculate. Also mark the room that must stay empty, like the way of a cable or a hand.`)
      : !many && !plan.moves ? no(1, "Put it together") : s(1, "Put it together", built?.kind === "assembly" && (!plan.moves || built.moving), plan.moves && built?.kind === "assembly" ? "The plan says it moves, but no joint turns or slides. Give the .asm a revolute, prismatic or threaded joint with a limit. Help topic \"assemblies\" shows how." : 'Write main.asm: use every part, also the bought ones, and join them. Read help topic "assemblies" first.'),
    s(2, "Build it without faults", built && !built.faults?.length, built ? `Repair this with edit: ${built.faults[0]}` : "It does not build as it is now. Repair the fault from the last answer with edit. It tells the file and line."),
    s(2, "Look at it", built && d.looked === now, "Call look and compare the picture with the purpose: is anything missing, floating, or in the wrong place?"),
    s(2, "Repeat until it is clean", built && !built.faults?.length && !built.notes?.length || d.looked === now && built && !built.faults?.length, "Repair the notes, or say in the plan's guesses why they do not matter.", { soft: true }),
    s(3, plan.moves ? "Move the joints through their full travel" : "Check it", checked?.ok, checked ? `The check failed: ${checked.failed}. Repair the design with edit, not the check line.` : plan.moves ? "Call check. It moves every joint through its travel and looks for parts that touch." : "Call check."),
    plan.carries_load === false ? no(3, "Set the pass mark, then stress test") : s(3, "Set the pass mark, then stress test", plan.target && !missing.length && tests.length && !stale,
      !plan.target ? `Call plan with "target", the safety factor to reach, before you see any result: at least ${LOWEST[harm] ?? 2}.` : missing.length ? `Write a test for the load "${missing[0].name}" (${amount(missing[0])}, ${missing[0].toward}): a file like ${missing[0].name.toLowerCase().replace(/[^a-z0-9]+/g, "_").slice(0, 30)}.test.txt, with a load of exactly that name and size and "target": ${plan.target}.${plan.placed === "stands" ? ' "hold" is ["table"].' : ""}${built?.objects?.length ? ` What pushes on an object is "on": "${built.objects[0]}".` : ""} Help topic "tests" shows how.` : `Call stress. ${stale ? `"${stale.name}" has not been run for the design as it is now.` : ""}`),
    plan.carries_load === false ? no(3, "Make it stronger where it fails") : s(3, "Make it stronger where it fails", tests.length && !weak && !stale, weak ? `"${weak.name}" fails: safety factor ${weak.result.safety}, needed ${Math.max(weak.result.target, plan.target ?? 0)}. The highest stress is at [${weak.result.at?.join(", ")}]${weak.result.feature ? ` on ${weak.result.feature}` : ""}. Make it thicker or rounder there with edit, then call check and stress again. Do not lower the load or the target.` : "Call stress."),
    s(3, "Check that it can be printed and assembled", checked?.fits && (!many || files.includes("build_it.tab.txt")), checked && !checked.fits ? `${checked.tooBig} does not fit the printer. Split it into parts that are joined, or call check with "bed" if the user's printer is larger.` : !checked ? "Call check." : 'Write build_it.tab.txt: what to buy, how to print each part, and the steps in an order that can really be done by hand. Help topic "tabs" shows how.'),
    !plan.moves && !bolts ? no(4, "Try it, shopping list and assembly steps") : s(4, "Try it, shopping list and assembly steps", (!plan.moves || files.includes("try_it.tab.txt")) && (!bolts || files.includes("build_it.tab.txt")), plan.moves && !files.includes("try_it.tab.txt") ? 'Write try_it.tab.txt, so the user can move it. Help topic "tabs" shows how.' : "Write build_it.tab.txt with what must be bought under \"buy\"."),
    plan.carries_load === false && harm === "nothing" ? no(4, "Let somebody else look for dangers") : s(4, "Let somebody else look for dangers", listOf(plan.review).length >= risks && plan.reviewer, `Start a sub-agent if you can: give it only the design's name and the user's words, and ask how this could hurt somebody or break. Without one, look for it yourself as if somebody else made it. Repair what is found. Then call plan with "reviewer" ("sub-agent" or "self") and "review": at least ${risks} of {"risk", "answer"}, where the answer says what you did about it.`),
    s(4, "Tell the user", d.finished === now, "Call finish. It gives you what to tell the user."),
  ].map((x, i) => ({ n: i + 1, ...x, easy: i === 13 && easy.length ? easy.map(t => t.name) : undefined }));
}
const open = all => all.find(s => !s.ok && !s.soft);

/** One line at the end of an answer. */
export function next(p) {
  const all = steps(p);
  if (!all) return p.files().some(f => /\.(part|asm)$/.test(f)) ? "\n\nThis design has no plan. Before you change its shape, call plan: the tools then lead you through the steps." : "\n\nNEXT (step 1 of 19): Call plan for this design first.";
  const s = open(all), easy = all.find(x => x.easy)?.easy;
  if (!s) return "\n\nAll 19 steps are done for the design as it is now.";
  const hint = easy && s.n > 14 ? `\nThe loads of ${easy.join(", ")} are far too small to break this part. If they are the real worst case, that is fine: go on, and do not test them again.` : "";
  return `\n\nNEXT (step ${s.n} of 19, ${STAGES[s.stage]}): ${s.todo}${hint}`;
}

// ---------------------------------------------------------------- what is refused

const refuse = text => ({ text, failed: true });
const START = 'Not written. A new design starts with its plan, not with a shape. Call plan like this, with your own answers:\n{"design": "NAME", "purpose": "Hold a shopping bag on the edge of a table", "moves": false, "carries_load": true, "if_it_breaks": "damage", "guesses": ["the table is 25 mm thick"], "loads": ' + example.loads + ', "bought": [], "material": "PETG", "print_side": "on its side, so the bending runs along the layers"}\nYou may send it in pieces: each answer tells what is still missing.';

/** Whether a file may be written now. Designs from before there were plans stay free. */
export function mayWrite(p, file, text) {
  if (file === "plan.json") return refuse("Not written: the plan is changed with the plan tool.");
  const all = steps(p), shapes = /\.(part|asm)$/.test(file);
  if (!all) return shapes && !p.files().some(f => /\.(part|asm)$/.test(f)) ? refuse(START) : null;
  if (shapes) {
    const s = all.slice(0, 4).find(s => !s.ok);
    if (s) return refuse(`Not written: the plan is not complete (step ${s.n} of 19). ${s.todo}`);
    // One sketch is free, and repairing it until it builds. Then the sums of a mechanism come first.
    // A shape that is broken may always be repaired.
    const b = done(p).built;
    if (done(p).sketched && b?.shape === shape(p) && !b.faults?.length) { const m = all.slice(5, 6).find(s => !s.ok); if (m) return refuse(`Not written (step ${m.n} of 19). ${m.todo}`); }
  }
  if (file.endsWith(".test.txt") && typeof text === "string") {
    const plan = planOf(p); let t = null;
    try { t = readTest(text, file); } catch (e) { return refuse(`Not written: ${e.message}.`); }
    if (plan.carries_load && !plan.target) return refuse(`Not written. ${all[13].todo}`);
    if (plan.target && t.target < plan.target) return refuse(`Not written: the plan's target is ${plan.target}, and this test asks for only ${t.target}. A design that fails is made stronger; the target stays.`);
    for (const x of listOf(t.loads)) {
      const l = listOf(plan.loads).find(l => same(l.name, x.name));
      if (l?.newtons && Array.isArray(x.force) && Math.hypot(...x.force) < 0.95 * l.newtons) return refuse(`Not written: the load "${l.name}" is ${l.newtons} N in the plan and only ${+Math.hypot(...x.force).toPrecision(3)} N here.`);
      if (l?.newton_metres && x.twist !== undefined && Math.abs(x.twist) < 0.95 * l.newton_metres) return refuse(`Not written: the twist "${l.name}" is ${l.newton_metres} Nm in the plan and only ${Math.abs(x.twist)} Nm here.`);
    }
  }
  return null;
}
/** Whether files may leave: not before the design is finished, unless the user wants a draft. */
export function mayExport(p, draft) {
  const all = steps(p), s = all && open(all.slice(0, 18));
  if (!s) return null;
  return draft ? { draft: `This is a DRAFT; tell the user so. Not done: ${all.slice(0, 18).filter(x => !x.ok && !x.soft).map(x => x.title.toLowerCase()).join(", ")}.` } : refuse(`Not exported: the design is not finished (step ${s.n} of 19, ${s.title}). ${s.todo}\nOnly if the user asked for the file as it is now: call export with "draft": true.`);
}

/** The last word: what is open, or what the user must hear. */
export function finish(p) {
  const all = steps(p);
  if (!all) return refuse("This design has no plan. Call plan first.");
  const left = all.slice(0, 18).filter(s => !s.ok && !s.soft);
  if (left.length) return refuse(`Not finished. ${left.length} of 19 steps are open:\n${left.map(s => `- step ${s.n}, ${s.title}`).join("\n")}\n\nNEXT (step ${left[0].n} of 19, ${STAGES[left[0].stage]}): ${left[0].todo}`);
  const plan = planOf(p), d = done(p), files = p.files(), out = [];
  const results = files.filter(f => f.endsWith(".stress.txt")).map(f => read(p, f)).filter(Boolean);
  note(p, { finished: shape(p) });
  out.push("All steps are done. Tell the user this in a few short sentences, in their language, without file names:");
  if (d.told) { const news = p.versions().filter(v => v.n > d.told).map(v => v.note).slice(-8); if (news.length) out.push(`- what changed since you last told them: ${news.join("; ")}`); }
  out.push(`- what it is: ${plan.purpose} ${d.built?.size ? `(${d.built.size.join(" × ")} mm${d.built.mass ? `, ${Math.round(d.built.mass)} g` : ""}, ${plan.material})` : ""}`);
  out.push(`- what was guessed; ask them to correct it: ${[...plan.guesses, ...[...listOf(plan.holds), ...listOf(plan.bought)].filter(b => b.source === "guess").map(b => `${b.name} is ${b.size}`)].join("; ")}`);
  if (d.checked?.fit?.length) out.push(`- how it does its work, measured on the drawing: ${d.checked.fit.join("; ")}`);
  if (results.length) out.push(`- what was tested, as estimates: ${results.map(r => `${r.title}: safety factor ${r.safety}${r.safety > TOO_EASY * r.target ? " (the load was too easy to prove anything)" : ` (needed ${r.target})`}`).join("; ")}`);
  if (plan.loosened) out.push(`- what was made easier, and why: ${plan.loosened.join("; ")}`);
  if (listOf(plan.review).length) out.push(`- dangers that were found ${plan.reviewer === "self" ? "(looked for by yourself, not by somebody else: say so)" : ""}: ${plan.review.map(r => `${r.risk} → ${r.answer}`).join("; ")}`);
  out.push(`- what is NOT proven: ${[plan.carries_load ? "the stress tests are estimates with typical material figures; wear, heat, glue, screws and bad prints were not tested" : "nothing was stress tested, because it carries no load", d.checked?.unknown && `these checks could not be decided: ${d.checked.unknown}`, "nobody has printed it yet"].filter(Boolean).join("; ")}`);
  out.push("Never say that it is safe. Then offer the files to print.");
  note(p, { told: p.versions().at(-1)?.n ?? 0 });
  return { text: out.join("\n") };
}

/** For the viewer. */
export function progress(p) {
  const all = steps(p);
  if (!all) return null;
  const at = open(all), { loosened, purpose, guesses, loads, target, if_it_breaks, material, bought, holds } = planOf(p);
  return { stages: STAGES, now: at?.n ?? null, steps: all.map(({ n, stage, title, ok, skip, soft }) => ({ n, stage, title, ok, skip: !!skip, soft: !!soft })), plan: { purpose, guesses, loads, target, if_it_breaks, material, bought: [...listOf(holds), ...listOf(bought)], loosened } };
}
