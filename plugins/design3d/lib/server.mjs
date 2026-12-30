// The viewer's web server. It answers on this device only, and only to addresses that hold a secret:
// on Android every app can reach 127.0.0.1, and in a browser any web page can try.
import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { createServer, request } from "node:http";
import { homedir } from "node:os";
import { extname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { ask } from "./kernel.mjs";
import { quantity, round } from "./lang.mjs";
import { libraries } from "./occ.mjs";
import { progress } from "./process.mjs";
import { designs } from "./project.mjs";
import { amountOf } from "./loads.mjs";
import { explain, project, runTest } from "./tasks.mjs";
import { readTest } from "./testfile.mjs";

const TYPES = { ".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".mjs": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8", ".wasm": "application/wasm" };
const here = path => fileURLToPath(new URL(path, import.meta.url));
/** The only files that are served, by their address. */
const FILES = {
  "app/viewer.js": here("../viewer/viewer.js"), "app/viewer.css": here("../viewer/viewer.css"), "app/physics.js": here("../viewer/physics.js"), ...Object.fromEntries(["tabs", "stress", "print", "plan"].map(n => [`app/${n}.js`, here(`../viewer/${n}.js`)])),
  ...Object.fromEntries(["vec", "motion", "lang", "loads", "tabs", "sim"].map(n => [`lib/${n}.mjs`, here(`./${n}.mjs`)])),
  ...Object.fromEntries(["three.module.js", "three.core.js"].map(n => [`three/${n}`, join(libraries(), "three/build", n)])),
  "three/OrbitControls.js": join(libraries(), "three/examples/jsm/controls/OrbitControls.js"),
  "mujoco/mujoco.js": join(libraries(), "@mujoco/mujoco/mujoco.js"), "mujoco/mujoco.wasm": join(libraries(), "@mujoco/mujoco/mujoco.wasm"),
};

const memory = () => join(process.env.XDG_STATE_HOME || join(homedir(), ".local", "state"), "design3d");
function secret() {
  const dir = memory(), file = join(dir, "key");
  if (existsSync(file)) { const k = readFileSync(file, "utf8").trim(); if (/^[0-9a-f]{32}$/.test(k)) return k; }
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  const k = randomBytes(16).toString("hex");
  writeFileSync(file, k, { mode: 0o600 });
  return k;
}
const same = (a, b) => a.length === b.length && timingSafeEqual(Buffer.from(a), Buffer.from(b));

/** Views of designs, as last built. A broken edit leaves the last good one in place. */
const good = new Map();
const revision = text => createHash("sha256").update(text).digest("hex").slice(0, 12);
async function look(p) {
  const stamp = p.stamp(), old = good.get(p.name);
  if (old?.stamp === stamp) return old;
  try {
    const view = await ask("view", { design: p.name });
    const next = { stamp, view, problem: null, rev: revision(stamp) };
    good.set(p.name, next);
    if (good.size > 4) good.delete(good.keys().next().value);
    return next;
  } catch (e) {
    const next = { stamp, view: old?.view ?? null, problem: explain(e), rev: revision(stamp + explain(e)) };
    good.set(p.name, next);
    return next;
  }
}
/** JSON, then the numbers of the meshes, which are too many for JSON. */
function pack(view, extra) {
  const arrays = [], meshes = view.meshes.map(m => {
    const o = { ...m };
    for (const k of ["vertices", "normals", "triangles", "lines"]) { const a = m[k]; o[k] = [arrays.reduce((s, x) => s + x.length, 0), a.length]; arrays.push(Buffer.from(a.buffer, a.byteOffset, a.byteLength)); }
    return o;
  });
  let head = Buffer.from(JSON.stringify({ ...view, ...extra, meshes }));
  head = Buffer.concat([head, Buffer.alloc((4 - (head.length + 4) % 4) % 4, 32)]);
  const size = Buffer.alloc(4);
  size.writeUInt32LE(head.length);
  return Buffer.concat([size, head, ...arrays]);
}
async function body(req) {
  if (req.saved) return JSON.parse(req.saved.toString() || "{}");
  const parts = []; let size = 0;
  for await (const c of req) { size += c.length; if (size > 200_000) throw new Error("too much"); parts.push(c); }
  return JSON.parse(Buffer.concat(parts).toString() || "{}");
}
/** Slider positions as text for the kernel, limited to the parameters there are. */
function wanted(view, changes) {
  const out = {};
  for (const { file, name, value } of changes) {
    const owner = file === view.file ? view : view.parts.find(p => p.file === file), s = (view.kind === "part" ? view.parts[0] : owner)?.params.find(x => x.name === name);
    if (!s || s.formula || !Number.isFinite(value)) throw new Error(`there is no size "${name}" that can be changed`);
    if (s.min !== undefined && (value < s.min - 1e-6 || value > s.max + 1e-6)) throw new Error(`${s.label} goes from ${s.min} to ${s.max} ${s.unit}`);
    if (s.unit) quantity(1, s.unit);
    (out[file] ??= {})[name] = `${round(value, 4)}${s.unit ? " " + s.unit : ""}`;
  }
  return out;
}
const words = (view, params) => Object.entries(params).flatMap(([f, v]) => Object.entries(v).map(([n, t]) => { const p = (view.kind === "assembly" && f === view.file ? view : view.parts.find(x => x.file === f)).params.find(x => x.name === n); return `${p.label} (${n} in ${f}) from ${round(p.value, 4)} to ${t}`; }));

const actions = {
  async view(p, q, res) {
    const v = await look(p);
    if (!v.view) return { rev: v.rev, name: p.info.title, progress: progress(p), problem: p.main() ? v.problem : null };
    const tabs = p.files().filter(f => f.endsWith(".tab.txt")).map(f => ({ file: f, text: p.read(f) }));
    const tests = p.files().filter(f => f.endsWith(".stress.txt")).map(f => { try { return { file: f, ...JSON.parse(p.read(f)) }; } catch { return null; } }).filter(Boolean);
    for (const t of tests) { const own = t.file.replace(".stress.txt", ".test.txt"); t.old = !p.files().includes(own) || t.of !== p.mark(own); delete t.of; }
    const plans = p.files().filter(f => f.endsWith(".test.txt")).map(f => { try { return { name: f.slice(0, -9), test: readTest(p.read(f), f) }; } catch (e) { return { name: f.slice(0, -9), problem: explain(e) }; } });
    send(res, 200, pack(v.view, { rev: v.rev, problem: v.problem, progress: progress(p), tabs, tests, plans, versions: p.versions().slice(-30).map(({ n, time, by, note }) => ({ n, time, by, note })), name: p.info.title, saved: p.info.views ?? [] }), "application/octet-stream");
  },
  state: async p => { const v = await look(p); return { rev: v.rev, problem: v.problem, progress: progress(p) }; },
  /** The design with other sizes, without saving them. */
  async preview(p, q, res) {
    const { view } = await look(p), params = wanted(view, q.changes ?? []);
    send(res, 200, pack(await ask("view", { design: p.name, params }), { preview: true }), "application/octet-stream");
  },
  async keep(p, q) {
    const { view } = await look(p), params = wanted(view, q.changes ?? []), said = words(view, params);
    if (!said.length) throw new Error("nothing was changed");
    await ask("build", { design: p.name, params });
    for (const [f, values] of Object.entries(params)) for (const [n, t] of Object.entries(values)) p.setParam(f, n, t);
    const n = p.keep("you", `changed ${said.join(", ")}`);
    p.tell(`changed by hand: ${said.join("; ")} (saved as version ${n}). Checks and stress tests have not been run since.`, true);
    return { version: n };
  },
  async restore(p, q) {
    const n = p.restore(Number(q.version), "you");
    p.tell(`went back to version ${q.version} (now version ${n})`, true);
    return { version: n };
  },
  async comment(p, q) {
    const text = String(q.text ?? "").trim().slice(0, 2000), at = q.at;
    if (!text) throw new Error("the comment is empty");
    const point = v => Array.isArray(v) && v.length === 3 && v.every(Number.isFinite) ? `[${v.map(x => round(x, 1)).join(", ")}] mm` : "?";
    const where = at ? ` — about ${String(at.part).slice(0, 80)}${at.face ? `, face ${String(at.face).slice(0, 80)}` : ""}, at ${point(at.own)} in that part's own axes (${point(at.world)} in the whole), seen from the ${String(at.side).slice(0, 20)}` : "";
    // In the app the comment goes straight into the chat.
    if (q.chat) return { text: `About the design "${p.info.title}" (${p.name}): ${text}${where}` };
    p.tell(`commented: "${text}"${where}`);
    return { ok: true };
  },
  /** Where a test's holds and loads are. */
  places: async (p, q) => ask("places", { design: p.name, test: { hold: [], loads: [], part: String(q.test?.part), ...only(q.test, ["hold", "loads"]) } }),
  /** A coarse calculation of a test that is not saved. */
  async trial(p, q) { return ask("stress", { design: p.name, test: tidyTest(q.test), quick: true }, 300); },
  /** Saves a test made in the viewer, and runs it in full. */
  async test(p, q) {
    const test = tidyTest(q.test), files = p.files();
    let name = String(q.name ?? "");
    if (!files.includes(name + ".test.txt")) {
      const base = test.title.toLowerCase().normalize("NFKD").replace(/[^a-z0-9]+/g, "_").replace(/^_+|_+$/g, "").slice(0, 40) || "test";
      name = base;
      for (let i = 2; files.includes(name + ".test.txt"); i++) name = `${base}_${i}`;
    }
    p.put(name + ".test.txt", JSON.stringify(test, null, 1) + "\n");
    p.tell(`set up the stress test "${test.title}" (${name}.test.txt): ${test.loads.map(l => `${l.name ?? "load"} ${amountOf(l)}`).join(", ")}; required safety factor ${test.target}`, true);
    try { const r = await runTest(p, name); p.tell(`ran it: safety factor ${r.safety} against ${r.target}`); } finally { p.keep("you", `stress test ${test.title}`); }
    return { name };
  },
  async rerun(p, q) {
    const name = String(q.name), r = await runTest(p, name);
    p.keep("you", `stress test ${r.title}`);
    p.tell(`ran the stress test ${name} again: safety factor ${r.safety} against ${r.target}`);
    return { name };
  },
  /** A flat face moved by hand: shown first, saved with `keep`. */
  async pull(p, q, res) {
    const file = String(q.part);
    if (!p.files().includes(file) || !file.endsWith(".part")) throw new Error("that part is not in the design");
    const { text, said } = await ask("pull", { design: p.name, part: file, at: q.at, out: q.out, mm: q.mm }), changed = { [file]: text };
    const view = await ask("view", { design: p.name, changed }), fault = view.notes.find(n => n.fault);
    if (fault) throw new Error(fault.text);
    if (!q.keep) return send(res, 200, pack(view, { preview: true }), "application/octet-stream");
    p.put(file, text);
    const n = p.keep("you", said);
    p.tell(`changed by hand: ${said} in ${file} (saved as version ${n}). Checks and stress tests have not been run since.`, true);
    return { version: n };
  },
  printed: p => ask("printed", { design: p.name }),
  /** A file to save. The browser asks for it by an ordinary link. */
  async file(p, q, res) {
    const file = q.file || undefined, format = String(q.format);
    if (file && !p.files().includes(file)) throw new Error("that part is not in the design");
    if (!["3mf", "stl", "step"].includes(format)) throw new Error("the format is 3mf, stl or step");
    const data = Buffer.from(await ask("export", { design: p.name, file, format, down: format !== "step" && q.down || undefined }));
    res.setHeader("content-disposition", `attachment; filename="${p.name}${file ? "-" + file.replace(/\.\w+$/, "") : ""}.${format}"`);
    send(res, 200, data, "application/octet-stream");
  },
};
const only = (o, keys) => Object.fromEntries(keys.filter(k => Array.isArray(o?.[k])).map(k => [k, o[k]]));
/** A test from the page, checked, with nothing in it that a test does not have. */
function tidyTest(t) {
  const { title, part, material, hold, loads, target, duration } = t ?? {};
  return JSON.parse(JSON.stringify(readTest(JSON.stringify({ title: String(title || "Test").slice(0, 80), part, material, hold, loads, target, duration }), "this test")));
}
function send(res, code, data, type = "application/json", engine = false) {
  res.writeHead(code, { "content-type": type, "content-length": Buffer.byteLength(data), "cache-control": "no-store", "x-content-type-options": "nosniff", "referrer-policy": "no-referrer",
    "content-security-policy": "default-src 'none'; script-src 'self' 'wasm-unsafe-eval' " + (engine ? "'unsafe-eval'" : `'sha256-${mapHash}'`) + "; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; worker-src 'self'; frame-ancestors 'none'" });
  res.end(data);
}
let mapHash = "";

let running = null;
/** Starts the server once; gives the address of a design's page. `apart`: for the app's window, beside the agent's own. */
export async function address(design, apart) {
  running ??= start(apart, !apart && !!design && !project(design).mirrored);
  const { port, key } = await running;
  return `http://127.0.0.1:${port}/${key}/${design ? `d/${design}/` : ""}`;
}
/** Where the agent's own process answers. Two kernels with the same design would cost twice the memory and the time. */
const whereabouts = () => join(memory(), "port");
function handOver(req, res, mine) {
  let port = 0;
  try { port = Number(readFileSync(whereabouts(), "utf8")); } catch { /* the agent has not worked on a design yet */ }
  if (!(port > 0 && port < 65536)) return Promise.resolve(false);
  return new Promise(done => {
    const host = `127.0.0.1:${port}`, r = request({ host: "127.0.0.1", port, method: req.method, path: req.url, headers: { ...req.headers, host, ...(req.headers.origin ? { origin: `http://${host}` } : {}) } }, a => {
      // Something else may have got the port since.
      if (a.headers["x-design3d"] !== mine) { a.resume(); return done(false); }
      res.writeHead(a.statusCode, a.headers); a.pipe(res); a.on("error", () => res.destroy()); a.on("end", () => done(true));
    });
    r.on("error", () => { if (res.headersSent) res.destroy(); done(res.headersSent); });
    if (req.method === "POST") r.end(req.saved); else r.end();
  });
}
async function start(apart, known) {
  const key = secret(), mine = createHash("sha256").update(key).digest("hex").slice(0, 16), page = readFileSync(here("../viewer/index.html"), "utf8");
  mapHash = createHash("sha256").update(/<script type="importmap">([\s\S]*?)<\/script>/.exec(page.replaceAll("{base}", `/${key}`))[1]).digest("base64");
  const server = createServer(async (req, res) => {
    try {
      const { port } = server.address();
      // Another web page may not talk to us, whatever name it gave this address.
      if (![`127.0.0.1:${port}`, `localhost:${port}`].includes(req.headers.host) || req.headers.origin && ![`http://127.0.0.1:${port}`, `http://localhost:${port}`].includes(req.headers.origin)) return send(res, 403, "{}");
      const [, k = "", ...rest] = new URL(req.url, "http://x").pathname.split("/");
      if (!same(k, key)) return send(res, 404, "{}");
      const path = rest.join("/");
      res.setHeader("x-design3d", mine);
      if (apart && path.includes("/api/")) {
        if (req.method === "POST") { const parts = []; let size = 0; for await (const c of req) { size += c.length; if (size > 200_000) throw new Error("too much"); parts.push(c); } req.saved = Buffer.concat(parts); }
        if (await handOver(req, res, mine)) return;
      }
      if (req.method === "GET" && Object.hasOwn(FILES, path)) {
        // MuJoCo makes small functions when it starts; only the worker it runs in may do that.
        return send(res, 200, readFileSync(FILES[path]), TYPES[extname(path)], path === "app/physics.js");
      }
      if (req.method === "GET" && (path === "" || /^d\/[A-Za-z0-9_-]+\/$/.test(path))) return send(res, 200, page.replaceAll("{base}", `/${key}`), TYPES[".html"]);
      if (path === "api/designs") return send(res, 200, JSON.stringify(designs()));
      const m = /^d\/([A-Za-z0-9_-]+)\/api\/([a-z]+)$/.exec(path);
      if (!m || !Object.hasOwn(actions, m[2])) return send(res, 404, "{}");
      if (!["view", "state", "file"].includes(m[2]) && req.method !== "POST") return send(res, 405, "{}");
      const out = await actions[m[2]](project(m[1]), req.method === "POST" ? await body(req) : Object.fromEntries(new URL(req.url, "http://x").searchParams), res);
      if (out) send(res, 200, JSON.stringify(out));
    } catch (e) { if (!res.headersSent) send(res, 400, JSON.stringify({ error: explain(e) })); else res.end(); }
  });
  // The same address as last time when possible, so that a page left open finds its way back.
  const listen = port => new Promise((done, fail) => { server.once("error", fail); server.listen(port, "127.0.0.1", () => { server.removeListener("error", fail); done(); }); });
  const wish = 41000 + parseInt(key.slice(0, 4), 16) % 8000;
  try { if (apart) throw 0; await listen(wish); } catch { await listen(0); }
  if (known) {
    const file = whereabouts(), port = String(server.address().port);
    writeFileSync(file + process.pid, port, { mode: 0o600 }); renameSync(file + process.pid, file);
    process.on("exit", () => { try { if (readFileSync(file, "utf8") === port) rmSync(file); } catch { /* another one has it */ } });
  }
  server.unref();
  return { port: server.address().port, key };
}
