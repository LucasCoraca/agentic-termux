// A design is a folder of text files. Every state that builds is kept as a version.
import { createHash } from "node:crypto";
import { accessSync, constants, copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, rmSync, statSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { LANGUAGE, setParam } from "./lang.mjs";

export const home = () => process.env.DESIGN3D_HOME || join(homedir(), "3d-designs");
/** What this kernel writes and reads; files from another generation are refused. */
export const FORMATS = { language: LANGUAGE, physics: 1, result: 1 };

const TEXT = /^[A-Za-z0-9_-]+\.(?:part|asm|test\.txt|stress\.txt|tab\.txt|txt|json)$/, MODEL = /^[A-Za-z0-9_-]+\.(?:step|stp|stl)$/i;
const KEPT = 200;

const mirror = () => process.env.DESIGN3D_WORK || join(tmpdir(), "design3d-work");
/** Whether files can be made here, or in the nearest folder above that exists. Makes nothing itself. */
function writable(dir) {
  while (!existsSync(dir) && dirname(dir) !== dir) dir = dirname(dir);
  try { accessSync(dir, constants.W_OK); return true; } catch { return false; }
}

export class Project {
  constructor(name) {
    if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,59}$/.test(name ?? "")) throw new Error("a design's name is letters, digits, - and _, like phone-clamp");
    this.name = name;
    this.dir = join(home(), name);
    // In a sandbox the designs can be read but not changed: then a copy is worked on, and every answer says so.
    this.mirrored = !writable(this.dir);
    this.works = this.mirrored ? join(mirror(), name) : this.dir;
    if (this.mirrored) this.seed();
  }
  /** Brings the copy up to date with the real design, unless something was changed in the copy. */
  seed() {
    if (!existsSync(join(this.dir, "design.json"))) return;
    const mark = join(this.works, ".seeded"), stamp = dir => existsSync(dir) ? readdirSync(dir).filter(f => TEXT.test(f) || MODEL.test(f)).sort().map(f => { const s = statSync(join(dir, f)); return `${f}:${s.size}:${s.mtimeMs}`; }).join("|") : "";
    let was = {};
    try { was = JSON.parse(readFileSync(mark, "utf8")); } catch { /* not copied yet */ }
    const real = stamp(this.dir);
    if (was.real === real || was.copy !== undefined && was.copy !== stamp(this.works)) return;
    mkdirSync(this.works, { recursive: true, mode: 0o700 });
    for (const f of this.files()) rmSync(join(this.works, f));
    for (const f of readdirSync(this.dir)) if (TEXT.test(f) || MODEL.test(f)) copyFileSync(join(this.dir, f), join(this.works, f));
    writeFileSync(mark, JSON.stringify({ real, copy: stamp(this.works) }));
  }
  get exists() { return existsSync(join(this.works, "design.json")); }
  create(title) {
    mkdirSync(this.works, { recursive: true });
    if (!this.exists) this.put("design.json", JSON.stringify({ title: title || this.name.replaceAll("-", " "), formats: FORMATS }, null, 2) + "\n");
  }
  file(name) {
    if (!TEXT.test(name) && !MODEL.test(name)) throw new Error(`"${name}" is not a file of a design: use NAME.part, NAME.asm, NAME.test.txt or NAME.tab.txt`);
    return join(this.works, name);
  }
  read(name) {
    try { return readFileSync(this.file(name), "utf8"); } catch (e) {
      if (e.code === "ENOENT") throw new Error(`there is no ${name} in "${this.name}"; it has ${this.files().join(", ") || "no files"}`);
      throw e;
    }
  }
  /** Written whole or not at all: phones end programs without warning. */
  put(name, text) {
    const path = this.file(name);
    writeFileSync(path + ".new~", text);
    renameSync(path + ".new~", path);
  }
  files() { return existsSync(this.works) ? readdirSync(this.works).filter(f => (TEXT.test(f) || MODEL.test(f)) && f !== "design.json").sort() : []; }
  get info() { try { return JSON.parse(readFileSync(join(this.works, "design.json"), "utf8")); } catch { return {}; } }
  set info(v) { this.put("design.json", JSON.stringify(v, null, 2) + "\n"); }
  checkFormats() {
    const f = this.info.formats ?? {};
    for (const [k, v] of Object.entries(FORMATS)) if (f[k] !== undefined && f[k] !== v) throw new Error(`this design's ${k} files are generation ${f[k]}, but this plugin speaks ${v}: ${f[k] > v ? "update the plugin" : "it must be converted"}`);
  }
  /** The file that is the whole design. */
  main() {
    const files = this.files(), chosen = this.info.main;
    if (chosen && files.includes(chosen)) return chosen;
    const asm = files.filter(f => f.endsWith(".asm")), parts = files.filter(f => f.endsWith(".part"));
    return asm.find(f => f === "main.asm") ?? asm[0] ?? parts.find(f => f === "main.part") ?? (parts.length === 1 ? parts[0] : null) ?? parts[0] ?? null;
  }

  // ---- versions
  get history() { return join(this.works, ".versions"); }
  versions() {
    if (!existsSync(this.history)) return [];
    return readdirSync(this.history).filter(d => /^\d+$/.test(d)).map(Number).sort((a, b) => a - b).map(n => {
      try { return { n, ...JSON.parse(readFileSync(join(this.history, String(n), ".about.json"), "utf8")) }; } catch { return null; }
    }).filter(Boolean);
  }
  /** Keeps the files as they are now, unless the newest version already is the same. */
  keep(by, note) {
    const all = this.versions(), last = all.at(-1), files = this.files();
    if (last) {
      const dir = join(this.history, String(last.n)), old = readdirSync(dir).filter(f => f !== ".about.json").sort();
      if (old.join() === files.join() && files.every(f => readFileSync(join(dir, f)).equals(readFileSync(join(this.works, f))))) return last.n;
    }
    const n = (last?.n ?? 0) + 1, dir = join(this.history, String(n));
    rmSync(dir + "~", { recursive: true, force: true });
    mkdirSync(dir + "~", { recursive: true });
    for (const f of files) copyFileSync(join(this.works, f), join(dir + "~", f));
    writeFileSync(join(dir + "~", ".about.json"), JSON.stringify({ time: new Date().toISOString(), by, note }));
    renameSync(dir + "~", dir);
    for (const v of all.slice(0, Math.max(0, all.length + 1 - KEPT))) rmSync(join(this.history, String(v.n)), { recursive: true, force: true });
    return n;
  }
  /** Goes back to a version. What is there now is kept first, so this can be undone too. The plan stays: it is what the user wants. */
  restore(n, by) {
    const dir = join(this.history, String(n));
    if (!Number.isInteger(n) || !existsSync(dir)) throw new Error(`there is no version ${n}`);
    this.keep(by, "before going back");
    const plan = this.files().includes("plan.json"), old = readdirSync(dir).filter(f => f !== ".about.json" && !(plan && f === "plan.json"));
    for (const f of this.files()) if (f !== "plan.json" && !old.includes(f)) rmSync(join(this.works, f));
    for (const f of old) copyFileSync(join(dir, f), join(this.works, f));
    return this.keep(by, `back to version ${n}`);
  }

  // ---- what the user did in the viewer, until the agent has heard of it
  get feedFile() { return join(this.works, ".feed.json"); }
  feed() { try { return JSON.parse(readFileSync(this.feedFile, "utf8")); } catch { return []; } }
  tell(text, changes = false) {
    const list = this.feed().concat({ time: new Date().toISOString(), text, changes }).slice(-50);
    writeFileSync(this.feedFile + "~", JSON.stringify(list));
    renameSync(this.feedFile + "~", this.feedFile);
  }
  heard() { const list = this.feed(); if (list.length) rmSync(this.feedFile, { force: true }); return list; }

  setParam(file, name, value) { this.put(file, setParam(this.read(file), file, name, value)); }
  stamp() { return this.files().filter(f => f !== "plan.json").map(f => { const s = statSync(join(this.works, f)); return `${f}:${s.size}:${s.mtimeMs}`; }).join("|"); }
  /** Tells whether a stress result still belongs to the parts and the test as they are. */
  mark(test) {
    const h = createHash("sha256");
    for (const f of this.files()) if (f.endsWith(".part") || MODEL.test(f) && !f.includes(".export.") || f === test) h.update(f + "\0").update(readFileSync(join(this.works, f))).update("\0");
    return h.digest("hex").slice(0, 16);
  }
  remove(name) { this.file(name); rmSync(join(this.works, name), { force: true }); }
}
export function designs() {
  const names = [home(), mirror()].flatMap(h => existsSync(h) ? readdirSync(h).filter(d => existsSync(join(h, d, "design.json"))) : []);
  return [...new Set(writable(home()) ? names.filter(d => existsSync(join(home(), d, "design.json"))) : names)].map(d => new Project(d))
    .map(p => ({ name: p.name, title: p.info.title ?? p.name, changed: statSync(p.works).mtimeMs })).sort((a, b) => b.changed - a.changed);
}
