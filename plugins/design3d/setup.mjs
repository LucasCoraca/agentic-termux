// Downloads the 3D kernel, the physics engine and the drawing library: fixed versions, with checksums. Needs only Node,
// so it works the same in Termux and on a Linux computer.
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { gunzipSync } from "node:zlib";
import { libraries } from "./lib/occ.mjs";

const PACKAGES = [
  { name: "replicad", url: "https://registry.npmjs.org/replicad/-/replicad-1.2.2.tgz",
    sha512: "M/sPKWuwTw/hItR9A17vMrivgB0BfS0IqnFmlZoTw0bfBCtpLM3V7jBo0UhEFI6Ox1qic/7zym5B93vJn5G7qw==",
    files: ["dist/replicad.js", "dist/casting-vXEZqO1R.js", "LICENSE"] },
  { name: "replicad-opencascadejs", url: "https://registry.npmjs.org/replicad-opencascadejs/-/replicad-opencascadejs-1.2.1.tgz",
    sha512: "nFWkL5+24JiN1sv5fLGhdQr3FKCOLR3PIBkeZJcLm37p4eraEtD7Jueo8dP2BoqClJwb9hTSkf2QMli3GVqhpg==",
    files: ["dist/replicad_single.js", "dist/replicad_single.wasm", "LICENSE"] },
  { name: "three", url: "https://registry.npmjs.org/three/-/three-0.188.0.tgz",
    sha512: "GaivmqgAanchd5Jcw3qV2BY6HwWjkJsYDIuG7MHFNAiVFqrJJjgUtZR+wfCNNIfoWb7pFGcI5nywzfeyvCamYg==",
    files: ["build/three.module.js", "build/three.core.js", "examples/jsm/controls/OrbitControls.js", "LICENSE"] },
  { name: "@mujoco/mujoco", url: "https://registry.npmjs.org/@mujoco/mujoco/-/mujoco-4.2.0.tgz",
    sha512: "qNtsCHBSppTgkiOwdowduAUfDvF5witRrKwTle3HAT2NI1+tpjFdRc/VuWaZzplfSUDvZ1mmiPfj28xZk/Jy3A==",
    files: ["mujoco.js", "mujoco.wasm", "README.md"] },
];

if (Number(process.versions.node.split(".")[0]) < 20) {
  console.error(`Node ${process.versions.node} is too old: this plugin needs Node 20 or newer`);
  process.exit(1);
}
const dir = libraries(), complete = PACKAGES.every(p => p.files.every(f => existsSync(join(dir, p.name, f))));
if (complete) console.log("Everything is already here.");
else {
  const fresh = dir + ".new";
  rmSync(fresh, { recursive: true, force: true });
  for (const p of PACKAGES) {
    console.log(`Downloading ${p.name}…`);
    const data = await download(p.url);
    if (createHash("sha512").update(data).digest("base64") !== p.sha512) throw new Error(`${p.name} is not the file that was expected; nothing was installed`);
    const found = unpack(gunzipSync(data), new Set(p.files.map(f => "package/" + f)));
    for (const f of p.files) {
      const body = found.get("package/" + f);
      if (!body) throw new Error(`${f} is missing from ${p.name}`);
      const to = join(fresh, p.name, f);
      mkdirSync(dirname(to), { recursive: true });
      writeFileSync(to, body);
    }
    // They are written as modules; without this, Node 20 reads them as something else.
    writeFileSync(join(fresh, p.name, "package.json"), '{"type":"module"}\n');
  }
  rmSync(dir, { recursive: true, force: true });
  renameSync(fresh, dir);
  console.log(`Ready, in ${dir}`);
}

async function download(url) {
  for (let turn = 1; ; turn++) {
    try {
      const r = await fetch(url, { signal: AbortSignal.timeout(300_000) });
      if (!r.ok) throw new Error(`the server answered ${r.status}`);
      return Buffer.from(await r.arrayBuffer());
    } catch (e) {
      if (turn === 3) throw new Error(`could not download ${url}: ${e.cause?.message ?? e.message}`);
      await new Promise(done => setTimeout(done, turn * 1500));
    }
  }
}
/** The wanted files of a tar archive. */
function unpack(tar, wanted) {
  const out = new Map();
  for (let at = 0; at + 512 <= tar.length;) {
    const text = (from, size) => tar.toString("latin1", at + from, at + from + size).replace(/\0.*$/s, "");
    const name = text(0, 100);
    if (!name) break;
    const size = parseInt(text(124, 12).trim() || "0", 8), full = text(345, 155) ? `${text(345, 155)}/${name}` : name;
    if (wanted.has(full)) out.set(full, Buffer.from(tar.subarray(at + 512, at + 512 + size)));
    at += 512 + Math.ceil(size / 512) * 512;
  }
  return out;
}
