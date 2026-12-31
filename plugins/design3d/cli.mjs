#!/usr/bin/env node
// design3d TASK DESIGN [FILE] [--name value …]: the same tasks the agent has, for a shell.
import { writeFileSync } from "node:fs";
import { stop } from "./lib/kernel.mjs";
import { explain, tasks, trust } from "./lib/tasks.mjs";

const [task, ...rest] = process.argv.slice(2), q = {}, plain = [];
for (let i = 0; i < rest.length; i++) {
  if (!rest[i].startsWith("--")) { plain.push(rest[i]); continue; }
  const key = rest[i].slice(2), v = rest[i + 1]?.startsWith("--") || rest[i + 1] === undefined ? "true" : rest[++i];
  try { q[key] = JSON.parse(v); } catch { q[key] = v; }
}
if (!Object.hasOwn(tasks, task ?? "")) {
  console.error(`usage: cli.mjs TASK DESIGN [FILE] [--option value]\ntasks: ${Object.keys(tasks).join(", ")}`);
  process.exit(2);
}
if (task === "help") q.topic ??= plain[0]; else { q.design ??= plain[0]; q.file ??= plain[1]; }
if (q.design) trust(q.design);
try {
  const r = await tasks[task](q);
  process.stdout.write(r.text + "\n");
  if (r.picture && q.out) writeFileSync(q.out, r.picture);
  process.exitCode = r.failed ? 1 : 0;
} catch (e) { console.error(explain(e)); if (process.env.DESIGN3D_DEBUG) console.error(e.stack, e.inside); process.exitCode = 1; }
stop();
