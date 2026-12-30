// The stress test: loads and clamps put on by hand, a quick calculation while trying, the full one when it is saved.
import { TOO_EASY, amountOf, scaled, verdict } from "../lib/loads.mjs";
import * as V from "../lib/vec.mjs";
import { el } from "./tabs.js";

const decode = (text, Type) => { const s = atob(text), b = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) b[i] = s.charCodeAt(i); return new Type(b.buffer); };
const KINDS = { point: "Force", spread: "Spread force", pressure: "Pressure", twist: "Twist", hold: "Clamp" };
const WAYS = [["-z", "down", [0, 0, -1]], ["+z", "up", [0, 0, 1]], ["-x", "to the left", [-1, 0, 0]], ["+x", "to the right", [1, 0, 0]], ["-y", "to the front", [0, -1, 0]], ["+y", "to the back", [0, 1, 0]]];
const list = x => Array.isArray(x) ? x : x === undefined ? [] : [x], copy = x => JSON.parse(JSON.stringify(x));
/** What is being tried outlives a redraw, for instance when the agent changes the design. */
const kept = { design: null, name: null, draft: null, scale: 1, trial: null };

export function stressPanel(panel, { THREE, state, scenery, draw, pose, aim, say, api, under, turnTo, picture, scenes, refresh, dark }) {
  const { saved } = state;
  if (kept.design !== location.pathname) Object.assign(kept, { design: location.pathname, name: null, draft: null, scale: 1, trial: null });
  if (!kept.draft && !saved.plans.some(p => p.name === kept.name)) kept.name = saved.plans[0]?.name ?? null;

  let where = null, armed = null, offered = false, shown = null, chosen = -1, gone = false, asked = 0, turn = 0, working = false, base = null, half = 1, color = "stress", big = null, framed = null;
  const signs = new THREE.Group(), body = new THREE.Group();
  const plan = () => saved.plans.find(p => p.name === kept.name), test = () => kept.draft ?? plan()?.test ?? null, result = () => kept.draft ? kept.trial : saved.tests.find(t => t.file === kept.name + ".stress.txt") ?? null;
  const part = () => { const i = saved.meshes.findIndex(m => m.file === test()?.part); return i < 0 ? null : state.parts.find(p => p.mesh === state.view.meshes[i]); };

  // ---- the picture
  const stops = ["#2b50c8", "#22a7b8", "#4db45e", "#e2c33a", "#d2382c"].map(x => new THREE.Color(x));
  function place() {
    for (const p of state.parts) p.group.visible = false;
    scenery.clear(); body.clear(); base = null;
    const p = part(), t = result();
    if (!p) return draw();
    p.group.matrix.identity(); p.group.updateMatrixWorld(true);
    half = V.dist(...p.mesh.box) / 2;
    scenery.add(body, signs);
    if (t?.skin) {
      const g = new THREE.BufferGeometry(), at = decode(t.skin.vertices, Float32Array);
      base = { at, stress: decode(t.skin.stress, Float32Array), move: decode(t.skin.move, Float32Array), g };
      g.setAttribute("position", new THREE.BufferAttribute(new Float32Array(at), 3)); g.setAttribute("color", new THREE.BufferAttribute(new Float32Array(at.length), 3)); g.setIndex(new THREE.BufferAttribute(decode(t.skin.triangles, Uint32Array), 1));
      body.add(new THREE.Mesh(g, new THREE.MeshStandardMaterial({ vertexColors: true, roughness: 0.7 })));
      const spot = new THREE.Mesh(new THREE.SphereGeometry(half * 0.025, 16, 12), new THREE.MeshBasicMaterial({ color: 0xffffff, depthTest: false })), ring = new THREE.Mesh(new THREE.SphereGeometry(half * 0.035, 16, 12), new THREE.MeshBasicMaterial({ color: 0x111111, depthTest: false }));
      ring.renderOrder = 3; spot.renderOrder = 4; ring.position.set(...t.at); spot.position.set(...t.at); body.add(ring, spot);
      paint(); bend();
    } else body.add(new THREE.Mesh(p.front.geometry, new THREE.MeshStandardMaterial({ color: p.mesh.color, roughness: 0.62 })));
    if (framed !== p.mesh.file) { framed = p.mesh.file; aim("home"); }
    draw();
  }
  function paint() {
    if (!base) return;
    const t = result(), a = base.g.attributes.color.array, c = new THREE.Color();
    for (let i = 0; i < base.stress.length; i++) {
      const v = color === "stress" ? base.stress[i] / t.peak : Math.hypot(base.move[i * 3], base.move[i * 3 + 1], base.move[i * 3 + 2]) / (t.deflection || 1), x = Math.min(1, v) * 4, k = Math.min(3, Math.floor(x));
      c.copy(stops[k]).lerp(stops[k + 1], x - k); a[i * 3] = c.r; a[i * 3 + 1] = c.g; a[i * 3 + 2] = c.b;
    }
    base.g.attributes.color.needsUpdate = true; draw();
  }
  const full = () => { const t = result(); return t?.deflection > 0 ? Math.min(200, Math.max(1, Math.round(half * 0.16 / t.deflection))) : 1; };
  function bend() {
    if (!base) return;
    const k = big ?? full(), p = base.g.attributes.position;
    for (let i = 0; i < p.array.length; i++) p.array[i] = base.at[i] + base.move[i] * k;
    p.needsUpdate = true; base.g.computeVertexNormals(); draw();
  }
  const items = () => { const t = test(); return t ? [...list(t.hold).map((h, i) => ({ what: "hold", i, on: h })), ...t.loads.map((l, i) => ({ what: "load", i, l, on: l.on }))] : []; };
  function drawSigns() {
    signs.clear();
    if (!where) return draw();
    items().forEach((it, n) => {
      const w = (it.what === "hold" ? where.hold : where.loads)[it.i];
      if (!w) return;
      const g = new THREE.Group(), col = it.what === "hold" ? (dark.matches ? 0xe4e7ea : 0x30353b) : 0xb01fa8, mat = new THREE.MeshBasicMaterial({ color: n === chosen ? 0xff8a00 : col, depthTest: false, transparent: true }), at = new THREE.Vector3(...w.at), out = new THREE.Vector3(...w.out), long = half * 0.42;
      const arrow = (dir, from) => { const q = new THREE.Quaternion().setFromUnitVectors(new THREE.Vector3(0, 1, 0), dir), head = long * 0.32, rod = new THREE.Mesh(new THREE.CylinderGeometry(half * 0.012, half * 0.012, long - head, 10), mat), tip = new THREE.Mesh(new THREE.ConeGeometry(half * 0.04, head, 16), mat); rod.quaternion.copy(q); tip.quaternion.copy(q); rod.position.copy(from).addScaledVector(dir, (long - head) / 2); tip.position.copy(from).addScaledVector(dir, long - head / 2); g.add(rod, tip); };
      const push = dir => arrow(dir, dir.dot(out) < 0.05 ? at.clone().addScaledVector(dir, -long) : at);
      if (it.what === "hold") { const m = new THREE.Mesh(new THREE.ConeGeometry(half * 0.055, half * 0.1, 4), mat); m.quaternion.setFromUnitVectors(new THREE.Vector3(0, -1, 0), out); m.position.copy(at).addScaledVector(out, half * 0.05); g.add(m); }
      else if (it.l.twist !== undefined) {
        const s = Math.sign(it.l.twist), axis = new THREE.Vector3(...w.axis).multiplyScalar(s), r = half * 0.16, ring = new THREE.Mesh(new THREE.TorusGeometry(r, half * 0.012, 8, 40, Math.PI * 1.5), mat), tip = new THREE.Mesh(new THREE.ConeGeometry(half * 0.04, half * 0.1, 16), mat), turned = new THREE.Group();
        tip.position.set(0, -r, 0); tip.rotation.z = -Math.PI / 2; turned.add(ring, tip); turned.quaternion.setFromUnitVectors(new THREE.Vector3(0, 0, 1), axis); turned.position.set(...w.middle).addScaledVector(out, half * 0.08); g.add(turned);
      } else push(it.l.pressure !== undefined ? out.clone().multiplyScalar(-Math.sign(it.l.pressure)) : new THREE.Vector3(...it.l.force).normalize());
      const grip = new THREE.Mesh(new THREE.SphereGeometry(half * 0.1, 10, 8), new THREE.MeshBasicMaterial({ transparent: true, opacity: 0, depthWrite: false })); grip.position.copy(at); g.add(grip);
      g.traverse(o => { o.renderOrder = 5; o.userData.item = n; }); signs.add(g);
    });
    signs.updateMatrixWorld(true); draw();
  }
  async function find() {
    const t = test(), mine = ++asked;
    if (!t) return;
    try { const w = await api("places", { test: t }); if (gone || mine !== asked) return; where = w; drawSigns(); } catch (e) { if (!gone && mine === asked) say(e.message, true); }
  }

  // ---- changing the test
  const edit = change => {
    if (!kept.draft) { kept.draft = copy(test()); kept.draft.hold = list(kept.draft.hold); kept.trial = null; }
    change?.(kept.draft); panelDraw(); find(); tryOut();
  };
  let timer = 0;
  /** One calculation at a time; what changes meanwhile is calculated next. */
  function tryOut() {
    clearTimeout(timer); const mine = ++turn;
    if (!kept.draft?.loads.length || !kept.draft.hold.length) { kept.trial = null; place(); drawSigns(); drawResult(); return; }
    drawResult();
    timer = setTimeout(async () => {
      if (working || gone || !kept.draft) return;
      working = true;
      let r = null, why = null;
      try { r = await api("trial", { test: kept.draft }); } catch (e) { why = e.message; }
      working = false;
      if (gone || !kept.draft) return;
      if (mine !== turn) return tryOut();
      kept.trial = r ?? { why }; place(); drawSigns(); drawResult();
    }, 350);
  }
  function put(hit) {
    const at = hit.point.toArray().map(v => +v.toFixed(3)), out = hit.face.normal.toArray(), kind = armed;
    armed = null; say();
    edit(d => {
      const name = `${KINDS[kind]} ${d.loads.length + 1}`, into = V.mul(out, -100).map(v => +v.toFixed(3) + 0);
      if (kind === "hold") d.hold.push({ face: at });
      else d.loads.push({ name, on: kind === "point" ? { at, within: Math.max(2, +(half * 0.08).toFixed(1)) } : { face: at }, ...(kind === "pressure" ? { pressure: 0.1 } : kind === "twist" ? { twist: 1 } : { force: into }) });
      chosen = kind === "hold" ? d.hold.length - 1 : d.hold.length + d.loads.length - 1;
    });
  }
  let drag = null, press = null;
  const surface = e => { const p = part(); return p && under(e, [p.front]); };
  const down = e => {
    if (e.target.id !== "canvas") return;
    press = [e.clientX, e.clientY];
    const on = !armed && under(e, signs.children);
    if (!on) return;
    e.stopPropagation(); picture.setPointerCapture?.(e.pointerId); drag = { n: on.object.userData.item, moved: false }; chosen = drag.n; panelDraw(); drawSigns();
  };
  const move = e => {
    if (!drag) return;
    e.stopPropagation();
    if (!drag.moved && Math.hypot(e.clientX - press[0], e.clientY - press[1]) < 6) return;
    const hit = surface(e);
    if (!hit) return;
    drag.moved = true; drag.at = hit.point.toArray().map(v => +v.toFixed(3));
    const g = signs.children[drag.n], it = items()[drag.n], w = (it.what === "hold" ? where.hold : where.loads)[it.i];
    g.position.set(...V.sub(drag.at, w.at)); draw();
  };
  const up = e => {
    const was = drag; drag = null;
    if (was) {
      e.stopPropagation();
      if (was.moved) { const it = items()[was.n], on = it.on?.within ? { at: was.at, within: it.on.within } : { face: was.at }; edit(d => { if (it.what === "hold") d.hold[it.i] = on; else d.loads[it.i].on = on; }); }
      return;
    }
    if (!armed || !press || Math.hypot(e.clientX - press[0], e.clientY - press[1]) > 6) return;
    const hit = surface(e); if (hit) put(hit);
  };
  const cancel = () => { drag = null; };
  picture.addEventListener("pointerdown", down, true); picture.addEventListener("pointermove", move, true); picture.addEventListener("pointerup", up, true); picture.addEventListener("pointercancel", cancel, true);

  // ---- the panel
  const answer = el("div", { role: "status" }), controls = el("div");
  const spot = on => typeof on === "string" ? on.replaceAll("_", " ").replace(".", ", ") : "a chosen place";
  function row(it, n) {
    const l = it.l, set = f => edit(d => f(d.loads[it.i])), number = (value, unit, label, f) => [el("input", { type: "number", class: "field", step: "any", value: +value.toPrecision(4), "aria-label": label, onchange: e => { const v = Number(e.target.value); if (Number.isFinite(v) && v) f(v); } }), unit];
    const fields = [];
    if (l?.force) {
      const size = V.norm(l.force), dir = V.unit(l.force), out = where?.loads[it.i]?.out, ways = [...(out ? [["in", "into the face", V.mul(out, -1)], ["out", "away from the face", out]] : []), ...WAYS], now = ways.find(w => V.dot(w[2], dir) > 0.9999)?.[0] ?? "own";
      const point = (d, s) => V.mul(d, s).map(v => +v.toFixed(3) + 0);
      fields.push(...number(size, "N", `Size of ${l.name ?? "the load"}`, v => set(x => { x.force = point(V.mul(dir, Math.sign(v)), Math.abs(v)); })), el("select", { "aria-label": `Direction of ${l.name ?? "the load"}`, value: now, onchange: e => { const w = ways.find(w => w[0] === e.target.value); if (w) set(x => { x.force = point(w[2], size); }); } }, ...(now === "own" ? [el("option", { value: "own" }, `[${dir.map(v => +v.toFixed(2)).join(", ")}]`)] : []), ...ways.map(w => el("option", { value: w[0] }, w[1]))));
    } else if (l?.pressure !== undefined) fields.push(...number(l.pressure, "MPa", `Pressure of ${l.name}`, v => set(x => { x.pressure = v; })));
    else if (l) fields.push(...number(l.twist, "Nm", `Twist of ${l.name}`, v => set(x => { x.twist = v; })));
    return el("div", { class: n === chosen ? "load on" : "load" }, el("div", { class: "top" }, el("strong", {}, l ? l.name ?? "Load" : "Held"), el("span", { class: "soft" }, spot(it.on)), el("button", { "aria-label": `Remove ${l ? l.name ?? "load" : "clamp"}`, onclick: () => { chosen = -1; edit(d => (l ? d.loads : d.hold).splice(it.i, 1)); } }, "Remove")), l ? el("div", { class: "fields" }, ...fields) : null);
  }
  const makeNew = () => { const first = saved.parts.find(p => p.material) ?? saved.parts[0]; Object.assign(kept, { draft: { title: `Test ${saved.plans.length + 1}`, part: first.file, hold: [], loads: [], target: 2, duration: "short" }, trial: null, scale: 1, name: null }); chosen = -1; where = null; armed = "hold"; offered = true; open(); };
  function panelDraw() {
    const t = test(), names = el("div", { class: "chips" }, ...saved.plans.map(p => el("button", { "aria-pressed": String(p.name === kept.name), onclick: () => { Object.assign(kept, { name: p.name, draft: null, trial: null, scale: 1 }); chosen = -1; where = null; armed = null; say(); turn++; open(); } }, p.test?.title ?? p.name)), el("button", { "aria-pressed": String(!!kept.draft && !kept.name), onclick: makeNew }, "New test"));
    const top = panel.scrollTop, focus = document.activeElement?.getAttribute("aria-label");
    if (!t) controls.replaceChildren(el("p", { class: plan()?.problem ? "bad" : "" }, plan()?.problem ?? "A stress test shows where a part would break first. Start one, clamp what holds the part, then add the forces it must take."));
    else controls.replaceChildren(...[
      kept.draft && !kept.name ? el("label", { class: "line" }, "Name", el("input", { class: "field", value: t.title, style: "width:60%", "aria-label": "Name of the test", onchange: e => { kept.draft.title = e.target.value.trim() || t.title; } })) : null,
      saved.parts.length > 1 ? kept.draft && !kept.name ? el("label", { class: "line" }, "Part", el("select", { "aria-label": "Part to test", value: t.part, onchange: e => { const f = e.target.value; where = null; edit(d => Object.assign(d, { part: f, hold: [], loads: [] })); place(); } }, ...saved.parts.map(p => el("option", { value: p.file }, p.title)))) : el("p", { class: "soft" }, saved.parts.find(p => p.file === t.part)?.title ?? t.part) : null,
      el("h2", {}, "Tap to add, then tap the part"),
      el("div", { class: "chips" }, ...["hold", "point", "spread", "pressure", "twist"].map(k => el("button", { "aria-pressed": String(armed === k), onclick: () => { armed = armed === k && !offered ? null : k; offered = false; hint(); panelDraw(); } }, KINDS[k]))),
      ...items().map(row),
      items().length ? el("p", { class: "soft" }, "Drag an arrow on the picture to move it.") : null,
      el("div", { class: "size" }, el("div", { class: "top" }, el("span", {}, "All loads"), times), slide),
      el("label", { class: "line" }, "Required safety factor", el("input", { type: "number", class: "field", min: 1, step: 0.5, value: t.target, "aria-label": "Required safety factor", onchange: e => { const v = Number(e.target.value); if (v >= 1) edit(d => { d.target = v; }); } })),
      el("label", { class: "line" }, "The load lasts", el("select", { "aria-label": "How long the load lasts", value: t.duration ?? "short", onchange: e => edit(d => { d.duration = e.target.value; }) }, el("option", { value: "short" }, "a moment"), el("option", { value: "long" }, "for a long time"), el("option", { value: "repeated" }, "again and again"))),
      kept.draft || kept.scale !== 1 ? el("div", { class: "row" }, el("button", { class: "main", disabled: !(t.loads.length && list(t.hold).length), onclick: keep }, "Save and run in full"), el("button", { onclick: () => { Object.assign(kept, { draft: null, trial: null, scale: 1 }); turn++; chosen = -1; where = null; armed = null; say(); if (!kept.name) kept.name = saved.plans[0]?.name ?? null; open(); } }, "Discard")) : null,
    ].filter(Boolean));
    if (!panel.contains(controls)) panel.replaceChildren(el("h2", {}, "Stress test"), names, controls, answer); else panel.children[1].replaceWith(names);
    panel.scrollTop = top; if (focus && !panel.contains(document.activeElement)) [...panel.querySelectorAll("[aria-label]")].find(e => e.getAttribute("aria-label") === focus)?.focus({ preventScroll: true });
  }
  const hint = () => say(armed ? armed === "hold" ? "Tap the face that holds the part, like a screw hole or the back." : `Tap where the ${KINDS[armed].toLowerCase()} goes.` : "");
  const times = el("span", { class: "soft" }), slide = el("input", { type: "range", min: 0.1, max: 5, step: 0.1, "aria-label": "All loads", oninput: () => { const was = kept.scale; kept.scale = +slide.value; drawResult(); if (was === 1 || kept.scale === 1) panelDraw(); } });
  async function keep(e) {
    const t = copy(test()), name = kept.name; t.loads = t.loads.map(l => scaled(l, kept.scale));
    e.target.disabled = true; e.target.textContent = "Calculating…"; state.busy = true; clearTimeout(timer); turn++;
    try { const r = await api("test", { name, test: t }); Object.assign(kept, { name: r.name, draft: null, trial: null, scale: 1 }); state.busy = false; await refresh(); }
    catch (x) { say(x.message, true); if (!gone) panelDraw(); } finally { state.busy = false; }
  }
  async function again(e) { e.target.disabled = true; e.target.textContent = "Calculating…"; state.busy = true; try { await api("rerun", { name: kept.name }); state.busy = false; await refresh(); } catch (x) { say(x.message, true); if (!gone) drawResult(); } finally { state.busy = false; } }

  function drawResult() {
    const t = result(), k = kept.scale, own = test();
    scenes.hidden = true;
    slide.value = k; times.textContent = `× ${k.toFixed(1)}`;
    if (!own) return answer.replaceChildren();
    if (kept.draft && !(own.loads.length && own.hold.length)) return answer.replaceChildren(el("p", { class: "soft" }, own.hold.length ? "Now add a force." : "Now add a clamp: something has to hold the part."));
    if (!t) return answer.replaceChildren(el("p", { class: "soft" }, kept.draft ? "Calculating…" : "This test has not been run."), ...(kept.draft ? [] : [el("button", { class: "main", onclick: again }, "Run it")]));
    if (t.why) return answer.replaceChildren(el("p", { class: "bad" }, t.why));
    // Twice the load is twice the stress and half the safety factor: no need to calculate again.
    const safety = t.safety / k, target = own.target, v = verdict(safety, target), peak = t.peak * k, deflection = t.deflection * k, n = x => String(+x.toPrecision(3)), old = !kept.draft && t.old, trying = t.quick || k !== 1;
    const word = { pass: trying ? "Would pass, by this estimate" : "Estimated pass", fail: "Fails", inconclusive: "Inconclusive: the load is too easy" }[v], spotText = `${t.feature ? t.feature.replaceAll("_", " ").replace(".", ", ") + " " : ""}near [${t.at.join(", ")}]`;
    scenes.replaceChildren(el("span", { class: `verdict ${old ? "soft" : v === "pass" ? "good" : "bad"}` }, `${old ? "Out of date" : { pass: trying ? "Would pass" : "Estimated pass", fail: "Fails", inconclusive: "Inconclusive" }[v]}: safety factor ${n(safety)}, needs ${target}`)); scenes.hidden = false;
    const often = el("span", { class: "soft" }, `shown ${big ?? full()} times larger`);
    answer.replaceChildren(...[
      old ? el("p", { class: "bad" }, "The design or the test has changed since this result.") : null,
      old ? el("button", { class: "main", onclick: again }, "Run it again") : null,
      el("div", { class: old ? "faded" : "" },
        el("h2", {}, t.quick ? "Quick result" : "Result"),
        el("p", { class: v === "pass" ? "good" : "bad" }, el("strong", {}, `${word}: safety factor ${n(safety)}`), ` (required ${target})`),
        el("dl", {}, el("dt", {}, "Highest stress"), el("dd", {}, `${n(peak)} MPa`), el("dt", {}, "Allowed"), el("dd", {}, `${t.allowed} MPa`), el("dt", {}, "Bends by up to"), el("dd", {}, `${n(deflection)} mm`), el("dt", {}, "Weakest point"), el("dd", {}, spotText)),
        el("div", { class: "chips" }, el("button", { onclick: () => turnTo(t.at) }, "Show the weakest point"), el("select", { "aria-label": "Colour by", value: color, onchange: e => { color = e.target.value; paint(); drawResult(); } }, el("option", { value: "stress" }, "Colour by stress"), el("option", { value: "bend" }, "Colour by bending"))),
        el("div", { class: "scale" }), el("div", { class: "ends soft" }, el("span", {}, "0"), el("span", {}, color === "stress" ? `${n(peak)} MPa` : `${n(deflection)} mm`)),
        el("div", { class: "size" }, el("div", { class: "top" }, el("span", {}, "Bending"), often), el("input", { type: "range", min: 0, max: full(), step: full() / 100, value: big ?? full(), "aria-label": "Bending", oninput: e => { big = +e.target.value; often.textContent = `shown ${big.toFixed(0)} times larger`; bend(); } })),
        el("details", { open: drawResult.open, ontoggle: e => { drawResult.open = e.target.open; } }, el("summary", {}, "Explain this result"),
          el("p", {}, `The loads are ${own.loads.map(l => `${l.name ?? "load"} ${amountOf(scaled(l, k))}`).join(", ")}. The hardest worked spot is ${spotText}. The material carries ${n(peak)} MPa there, and ${t.allowed} MPa is counted as its strength, so by this estimate it gives way at about ${n(safety)} times this load.`),
          el("p", {}, { pass: "That is above what you asked for. It is an estimate, not proof that the part holds: it only answers for the loads above, not for a knock from the side or a bad print.", fail: "That is less than you asked for. Make the part thicker where it is red, round the inner corners there, or ask the agent to.", inconclusive: `That is more than ${TOO_EASY} times what you asked for, which usually means that the load is not the real one. Put in the hardest push, knock or weight it could meet.` }[v]),
          el("p", { class: "soft" }, "This rests on:"), el("ul", {}, ...t.guesses.map(x => el("li", {}, x))))),
    ].filter(Boolean));
  }
  function open() { panelDraw(); place(); drawSigns(); drawResult(); hint(); find().then(() => { if (!gone) panelDraw(); }); if (kept.draft && !kept.trial) tryOut(); }
  stressPanel.test = test;
  open();
  return () => {
    gone = true; clearTimeout(timer); scenes.hidden = true; scenery.clear();
    picture.removeEventListener("pointerdown", down, true); picture.removeEventListener("pointermove", move, true); picture.removeEventListener("pointerup", up, true); picture.removeEventListener("pointercancel", cancel, true);
    for (const p of state.parts) p.group.visible = true;
    pose();
  };
}
