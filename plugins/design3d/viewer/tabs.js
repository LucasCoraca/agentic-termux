// The tabs beside the model: Try it, Build it, Tests.
import { MOVES, solve } from "../lib/motion.mjs";
import { readBuild, readTry, readout, shown } from "../lib/tabs.mjs";
import * as V from "../lib/vec.mjs";
import { printPanel } from "./print.js";

export function el(tag, attributes = {}, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attributes)) {
    if (k.startsWith("on")) e[k] = v; else if (typeof v === "boolean") e.toggleAttribute(k, v); else if (v !== undefined && v !== null) e.setAttribute(k, v);
  }
  if ("value" in attributes) e.value = attributes.value;
  e.append(...children.filter(c => c !== null && c !== undefined));
  return e;
}

export function tryPanel(panel, raw, { THREE, state, scenery, pose, aim, scenes }) {
  let tab;
  try { tab = readTry(raw, state.view); } catch (e) { panel.replaceChildren(el("p", { class: "bad" }, `This tab does not fit the design: ${e.message}`)); return null; }
  const moving = state.view.motion.filter(j => MOVES[j.type]), props = [];
  for (const p of tab.props) {
    const g = p.shape === "box" ? new THREE.BoxGeometry(...p.size) : p.shape === "sphere" ? new THREE.SphereGeometry(p.size[0] / 2, 32, 20) : new THREE.CylinderGeometry(p.size[0] / 2, p.size[0] / 2, p.size[2], 40).rotateX(Math.PI / 2);
    const m = new THREE.Mesh(g, new THREE.MeshStandardMaterial({ color: p.color, roughness: 0.85 }));
    m.position.set(...p.at); scenery.add(m);
    if (p.with) { m.matrixAutoUpdate = false; props.push([m, p]); }
  }
  const follow = poses => { for (const [m, p] of props) { m.matrix.set(...V.compose(poses[state.view.instances.findIndex(i => i.id === p.with)], V.shift(p.at)), 0, 0, 0, 1); m.matrixWorldNeedsUpdate = true; } };
  /** Called before the parts are placed. */
  const flex = values => { for (const f of tab.flexible) { const p = state.parts.find(p => p.id === f.id), own = p.mesh.box[1][2] - p.mesh.box[0][2]; try { p.stretch = Math.max(0.05, readout(f.length, tab.names, moving, values, {}).v / own); } catch { p.stretch = null; } } };
  const figures = el("dl"), result = el("div", { role: "status" }), buttons = tab.scenes.map((s, n) => el("button", { class: n ? "" : "main", onclick: () => start(n) }, s.title));
  const kind = el("p", { class: "soft" }, tab.simulated ? "Simulated: joints, springs, friction and weight as given. Parts are rigid." : "An animation, not a simulation.");
  const show = (values, forces) => { try { figures.replaceChildren(...tab.readouts.flatMap(r => [el("dt", {}, r.label), el("dd", {}, shown(readout(r.value, tab.names, moving, values, forces)))])); } catch (e) { figures.replaceChildren(el("dd", { class: "bad" }, e.message)); } };
  const sliders = moving.filter(j => j.limit).map(j => {
    const most = tab.scenes.flatMap(s => s.moves).filter(m => m.joint === j.name).map(m => m.most).filter(Number.isFinite);
    const s = el("input", { type: "range", min: j.limit[0], max: j.limit[1], step: (j.limit[1] - j.limit[0]) / 300, value: j.value, "aria-label": `Push ${j.name}` });
    s.oninput = () => push(j, +s.value, most.length ? Math.max(...most) : j.type === "prismatic" ? 100 : 5000);
    s.onchange = () => { if (tab.simulated) letGo(); };
    return { j, s, row: el("div", { class: "size" }, el("div", { class: "top" }, el("span", {}, j.name.replaceAll("_", " "))), s) };
  });
  panel.replaceChildren(...[el("h2", {}, tab.title), tab.about ? el("p", {}, tab.about) : null, result, el("h2", {}, "Now"), figures, sliders.length ? el("h2", {}, tab.simulated ? "Push it yourself, then let go" : "Move it yourself") : null, ...sliders.map(s => s.row), kind].filter(Boolean));
  scenes.replaceChildren(...buttons); scenes.hidden = !buttons.length;
  follow(state.poses); aim(tab.camera); show(state.values, {});

  let worker = null, frame = 0, push, letGo = () => {}, start, busy = null;
  if (!tab.simulated) {
    push = (j, v) => { cancelAnimationFrame(frame); state.values[j.name] = v; flex(state.values); pose(); follow(state.poses); show(state.values, {}); };
    start = n => {
      cancelAnimationFrame(frame);
      const s = tab.scenes[n], begin = performance.now(), from = s.moves.map(() => null);
      const next = () => {
        const t = (performance.now() - begin) / 1000;
        s.moves.forEach((m, i) => { if (t < m.t) return; from[i] ??= state.values[m.joint]; const x = Math.min(1, (t - m.t) / (m.over || 1e-6)); state.values[m.joint] = from[i] + (m.to - from[i]) * x * x * (3 - 2 * x); });
        const q = solve({ ground: state.view.ground, joints: state.view.motion }, state.values);
        flex(state.values); pose(state.view.instances.map(i => q.poses.get(i.id))); follow(state.poses); show(state.values, {});
        if (t < s.seconds) frame = requestAnimationFrame(next);
      };
      next();
    };
    return () => { cancelAnimationFrame(frame); scenes.hidden = true; };
  }
  for (const b of buttons) b.disabled = true;
  worker = new Worker(new URL("./physics.js", import.meta.url), { type: "module" });
  const failed = why => { result.replaceChildren(el("p", { class: "bad" }, `Not simulated on this device: ${why}`)); for (const s of sliders) s.s.disabled = true; };
  worker.onerror = e => failed(e.message || "the physics engine could not start");
  worker.onmessage = ({ data }) => {
    if (data.error) return failed(data.error);
    if (data.ready) { for (const b of buttons) b.disabled = false; return; }
    flex(data.values); pose(data.poses); follow(data.poses); show(data.values, data.forces);
    for (const { j, s } of sliders) if (s !== busy) s.value = data.values[j.name];
    if (data.verdict) result.replaceChildren(...(data.verdict.length ? [el("ul", {}, ...data.verdict.map(v => el("li", { class: v.ok ? "good" : "bad" }, `${v.ok ? "As expected" : "Not as expected"}: ${v.text} (${v.measured.toFixed(1)} ${v.unit})`)))] : []));
  };
  start = n => { result.replaceChildren(); worker.postMessage({ do: "scene", n }); };
  push = (j, to, most) => { busy = sliders.find(x => x.j === j).s; worker.postMessage({ do: "hold", joint: j.name, to, most }); };
  letGo = () => { busy = null; worker.postMessage({ do: "hold" }); };
  const { instances, motion, meshes, ground } = state.view;
  worker.postMessage({ do: "start", tab: raw, view: { instances, motion, ground, meshes: meshes.map(m => ({ vertices: m.vertices.slice(), triangles: m.triangles.slice(), density: m.density })) } });
  const hide = () => worker.postMessage({ do: "pause", on: document.hidden });
  document.addEventListener("visibilitychange", hide);

  return () => { scenes.hidden = true; worker.terminate(); document.removeEventListener("visibilitychange", hide); };
}

/** How to put it together, and how to print it. */
export function buildPanel(panel, raw, tools) {
  const body = el("div"), views = raw ? [["steps", "Steps"], ["print", "Print"]] : [["print", "Print"]];
  let leave = null;
  const go = k => { leave?.(); buildPanel.last = k; for (const b of buttons) b.setAttribute("aria-pressed", String(b.value === k)); leave = k === "steps" ? stepsPanel(body, raw, tools) : printPanel(body, tools); };
  const buttons = views.map(([k, t]) => el("button", { value: k, onclick: () => go(k) }, t));
  panel.replaceChildren(...(raw ? [el("div", { class: "chips" }, ...buttons)] : []), body);
  go(raw && buildPanel.last !== "print" ? "steps" : "print");
  return () => leave?.();
}
function stepsPanel(panel, raw, { state, pose, aim }) {
  let tab;
  try { tab = readBuild(raw, state.view); } catch (e) { panel.replaceChildren(el("p", { class: "bad" }, `This tab does not fit the design: ${e.message}`)); return null; }
  const size = Math.max(...state.view.size), at = id => state.parts.find(p => p.id === id);
  let n = -1, frame = 0;
  const step = el("div"), group = (title, list) => list.length ? [el("h2", {}, title), el("ul", {}, ...list.map(b => el("li", {}, b.count ? `${b.count} × ` : "", b.name, b.note ? el("div", { class: "soft" }, b.note) : null)))] : [];
  const go = k => {
    n = Math.max(-1, Math.min(tab.steps.length - 1, k)); cancelAnimationFrame(frame);
    const s = tab.steps[n], here = new Set(tab.steps.slice(0, n + 1).flatMap(s => s.moves.map(m => m.add)));
    state.hidden.clear(); for (const p of state.parts) { p.away = null; if (s && !here.has(p.id)) state.hidden.add(p.id); }
    step.replaceChildren(el("div", { class: "row" }, el("button", { onclick: () => go(n - 1), disabled: n < 0 }, "Back"), el("button", { class: "main", onclick: () => go(n + 1), disabled: n === tab.steps.length - 1 }, n < 0 ? "Start building" : "Next"), s ? el("span", { class: "soft" }, `Step ${n + 1} of ${tab.steps.length}`) : null),
      ...(s ? [el("h2", {}, s.title), el("p", {}, s.note), el("ul", {}, ...s.moves.map(m => el("li", {}, `Add ${m.add.replaceAll("_", " ")}`, [m.by, m.with && `with ${m.with}`].filter(Boolean).length ? `: ${[m.by, m.with && `with ${m.with}`].filter(Boolean).join(" ")}` : "")))] : []));
    pose();
    if (!s) return;
    const begin = performance.now(), still = matchMedia("(prefers-reduced-motion: reduce)").matches;
    const next = () => {
      const t = still ? 1e9 : (performance.now() - begin) / 700;
      s.moves.forEach((m, i) => { const x = Math.min(1, Math.max(0, t - i)); at(m.add).away = V.mul(m.from, size * 0.8 * (1 - x) ** 3); });
      pose();
      if (t < s.moves.length) frame = requestAnimationFrame(next);
    };
    next();
  };
  panel.replaceChildren(...[el("h2", {}, tab.title), tab.about ? el("p", {}, tab.about) : null, step, ...group("To buy", tab.buy), ...group("To make", tab.making), ...group("Tools", tab.tools), ...group("Before you start", tab.before)].filter(Boolean));
  aim("home"); go(-1);
  return () => { cancelAnimationFrame(frame); state.hidden.clear(); for (const p of state.parts) p.away = null; pose(); };
}

