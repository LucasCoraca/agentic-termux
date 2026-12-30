// The simulation, off the page's own thread.
import { Machine } from "../lib/sim.mjs";
import { readTry } from "../lib/tabs.mjs";

let machine = null, timer = 0, last = 0, paused = true, held = null;
let engine;
const load = () => engine ??= (async () => {
  const url = new URL("../mujoco/mujoco.js", import.meta.url).href;
  return (await import(url)).default({ locateFile: f => new URL(f, url).href, print() {}, printErr() {} });
})();
function tick() {
  timer = setTimeout(tick, 16);
  const now = performance.now(), seconds = Math.min(0.05, (now - last) / 1000);
  last = now;
  if (paused) return;
  try {
    if (held) machine.drive(held.joint, held.to, held.most);
    const ended = machine.run(seconds);
    postMessage({ poses: machine.poses(), values: machine.values, forces: machine.forces, verdict: ended ? machine.verdict() : undefined });
    if (ended) machine.scene = null;
  } catch (e) { paused = true; postMessage({ error: e.message }); }
}
onmessage = async ({ data }) => {
  try {
    switch (data.do) {
      case "start": {
        const mj = await load();
        machine = new Machine(mj, data.view, readTry(data.tab, data.view));
        clearTimeout(timer); last = performance.now(); paused = false; held = null; tick();
        postMessage({ ready: true });
        break;
      }
      case "scene": held = null; machine?.play(machine.tab.scenes[data.n]); break;
      case "hold": held = data.joint ? data : null; if (!held) for (const j of machine?.joints ?? []) machine.release(j.name); break;
      case "pause": paused = data.on; break;
      case "reset": held = null; machine?.reset(); break;
    }
  } catch (e) { postMessage({ error: e.message, fatal: data.do === "start" }); }
};
