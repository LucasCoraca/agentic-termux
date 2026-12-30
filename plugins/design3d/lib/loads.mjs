// What the solver, the agent's texts and the viewer share about loads and verdicts. No kernel needed.
import * as V from "./vec.mjs";

/** A result this many times above its target says more about the load than about the part. */
export const TOO_EASY = 20;
export const verdict = (safety, target) => safety < target ? "fail" : safety > TOO_EASY * target ? "inconclusive" : "pass";
export const VERDICTS = { fail: "FAIL", inconclusive: "an inconclusive result", pass: "an estimated pass" };

const short = v => String(+v.toPrecision(3));
export const amountOf = l => l.pressure !== undefined ? `${short(l.pressure)} MPa` : l.twist !== undefined ? `${short(l.twist)} Nm` : `${short(V.norm(l.force))} N`;
/** The same load, `k` times as strong. */
export const scaled = (l, k) => {
  const n = v => +(v * k).toPrecision(6);
  return l.pressure !== undefined ? { ...l, pressure: n(l.pressure) } : l.twist !== undefined ? { ...l, twist: n(l.twist) } : { ...l, force: l.force.map(n) };
};
const facing = ([a, b, c]) => { const n = V.cross(V.sub(b, a), V.sub(c, a)); return V.mul(n, 0.5); };
/** The middle of a region, its area, the way it looks, and the axis a twist on it turns around. */
export function about(triangles) {
  let area = 0, middle = [0, 0, 0], out = [0, 0, 0];
  const M = [0, 0, 0, 0, 0, 0, 0, 0, 0];
  for (const t of triangles) {
    const n = facing(t), a = V.norm(n);
    if (a < 1e-12) continue;
    area += a; out = V.add(out, n); middle = V.add(middle, V.mul(V.add(V.add(t[0], t[1]), t[2]), a / 3));
    for (let i = 0; i < 3; i++) for (let j = 0; j < 3; j++) M[i * 3 + j] += n[i] * n[j] / a;
  }
  middle = V.mul(middle, 1 / (area || 1));
  const flat = V.norm(out) > 0.5 * area;
  let axis = V.unit(out);
  if (!flat) {
    // Round a bore the normals all look across its axis: it is the direction they have least of.
    const less = [0, 1, 2, 3, 4, 5, 6, 7, 8].map(i => (i % 4 ? 0 : area) - M[i]);
    axis = V.unit([0.41, 0.53, 0.74]);
    for (let i = 0; i < 200; i++) axis = V.unit(V.turn([less[0], less[1], less[2], 0, less[3], less[4], less[5], 0, less[6], less[7], less[8], 0], axis));
    const k = [0, 1, 2].sort((a, b) => Math.abs(axis[b]) - Math.abs(axis[a]))[0];
    if (axis[k] < 0) axis = V.mul(axis, -1);
  }
  return { area, middle, out: flat ? V.unit(out) : null, axis };
}
