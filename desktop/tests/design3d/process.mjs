// The 19 steps, walked by somebody who only does what NEXT says, and by somebody who tries to skip them.
//   DESIGN3D_LIB=… node tests/design3d/process.mjs [steps|objects]
import assert from "node:assert/strict";
import { existsSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const home = mkdtempSync(join(tmpdir(), "design3d-process-"));
process.env.DESIGN3D_HOME = home; process.env.XDG_STATE_HOME = home;
const { tasks } = await import("../../../plugins/design3d/lib/tasks.mjs"), { stop } = await import("../../../plugins/design3d/lib/kernel.mjs");
const say = async (name, q) => { try { return (await tasks[name](q)).text; } catch (e) { return e.message; } };
const has = (text, ...parts) => { for (const p of parts) assert.ok(text.includes(p), `"${p}" is not in:\n${text}`); return text; };
const step = (text, n) => has(text, `NEXT (step ${n} of 19`);
const hook = (t, extra = "") => `partdown 3\npart "Hook" {\n  material "PETG"\n  param t = ${t} mm in 3 mm..20 mm "Thickness"\n  plate = box([30 mm, t, 60 mm])\n  arm = box([30 mm, 40 mm, t], at: [0, 20 mm, 0 mm])\n${extra}}`;
const test = (name, force, target = 2) => JSON.stringify({ title: name, part: "hook.part", hold: ["plate.back"], loads: [{ name, on: "arm.top", force }], target });
async function steps() {
  const d = { design: "hook" };
  // A shape first: refused, and nothing is made.
  has(await say("write", { ...d, file: "hook.part", content: hook(6) }), "starts with its plan", '"purpose"');
  assert.ok(!existsSync(join(home, "hook")));
  step(await say("plan", { ...d, title: "Bag hook", purpose: "Hold a bag on a wall", moves: false, carries_load: true, placed: "fastened", if_it_breaks: "damage" }), 2);
  has(await say("write", { ...d, file: "hook.part", content: hook(6) }), "plan is not complete (step 2 of 19)");
  has(await say("plan", { ...d, loads: [{ name: "bag", newtons: "heavy", toward: "down", from: "a bag" }] }), 'needs "newtons"');
  // Lists as text, as small models send them.
  step(await say("plan", { ...d, guesses: '["the wall is brick"]', loads: '[{"name":"bag","newtons":50,"toward":"down","from":"5 kg of shopping"}]' }), 3);
  step(await say("plan", { ...d, loads: [{ name: "bag", newtons: 50, toward: "down", from: "5 kg of shopping" }, { name: "knock", newtons: 20, toward: "sideways", from: "a shoulder" }] }), 4);
  step(await say("plan", { ...d, bought: [], holds: [] }), 5);
  // Failing again and again: told to step back.
  for (let i = 0; i < 2; i++) assert.ok(!(await say("write", { ...d, file: "hook.part", content: "partdown 3\npart" })).includes("in a row"));
  has(await say("write", { ...d, file: "hook.part", content: "partdown 3\npart" }), "failure number 3 in a row", "example");
  step(await say("write", { ...d, file: "hook.part", content: hook(3) }), 7);
  has(await say("edit", { ...d, file: "hook.part", old_text: "t = 3 mm", new_text: "t = 3.5 mm" }), "NEXT (step 7 of 19");
  has(await say("open", { ...d, file: "hook.part" }), "t = 3.5 mm");
  step(await say("plan", { ...d, material: "PETG", print_side: "left side down: the bending runs along the layers" }), 13);
  step(await say("edit", { ...d, file: "hook.part", old_text: "t = 3.5 mm", new_text: "t = 4 mm" }), 13);
  has(await say("export", { ...d, format: "stl" }), "Not exported", "step 13");
  has(await say("export", { ...d, format: "stl", draft: true }), "DRAFT");
  step(await say("check", d), 14);
  // The pass mark before the test, and not too low.
  has(await say("write", { ...d, file: "bag.test.txt", content: test("bag", [0, 0, -50]) }), 'plan with "target"');
  has(await say("plan", { ...d, target: 1.2 }), "at least 2");
  has(await say("plan", { ...d, target: 3 }), 'load "bag"');
  has(await say("write", { ...d, file: "bag.test.txt", content: test("bag", [0, 0, -5], 3) }), "50 N in the plan and only 5 N here");
  has(await say("write", { ...d, file: "bag.test.txt", content: test("bag", [0, 0, -50], 1) }), "target is 3");
  has(await say("write", { ...d, file: "bag.test.txt", content: test("bag", [0, 0, -400], 3) }), 'load "knock"');
  has(await say("write", { ...d, file: "knock.test.txt", content: test("knock", [20, 0, 0], 3) }), "Call stress");
  step(has(await say("stress", d), "FAIL", "Make it thicker"), 15);
  // Not by asking for less.
  has(await say("plan", { ...d, target: 2 }), "easier to pass", '"reason"');
  has(await say("plan", { ...d, loads: [{ name: "knock", newtons: 20, toward: "sideways", from: "a shoulder" }, { name: "wind", newtons: 1, toward: "up", from: "a draught" }] }), 'the load "bag" (taken out)');
  has(await say("finish", d), "Not finished", "step 15");
  // Going back to a version from before does not bring the old plan back.
  has(await say("versions", { ...d, restore: 1 }), "NEXT");
  assert.equal(JSON.parse(readFileSync(join(home, "hook/plan.json"), "utf8")).target, 3);
  await say("write", { ...d, file: "bag.test.txt", content: test("bag", [0, 0, -50], 3) }); await say("write", { ...d, file: "knock.test.txt", content: test("knock", [20, 0, 0], 3) });
  step(await say("write", { ...d, file: "hook.part", content: hook(12) }), 13);
  step(await say("check", d), 14);
  step(has(await say("stress", d), "pass"), 18);
  has(await say("plan", { ...d, reviewer: "self", review: [{ risk: "the bag slides off", answer: "a guess: the arm is level" }] }), "NEXT (step 19 of 19");
  has(await say("finish", d), "Hold a bag on a wall", "the wall is brick", "NOT proven", "by yourself");
  has(await say("open", d), "All 19 steps are done");
  assert.ok(!(await say("export", { ...d, format: "stl" })).includes("DRAFT"));
  // A change opens the steps after it again.
  step(await say("edit", { ...d, file: "hook.part", old_text: "t = 12 mm", new_text: "t = 11 mm" }), 13);
  // Lowering it with a reason is told to the user.
  await say("plan", { ...d, target: 2, reason: "the user said it is for a hat" });
  await say("check", d); await say("stress", d);
  has(await say("finish", d), "made easier", "for a hat", "what changed since");

  // A new wish does not land in an old design; a finished one is changed after it was opened.
  has(await say("plan", { ...d, purpose: "Hold a hat", moves: false }), "already is a design", '"hook-2"');
  await say("open", d);
  has(await say("plan", { ...d, purpose: "Hold a hat on a wall" }), "The plan is saved");

}
async function objects() {
  // A stand for a real thing: what small models get wrong is said, with the place and the way out.
  const b = { design: "stand" }, body = (depth, more = "", floor = 6) => `partdown 3\npart "Stand" {\n  material "PETG"\n  sketch side on yz { outline = polygon([0, 0], [0, ${floor + 6} mm], [5 mm, ${floor + 6} mm], [5 mm, ${floor} mm], [17 mm, ${floor} mm], [52 mm, ${floor + 60} mm], [${depth} mm, 0]) }\n  body = extrude(side, 70 mm, both: true)\n${more}}`;
  const book = `  let floor = facing(body, [0, 0, 1])\n  let rest = facing(body, [0, -1, 0.5])\n  thing tablet = item([72 mm, 148 mm, 8 mm], stands: floor, leans: rest, mass: 170 g)\n`, plug = "  free plug = cylinder(on: tablet.bottom, d: 10 mm, length: 25 mm)\n";
  await say("plan", { ...b, purpose: "Hold a tablet on a desk", moves: false, carries_load: true, placed: "stands", if_it_breaks: "damage", guesses: ["portrait"], loads: [{ name: "weight", newtons: 2, toward: "down", from: "the tablet" }, { name: "tap", newtons: 10, toward: "back", from: "a finger" }], bought: [], holds: [{ name: "Tablet", size: "72 x 148 x 8 mm", source: "user" }], material: "PETG", print_side: "on its side" });
  await say("write", { ...b, file: "stand.part", content: body(60) });
  has(step(await say("write", { ...b, file: "stand.part", content: body(62) }), 9), '"Tablet" (72 x 148 x 8 mm)', '"objects"');
  has(step(await say("write", { ...b, file: "stand.part", content: body(62, book + plug) }), 13), "real object: tablet", "must stay empty: plug", "two sides");
  let c = await say("check", b);
  assert.ok(!c.includes("NOT CHECKED"));
  has(c, "pass: tablet fits", "FAIL: plug is free", "the part is in the way", "FAIL: a tap on tablet does not tip it over", "to the back (+y)", "all through", "The check failed");
  // No room marked: said, not passed over.
  await say("write", { ...b, file: "stand.part", content: body(62, book) });
  has(await say("check", b), "NOT CHECKED: whether a cable");
  // Trying something out beside it leaves the design what it is.
  has(await say("write", { ...b, file: "a_probe.part", content: 'partdown 3\npart "P" {\n  a = box([5 mm, 5 mm, 5 mm])\n}\n' }), "a_probe.part builds", "which stays stand.part");
  has(await say("check", b), "tablet fits");
  has(await say("write", { ...b, file: "a_probe.part", content: "" }), "is removed");
  // A tunnel that ends in the middle, as one of them made, is still in the way; a floor that is too low as well.
  has(await say("write", { ...b, file: "stand.part", content: body(130, book + plug + "  cut(box([16 mm, 30 mm, 3 mm], at: [0, 0, 1.5 mm]))\n") }), "It builds");
  has(await say("check", b), "FAIL: plug is free");
  await say("write", { ...b, file: "stand.part", content: body(130, book + plug + "  cut(box([16 mm, 50 mm, 80 mm], at: [0, 10 mm, -1 mm]))\n") });
  has(await say("check", b), "below the table");
  has(step(await say("write", { ...b, file: "stand.part", content: body(130, book + plug + "  cut(box([16 mm, 34 mm, 80 mm], at: [0, 10 mm, -1 mm]))\n", 28) }), 13), "It builds");
  c = await say("check", b);
  has(c, "pass: plug is free", "pass: a tap on tablet", "pass: tablet fits"); step(c, 14);
  has(await say("plan", { ...b, target: 2 }), '"hold" is ["table"]', '"on": "tablet"');
  has(await say("write", { ...b, file: "tap.test.txt", content: '{"part": "stand.part", "hold": ["table"], "loads": [{"name": "tap", "on": "tablet", "force": [0, 20 * 0.5, 0]}], "target": 2}' }), "Not written", "never a sum");
  has(await say("write", { ...b, file: "tap.test.txt", content: '{"part": "stand.part", "hold": ["base.bottom"], "loads": [{"name": "tap", "on": "tablet", "force": [0, 10, 0]}], "target": 2}' }), '"base.bottom" cannot be found', "there are body", "the objects tablet");
  has(await say("write", { ...b, file: "tap.test.txt", content: '{"part": "stand.part", "hold": ["table"], "loads": [{"name": "tap", "on": {"face": [30, 0, 40]}, "force": [0, 10, 0]}], "target": 2}' }), "The nearest point of the surface is [30,", "on body");
  has(await say("write", { ...b, file: "tap.test.txt", content: '{"part": "stand.part", "hold": ["table"], "loads": [{"name": "tap", "on": "body.front", "force": [0, -10, 0]}], "target": 2}' }), "PULLS");
  has(await say("write", { ...b, file: "tap.test.txt", content: '{"part": "stand.part", "hold": ["table"], "loads": [{"name": "tap", "on": "tablet", "force": [0, 10, 0]}], "target": 2}' }), "The test is ready", "10 N towards the back");
  await say("write", { ...b, file: "weight.test.txt", content: '{"part": "stand.part", "hold": ["table"], "loads": [{"name": "weight", "on": "tablet", "force": [0, 0, -2]}], "target": 2}' });
  // A left-over test is named and does not hide the others; writing it empty removes it.
  await say("write", { ...b, file: "old.test.txt", content: '{"part": "stand.part", "hold": ["base.bottom"], "loads": [{"on": "tablet", "force": [0, 1, 0]}], "target": 2}' });
  has(await say("stress", b), "old.test.txt did NOT run", "tap: ", "weight: ");
  has(await say("write", { ...b, file: "old.test.txt", content: "" }), "is removed");
  has(await say("stress", b), "NEXT (step 18 of 19", "that is fine: go on");
  await say("plan", { ...b, reviewer: "self", review: [{ risk: "it slides", answer: "a guess: rubber feet" }] });
  has(await say("finish", b), "how it does its work", "plug is free");

  // Something simple stays short: a plan, a shape, a check.
  const s = { design: "plate" };
  step(await say("plan", { ...s, purpose: "A name plate for a desk", moves: false, carries_load: false, placed: "stands", if_it_breaks: "nothing", guesses: ["80 mm wide"], holds: [], bought: [], material: "PLA", print_side: "back down: flat" }), 5);
  step(await say("write", { ...s, file: "plate.part", content: 'partdown 3\npart "Plate" {\n  material "PLA"\n  a = box([80 mm, 20 mm, 3 mm])\n}' }), 13);
  step(await say("check", s), 19);
  has(await say("finish", s), "name plate", "nothing was stress tested");
}
try {
  const only = process.argv[2];
  if (only !== "objects") await steps();
  if (only !== "steps") await objects();
  console.log("ok     the 19 steps");
} finally { stop(); rmSync(home, { recursive: true, force: true }); }
