// The design as a machine that moves, in MuJoCo. Runs the same in the viewer and in Node.
import { MOVES } from "./motion.mjs";
import * as V from "./vec.mjs";

const RAD = Math.PI / 180, n = x => Number(x.toPrecision(9)).toString();
const quat = m => {
  const t = m[0] + m[5] + m[10];
  let q;
  if (t > 0) { const s = Math.sqrt(t + 1) * 2; q = [s / 4, (m[9] - m[6]) / s, (m[2] - m[8]) / s, (m[4] - m[1]) / s]; }
  else if (m[0] > m[5] && m[0] > m[10]) { const s = Math.sqrt(1 + m[0] - m[5] - m[10]) * 2; q = [(m[9] - m[6]) / s, s / 4, (m[1] + m[4]) / s, (m[2] + m[8]) / s]; }
  else if (m[5] > m[10]) { const s = Math.sqrt(1 + m[5] - m[0] - m[10]) * 2; q = [(m[2] - m[8]) / s, (m[1] + m[4]) / s, s / 4, (m[6] + m[9]) / s]; }
  else { const s = Math.sqrt(1 + m[10] - m[0] - m[5]) * 2; q = [(m[4] - m[1]) / s, (m[2] + m[8]) / s, (m[6] + m[9]) / s, s / 4]; }
  return q;
};

/** Mass, centre and inertia of a closed mesh, in kg and metres. */
export function inertia(mesh, density) {
  const p = mesh.vertices, t = mesh.triangles;
  let vol = 0; const c = [0, 0, 0], P = [0, 0, 0, 0, 0, 0];
  for (let i = 0; i < t.length; i += 3) {
    const a = [p[t[i] * 3], p[t[i] * 3 + 1], p[t[i] * 3 + 2]], b = [p[t[i + 1] * 3], p[t[i + 1] * 3 + 1], p[t[i + 1] * 3 + 2]], d = [p[t[i + 2] * 3], p[t[i + 2] * 3 + 1], p[t[i + 2] * 3 + 2]];
    const v = V.dot(a, V.cross(b, d)) / 6, s = V.add(V.add(a, b), d);
    vol += v;
    for (let k = 0; k < 3; k++) c[k] += v * s[k] / 4;
    [[0, 0], [1, 1], [2, 2], [0, 1], [0, 2], [1, 2]].forEach(([x, y], k) => { P[k] += v / 20 * (a[x] * a[y] + b[x] * b[y] + d[x] * d[y] + s[x] * s[y]); });
  }
  const centre = V.mul(c, 1 / vol), m = vol * density / 1000;
  const off = [[0, 0], [1, 1], [2, 2], [0, 1], [0, 2], [1, 2]].map(([x, y], k) => P[k] - vol * centre[x] * centre[y]);
  const k = density / 1000 * 1e-6;
  return { mass: Math.max(m, 1e-6), centre, full: [off[1] + off[2], off[0] + off[2], off[0] + off[1], -off[3], -off[4], -off[5]].map((v, i) => i < 3 ? Math.max(v * k, 1e-12) : v * k) };
}

const xmlName = s => s.replace(/[^A-Za-z0-9_\[\]-]/g, "_");
function world(view, tab) {
  const byId = new Map(view.instances.map(i => [i.id, i])), joints = view.motion.filter(j => j.type !== "close"), used = new Set(), extra = [], assets = [], motors = [];
  const touching = new Set(tab.contact.flat()), start = new Map(), masses = view.meshes.map(m => inertia(m, m.density ?? 0.0012));
  const geom = (i, bit) => {
    if (!touching.has(i.id)) return "";
    const m = view.meshes[i.mesh], name = "m" + i.mesh;
    if (!assets.some(a => a.includes(`name="${name}"`))) assets.push(`<mesh name="${name}" scale="0.001 0.001 0.001" vertex="${Array.from(m.vertices, v => n(v)).join(" ")}"/>`);
    return `<geom name="g:${xmlName(i.id)}" type="mesh" mesh="${name}" contype="0" conaffinity="0" condim="3" friction="0.35" ${bit}/>`;
  };
  const place = m => `pos="${V.originOf(m).map(v => n(v / 1000)).join(" ")}" quat="${quat(m).map(n).join(" ")}"`;
  const body = (id, pose, move) => {
    const i = byId.get(id), w = masses[i.mesh];
    let out = `<body name="${xmlName(id)}" ${place(pose)}><inertial pos="${w.centre.map(v => n(v / 1000)).join(" ")}" mass="${n(w.mass)}" fullinertia="${w.full.map(n).join(" ")}"/>`;
    if (move) out += move;
    out += geom(i, "") + below(id);
    return out + "</body>";
  };
  const below = id => {
    let out = "";
    for (const j of joints) {
      if (used.has(j) || j.a !== id && j.b !== id) continue;
      used.add(j);
      const child = j.a === id ? j.b : j.a, away = j.a === id, own = away ? j.fb : j.fa;
      const rel = V.compose(away ? j.fa : j.fb, V.inverse(own));
      out += body(child, rel, move(j, own, away ? 1 : -1));
    }
    return out;
  };
  const move = (j, own, sign) => {
    if (!MOVES[j.type]) return "";
    const turns = MOVES[j.type] === "deg", s = tab.joints[j.name] ?? { spring: 0, rest: 0, friction: 0, damping: null };
    // Each joint counts its own way; mirrored trees turn the axis instead of the numbers.
    const axis = V.mul(V.zOf(own), sign).map(n).join(" "), pos = V.originOf(own).map(v => n(v / 1000)).join(" "), k = turns ? RAD : 1e-3, name = "j:" + j.name;
    const torque = turns ? 1e-3 : 1;
    start.set(j.name, j.value);
    const limits = j.limit ? `limited="true" range="${n(j.limit[0] * k)} ${n(j.limit[1] * k + 1e-6)}" solreflimit="0.004 1"` : 'limited="false"';
    let out = "";
    if (j.type === "threaded") {
      out += `<joint name="${name}:slide" type="slide" axis="${axis}" pos="${pos}" damping="0.1"/>`;
      extra.push(`<joint joint1="${name}:slide" joint2="${name}" polycoef="0 ${n(j.pitch / 1000 / (2 * Math.PI))} 0 0 0"/>`);
    }
    out += `<joint name="${name}" type="${turns ? "hinge" : "slide"}" axis="${axis}" pos="${pos}" ${limits} stiffness="${n(s.spring * torque / k)}" springref="${n(s.rest * k)}" frictionloss="${n(s.friction * torque)}"${s.damping === null ? "" : ` damping="${n(s.damping * torque / k)}"`} armature="${turns ? "1e-6" : "1e-3"}"/>`;
    motors.push(`<position name="a:${j.name}" joint="${name}" kp="1" kv="0"/>`);
    return out;
  };
  const tree = body(view.ground ?? view.instances[0].id, V.IDENTITY, "");
  for (const j of view.motion.filter(j => j.type === "close")) {
    const at = V.originOf(j.fa).map(v => n(v / 1000)).join(" ");
    extra.push(`<connect body1="${xmlName(j.a)}" body2="${xmlName(j.b)}" anchor="${at}" solref="0.004 1"/>`);
  }
  const pairs = tab.contact.map(([a, b]) => `<pair geom1="g:${xmlName(a)}" geom2="g:${xmlName(b)}" condim="3" friction="0.35 0.35 0.005 0.0001 0.0001"/>`);
  return { start, xml: `<mujoco><compiler angle="radian" inertiafromgeom="false" balanceinertia="true" boundmass="1e-6" boundinertia="1e-12"/><option timestep="0.001" integrator="implicitfast" gravity="0 0 ${tab.gravity ? -9.81 : 0}"/><size memory="16M"/><asset>${assets.join("")}</asset><worldbody>${tree}</worldbody><contact>${pairs.join("")}</contact><equality>${extra.join("")}</equality><actuator>${motors.join("")}</actuator></mujoco>` };
}

const ease = x => x <= 0 ? 0 : x >= 1 ? 1 : x * x * x * (x * (6 * x - 15) + 10);

export class Machine {
  constructor(mj, view, tab) {
    this.mj = mj; this.view = view; this.tab = tab;
    const { xml, start } = world(view, tab);
    try { this.model = mj.MjModel.from_xml_string(xml); } catch (e) { throw new Error("this mechanism cannot be simulated: " + String(e.message ?? e).split("\n").slice(0, 2).join(" ")); }
    this.data = new mj.MjData(this.model);
    const id = (kind, name) => mj.mj_name2id(this.model, mj.mjtObj[kind].value, name);
    this.joints = view.motion.filter(j => MOVES[j.type]).map(j => {
      const i = id("mjOBJ_JOINT", "j:" + j.name), dof = this.model.jnt_dofadr[i], k = MOVES[j.type] === "deg" ? RAD : 1e-3;
      const slide = j.type === "threaded" ? id("mjOBJ_JOINT", `j:${j.name}:slide`) : -1;
      return { ...j, q: this.model.jnt_qposadr[i], dof, motor: id("mjOBJ_ACTUATOR", "a:" + j.name), k, torque: MOVES[j.type] === "deg" ? 1e-3 : 1, slide: slide < 0 ? -1 : this.model.jnt_qposadr[slide], start: start.get(j.name) };
    });
    this.bodies = view.instances.map(i => id("mjOBJ_BODY", xmlName(i.id)));
    this.targets = new Map();
    for (const j of this.joints) {
      // Without a given damping: enough that a spring settles in a few swings.
      if (tab.joints[j.name]?.damping == null) this.model.dof_damping[j.dof] = 2 * 0.25 * Math.sqrt(Math.max(this.model.jnt_stiffness[id("mjOBJ_JOINT", "j:" + j.name)], 0) * this.model.dof_M0[j.dof]) + (j.k === RAD ? 1e-5 : 0.05);
    }
    this.reset();
  }
  reset() {
    this.mj.mj_resetData(this.model, this.data);
    for (const j of this.joints) { this.data.qpos[j.q] = j.start * j.k; if (j.slide >= 0) this.data.qpos[j.slide] = j.start / 360 * j.pitch / 1000; this.release(j.name); }
    this.scene = null; this.peak = {};
    this.mj.mj_forward(this.model, this.data);
  }
  joint(name) { return this.joints.find(j => j.name === name); }
  /** Pushes a joint towards a position, never harder than `most`. */
  drive(name, to, most = Infinity) {
    const j = this.joint(name), a = j.motor, m = this.model, inertia = m.dof_M0[j.dof], fast = 70;
    // Stiff enough to follow the hand, soft enough for the time step.
    const spring = Math.max(inertia * fast * fast, Number.isFinite(most) ? most * j.torque / (j.k * (j.k === RAD ? 3 : 1)) : 0), kp = Math.min(spring, inertia * 2.5e5);
    m.actuator_gainprm[a * 10] = kp; m.actuator_biasprm[a * 10 + 1] = -kp; m.actuator_biasprm[a * 10 + 2] = -1.4 * Math.sqrt(kp * inertia);
    m.actuator_forcelimited[a] = 1;
    const f = Math.min(most * j.torque, 1e5);
    m.actuator_forcerange[a * 2] = -f; m.actuator_forcerange[a * 2 + 1] = f;
    // A hand keeps pushing until it is there: what is still missing adds up, unless it already pushes its hardest.
    const missing = to * j.k - this.data.qpos[j.q], hard = Math.abs(this.data.actuator_force[a]) >= f * 0.98;
    if (!hard) j.extra += missing * 0.001 * 25;
    this.data.ctrl[a] = to * j.k + j.extra;
  }
  release(name) {
    const j = this.joint(name), a = j.motor, m = this.model;
    j.extra = 0;
    m.actuator_gainprm[a * 10] = 0; m.actuator_biasprm[a * 10 + 1] = 0; m.actuator_biasprm[a * 10 + 2] = 0; this.data.ctrl[a] = 0;
  }
  play(scene) {
    this.reset();
    this.scene = scene; this.since = this.data.time;
    this.from = new Map(); this.seen = Object.fromEntries(this.joints.map(j => [j.name, { min: Infinity, max: -Infinity, force: 0 }]));
  }
  get values() { return Object.fromEntries(this.joints.map(j => [j.name, this.data.qpos[j.q] / j.k])); }
  get forces() { return Object.fromEntries(this.joints.map(j => [j.name, this.data.actuator_force[j.motor] / j.torque])); }
  /** Goes on for some seconds. Returns true when the scene has just ended. */
  run(seconds) {
    const steps = Math.max(1, Math.round(seconds / 0.001));
    for (let s = 0; s < steps; s++) {
      if (this.scene) {
        const t = this.data.time - this.since;
        this.scene.moves.forEach((m, i) => {
          if (t < m.t) return;
          if (!this.from.has(i)) this.from.set(i, this.data.qpos[this.joint(m.joint).q] / this.joint(m.joint).k);
          if (t > m.t + m.over + m.hold) { if (this.from.get(i) !== null) { this.release(m.joint); this.from.set(i, null); } return; }
          if (this.from.get(i) !== null) this.drive(m.joint, this.from.get(i) + (m.to - this.from.get(i)) * ease((t - m.t) / (m.over || 1e-6)), m.most);
        });
      }
      this.mj.mj_step(this.model, this.data);
      if (this.scene) {
        for (const j of this.joints) { const v = this.data.qpos[j.q] / j.k, w = this.seen[j.name]; w.min = Math.min(w.min, v); w.max = Math.max(w.max, v); w.force = Math.max(w.force, Math.abs(this.data.actuator_force[j.motor] / j.torque)); }
        if (this.data.time - this.since >= this.scene.seconds) return true;
      }
    }
    if (!Number.isFinite(this.data.qpos[0])) throw new Error("the simulation became unstable");
    return false;
  }
  /** Compares the scene that ran with what it expected. */
  verdict() {
    const now = this.values;
    return this.scene.expect.map(e => {
      const s = this.seen[e.joint], v = e.what === "end" ? now[e.joint] : s[e.what];
      return { text: e.text, ok: { "<": v < e.value, ">": v > e.value, "<=": v <= e.value + 1e-3, ">=": v >= e.value - 1e-3 }[e.op], measured: v, unit: e.what === "force" ? (this.joint(e.joint).k === RAD ? "Nmm" : "N") : MOVES[this.joint(e.joint).type] };
    });
  }
  /** Where each part is, as poses in mm. */
  poses() {
    const p = this.data.xpos, r = this.data.xmat;
    return this.bodies.map(b => { const m = r.subarray(b * 9, b * 9 + 9), o = b * 3; return [m[0], m[1], m[2], p[o] * 1000, m[3], m[4], m[5], p[o + 1] * 1000, m[6], m[7], m[8], p[o + 2] * 1000]; });
  }
}
