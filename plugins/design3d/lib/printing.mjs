// What a printed part needs: which side goes down, and roughly how much filament.
import { bestWay } from "./checks.mjs";
import { round } from "./lang.mjs";
import { r } from "./occ.mjs";

const LINE = 0.45;
export function printed(part) {
  const by = part.made.find(m => m.process === "print") ?? {}, walls = by.walls ?? 3, infill = by.infill ?? 15;
  const area = part.solid.faces.reduce((s, f) => s + r.measureArea(f), 0);
  // A closed skin of `walls` lines all round, the rest filled in part. Supports and waste are not in it.
  const skin = Math.min(part.volume, area * walls * LINE), used = skin + (part.volume - skin) * Math.min(100, infill) / 100;
  return {
    file: part.file, title: part.title, material: part.material ?? null, walls, infill, assumed: by.walls === undefined || by.infill === undefined,
    grams: part.density ? round(used * part.density, 1) : null, metres: round(used / (Math.PI * 0.875 ** 2) / 1000, 1),
    size: part.box[1].map((v, k) => round(v - part.box[0][k], 2)),
    ways: bestWay(part).map(w => ({ down: w.down, support: round(w.support / 100, 1), height: round(w.height, 1) })),
  };
}
