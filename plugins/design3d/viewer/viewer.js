// The interactive view of a design. It draws and moves; checks and exact figures are the kernel's.
import * as THREE from "three";
import { OrbitControls } from "../three/OrbitControls.js";
import { MOVES, solve } from "../lib/motion.mjs";
import * as V from "../lib/vec.mjs";
import { line as stepLine, planPanel } from "./plan.js";
import { stressPanel } from "./stress.js";
import { buildPanel, el, tryPanel } from "./tabs.js";

const $ = id => document.getElementById(id), picture = $("picture"), panel = $("panel");
const NAMES = { home: [-0.62, -0.72, 0.5], front: [0, -1, 0], back: [0, 1, 0], left: [-1, 0, 0], right: [1, 0, 0], top: [0, -1e-4, 1], bottom: [0, -1e-4, -1] };
const say = (text, bad) => { const n = $("notice"); n.hidden = !text; n.textContent = text ?? ""; n.className = bad ? "bad" : ""; };

// ---------------------------------------------------------------- inside the app

// The app gives its colors after the address, and hears from the page through `app.postMessage`.
const app = window.webkit?.messageHandlers?.app ?? window.app, tell = m => app?.postMessage(JSON.stringify(m));
const system = matchMedia("(prefers-color-scheme: dark)"), dark = new EventTarget();
function dress() {
  const look = new URLSearchParams(location.hash.slice(1)), root = document.documentElement, mode = look.get("app");
  root.classList.toggle("app", !!mode);
  root.style.colorScheme = mode ?? "";
  for (const [k, v] of look) if (/^[a-z-]+$/.test(k) && /^[0-9a-f]{6}$/i.test(v)) root.style.setProperty(`--${k}`, `#${v}`);
  dark.matches = mode ? mode === "dark" : system.matches;
  dark.dispatchEvent(new Event("change"));
}
dress();
addEventListener("hashchange", dress); system.addEventListener("change", dress);

// ---------------------------------------------------------------- drawing

let renderer;
try { renderer = new THREE.WebGLRenderer({ canvas: $("canvas"), antialias: true, preserveDrawingBuffer: false }); }
catch { say("3D drawing (WebGL) is not available in this browser. Ask the agent for pictures instead.", true); throw new Error("no WebGL"); }
renderer.localClippingEnabled = true;
const world = new THREE.Scene(), camera = new THREE.PerspectiveCamera(32, 1, 0.1, 1e5), controls = new OrbitControls(camera, renderer.domElement);
camera.up.set(0, 0, 1);
const sun = new THREE.DirectionalLight(0xffffff, 2.1);
world.add(new THREE.HemisphereLight(0xffffff, 0x8a8f99, 1.9), sun, sun.target);
const root = new THREE.Group(), scenery = new THREE.Group();
world.add(root, scenery);
let asked = false;
/** Draws once, when something changed: a still design costs nothing. */
export function draw() {
  if (asked) return;
  asked = true;
  requestAnimationFrame(() => {
    asked = false;
    const back = camera.position.clone().sub(controls.target);
    sun.position.copy(controls.target).add(back.clone().add(new THREE.Vector3(0, 0, back.length() * 0.8)).add(new THREE.Vector3().crossVectors(camera.up, back).multiplyScalar(-0.5)));
    sun.target.position.copy(controls.target);
    renderer.render(world, camera);
  });
}
controls.addEventListener("change", draw);
const paint = () => { renderer.setClearColor(new THREE.Color(getComputedStyle(document.documentElement).getPropertyValue("--bg").trim() || "#f1f3f5")); draw(); };
dark.addEventListener("change", paint);
new ResizeObserver(() => {
  const w = picture.clientWidth, h = picture.clientHeight;
  if (!w || !h) return;
  renderer.setPixelRatio(Math.min(devicePixelRatio, 2));
  renderer.setSize(w, h, false);
  camera.aspect = w / h; camera.updateProjectionMatrix(); draw();
}).observe(picture);

// ---------------------------------------------------------------- the design

export const state = { view: null, parts: [], explode: 0, cut: null, values: {}, poses: null, tab: "model", changes: [], hidden: new Set() };
const plane = new THREE.Plane();

async function api(name, data) {
  const r = await fetch("api/" + name, data ? { method: "POST", body: JSON.stringify(data), headers: { "content-type": "application/json" } } : {});
  if (r.headers.get("content-type")?.startsWith("application/octet-stream")) return unpack(await r.arrayBuffer());
  const out = await r.json();
  if (!r.ok) throw new Error(out.error ?? "this did not work");
  return out;
}
const link = q => "api/file?" + new URLSearchParams(q);
function unpack(buffer) {
  const size = new DataView(buffer).getUint32(0, true), view = JSON.parse(new TextDecoder().decode(new Uint8Array(buffer, 4, size)));
  for (const m of view.meshes) for (const k of ["vertices", "normals", "triangles", "lines"]) m[k] = new (k === "triangles" ? Uint32Array : Float32Array)(buffer, 4 + size + m[k][0], m[k][1]);
  return view;
}
const materials = (color, clip) => {
  const c = new THREE.Color(color), clippingPlanes = clip ? [plane] : null;
  return {
    front: new THREE.MeshStandardMaterial({ color: c, roughness: 0.62, metalness: 0.05, clippingPlanes, polygonOffset: true, polygonOffsetFactor: 1, polygonOffsetUnits: 1 }),
    // Seen from inside, a cut solid is filled with a flat colour: it looks like the cut face.
    back: new THREE.MeshBasicMaterial({ color: c.clone().multiplyScalar(0.62), side: THREE.BackSide, clippingPlanes }),
    line: new THREE.LineBasicMaterial({ color: c.clone().multiplyScalar(0.28), clippingPlanes }),
  };
};
function show(view, keepCamera) {
  for (const p of state.parts) p.group.removeFromParent();
  const shapes = view.meshes.map(m => {
    const g = new THREE.BufferGeometry(), l = new THREE.BufferGeometry();
    g.setAttribute("position", new THREE.BufferAttribute(m.vertices, 3)); g.setAttribute("normal", new THREE.BufferAttribute(m.normals, 3)); g.setIndex(new THREE.BufferAttribute(m.triangles, 1));
    l.setAttribute("position", new THREE.BufferAttribute(m.lines, 3));
    g.computeBoundingBox();
    return { g, l };
  });
  state.view = view;
  state.parts = view.instances.map(i => {
    const m = view.meshes[i.mesh], s = shapes[i.mesh], mat = materials(m.color, !!state.cut), group = new THREE.Group();
    const front = new THREE.Mesh(s.g, mat.front), back = new THREE.Mesh(s.g, mat.back), line = new THREE.LineSegments(s.l, mat.line);
    back.visible = !!state.cut;
    front.userData.id = i.id; group.matrixAutoUpdate = false; group.add(front, back, line); root.add(group);
    return { id: i.id, mesh: m, group, front, back, line, mat, middle: V.mul(V.add(m.box[0], m.box[1]), 0.5) };
  });
  // Real objects like glass, room that must stay empty in red. They are looked at only: not chosen, not printed.
  for (const g of state.glass ?? []) g.removeFromParent();
  state.glass = (view.things ?? []).map(t => {
    const g = new THREE.BufferGeometry();
    g.setAttribute("position", new THREE.BufferAttribute(Float32Array.from(t.vertices), 3)); g.setIndex(t.triangles);
    const m = new THREE.Group(), color = t.room ? 0xe15a50 : 0x8090a5;
    m.add(new THREE.Mesh(g, new THREE.MeshBasicMaterial({ color, transparent: true, opacity: 0.22, depthWrite: false, side: THREE.DoubleSide })), new THREE.LineSegments(new THREE.EdgesGeometry(g, 25), new THREE.LineBasicMaterial({ color, transparent: true, opacity: 0.7 })));
    root.add(m); m.visible = state.tab === "model"; m.box = new THREE.Box3().setFromObject(m);
    return m;
  });
  state.values = Object.fromEntries(view.motion.filter(j => MOVES[j.type]).map(j => [j.name, j.value]));
  state.poses = null;
  pose();
  if (!keepCamera) aim("home");
}
const asm = () => ({ ground: state.view.ground, joints: state.view.motion, last: asm.last });
/** Puts every part where the joints, or the simulation, have it. */
export function pose(poses) {
  if (poses) state.poses = poses;
  else if (state.view.motion.length) { const s = solve(asm(), state.values); asm.last = s.values; state.poses = state.view.instances.map(i => s.poses.get(i.id)); }
  else state.poses = state.view.instances.map(i => i.pose);
  const middles = state.parts.map((p, i) => V.apply(state.poses[i], p.middle)), c = V.mul(middles.reduce(V.add), 1 / middles.length);
  state.parts.forEach((p, i) => {
    const out = V.mul(V.sub(middles[i], c), state.explode * 1.4), extra = p.away ?? [0, 0, 0];
    p.shift = V.add(out, extra);
    const m = V.compose(V.shift(p.shift), state.poses[i]);
    // A spring that is pressed: shorter along its own z, from its foot.
    if (p.stretch) for (const k of [2, 6, 10]) { m[k + 1] += m[k] * p.mesh.box[0][2] * (1 - p.stretch); m[k] *= p.stretch; }
    p.group.matrix.set(...m, 0, 0, 0, 1); p.group.matrixWorldNeedsUpdate = true;
    p.group.visible = !state.hidden.has(p.id);
  });
  unhide.hidden = state.tab !== "model" || !state.hidden.size; unhide.textContent = `Show all (${state.hidden.size} hidden)`;
  if (state.cut) cutAt();
  draw();
}
/** Hides these parts, or everything else. */
function hide(ids, others) { state.hidden = new Set(others ? state.parts.map(p => p.id).filter(id => !ids.includes(id)) : [...state.hidden, ...ids]); unmark(); pose(); drawPanel(); }
const bounds = () => { root.updateMatrixWorld(true); const b = new THREE.Box3(); for (const p of state.parts) if (p.group.visible) b.union(p.front.geometry.boundingBox.clone().applyMatrix4(p.group.matrix)); for (const g of state.glass ?? []) if (g.visible) b.union(g.box); return b.isEmpty() ? b.setFromObject(scenery) : b; };
export function aim(name) {
  const b = bounds(), c = b.getCenter(new THREE.Vector3()), r = b.getSize(new THREE.Vector3()).length() / 2 || 50, d = new THREE.Vector3(...(NAMES[name] ?? NAMES.home)).normalize();
  const far = r / Math.sin(camera.fov * Math.PI / 360) * (camera.aspect < 1 ? 1 / camera.aspect : 1) * 0.92;
  camera.near = far / 200; camera.far = far * 20; camera.updateProjectionMatrix();
  controls.target.copy(c); camera.position.copy(c).addScaledVector(d, far); controls.update(); draw();
}
function cutAt() {
  const b = bounds(), k = "xyz".indexOf(state.cut.axis), lo = b.min.getComponent(k), hi = b.max.getComponent(k), at = lo + (hi - lo) * state.cut.at;
  const side = camera.position.getComponent(k) > controls.target.getComponent(k) ? -1 : 1, n = new THREE.Vector3().setComponent(k, side);
  plane.set(n, -side * at);
}
function setCut(cut) {
  const was = !!state.cut;
  state.cut = cut;
  if (was !== !!cut) for (const p of state.parts) { for (const m of Object.values(p.mat)) { m.clippingPlanes = cut ? [plane] : null; m.needsUpdate = true; } p.back.visible = !!cut; }
  pose(state.tab === "model" ? undefined : state.poses);
}

// ---------------------------------------------------------------- buttons over the picture

const views = $("views");
const choose = el("select", { "aria-label": "Side to look from" }, ...Object.keys(NAMES).map(n => el("option", { value: n }, n[0].toUpperCase() + n.slice(1))));
choose.onchange = () => aim(choose.value);
const fit = el("button", { onclick: () => aim(choose.value) }, "Fit");
const spread = el("input", { type: "range", min: 0, max: 1, step: 0.01, value: 0, oninput: e => { state.explode = +e.target.value; pose(state.tab === "try" ? state.poses : undefined); } });
const spreadLabel = el("label", {}, "Pull apart", spread);
const cutWhere = el("input", { type: "range", min: 0, max: 1, step: 0.005, value: 0.5, "aria-label": "Where the cut is", oninput: () => setCut({ axis: cutAxis.value, at: +cutWhere.value }) });
const cutAxis = el("select", { "aria-label": "Cut open" }, el("option", { value: "" }, "Whole"), el("option", { value: "x" }, "Cut across x"), el("option", { value: "y" }, "Cut across y"), el("option", { value: "z" }, "Cut across z"));
cutAxis.onchange = () => { cutWhere.hidden = !cutAxis.value; setCut(cutAxis.value ? { axis: cutAxis.value, at: +cutWhere.value } : null); };
cutWhere.hidden = true;
const unhide = el("button", { hidden: true, onclick: () => { state.hidden.clear(); pose(); drawPanel(); } });
views.append(unhide, el("label", {}, choose), fit, el("label", {}, cutAxis, cutWhere), spreadLabel);

// ---------------------------------------------------------------- choosing a face

const ray = new THREE.Raycaster();
let mark = null, down = null;
let pulling = null;
function unmark() { if (pulling) { const was = pulling; pulling = null; was.stop(); } mark?.removeFromParent(); mark = null; $("picked").hidden = true; draw(); }
$("canvas").addEventListener("pointerdown", e => { down = [e.clientX, e.clientY]; });
$("canvas").addEventListener("pointerup", e => {
  if (!down || Math.hypot(e.clientX - down[0], e.clientY - down[1]) > 6 || state.tab !== "model") return;
  const r = e.target.getBoundingClientRect();
  ray.setFromCamera(new THREE.Vector2((e.clientX - r.left) / r.width * 2 - 1, 1 - (e.clientY - r.top) / r.height * 2), camera);
  if (state.changes.length) return say("Keep or undo your size changes first.");
  const hit = ray.intersectObjects(state.parts.filter(p => p.group.visible).map(p => p.front)).find(h => !state.cut || plane.distanceToPoint(h.point) >= 0);
  unmark();
  if (hit) pick(state.parts.find(p => p.front === hit.object), hit);
});
function pick(p, hit) {
  const t = hit.faceIndex * 3, group = p.mesh.groups.find(g => t >= g.start && t < g.start + g.count), i = state.parts.indexOf(p);
  const g = new THREE.BufferGeometry();
  g.setAttribute("position", p.front.geometry.getAttribute("position"));
  g.setIndex(new THREE.BufferAttribute(p.mesh.triangles.slice(group.start, group.start + group.count), 1));
  mark = new THREE.Mesh(g, new THREE.MeshBasicMaterial({ color: 0x2f6fde, transparent: true, opacity: 0.45, depthTest: true, clippingPlanes: state.cut ? [plane] : null }));
  p.group.add(mark);
  const world = V.sub(hit.point.toArray(), p.shift), own = V.apply(V.inverse(state.poses[i]), world);
  const d = camera.position.clone().sub(controls.target).toArray(), k = [0, 1, 2].sort((a, b) => Math.abs(d[b]) - Math.abs(d[a]))[0], side = [["left", "right"], ["front", "back"], ["bottom", "top"]][k][d[k] > 0 ? 1 : 0];
  const name = state.view.kind === "assembly" ? p.id : p.mesh.title, box = $("picked"), text = el("textarea", { placeholder: "For example: this wall is too thin", "aria-label": "Your comment" });
  const send = el("button", { class: "main", onclick: async () => {
    try { const r = await api("comment", { chat: !!app, text: text.value, at: { part: `${name} (${p.mesh.file})`, face: group.name, own, world, side } }); unmark(); if (app) { tell({ say: r.text }); say("Sent to the agent."); } else say("Saved for the agent. It sees this with your next message."); setTimeout(() => say(), 5000); }
    catch (e) { say(e.message, true); }
  } }, "Comment");
  box.replaceChildren(el("strong", {}, name), " ", el("span", { class: "soft" }, group.name ? group.name.replaceAll("_", " ").replace(".", ", ") : "a face"), text, el("div", { class: "row" }, send, group.type === "PLANE" ? el("button", { onclick: () => pull(p, group, own, hit) }, "Pull this face") : null, state.parts.length > 1 ? el("button", { onclick: () => hide([p.id], true) }, "Only this part") : null, state.parts.length > 1 ? el("button", { onclick: () => hide([p.id]) }, "Hide this part") : null, el("button", { onclick: unmark }, "Close")));
  box.hidden = false;
  draw();
}

/** A flat face moved along the way it looks. */
function pull(p, group, at, hit) {
  const box = $("picked"), size = Math.max(...state.view.size), out = hit.face.normal.toArray(), q = { part: p.mesh.file, at, out }, most = Math.max(2, tidy(size / 4));
  let timer = 0, turn = 0, ready = 0;
  const number = el("input", { type: "number", class: "field", step: "any", value: 0, "aria-label": "Pull by, in mm", onchange: e => set(e.target.value) });
  const slide = el("input", { type: "range", min: -most, max: most, step: tidy(most / 50), value: 0, "aria-label": "Pull the face", oninput: e => { number.value = e.target.value; }, onchange: e => set(e.target.value) });
  const why = el("p", { class: "bad" }), keep = el("button", { class: "main", disabled: true, onclick: async () => { keep.disabled = true; try { await api("pull", { ...q, mm: ready, keep: true }); pulling = null; await refresh(true); } catch (e) { why.textContent = e.message; } } }, "Keep");
  const set = x => {
    const mm = Number(x), mine = ++turn; keep.disabled = true; why.textContent = "";
    if (!Number.isFinite(mm)) return;
    number.value = slide.value = mm; clearTimeout(timer);
    timer = setTimeout(async () => {
      if (Math.abs(mm) < 0.01) { back(); return; }
      try { const v = await api("pull", { ...q, mm }); if (mine !== turn || !pulling) return; preview(v); ready = mm; keep.disabled = false; } catch (e) { if (mine === turn && pulling) { back(); why.textContent = e.message; } }
    }, 200);
  };
  const preview = v => { const was = state.values; showPreview(v, was); };
  const back = () => { state.now = null; showPreview(state.saved, state.values); state.now = null; figures(); };
  mark?.removeFromParent(); mark = null;
  pulling = { stop() { turn++; clearTimeout(timer); back(); } };
  box.replaceChildren(el("strong", {}, "Pull the face"), " ", el("span", { class: "soft" }, "in mm; less than 0 pushes it in"), slide, why, el("div", { class: "row" }, number, keep, el("button", { onclick: unmark }, "Cancel")));
  slide.style.width = "100%";
  slide.focus();
}

// ---------------------------------------------------------------- sizes

const same = (a, b) => a.file === b.file && a.name === b.name;
/** The newest value of every changed size. */
const current = () => state.changes.filter((c, i) => !state.changes.slice(i + 1).some(o => same(o, c)));
let waiting = 0, turn = 0;
/** Draws a design that is not saved, with the joints where they were. */
function showPreview(v, values) {
  const shown = state.saved;
  show(v, true); state.view = { ...shown, ...v, params: shown.params, parts: shown.parts, tabs: shown.tabs, tests: shown.tests }; state.now = v;
  for (const k of Object.keys(values)) if (k in state.values) state.values[k] = values[k];
  pose(); figures();
}
function preview() {
  clearTimeout(waiting);
  waiting = setTimeout(async () => {
    const mine = ++turn, values = state.values;
    try {
      const v = await api("preview", { changes: current() });
      if (mine !== turn) return;
      say(); showPreview(v, values);
    } catch (e) { if (mine === turn) say(`With this size the design does not work: ${e.message}`, true); }
  }, 180);
}
function change(c) { state.changes.push(c); preview(); drawPanel(); }
function undo() { if (!state.changes.length) return; state.changes.pop(); if (state.changes.length) preview(); else { turn++; clearTimeout(waiting); say(); show(state.saved, true); state.now = null; } drawPanel(); }
addEventListener("keydown", e => { if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "z" && !e.target.matches?.("textarea")) { e.preventDefault(); undo(); } if (e.key === "Escape") unmark(); });
/** The next round step: 0.1, 0.2, 0.5, 1 … */
const tidy = x => { const t = 10 ** Math.floor(Math.log10(x)); return +(([1, 2, 5].find(k => k * t >= x * 0.999) ?? 10) * t).toPrecision(1); };
function size(file, p) {
  const c = current().find(o => same(o, { file, name: p.name })), v = c?.value ?? p.value, step = p.max === undefined ? "any" : tidy((p.max - p.min) / 200);
  const set = x => { x = Number(x); if (Number.isFinite(x)) { if (p.min !== undefined) x = Math.min(p.max, Math.max(p.min, x)); change({ file, name: p.name, value: x }); } };
  const box = el("input", { type: "number", value: +v.toFixed(3), step: "any", disabled: p.formula, "aria-label": p.label, onchange: e => set(e.target.value) });
  const slide = p.min !== undefined && !p.formula ? el("input", { type: "range", min: p.min, max: p.max, step, value: v, "aria-label": p.label, oninput: e => { box.value = e.target.value; }, onchange: e => set(e.target.value) }) : null;
  return el("div", { class: "size" }, el("div", { class: "top" }, el("span", {}, p.label, p.formula ? el("span", { class: "soft" }, " (calculated)") : null), el("span", {}, box, " ", p.unit)), slide);
}
const grams = g => g == null ? "no material" : g >= 1000 ? `${(g / 1000).toFixed(2)} kg` : `${g.toFixed(1)} g`;
const facts = el("dl"), own = new Map();
const line = p => [p.material ?? "no material", grams(p.mass) + (p.count > 1 ? " each" : ""), p.size.map(x => +x.toFixed(1)).join(" × ") + " mm"].join(" · ");
function figures() { const v = state.now ?? state.view; (v.parts ?? []).forEach((p, i) => { const e = own.get(i); if (e) e.textContent = line(p); }); facts.replaceChildren(el("dt", {}, "Size"), el("dd", {}, v.size.map(x => x.toFixed(1)).join(" × ") + " mm"), el("dt", {}, "Mass"), el("dd", {}, grams(v.mass))); }
function modelPanel() {
  const v = state.saved, out = [];
  figures();
  out.push(facts);
  if (state.changes.length) out.push(el("div", { class: "row" }, el("button", { class: "main", onclick: async e => { e.target.disabled = true; try { await api("keep", { changes: current() }); state.changes = []; state.now = null; await refresh(true); } catch (x) { say(x.message, true); e.target.disabled = false; } } }, "Keep changes"), el("button", { onclick: undo }, "Undo")), el("p", { class: "soft" }, "Not saved yet. Checks are run by the agent, not here."));
  if (v.params.length) out.push(el("h2", {}, "The whole"), ...v.params.map(p => size(v.file, p)));
  own.clear();
  v.parts.forEach((p, i) => {
    const ids = v.instances.filter(x => x.mesh === i).map(x => x.id), gone = ids.every(id => state.hidden.has(id)), about = el("div", { class: "soft" }, line((state.now ?? v).parts[i] ?? p));
    own.set(i, about);
    out.push(el("div", { class: gone ? "part gone" : "part" }, el("h2", {}, p.title, p.count > 1 ? ` ×${p.count}` : ""), about,
      v.instances.length > 1 ? el("div", { class: "chips" }, el("button", { "aria-label": `${gone ? "Show" : "Hide"} ${p.title}`, onclick: () => { if (gone) { for (const id of ids) state.hidden.delete(id); pose(); drawPanel(); } else hide(ids); } }, gone ? "Show" : "Hide"), el("button", { "aria-label": `Only ${p.title}`, onclick: () => hide(ids, true) }, "Only this")) : null,
      ...p.params.map(x => size(p.file, x))));
  });
  const moving = v.motion.filter(j => MOVES[j.type] && j.limit);
  if (moving.length) out.push(el("h2", {}, "Move the joints"), ...moving.map(j => { const n = el("span", { class: "soft" }, `${state.values[j.name].toFixed(1)} ${MOVES[j.type]}`); return el("div", { class: "size" }, el("div", { class: "top" }, el("span", {}, j.name.replaceAll("_", " ")), n), el("input", { type: "range", min: j.limit[0], max: j.limit[1], step: (j.limit[1] - j.limit[0]) / 200, value: state.values[j.name], "aria-label": j.name, oninput: e => { state.values[j.name] = +e.target.value; n.textContent = `${(+e.target.value).toFixed(1)} ${MOVES[j.type]}`; pose(); } })); }));
  if (v.versions.length > 1) {
    const pick = el("select", { "aria-label": "Earlier versions" }, ...v.versions.slice(0, -1).reverse().map(x => el("option", { value: x.n }, `${x.n}: ${x.note}`.slice(0, 60))));
    out.push(el("h2", {}, "Earlier versions"), el("div", { class: "row" }, pick, el("button", { onclick: async () => { try { await api("restore", { version: +pick.value }); state.changes = []; await refresh(true); } catch (e) { say(e.message, true); } } }, "Go back to this")));
    pick.style.maxWidth = "100%";
  }
  out.push(el("p", { class: "soft" }, "Tap a face to comment on it or to pull it."));
  return out;
}

// ---------------------------------------------------------------- tabs

let leave = null;
const parse = f => { const t = state.saved.tabs.find(t => t.file === f); try { return t && JSON.parse(t.text); } catch { return null; } };
function drawTabs() {
  const list = [["model", "Model"]];
  if (parse("try_it.tab.txt")) list.push(["try", "Try it"]);
  list.push(["build", "Build it"], ["tests", "Stress test"]);
  if (state.progress) list.push(["plan", "Plan"]);
  if (!list.some(([k]) => k === state.tab)) state.tab = "model";
  $("tabs").replaceChildren(...(list.length > 1 ? list : []).map(([k, t]) => el("button", { role: "tab", "aria-selected": String(k === state.tab), onclick: () => go(k) }, t)));
}
function go(k) {
  leave?.(); leave = null; unmark(); say();
  state.tab = k; scenery.clear();
  for (const p of state.parts) p.away = p.stretch = null;
  if (state.changes.length) { state.changes = []; state.now = null; turn++; show(state.saved, true); }
  state.hidden.clear(); pose();
  drawTabs(); drawPanel();
}
/** Turns the view around a point without changing the distance. */
const turnTo = p => { const v = new THREE.Vector3(...p), d = v.clone().sub(controls.target); controls.target.copy(v); camera.position.add(d); controls.update(); draw(); };
/** Where a press on the picture meets these things. */
const under = (e, things) => { const r = $("canvas").getBoundingClientRect(); ray.setFromCamera(new THREE.Vector2((e.clientX - r.left) / r.width * 2 - 1, 1 - (e.clientY - r.top) / r.height * 2), camera); return ray.intersectObjects(things, true)[0]; };
const tools = { THREE, state, scenery, draw, pose, aim, say, api, link, under, turnTo, picture, scenes: $("scenes"), dark, refresh: () => refresh(true) };
function drawPanel() {
  for (const g of state.glass ?? []) g.visible = state.tab === "model" && !state.cut;
  const old = document.activeElement?.getAttribute("aria-label"), top = panel.scrollTop;
  if (state.tab === "model") { panel.replaceChildren(...modelPanel()); panel.scrollTop = top; if (old) [...panel.querySelectorAll("[aria-label]")].find(e => e.getAttribute("aria-label") === old)?.focus({ preventScroll: true }); return; }
  if (state.tab === "try") leave = tryPanel(panel, parse("try_it.tab.txt"), tools);
  if (state.tab === "build") leave = buildPanel(panel, parse("build_it.tab.txt"), tools);
  if (state.tab === "plan") { planPanel(panel, state.progress); panel.scrollTop = top; }
  if (state.tab === "tests") leave = stressPanel(panel, tools);
}

// ---------------------------------------------------------------- keeping up with the agent

let rev = null;
async function refresh(keepCamera) {
  const v = await api("view");
  rev = v.rev;
  // Before there is a shape there is a plan.
  document.body.classList.toggle("list", !v.meshes && !!v.progress);
  document.title = v.name ?? v.title ?? "";
  if (!v.meshes) {
    steps(v.progress);
    if (v.progress) planPanel(panel, v.progress);
    return say(v.problem ? `The design does not build yet: ${v.problem}` : "The agent is still making this design.");
  }
  leave?.(); leave = null; pulling = null;
  state.saved = v; state.changes = []; state.now = null; scenery.clear(); asm.last = null; unmark();
  $("title").textContent = document.title;
  steps(v.progress);
  spreadLabel.hidden = v.instances.length < 2;
  for (const id of state.hidden) if (!v.instances.some(i => i.id === id)) state.hidden.delete(id);
  show(v, keepCamera);
  drawTabs(); drawPanel();
  if (v.problem) say("The agent is changing the design; you see the last version that works.");
  else say();
}
/** How far the agent is: also for the app, which shows it under the title. */
function steps(p) {
  const now = JSON.stringify([rev !== null && document.title, p ?? null]);
  if (now === steps.last) return;
  steps.last = now;
  const had = !!state.progress;
  state.progress = p ?? null;
  tell({ title: rev === null ? "" : document.title, status: stepLine(p) });
  if (!state.saved) { if (p) planPanel(panel, p); return; }
  if (had !== !!p) drawTabs();
  if (state.tab === "plan") drawPanel();
}
async function follow() {
  try {
    const s = await api("state");
    steps(s.progress);
    if (s.rev !== rev && !state.changes.length && !pulling && !state.busy) await refresh(!!state.view);
    if (follow.lost) { follow.lost = false; say(); }
  } catch { if (!follow.lost) say("The agent is not running now. You can still turn and look at the design."); follow.lost = true; }
  setTimeout(follow, document.hidden ? 8000 : 2000);
}
paint();
if (/\/d\/[^/]+\/$/.test(location.pathname)) follow();
else {
  const list = await (await fetch("api/designs")).json();
  views.hidden = true; document.body.classList.add("list");
  panel.replaceChildren(el("h2", {}, "Your designs"), ...(list.length ? list.map(d => el("p", {}, el("a", { href: `d/${d.name}/${location.hash}` }, d.title))) : [el("p", { class: "soft" }, "None yet: ask the agent to design something.")]));
}
window.design3d = {
  state, test: () => stressPanel.test?.(),
  /** Where a point of the first part, drawn at its own place, is on the screen. */
  screen: p => { camera.updateMatrixWorld(); const v = new THREE.Vector3(...p).applyMatrix4(state.parts[0].group.matrix).project(camera), r = $("canvas").getBoundingClientRect(); return [r.left + (v.x + 1) / 2 * r.width, r.top + (1 - v.y) / 2 * r.height]; },
  ready: () => !!state.view && !asked, camera: () => [camera.position.toArray(), controls.target.toArray()] };
