// Reads a stress test. No kernel needed.
import { Fault } from "./lang.mjs";

export const list = x => Array.isArray(x) ? x : x === undefined ? [] : [x];
export function readTest(text, file) {
  let t;
  try { t = JSON.parse(text); } catch (e) { throw new Fault(`this is not valid JSON: ${e.message}. Numbers are written out: 2.0, never a sum like 4 * 0.5`, { file }); }
  const wrong = m => { throw new Fault(m, { file }); };
  if (typeof t.part !== "string") wrong('"part" must name the .part file');
  if (!list(t.hold).length) wrong('"hold" must list the faces that are held, like ["bore.wall"]');
  if (!list(t.loads).length) wrong('"loads" must list at least one {"name", "on", "force": [x, y, z]} in N');
  for (const l of t.loads) {
    const name = l.name ?? "a load", kinds = ["force", "pressure", "twist"].filter(k => l[k] !== undefined);
    if (kinds.length !== 1) wrong(`"${name}" needs one of "force": [x, y, z] in N, "pressure" in MPa or "twist" in Nm`);
    if (l.force ? !Array.isArray(l.force) || l.force.length !== 3 || !l.force.every(Number.isFinite) || !l.force.some(v => v) : false) wrong(`the force of "${name}" must be three numbers in N, like [0, 0, -200]`);
    if (!l.force && !(Number.isFinite(l[kinds[0]]) && l[kinds[0]])) wrong(`the ${kinds[0]} of "${name}" must be a number that is not 0`);
    if (l.on === undefined) wrong(`"${name}" must say where it is: "on": "arm.top"`);
  }
  if (t.duration !== undefined && !["short", "long", "repeated"].includes(t.duration)) wrong('"duration" is "short", "long" or "repeated"');
  if (!(t.target >= 1)) wrong('"target" is the safety factor to reach, 1 or more');
  return { ...t, title: t.title ?? file.replace(/\.test\.txt$/, "").replaceAll("_", " ") };
}
