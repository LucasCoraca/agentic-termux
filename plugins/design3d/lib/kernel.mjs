// Talks to the kernel's process, starting it when needed and ending it when idle or stuck.
import { fork } from "node:child_process";
import { fileURLToPath } from "node:url";

const IDLE = Number(process.env.DESIGN3D_IDLE_MS || 90_000);
let child = null, next = 1, idle = null;
const waiting = new Map();

function start() {
  const c = fork(fileURLToPath(new URL("./engine.mjs", import.meta.url)), [], { serialization: "advanced", stdio: ["ignore", "ignore", "pipe", "ipc"], execArgv: ["--max-old-space-size=1024"] });
  let last = "";
  c.stderr.on("data", d => { last = (last + d).slice(-2000); });
  c.on("message", ({ id, result, error }) => {
    const w = waiting.get(id);
    if (!w) return;
    waiting.delete(id); clearTimeout(w.timer); rest();
    if (error) { const e = new Error(error.message); Object.assign(e, { file: error.file, line: error.line, inside: error.stack }); w.reject(e); } else w.resolve(result);
  });
  const gone = () => {
    if (child === c) child = null;
    for (const [id, w] of waiting) if (w.child === c) { waiting.delete(id); clearTimeout(w.timer); w.reject(new Error(w.late ? `this took more than ${w.seconds} s and was stopped: make the geometry simpler` : `the 3D kernel stopped unexpectedly${last ? ": " + last.trim().split("\n").at(-1) : ""}`)); }
  };
  c.on("exit", gone); c.on("error", gone);
  return c;
}
function rest() {
  clearTimeout(idle);
  if (!waiting.size) { idle = setTimeout(stop, IDLE); idle.unref(); }
}
export function stop() { const c = child; child = null; c?.kill(); }
export function ask(op, q, seconds = 120) {
  child ??= start();
  clearTimeout(idle);
  return new Promise((resolve, reject) => {
    const id = next++, w = { resolve, reject, child, seconds };
    w.timer = setTimeout(() => { w.late = true; w.child.kill("SIGKILL"); }, seconds * 1000);
    waiting.set(id, w);
    w.child.send({ id, op, q }, err => { if (err && waiting.delete(id)) { clearTimeout(w.timer); reject(new Error("the 3D kernel could not be reached")); } });
  });
}
process.on("exit", stop);
