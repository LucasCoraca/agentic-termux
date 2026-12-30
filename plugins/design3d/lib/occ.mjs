// OpenCascade, compiled to WebAssembly: loaded once, and the few things the rest needs from it.
import { existsSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { unit } from "./vec.mjs";

export let r = null;
export let OC = null;
/** What the kernel remarked while working; replicad reports some problems only this way. */
export let remarks = [];

export const libraries = () => process.env.DESIGN3D_LIB ||
  join(process.env.XDG_DATA_HOME || join(homedir(), ".local", "share"), "design3d", "lib-1");

export async function load() {
  if (r) return;
  const dir = libraries();
  const wasm = join(dir, "replicad-opencascadejs/dist/replicad_single.wasm");
  if (!existsSync(wasm)) throw new Error("the 3D kernel is not downloaded yet: run this plugin's setup in Settings, Plugins");
  const module = path => import(pathToFileURL(join(dir, path)).href);
  const quiet = line => { remarks.push(String(line)); };
  // MCP speaks on stdout: nothing else may print there.
  console.log = console.warn = console.info = (...x) => quiet(x.join(" "));
  const init = (await module("replicad-opencascadejs/dist/replicad_single.js")).default;
  OC = await init({ wasmBinary: readFileSync(wasm), print: quiet, printErr: quiet });
  r = await module("replicad/dist/replicad.js");
  r.setOC(OC);
}

/** A readable reason for something the kernel threw. */
export function reason(err) {
  if (typeof WebAssembly.Exception === "function" && err instanceof WebAssembly.Exception) {
    try {
      const [type, text] = OC.getExceptionMessage(err);
      return text || type;
    } catch { return "the geometry kernel failed"; }
  }
  return err?.message ?? String(err);
}

/** A shape in another pose. Shares the geometry, so it costs nothing. */
export function moved(shape, m) {
  const t = new OC.gp_Trsf();
  t.SetValues(...m);
  const at = new OC.TopLoc_Location(t);
  const out = r.cast(shape.wrapped.Moved(at, false));
  at.delete(); t.delete();
  return out;
}

export const isFlat = face => face.geomType === "PLANE";
/** Points on a face, for telling which surface it lies on. */
export function samples(face) {
  return [[0.5, 0.5], [0.13, 0.21], [0.87, 0.33], [0.31, 0.91]].map(([u, v]) => face.pointOnSurface(u, v).toTuple());
}
export const normalAt = (face, p) => unit(face.normalAt(p).toTuple());

export function touches(face, point, tolerance = 2e-4) {
  const v = r.makeVertex(point);
  try { return r.measureDistanceBetween(v, face) <= tolerance; } finally { v.delete(); }
}

export function valid(shape) {
  const c = new OC.BRepCheck_Analyzer(shape.wrapped, true, false, false);
  try { return c.IsValid(); } finally { c.delete(); }
}

export function properties(shape) {
  const p = r.measureShapeVolumeProperties(shape);
  try { return { volume: p.volume, centre: [...p.centerOfMass] }; } finally { p.delete(); }
}
export const box = shape => { const b = shape.boundingBox.bounds; return [[...b[0]], [...b[1]]]; };
export const boxesApart = (a, b, gap = 0) => [0, 1, 2].some(i => a[0][i] > b[1][i] + gap || b[0][i] > a[1][i] + gap);
