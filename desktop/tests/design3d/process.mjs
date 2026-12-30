// The 19 steps, walked by somebody who only does what NEXT says, and by somebody who tries to skip them.
//   DESIGN3D_LIB=… node tests/design3d/process.mjs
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
try {
  const d = { design: "hook" };
  // A shape first: refused, and nothing is made.
  has(await say("write", { ...d, file: "hook.part", content: hook(6) }), "starts with its plan", '"purpose"');
  assert.ok(!existsSync(join(home, "hook")));
  step(await say("plan", { ...d, title: "Bag hook", purpose: "Hold a bag on a wall", moves: false, carries_load: true, if_it_breaks: "damage" }), 2);
  has(await say("write", { ...d, file: "hook.part", content: hook(6) }), "plan is not complete (step 2 of 19)");
  has(await say("plan", { ...d, loads: [{ name: "bag", newtons: "heavy", toward: "down", from: "a bag" }] }), 'needs "newtons"');
  // Lists as text, as small models send them.
  step(await say("plan", { ...d, guesses: '["the wall is brick"]', loads: '[{"name":"bag","newtons":50,"toward":"down","from":"5 kg of shopping"}]' }), 3);
  step(await say("plan", { ...d, loads: [{ name: "bag", newtons: 50, toward: "down", from: "5 kg of shopping" }, { name: "knock", newtons: 20, toward: "sideways", from: "a shoulder" }] }), 4);
  step(await say("plan", { ...d, bought: [] }), 5);
  // Failing again and again: told to step back.
  for (let i = 0; i < 2; i++) assert.ok(!(await say("write", { ...d, file: "hook.part", content: "partdown 3\npart" })).includes("in a row"));
  has(await say("write", { ...d, file: "hook.part", content: "partdown 3\npart" }), "failure number 3 in a row", "example");
  step(await say("write", { ...d, file: "hook.part", content: hook(3) }), 7);
  has(await say("edit", { ...d, file: "hook.part", old_text: "t = 3 mm", new_text: "t = 4 mm" }), "Not written (step 7 of 19)");
  has(await say("open", { ...d, file: "hook.part" }), "t = 3 mm");
  step(await say("plan", { ...d, material: "PETG", print_side: "left side down: the bending runs along the layers" }), 8);
  step(await say("edit", { ...d, file: "hook.part", old_text: "t = 3 mm", new_text: "t = 4 mm" }), 13);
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

  // Something simple stays short: a plan, a shape, a check.
  const s = { design: "plate" };
  step(await say("plan", { ...s, purpose: "A name plate for a desk", moves: false, carries_load: false, if_it_breaks: "nothing", guesses: ["80 mm wide"], bought: [], material: "PLA", print_side: "back down: flat" }), 5);
  step(await say("write", { ...s, file: "plate.part", content: 'partdown 3\npart "Plate" {\n  material "PLA"\n  a = box([80 mm, 20 mm, 3 mm])\n}' }), 13);
  step(await say("check", s), 19);
  has(await say("finish", s), "name plate", "nothing was stress tested");
  console.log("ok     the 19 steps");
} finally { stop(); rmSync(home, { recursive: true, force: true }); }
