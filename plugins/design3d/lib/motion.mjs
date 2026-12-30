// How joints place parts. Shared with the viewer: nothing here needs the kernel.
import * as V from "./vec.mjs";

/** The kinds of joints, and the unit each moves in. */
export const MOVES = { fixed: null, revolute: "deg", prismatic: "mm", threaded: "deg", close: null };

const motion = (joint, value) => {
  if (joint.type === "revolute") return V.rotation([0, 0, 1], value);
  if (joint.type === "prismatic") return V.shift([0, 0, value]);
  if (joint.type === "threaded") return V.compose(V.shift([0, 0, value / 360 * joint.pitch]), V.rotation([0, 0, 1], value));
  return V.IDENTITY;
};

/** Where every part is when the joints have these values. */
export function solve(asm, values = {}) {
  const at = j => values[j.name] ?? j.value;
  const place = v => {
    const pose = new Map([[asm.ground, V.IDENTITY]]);
    let grew = true;
    while (grew) {
      grew = false;
      for (const j of asm.joints) {
        if (j.type === "close") continue;
        const a = pose.get(j.a), b = pose.get(j.b);
        if (!a === !b) continue;
        const step = V.compose(V.compose(j.fa, motion(j, v(j))), V.inverse(j.fb));
        if (a) pose.set(j.b, V.compose(a, step)); else pose.set(j.a, V.compose(b, V.inverse(step)));
        grew = true;
      }
    }
    return pose;
  };
  const loops = asm.joints.filter(j => j.type === "close");
  if (!loops.length) return { poses: place(at), values: Object.fromEntries(asm.joints.filter(j => MOVES[j.type]).map(j => [j.name, at(j)])) };
  // Loops: the joints without a set position follow the others.
  const free = asm.joints.filter(j => MOVES[j.type] && j.follows && !Object.hasOwn(values, j.name)), x = free.map(j => asm.last?.[j.name] ?? j.value);
  const pose = x => place(j => { const i = free.indexOf(j); return i < 0 ? at(j) : x[i]; });
  const error = x => {
    const p = pose(x), out = [];
    for (const j of loops) {
      const a = V.compose(p.get(j.a), j.fa), b = V.compose(p.get(j.b), j.fb);
      out.push(...V.sub(V.originOf(a), V.originOf(b)));
      if (j.axis) out.push(...V.mul(V.cross(V.zOf(a), V.zOf(b)), 20));
    }
    return out;
  };
  let e = error(x), size = Math.hypot(...e), damping = 1e-3;
  for (let i = 0; i < 80 && size > 1e-6; i++) {
    const J = free.map((_, k) => { const y = [...x]; y[k] += 1e-4; const f = error(y); return f.map((v, n) => (v - e[n]) / 1e-4); });
    const n = free.length, A = J.map((a, r) => [...J.map((b, c) => a.reduce((s, v, i) => s + v * b[i], 0) + (r === c ? damping : 0)), -a.reduce((s, v, i) => s + v * e[i], 0)]);
    for (let c = 0; c < n; c++) {
      let p = c;
      for (let q = c + 1; q < n; q++) if (Math.abs(A[q][c]) > Math.abs(A[p][c])) p = q;
      [A[c], A[p]] = [A[p], A[c]];
      for (let q = 0; q < n; q++) if (q !== c) { const f = A[q][c] / A[c][c]; for (let k = c; k <= n; k++) A[q][k] -= f * A[c][k]; }
    }
    const next = x.map((v, k) => v + Math.max(-20, Math.min(20, A[k][n] / A[k][k]))), f = error(next), s = Math.hypot(...f);
    if (s < size) { x.splice(0, n, ...next); e = f; size = s; damping = Math.max(1e-9, damping / 5); } else { damping *= 10; if (damping > 1e9) break; }
  }
  const out = { poses: pose(x), values: Object.fromEntries(asm.joints.filter(j => MOVES[j.type]).map(j => { const i = free.indexOf(j); return [j.name, i < 0 ? at(j) : x[i]]; })) };
  if (size > 0.01) out.open = Math.round(size * 1000) / 1000;
  else asm.last = out.values;
  return out;
}
