// Build it, Print: the parts on the printer's bed, how much filament they take, and files to save.
import * as V from "../lib/vec.mjs";
import { el } from "./tabs.js";

const PRINTERS = [["Bambu Lab A1, P1, X1", 256, 256, 256], ["Bambu Lab A1 mini", 180, 180, 180], ["Prusa MK4", 250, 210, 220], ["Prusa MINI", 180, 180, 180], ["Creality Ender 3", 220, 220, 250], ["Creality K1", 220, 220, 250]];
const DOWN = { front: [0, -1, 0], back: [0, 1, 0], left: [-1, 0, 0], right: [1, 0, 0], top: [0, 0, 1], bottom: [0, 0, -1] };
const KEY = "design3d-printer", GAP = 6;
const kept = () => { try { const b = JSON.parse(localStorage.getItem(KEY)); if (Array.isArray(b) && b.length === 3 && b.every(v => v >= 40 && v <= 2000)) return b; } catch { /* none, or not allowed */ } return PRINTERS[0].slice(1); };

/** Rows of parts, front to back; a new plate when one is full. */
export function arrange(items, [w, d, h]) {
  const plates = [], left = [];
  let x = 0, y = 0, deep = 0;
  for (const i of [...items].sort((a, b) => Math.min(b.w, b.d) - Math.min(a.w, a.d))) {
    let turned = i.w < i.d, a = turned ? i.d : i.w, b = turned ? i.w : i.d;
    if (a > w || b > d) { turned = !turned; [a, b] = [b, a]; }
    if (a > w || b > d || i.h > h) { left.push(i); continue; }
    if (x + a > w) { x = 0; y += deep + GAP; deep = 0; }
    if (!plates.length || y + b > d) { plates.push([]); x = y = deep = 0; }
    plates.at(-1).push({ ...i, x, y, a, b, turned });
    x += a + GAP; deep = Math.max(deep, b);
  }
  return { plates, left };
}
export function printPanel(panel, { THREE, state, scenery, draw, aim, api, link, dark }) {
  let bed = kept(), parts = null, gone = false;
  const status = el("div", {}, el("p", { class: "soft" }, "Working out how each part lies…"));
  const custom = el("div", { class: "fields" }, ...["Width", "Depth", "Height"].map((t, k) => el("input", { type: "number", class: "field", min: 40, max: 2000, "aria-label": `${t} in mm`, onchange: e => { const v = Number(e.target.value); if (v >= 40 && v <= 2000) { bed = bed.with ? bed.with(k, v) : bed.map((o, j) => j === k ? v : o); save(); } } })), "mm");
  const at = () => PRINTERS.findIndex(p => p.slice(1).join() === bed.join());
  const choose = el("select", { "aria-label": "Printer", onchange: () => { custom.hidden = choose.value !== "-1"; if (choose.value !== "-1") { bed = PRINTERS[choose.value].slice(1); save(); } } }, ...PRINTERS.map((p, i) => el("option", { value: i }, `${p[0]} (${p.slice(1).join(" × ")})`)), el("option", { value: -1 }, "Another printer"));
  const save = () => { try { localStorage.setItem(KEY, JSON.stringify(bed)); } catch { /* it lasts until the page closes */ } show(); };
  choose.value = String(at()); custom.hidden = at() >= 0;
  panel.replaceChildren(el("h2", {}, "Print it"), choose, custom, status);
  for (const p of state.parts) p.group.visible = false;

  function show() {
    [...custom.querySelectorAll("input")].forEach((i, k) => { i.value = bed[k]; });
    if (!parts) return;
    scenery.clear();
    const items = parts.flatMap(p => {
      // The best side that fits under the printer's top.
      const way = p.ways.find(w => fits(p, w, bed)) ?? p.ways[0], m = V.inverse(V.frame([0, 0, 0], V.mul(DOWN[way.down], -1))), box = state.view.meshes[p.mesh].box;
      const c = [0, 1, 2, 3, 4, 5, 6, 7].map(i => V.apply(m, [0, 1, 2].map(k => box[i >> k & 1][k]))), lo = [0, 1, 2].map(k => Math.min(...c.map(v => v[k]))), hi = [0, 1, 2].map(k => Math.max(...c.map(v => v[k])));
      p.way = way;
      return Array.from({ length: p.count }, () => ({ p, m, lo, w: hi[0] - lo[0], d: hi[1] - lo[1], h: hi[2] - lo[2] }));
    });
    const { plates, left } = arrange(items, bed);
    (plates.length ? plates : [[]]).forEach((plate, n) => {
      const g = new THREE.Group(), [w, d] = bed;
      g.position.x = n * (w * 1.12);
      const base = new THREE.Mesh(new THREE.BoxGeometry(w, d, 2), new THREE.MeshStandardMaterial({ color: dark.matches ? 0x3a3f45 : 0xd5d9de, roughness: 0.9 })), lines = [];
      base.position.set(w / 2, d / 2, -1.05); g.add(base);
      for (let x = 0; x <= w; x += 10) lines.push(x, 0, 0, x, d, 0);
      for (let y = 0; y <= d; y += 10) lines.push(0, y, 0, w, y, 0);
      g.add(new THREE.LineSegments(new THREE.BufferGeometry().setAttribute("position", new THREE.Float32BufferAttribute(lines, 3)), new THREE.LineBasicMaterial({ color: dark.matches ? 0x565d65 : 0xb4bac2 })));
      const wide = Math.max(0, ...plate.map(i => i.x + i.a)), deep = Math.max(0, ...plate.map(i => i.y + i.b));
      for (const i of plate) {
        const own = V.compose(V.shift(V.mul(i.lo, -1)), i.m), spin = i.turned ? V.compose(V.shift([i.d, 0, 0]), V.rotation([0, 0, 1], 90)) : V.IDENTITY;
        const mesh = new THREE.Mesh(state.parts.find(x => x.mesh === state.view.meshes[i.p.mesh]).front.geometry, new THREE.MeshStandardMaterial({ color: state.view.meshes[i.p.mesh].color, roughness: 0.62 }));
        mesh.matrixAutoUpdate = false; mesh.matrix.set(...V.compose(V.shift([i.x + (w - wide) / 2, i.y + (d - deep) / 2, 0]), V.compose(spin, own)), 0, 0, 0, 1); g.add(mesh);
      }
      scenery.add(g);
    });
    const total = parts.reduce((s, p) => s + (p.grams ?? 0) * p.count, 0), known = parts.every(p => p.grams !== null);
    status.replaceChildren(...[
      el("dl", {}, el("dt", {}, "Filament, about"), el("dd", {}, known ? `${total.toFixed(0)} g, ${parts.reduce((s, p) => s + p.metres * p.count, 0).toFixed(1)} m` : "a part has no material"), el("dt", {}, "Plates"), el("dd", {}, String(plates.length))),
      el("p", { class: "soft" }, "A rough figure from walls and infill, for 1.75 mm filament, without supports. Your slicer gives the real one."),
      left.length ? el("p", { class: "bad" }, `Too big for this printer: ${[...new Set(left.map(i => i.p.title))].join(", ")}`) : null,
      ...parts.map(p => el("div", { class: "part" }, el("h2", {}, p.title, p.count > 1 ? ` ×${p.count}` : ""),
        el("div", { class: "soft" }, [p.material ?? "no material", p.grams === null ? null : `about ${p.grams} g each`, `${p.walls} walls, ${p.infill} % infill${p.assumed ? " (assumed)" : ""}`].filter(Boolean).join(" · ")),
        el("div", { class: "soft" }, `${p.way.down[0].toUpperCase() + p.way.down.slice(1)} side down, ${p.way.height} mm high, ${p.way.support > 0.2 ? `about ${p.way.support} cm² needs support` : "no supports needed"}`),
        el("div", { class: "chips" }, ...["3mf", "stl", "step"].map(f => el("a", { class: "save", href: link({ file: p.file, format: f, down: p.way.down }), download: "", "aria-label": `Save ${p.title} as ${f.toUpperCase()}` }, f.toUpperCase()))))),
      el("p", { class: "soft" }, "3MF and STL lie as shown; STEP is for other CAD programs. Have someone qualified check a part before you rely on it."),
    ].filter(Boolean));
    aim("home"); draw();
  }
  api("printed", {}).then(list => { if (gone) return; parts = list; if (list.length) show(); else status.replaceChildren(el("p", {}, "Nothing in this design is made by printing.")); }).catch(e => { if (!gone) status.replaceChildren(el("p", { class: "bad" }, e.message)); });
  return () => { gone = true; scenery.clear(); for (const p of state.parts) p.group.visible = true; };
}
const fits = (p, way, [w, d, h]) => { const k = DOWN[way.down].findIndex(v => v), s = p.size.filter((_, i) => i !== k); return p.size[k] <= h && (s[0] <= w && s[1] <= d || s[0] <= d && s[1] <= w); };
