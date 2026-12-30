// Files for other programs.
import { deflateRawSync } from "node:zlib";
import { Fault } from "./lang.mjs";
import { meshOf } from "./mesh.mjs";
import { SIDES } from "./part.mjs";
import { r } from "./occ.mjs";
import { crc32, scene } from "./render.mjs";
import * as V from "./vec.mjs";
import { moved } from "./occ.mjs";

const FINE = 0.02;
/** The pose that lays a part on the bed with this side down. */
export const laid = (part, side) => {
  if (!Object.hasOwn(SIDES, side)) throw new Fault(`the side is one of ${Object.keys(SIDES).join(", ")}`);
  const m = V.inverse(V.frame([0, 0, 0], V.mul(SIDES[side], -1))), low = Math.min(...[0, 1, 2, 3, 4, 5, 6, 7].map(i => V.apply(m, [0, 1, 2].map(k => part.box[i >> k & 1][k]))[2]));
  return V.compose(V.shift([0, 0, -low]), m);
};
const placed = (model, down) => scene(model).map(x => ({ ...x, pose: down ? V.compose(laid(x.part, down), x.pose) : x.pose, mesh: meshOf(x.part, FINE) }));

export function stl(model, down) {
  const items = placed(model, down), total = items.reduce((s, x) => s + x.mesh.triangles.length / 3, 0), out = Buffer.alloc(84 + total * 50);
  out.write("binary STL, millimetres", 0, "latin1"); out.writeUInt32LE(total, 80);
  let o = 84;
  for (const x of items) for (let t = 0; t < x.mesh.triangles.length; t += 3) {
    const p = [0, 1, 2].map(k => { const i = x.mesh.triangles[t + k] * 3, v = x.mesh.vertices; return V.apply(x.pose, [v[i], v[i + 1], v[i + 2]]); });
    for (const v of [V.unit(V.cross(V.sub(p[1], p[0]), V.sub(p[2], p[0]))), ...p]) for (const n of v) { out.writeFloatLE(n, o); o += 4; }
    o += 2;
  }
  return out;
}

export function threeMF(model, down) {
  const items = placed(model, down), parts = [...new Set(items.map(x => x.part))], n = v => String(Math.round(v * 1e5) / 1e5);
  const esc = s => String(s).replace(/[<>&"]/g, c => `&#${c.charCodeAt(0)};`);
  const objects = parts.map((p, i) => {
    // Triangles of neighbouring faces must share corners, or a slicer sees holes.
    const m = meshOf(p, FINE), ids = new Map(), corners = [], map = [];
    for (let k = 0; k < m.vertices.length; k += 3) {
      const key = [0, 1, 2].map(d => Math.round(m.vertices[k + d] * 1e4)).join();
      if (!ids.has(key)) { ids.set(key, corners.length); corners.push(`<vertex x="${n(m.vertices[k])}" y="${n(m.vertices[k + 1])}" z="${n(m.vertices[k + 2])}"/>`); }
      map.push(ids.get(key));
    }
    let tris = "";
    for (let t = 0; t < m.triangles.length; t += 3) {
      const [a, b, c] = [0, 1, 2].map(k => map[m.triangles[t + k]]);
      if (a !== b && b !== c && a !== c) tris += `<triangle v1="${a}" v2="${b}" v3="${c}"/>`;
    }
    return `<object id="${i + 1}" type="model" name="${esc(p.title)}"><mesh><vertices>${corners.join("")}</vertices><triangles>${tris}</triangles></mesh></object>`;
  });
  const build = items.map(x => { const m = x.pose; return `<item objectid="${parts.indexOf(x.part) + 1}" transform="${[m[0], m[4], m[8], m[1], m[5], m[9], m[2], m[6], m[10], m[3], m[7], m[11]].map(n).join(" ")}"/>`; });
  return zip({
    "[Content_Types].xml": '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="model" ContentType="application/vnd.ms-package.3dmanufacturing-3dmodel+xml"/></Types>',
    "_rels/.rels": '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Target="/3D/3dmodel.model" Id="r0" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/></Relationships>',
    "3D/3dmodel.model": `<?xml version="1.0" encoding="UTF-8"?><model unit="millimeter" xml:lang="en" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02"><resources>${objects.join("")}</resources><build>${build.join("")}</build></model>`,
  });
}
function zip(files) {
  const parts = [], central = [];
  let at = 0;
  for (const [name, text] of Object.entries(files)) {
    const raw = Buffer.from(text), data = deflateRawSync(raw), id = Buffer.from(name), head = Buffer.alloc(26);
    head.writeUInt16LE(20, 0); head.writeUInt16LE(8, 4); head.writeUInt16LE(0x21, 8); head.writeUInt32LE(crc32(raw), 10);
    head.writeUInt32LE(data.length, 14); head.writeUInt32LE(raw.length, 18); head.writeUInt16LE(id.length, 22);
    parts.push(Buffer.from("PK\x03\x04"), head, id, data);
    const tail = Buffer.alloc(14); tail.writeUInt32LE(at, 10);
    central.push(Buffer.from("PK\x01\x02"), Buffer.from([20, 0]), head, tail, id);
    at += 30 + id.length + data.length;
  }
  const c = Buffer.concat(central), end = Buffer.alloc(22), n = Object.keys(files).length;
  end.write("PK\x05\x06", 0, "latin1"); end.writeUInt16LE(n, 8); end.writeUInt16LE(n, 10); end.writeUInt32LE(c.length, 12); end.writeUInt32LE(at, 16);
  return Buffer.concat([...parts, c, end]);
}

export async function step(model) {
  const blob = r.exportSTEP(scene(model).map(x => ({ shape: moved(x.part.solid, x.pose), name: x.id, color: x.color })), { unit: "MM", modelUnit: "MM" });
  return Buffer.from(await blob.arrayBuffer());
}

/** The outline of a flat part, for a laser or a router: the section halfway through its thinnest side. */
export function dxf(model) {
  if (model.kind !== "part") throw new Fault("DXF is for one flat part");
  const size = V.sub(model.box[1], model.box[0]), k = size.indexOf(Math.min(...size)), lines = [];
  const [a, b] = [0, 1, 2].filter(d => d !== k), at = (model.box[0][k] + model.box[1][k]) / 2;
  const m = meshOf(model, FINE);
  for (let t = 0; t < m.triangles.length; t += 3) {
    const p = [0, 1, 2].map(j => { const i = m.triangles[t + j] * 3; return [m.vertices[i], m.vertices[i + 1], m.vertices[i + 2]]; }), hit = [];
    for (let j = 0; j < 3; j++) { const u = p[j], v = p[(j + 1) % 3], x = u[k] - at, y = v[k] - at; if (x * y < 0) hit.push(V.add(u, V.mul(V.sub(v, u), x / (x - y)))); }
    if (hit.length === 2) lines.push(`0\nLINE\n8\ncut\n10\n${hit[0][a]}\n20\n${hit[0][b]}\n30\n0\n11\n${hit[1][a]}\n21\n${hit[1][b]}\n31\n0`);
  }
  if (!lines.length) throw new Fault("this part has no outline to cut");
  return Buffer.from(`0\nSECTION\n2\nHEADER\n9\n$INSUNITS\n70\n4\n0\nENDSEC\n0\nSECTION\n2\nENTITIES\n${lines.join("\n")}\n0\nENDSEC\n0\nEOF\n`);
}
export const FORMATS = { step, stl, "3mf": threeMF, dxf };
