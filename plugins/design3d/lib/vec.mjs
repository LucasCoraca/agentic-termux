// Small vector and pose helpers. A pose is a row-major 3x4 matrix: 12 numbers.
export const add = (a, b) => [a[0] + b[0], a[1] + b[1], a[2] + b[2]];
export const sub = (a, b) => [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
export const mul = (a, k) => [a[0] * k, a[1] * k, a[2] * k];
export const dot = (a, b) => a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
export const cross = (a, b) => [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
export const norm = a => Math.hypot(a[0], a[1], a[2]);
export const unit = a => { const n = norm(a) || 1; return [a[0] / n, a[1] / n, a[2] / n]; };
export const dist = (a, b) => norm(sub(a, b));

export const IDENTITY = [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0];
export const apply = (m, p) => [
  m[0] * p[0] + m[1] * p[1] + m[2] * p[2] + m[3],
  m[4] * p[0] + m[5] * p[1] + m[6] * p[2] + m[7],
  m[8] * p[0] + m[9] * p[1] + m[10] * p[2] + m[11]];
export const turn = (m, p) => [
  m[0] * p[0] + m[1] * p[1] + m[2] * p[2],
  m[4] * p[0] + m[5] * p[1] + m[6] * p[2],
  m[8] * p[0] + m[9] * p[1] + m[10] * p[2]];
export function compose(a, b) {
  const out = new Array(12);
  for (let r = 0; r < 3; r++) for (let c = 0; c < 4; c++) {
    out[r * 4 + c] = a[r * 4] * b[c] + a[r * 4 + 1] * b[4 + c] + a[r * 4 + 2] * b[8 + c] + (c === 3 ? a[r * 4 + 3] : 0);
  }
  return out;
}
export function inverse(m) {
  const t = [m[3], m[7], m[11]];
  const r = [m[0], m[4], m[8], 0, m[1], m[5], m[9], 0, m[2], m[6], m[10], 0];
  const p = turn(r, t);
  r[3] = -p[0]; r[7] = -p[1]; r[11] = -p[2];
  return r;
}
/** Turns by `deg` around an axis through `at`. */
export function rotation(axis, deg, at = [0, 0, 0]) {
  const [x, y, z] = unit(axis), a = deg * Math.PI / 180, c = Math.cos(a), s = Math.sin(a), k = 1 - c;
  const m = [c + x * x * k, x * y * k - z * s, x * z * k + y * s, 0, y * x * k + z * s, c + y * y * k, y * z * k - x * s, 0,
    z * x * k - y * s, z * y * k + x * s, c + z * z * k, 0];
  const p = sub(at, turn(m, at));
  m[3] = p[0]; m[7] = p[1]; m[11] = p[2];
  return m;
}
export const shift = v => [1, 0, 0, v[0], 0, 1, 0, v[1], 0, 0, 1, v[2]];

/** A direction that is square to z: the one nearest to `x`, or a readable default. */
export function square(z, x) {
  let v = x && sub(x, mul(z, dot(x, z)));
  if (!v || norm(v) < 1e-9) v = Math.abs(z[2]) > 0.999 ? [1, 0, 0] : cross([0, 0, 1], z);
  return unit(v);
}
/** The pose whose origin, x and z are given: it takes a frame's own coordinates to the part's. */
export function frame(origin, z, x) {
  z = unit(z); x = square(z, x);
  const y = cross(z, x);
  return [x[0], y[0], z[0], origin[0], x[1], y[1], z[1], origin[1], x[2], y[2], z[2], origin[2]];
}
export const originOf = m => [m[3], m[7], m[11]];
export const xOf = m => [m[0], m[4], m[8]];
export const zOf = m => [m[2], m[6], m[10]];
