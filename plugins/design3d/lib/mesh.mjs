// Triangles for pictures, the viewer, wall thickness and STL.
import { Faces, ownersOf } from "./part.mjs";

/** A part's triangles: {vertices, normals, triangles, groups: [{start, count, face}], lines, box}. */
export function meshOf(part, tolerance = 0.05) {
  part.meshes ??= new Map();
  if (part.meshes.has(tolerance)) return part.meshes.get(tolerance);
  // Asked finest first by export; a coarser mesh made after a fine one would only repeat it.
  const m = part.solid.mesh({ tolerance, angularTolerance: 12 * Math.PI / 180 });
  const e = part.solid.meshEdges({ tolerance, angularTolerance: 12 * Math.PI / 180 });
  const names = faceNames(part), faces = part.solid.faces;
  const groups = m.faceGroups.map((g, i) => {
    const k = faces.findIndex(f => f.hashCode === g.faceId), at = k < 0 ? i : k;
    return { start: g.start, count: g.count, name: names[at] ?? "", type: faces[at]?.geomType ?? "" };
  });
  const out = { vertices: m.vertices, normals: m.normals, triangles: m.triangles, groups, lines: smoothOut(part, e), box: part.box };
  part.meshes.set(tolerance, out);
  return out;
}
/** Edge lines without the seams between faces that run smoothly into each other. */
function smoothOut(part, e) {
  const keep = new Set();
  for (const [edge, owners] of ownersOf(part.solid.faces)) {
    if (owners.length === 2) {
      const at = edge.pointAt(0.5), a = owners[0].normalAt(at), b = owners[1].normalAt(at);
      const dot = (a.x * b.x + a.y * b.y + a.z * b.z) / (Math.hypot(a.x, a.y, a.z) * Math.hypot(b.x, b.y, b.z) || 1);
      if (dot > 0.996) continue;
    } else continue;
    keep.add(edge.hashCode);
  }
  const out = [];
  for (const g of e.edgeGroups) if (keep.has(g.edgeId)) for (let i = g.start * 3; i < (g.start + g.count) * 3; i++) out.push(e.lines[i]);
  return out;
}
/** Which feature made each face of the finished part, for "this face" in the viewer. */
export function faceNames(part) {
  if (part.faceNames) return part.faceNames;
  const faces = part.solid.faces, out = faces.map(() => null);
  // The last feature that made a face names it, as in a list of steps.
  for (const [name, v] of [...part.names].reverse()) {
    if (!v?.solids?.length || !v.name) continue;
    const named = Object.entries(v.named ?? {}).filter(([k, x]) => x?.sources?.length && k !== "sides"), all = v.get("faces");
    faces.forEach((f, i) => {
      if (out[i]) return;
      const hit = named.find(([, x]) => x.on({ faces: [f] }).length);
      if (hit) out[i] = `${name}.${hit[0]}`;
      else if ((v.removes ? new Faces(all.sources.map(turnedOver), "") : all).on({ faces: [f] }).length) out[i] = name;
    });
  }
  // What is left was made by rounding or hollowing.
  const soft = part.features.filter(f => ["fillet", "chamfer", "shell"].includes(f.kind));
  return part.faceNames = out.map(n => n ?? (soft.length === 1 ? soft[0].name : ""));
}
/** A cut leaves the part a face looking the other way. */
const turnedOver = s => s.flat ? { ...s, normal: s.normal.map(v => -v) } : s;
