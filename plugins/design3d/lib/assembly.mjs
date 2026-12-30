// One .asm file -> placed parts and the joints between them.
import { Fault, Q, angle, count, evaluate, format, len, parse } from "./lang.mjs";
import { MOVES, solve } from "./motion.mjs";
import { moved } from "./occ.mjs";
import { Faces, Feature, Frame, buildPart } from "./part.mjs";
import { only } from "./sketch.mjs";
import * as V from "./vec.mjs";

export { MOVES, solve };

/** One placed part. */
export class Instance {
  constructor(id, part) { this.id = id; this.part = part; this.pose = null; }
  get label() { return this.id; }
  get(name) {
    if (name === "body") return this;
    const v = this.part.frames[name] ?? this.part.values[name];
    if (v === undefined) return undefined;
    return v instanceof Frame || v instanceof Faces || v instanceof Feature || Array.isArray(v) ? new Place(this, v, `${this.id}.${name}`) : v;
  }
}
/** A frame or face of a placed part. */
export class Place {
  constructor(instance, value, label) { this.instance = instance; this.value = value; this.label = label; }
  at(i) { const v = Array.isArray(this.value) ? this.value[i] : this.value.at?.(i); return v && new Place(this.instance, v, `${this.label}[${i}]`); }
  get(name) {
    const v = this.value.get?.(name);
    return v instanceof Frame || v instanceof Faces || v instanceof Feature ? new Place(this.instance, v, `${this.label}.${name}`) : v;
  }
  get frame() {
    const v = this.value;
    if (v instanceof Frame) return v.m;
    if (v instanceof Faces) return v.frame();
    if (v instanceof Feature && v.named?.frame) return v.named.frame.m;
    throw new Fault(`${this.label} is not a frame or a flat face`);
  }
}

export function buildAssembly(file, files, given = {}) {
  const doc = parse(files.read(file), file);
  const asm = { file, title: doc.title, kind: "assembly", instances: [], joints: [], checks: [], notes: [], params: [], warnings: [], made: [] };
  const names = new Map([["x", { axis: "x" }], ["y", { axis: "y" }], ["z", { axis: "z" }]]);
  const cache = new Map();
  let ground = null, statement;

  const placeOf = (v, what) => { if (v instanceof Place) { void v.frame; return v; } throw new Fault(`${what} must be a frame or flat face of a part, like arm.pivot`); };
  const joint = type => (args, n) => {
    only(n, type === "fixed" ? ["flip", "turn", "gap"] : type === "close" ? ["axis"] : ["limit", "at", "flip", "same_way", "free", "pitch"], `${type}()`);
    if (args.length !== 2) throw new Fault(`${type}() joins two frames: ${type}(a.frame, b.frame)`);
    const a = placeOf(args[0], "the first side"), b = placeOf(args[1], "the second side");
    if (a.instance === b.instance) throw new Fault("a joint is between two different parts");
    const j = { type, a: a.instance, b: b.instance, fa: a.frame, fb: b.frame, labels: [a.label, b.label], value: 0 };
    if (n.flip === true) j.fb = V.compose(j.fb, V.rotation([1, 0, 0], 180));
    if (n.turn) j.fa = V.compose(j.fa, V.rotation([0, 0, 1], angle(n.turn, "turn")));
    if (n.gap) j.fa = V.compose(j.fa, V.shift([0, 0, len(n.gap, "gap")]));
    if (type === "close") j.axis = n.axis !== false;
    const read = type === "prismatic" ? len : angle;
    if (n.limit !== undefined) {
      if (!n.limit.range) throw new Fault("limit: is a range, like 0 deg..15 deg");
      // "0..15 deg": the unit may be written once.
      const [lo, hi] = n.limit.range;
      const unitless = typeof lo === "number" && hi instanceof Q ? new Q(lo, hi.d) : lo;
      j.limit = [read(unitless, "limit"), read(hi, "limit")];
      if (j.limit[0] > j.limit[1]) throw new Fault("the limit's first value is larger than its second");
    }
    if (n.at !== undefined) j.value = read(n.at, "at");
    else { j.follows = true; if (j.limit) j.value = Math.min(Math.max(0, j.limit[0]), j.limit[1]); }
    if (j.limit && (j.value < j.limit[0] - 1e-9 || j.value > j.limit[1] + 1e-9)) throw new Fault("at: is outside limit:");
    if (type === "threaded") {
      j.pitch = n.pitch ? len(n.pitch, "pitch") : null;
      if (!j.pitch) throw new Fault("threaded() needs pitch:, how far it moves in one turn");
    }
    j.sameWay = n.same_way === true; j.free = n.free === true;
    return j;
  };
  const functions = {
    part(args, n) {
      if (typeof args[0] !== "string") throw new Fault('part() takes a file name, like part("arm.part")');
      const { copies, mirror, ...given } = n;
      if (mirror) throw new Fault("a mirrored copy is another part: write it as a .part with body = mirror(use.body, across: yz, only: true)");
      const name = files.name(args[0], ".part"), key = name + JSON.stringify(given, (_, v) => v instanceof Q ? [v.v, v.d] : v);
      if (!cache.has(key)) cache.set(key, buildPart(name, files, given));
      return { part: cache.get(key), copies: copies === undefined ? null : count(copies, "copies", 200) };
    },
    fixed: joint("fixed"), revolute: joint("revolute"), prismatic: joint("prismatic"), threaded: joint("threaded"), close: joint("close"),
  };
  const scope = {
    get: name => names.get(name),
    call(name, args, named) {
      if (Object.hasOwn(functions, name)) return functions[name](args, named);
      throw new Fault(`there is no ${name}() in an assembly`);
    },
  };
  for (const s of doc.statements) {
    statement = s;
    try {
      switch (s.type) {
        case "param": {
          const own = evaluate(s.expr, scope), v = Object.hasOwn(given, s.name) ? given[s.name] : own, n = x => x instanceof Q ? x.v : x;
          const min = s.min && evaluate(s.min, scope), max = s.max && evaluate(s.max, scope);
          if (min !== undefined && (n(v) < n(min) - 1e-9 || n(v) > n(max) + 1e-9)) throw new Fault(`"${s.name}" is ${format(v)}, outside its range ${format(min)}..${format(max)}`);
          names.set(s.name, v);
          asm.params.push({ name: s.name, label: s.label ?? s.name.replaceAll("_", " "), value: n(v), unit: v instanceof Q ? v.unit : "", line: s.line,
            ...(min !== undefined ? { min: n(min), max: n(max) } : {}), formula: s.expr.e !== "value" && s.expr.e !== "neg" });
          break;
        }
        case "use": {
          const u = evaluate(s.expr, scope);
          if (!u?.part) throw new Fault('use takes a part: use arm = part("arm.part")');
          const list = Array.from({ length: u.copies ?? 1 }, (_, i) => new Instance(u.copies ? `${s.name}[${i}]` : s.name, u.part));
          asm.instances.push(...list);
          names.set(s.name, u.copies ? list : list[0]);
          break;
        }
        case "joint": {
          const j = evaluate(s.expr, scope);
          if (!j?.labels) throw new Fault("a joint is fixed(…), revolute(…), prismatic(…), threaded(…) or close(…)");
          Object.assign(j, { name: s.name, line: s.line });
          asm.joints.push(j);
          break;
        }
        case "ground": ground = evaluate(s.expr, scope); if (!(ground instanceof Instance)) throw new Fault("ground takes a part of the assembly"); break;
        case "check": asm.checks.push(s); break;
        case "warning": asm.warnings.push(s.value); break;
        case "let": names.set(s.name, evaluate(s.expr, scope)); break;
        default: throw new Fault(`"${s.type}" belongs in a part`);
      }
    } catch (err) {
      if (err instanceof Fault) { err.file ??= s.file; err.line ??= s.line; }
      throw err;
    }
  }
  void statement;
  if (!asm.instances.length) throw new Fault("this assembly uses no parts", { file });
  asm.ground = ground ?? asm.instances[0];
  asm.names = names;
  const state = solve(asm);
  for (const j of asm.joints) if (j.type !== "close") {
    // A joint whose parts are already held twice has to be a close(…).
    const others = asm.joints.slice(0, asm.joints.indexOf(j)).filter(o => o.type !== "close");
    const seen = new Set([j.a]);
    for (let n = -1; n !== seen.size;) { n = seen.size; for (const o of others) { if (seen.has(o.a)) seen.add(o.b); if (seen.has(o.b)) seen.add(o.a); } }
    if (seen.has(j.b)) throw new Fault(`"${j.name}" closes a loop: ${j.labels.join(" and ")} are already joined through other parts; use close(…) for the last joint of a loop`, { file, line: j.line });
  }
  const lost = asm.instances.filter(i => !state.poses.has(i));
  if (lost.length) throw new Fault(`${lost.map(i => i.id).join(", ")} ${lost.length > 1 ? "are" : "is"} not joined to anything`, { file });
  if (state.open) asm.notes.push({ file, text: `the loop does not close: it misses by ${state.open} mm`, fault: true });
  setPose(asm, state);
  asm.mass = asm.instances.every(i => i.part.mass != null) ? asm.instances.reduce((s, i) => s + i.part.mass, 0) : null;
  asm.volume = asm.instances.reduce((s, i) => s + i.part.volume, 0);
  return asm;
}
export function setPose(asm, state) {
  for (const i of asm.instances) i.pose = state.poses.get(i);
  asm.values = state.values;
}
export const shapeOf = (i, pose = i.pose) => moved(i.part.solid, pose);
