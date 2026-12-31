// The design language: text -> statements -> values. No geometry here, and nothing in a design file can run code.

/** A fault in a design file, with where it is. */
export class Fault extends Error {
  constructor(message, at) {
    super(message);
    this.file = at?.file;
    this.line = at?.line;
  }
  toString() {
    return `${this.file ?? "design"}${this.line ? ":" + this.line : ""}: ${this.message}`;
  }
}

// ---------------------------------------------------------------- quantities

const DIMS = ["mm", "deg", "N", "g", "s"];

/** A number with a unit, kept in mm, deg, N, g and s. Numbers without a unit are plain JavaScript numbers. */
export class Q {
  constructor(v, d) { this.v = v; this.d = d; }
  get unit() { return unitName(this.d); }
  toString() { return format(this); }
}

const D = (mm = 0, deg = 0, N = 0, g = 0, s = 0) => [mm, deg, N, g, s];
const UNITS = {
  um: [1e-3, D(1)], mm: [1, D(1)], cm: [10, D(1)], m: [1000, D(1)], in: [25.4, D(1)], ft: [304.8, D(1)],
  deg: [1, D(0, 1)], rad: [180 / Math.PI, D(0, 1)], turn: [360, D(0, 1)],
  N: [1, D(0, 0, 1)], kN: [1000, D(0, 0, 1)], lbf: [4.4482216, D(0, 0, 1)], kgf: [9.80665, D(0, 0, 1)],
  g: [1, D(0, 0, 0, 1)], kg: [1000, D(0, 0, 0, 1)], lb: [453.59237, D(0, 0, 0, 1)],
  s: [1, D(0, 0, 0, 0, 1)], ms: [1e-3, D(0, 0, 0, 0, 1)], min: [60, D(0, 0, 0, 0, 1)], h: [3600, D(0, 0, 0, 0, 1)],
  Pa: [1e-6, D(-2, 0, 1)], kPa: [1e-3, D(-2, 0, 1)], MPa: [1, D(-2, 0, 1)], GPa: [1000, D(-2, 0, 1)],
  mm2: [1, D(2)], cm2: [100, D(2)], mm3: [1, D(3)], cm3: [1000, D(3)], Nm: [1000, D(1, 0, 1)], Nmm: [1, D(1, 0, 1)],
  "%": [0.01, D()],
};

function unitName(d) {
  const up = [], down = [];
  d.forEach((n, i) => { if (n) (n > 0 ? up : down).push(DIMS[i] + (Math.abs(n) > 1 ? "^" + Math.abs(n) : "")); });
  if (d[2] === 1 && d[0] === -2 && !d[1] && !d[3] && !d[4]) return "MPa";
  return (up.join("·") || (down.length ? "1" : "")) + (down.length ? "/" + down.join("/") : "");
}

export const round = (n, digits = 3) => { const p = 10 ** digits; return Math.round(n * p) / p + 0; };
export function format(x) {
  if (x instanceof Q) return `${round(x.v, Math.abs(x.v) < 1 ? 4 : 3)} ${x.unit}`.trim();
  if (typeof x === "number") return String(round(x, 4));
  if (Array.isArray(x)) return "[" + x.map(format).join(", ") + "]";
  return String(x?.label ?? x);
}
export const quantity = (v, unit) => {
  const total = D(); let scale = 1;
  unit.split("/").forEach((name, i) => {
    const u = Object.hasOwn(UNITS, name) ? UNITS[name] : null;
    if (!u) throw new Fault(`unknown unit "${name}"`);
    scale *= i ? 1 / u[0] : u[0];
    u[1].forEach((n, k) => { total[k] += i ? -n : n; });
  });
  return make(v * scale, total);
};
const make = (v, d) => d.some(n => n) ? new Q(v, d) : v;
const dimOf = x => x instanceof Q ? x.d : D();
const valOf = x => x instanceof Q ? x.v : x;
const isNum = x => typeof x === "number" || x instanceof Q;
const sameDim = (a, b) => dimOf(a).every((n, i) => n === dimOf(b)[i]);

/** The number in `unit` ("mm", "deg", …); a bare number is refused, except 0. */
export function amount(x, unit, what) {
  if (!isNum(x)) throw new Fault(`${what} must be a number with a unit, like 5 ${unit || ""}`.trim());
  if (x === 0) return 0;
  const want = unit ? quantity(1, unit) : 1;
  if (!sameDim(x, want)) {
    throw new Fault(typeof x === "number" ? `${what} needs a unit: write ${round(x)} ${unit}`
      : unit ? `${what} is in ${x.unit}, but must be in ${unit}` : `${what} must be a plain number, not in ${x.unit}`);
  }
  return valOf(x) / valOf(want);
}
export const len = (x, what) => amount(x, "mm", what);
export const angle = (x, what) => amount(x, "deg", what);
export const plain = (x, what) => amount(x, "", what);
export function count(x, what, max = 2000) {
  const n = plain(x, what);
  if (!Number.isInteger(n) || n < 1 || n > max) throw new Fault(`${what} must be a whole number from 1 to ${max}`);
  return n;
}

// ---------------------------------------------------------------- reading

const PUNCT = ["..", "<=", ">=", "==", "(", ")", "[", "]", "{", "}", ",", ":", "+", "-", "*", "/", "=", "<", ">", "."];

function tokenize(text, file) {
  const tokens = [];
  const comments = [];
  let i = 0, line = 1, depth = 0;
  const at = () => ({ file, line });
  while (i < text.length) {
    const c = text[i];
    if (c === "\n") {
      if (!depth && tokens.length && tokens.at(-1).type !== "nl") tokens.push({ type: "nl", line, start: i, end: i + 1 });
      line++; i++; continue;
    }
    if (c === " " || c === "\t" || c === "\r") { i++; continue; }
    if (c === "/" && text[i + 1] === "/") {
      let j = text.indexOf("\n", i);
      if (j < 0) j = text.length;
      comments.push({ line, text: text.slice(i + 2, j).trim() });
      i = j; continue;
    }
    if (c === '"') {
      const j = text.slice(i + 1).search(/["\n]/) + i + 1;
      if (j <= i || text[j] !== '"') throw new Fault("this text has no closing quote", at());
      tokens.push({ type: "string", value: text.slice(i + 1, j), line, start: i, end: j + 1 });
      i = j + 1; continue;
    }
    if (c === "#") {
      const m = /^#[0-9a-fA-F]{6}\b/.exec(text.slice(i, i + 8));
      if (!m) throw new Fault("a colour looks like \"#e2592b\"", at());
      tokens.push({ type: "string", value: m[0], line, start: i, end: i + 7 });
      i += 7; continue;
    }
    if (/[0-9]/.test(c)) {
      const m = /^\d+(?:\.\d+)?(?:e[+-]?\d+)?/i.exec(text.slice(i, i + 40));
      let end = i + m[0].length, unit = "";
      // "190 N/mm": units joined by a slash without spaces belong to the number.
      const u = /^ ?((?:[A-Za-z]+[23]?|%)(?:\/[A-Za-z]+[23]?)*)/.exec(text.slice(end, end + 30));
      if (u) {
        const names = u[1].split("/");
        if (Object.hasOwn(UNITS, names[0])) {
          let n = 1;
          while (n < names.length && Object.hasOwn(UNITS, names[n])) n++;
          unit = names.slice(0, n).join("/");
          end += u[0].indexOf(u[1]) + unit.length;
        } else if (!["in", "x"].includes(names[0])) {
          throw new Fault(`unknown unit "${names[0]}"`, at());
        }
      }
      tokens.push({ type: "number", value: Number(m[0]), unit, line, start: i, end });
      i = end; continue;
    }
    if (/[A-Za-z_]/.test(c)) {
      const m = /^[A-Za-z_][A-Za-z0-9_]*/.exec(text.slice(i));
      tokens.push({ type: "name", value: m[0], line, start: i, end: i + m[0].length });
      i += m[0].length; continue;
    }
    const p = PUNCT.find(s => text.startsWith(s, i));
    if (!p) throw new Fault(`"${c}" has no meaning here`, at());
    if (p === "(" || p === "[") depth++;
    if (p === ")" || p === "]") depth = Math.max(0, depth - 1);
    tokens.push({ type: p, line, start: i, end: i + p.length });
    i += p.length;
  }
  tokens.push({ type: "nl", line, start: i, end: i }, { type: "end", line, start: i, end: i });
  return { tokens, comments };
}

export const LANGUAGE = 3;
const NAME = /^[a-z][a-z0-9_]*$/;
const PLANES = new Set(["xy", "yz", "zx"]);

/** Reads a .part or .asm file into {kind, title, statements, comments}. */
export function parse(text, file) {
  if (text.length > 400_000) throw new Fault("this file is too long", { file });
  const { tokens, comments } = tokenize(text, file);
  let p = 0, nesting = 0;
  const peek = (type, value) => tokens[p].type === type && (value === undefined || tokens[p].value === value);
  const here = () => ({ file, line: tokens[p].line });
  const fail = message => { throw new Fault(message, here()); };
  const shown = t => t.type === "nl" ? "the end of the line" : t.type === "end" ? "the end of the file" : `"${t.value ?? t.type}"`;
  const take = (type, value) => peek(type, value) ? tokens[p++] : null;
  const need = (type, what) => take(type) ?? fail(`expected ${what ?? `"${type}"`}, found ${shown(tokens[p])}`);
  const lines = () => { while (take("nl")); };

  lines();
  if (!take("name", "partdown")) fail(`the first line must be "partdown ${LANGUAGE}"`);
  const version = need("number", "the language version").value;
  if (version !== LANGUAGE) fail(`this file is written in partdown ${version}, but this kernel reads partdown ${LANGUAGE}`);
  lines();
  const kind = need("name", '"part" or "assembly"').value;
  if (kind !== "part" && kind !== "assembly") fail('expected "part" or "assembly"');
  const title = need("string", "a title in quotes").value;
  const statements = block(kind);
  lines();
  if (!peek("end")) fail("a file holds one block; this is after its closing brace");
  return { file, kind, title, statements, comments };

  function block(kind) {
    need("{");
    const out = [], names = new Map();
    for (;;) {
      lines();
      if (take("}")) return out;
      if (peek("end")) fail('a closing "}" is missing');
      const line = tokens[p].line, start = tokens[p].start;
      const s = { ...statement(kind), line, file, start };
      s.end = tokens[p].start;
      if (!peek("}")) need("nl", "the end of the line (one statement per line)");
      if (s.name) {
        if (!NAME.test(s.name)) throw new Fault(`the name "${s.name}" must be lowercase letters, digits and underscores`, { file, line });
        // panel = extrude(panel, …): the solid takes over the name of its sketch.
        if (names.has(s.name) && !(names.get(s.name) === "sketch" && s.type === "let")) throw new Fault(`"${s.name}" is already defined; each name is used once. To change a solid you have, write the change by itself: cut(…) takes away from the part, and any new solid with its own name is joined to it`, { file, line });
        names.set(s.name, s.type);
      }
      out.push(s);
    }
  }

  function statement(kind) {
    if (!peek("name")) fail(`expected a statement, found ${shown(tokens[p])}`);
    const word = tokens[p].value, next = tokens[p + 1].type;
    if (next === "=") {
      p += 2;
      return { type: "let", name: word, expr: expr() };
    }
    p++;
    switch (kind === "sketch" ? "" : word) {
      case "material": case "color": case "warning": case "kind":
        return { type: word, value: need("string", `${word} in quotes`).value };
      case "density": return { type: word, expr: expr() };
      case "ground": return { type: word, expr: expr() };
      case "or": case "made": {
        if (word === "or" && !take("name", "made")) fail('expected "or made by"');
        if (!take("name", "by")) fail('expected "made by"');
        const by = expr();
        const material = take(",") ? (take("name", "material") ?? fail('expected material "…"'), need("string").value) : null;
        return { type: "made", alternative: word === "or", by, material };
      }
      case "param": {
        const name = need("name", "a name").value;
        need("=");
        const from = tokens[p].start, value = expr(), to = tokens[p - 1].end;
        let min, max;
        if (take("name", "in")) { min = sum(); need("..", 'a range like 1 mm..5 mm'); max = sum(); }
        const label = take("string")?.value;
        return { type: "param", name, expr: value, span: [from, to], min, max, label };
      }
      case "sketch": {
        const name = need("name", "a name").value;
        if (!take("name", "on")) fail('expected "on" and a plane: sketch NAME on xy { … }');
        return { type: "sketch", name, on: expr(), body: block("sketch") };
      }
      case "use": case "frame": case "joint": case "thing": case "free": {
        const name = need("name", "a name").value;
        need("=");
        return { type: word, name, expr: expr() };
      }
      case "let": {
        const name = need("name", "a name").value;
        need("=");
        return { type: "let", name, expr: expr() };
      }
      case "check": {
        const from = tokens[p].start, left = expr();
        const op = ["<=", ">=", "==", "<", ">"].find(o => take(o));
        const right = op ? expr() : null;
        return { type: "check", left, op, right, text: text.slice(from, tokens[p - 1].end) };
      }
    }
    p--;
    // cut(…) by itself can only mean one thing: it gets a name of its own.
    if (kind === "part" && next === "(" && ["cut", "hole", "fillet", "chamfer", "shell"].includes(word)) return { type: "let", name: `${word}_line${tokens[p].line}`, expr: expr() };
    if (kind === "part" && next === "(") fail(`${word}() makes something new and needs a name: NAME = ${word}(…)${["turn", "move"].includes(word) ? `. To put a solid somewhere else, do it where it is made, in one line: panel = move(turn(extrude(outline, 5 mm), 60 deg, around: x), [0, 10 mm, 0])` : ""}`);
    return fail(`"${word}" is not a statement here; a feature is written NAME = …`);
  }

  function expr() {
    if (++nesting > 200) fail("this is nested too deeply");
    const e = sum();
    nesting--;
    return e;
  }
  function sum() {
    let left = product();
    for (;;) {
      const at = here(), op = take("+") ?? take("-");
      if (!op) return left;
      left = { e: "op", op: op.type, a: left, b: product(), at };
    }
  }
  function product() {
    let left = unary();
    for (;;) {
      const at = here(), op = take("*") ?? take("/");
      if (!op) return left;
      left = { e: "op", op: op.type, a: left, b: unary(), at };
    }
  }
  function unary() {
    const at = here();
    if (take("-")) return { e: "neg", a: unary(), at };
    let v = atom();
    for (;;) {
      const at = here();
      if (take(".")) v = { e: "get", of: v, name: need("name", "a name after the dot").value, at };
      else if (take("[")) { v = { e: "index", of: v, i: expr(), at }; need("]"); }
      else return v;
    }
  }
  function atom() {
    const at = here(), t = tokens[p];
    if (t.type === "name" && t.value === "sketch" && tokens[p + 1].type === "name") fail("a sketch has a line of its own, above: sketch side on yz { outline = … }, and then: rib = extrude(side, 5 mm)");
    if (take("number")) return { e: "value", value: t.unit ? quantity(t.value, t.unit) : t.value, at };
    if (take("string")) return { e: "value", value: t.value, at };
    if (take("(")) { const e = expr(); need(")"); return e; }
    if (take("[")) {
      const items = [];
      while (!take("]")) { items.push(expr()); if (!take(",") && !peek("]")) need("]"); }
      return { e: "list", items, at };
    }
    if (take("name")) {
      if (t.value === "true" || t.value === "false") return { e: "value", value: t.value === "true", at };
      if (!take("(")) return { e: "name", name: t.value, at };
      const args = [], named = {};
      while (!take(")")) {
        if (peek("name") && tokens[p + 1].type === ":") {
          const key = tokens[p].value;
          if (Object.hasOwn(named, key)) fail(`"${key}:" is given twice`);
          p += 2;
          const v = expr();
          named[key] = take("..") ? { e: "range", a: v, b: expr(), at } : v;
        } else args.push(expr());
        if (!take(",") && !peek(")")) need(")", '"," or ")"');
      }
      return { e: "call", name: t.value, args, named, at };
    }
    return fail(`expected a value, found ${shown(t)}`);
  }
}

// ---------------------------------------------------------------- values

const unit1 = f => (x, ...r) => f(plain(x, "the value"), ...r);
/** Functions on numbers, available everywhere. */
const MATH = {
  sin: x => Math.sin(angle(x, "the angle of sin()") * Math.PI / 180),
  cos: x => Math.cos(angle(x, "the angle of cos()") * Math.PI / 180),
  tan: x => Math.tan(angle(x, "the angle of tan()") * Math.PI / 180),
  asin: unit1(x => new Q(Math.asin(x) * 180 / Math.PI, D(0, 1))),
  acos: unit1(x => new Q(Math.acos(x) * 180 / Math.PI, D(0, 1))),
  atan2: (y, x) => { const a = y instanceof Q ? y : new Q(y), b = x instanceof Q ? x : new Q(x); return new Q(Math.atan2(a.v, b.v) * 180 / Math.PI, D(0, 1)); },
  atan: unit1(x => new Q(Math.atan(x) * 180 / Math.PI, D(0, 1))),
  sqrt: x => {
    if (dimOf(x).some(n => n % 2)) throw new Fault("sqrt() needs a number, or an area");
    return make(Math.sqrt(valOf(x)), dimOf(x).map(n => n / 2));
  },
  abs: x => make(Math.abs(valOf(x)), dimOf(x)),
  floor: unit1(Math.floor), ceil: unit1(Math.ceil),
  min: (...x) => pick(x, Math.min, "min"), max: (...x) => pick(x, Math.max, "max"),
};
function pick(x, f, name) {
  if (!x.length || !x.every(isNum)) throw new Fault(`${name}() needs numbers`);
  const d = x.find(v => v instanceof Q) ?? x[0];
  if (!x.every(v => v === 0 || sameDim(v, d))) throw new Fault(`${name}() needs numbers in the same unit`);
  return make(f(...x.map(valOf)), dimOf(d));
}

function arithmetic(op, a, b) {
  if (op === "*") return make(valOf(a) * valOf(b), dimOf(a).map((n, i) => n + dimOf(b)[i]));
  if (op === "/") {
    if (!valOf(b)) throw new Fault("this divides by zero");
    return make(valOf(a) / valOf(b), dimOf(a).map((n, i) => n - dimOf(b)[i]));
  }
  if (!sameDim(a, b) && a !== 0 && b !== 0) {
    throw new Fault(`${format(a)} and ${format(b)} have different units`);
  }
  return make(op === "+" ? valOf(a) + valOf(b) : valOf(a) - valOf(b), a === 0 ? dimOf(b) : dimOf(a));
}

/**
 * Works out an expression. `scope.get(name)` gives a named value or undefined; `scope.call(name, args, named, at)`
 * runs a function that is not arithmetic; `scope.op(op, a, b)` combines things that are not numbers.
 */
export function evaluate(e, scope) {
  const value = x => evaluate(x, scope);
  try {
    switch (e.e) {
      case "value": return e.value;
      case "list": return e.items.map(value);
      case "range": return { range: [value(e.a), value(e.b)] };
      case "name": {
        const v = scope.get(e.name);
        if (v !== undefined) return v;
        if (e.name === "pi") return Math.PI;
        if (PLANES.has(e.name)) return { plane: e.name };
        throw new Fault(`"${e.name}" is not defined above this line`);
      }
      case "neg": {
        const v = value(e.a);
        if (!isNum(v)) throw new Fault("only numbers can be negative");
        return make(-valOf(v), dimOf(v));
      }
      case "op": {
        const a = value(e.a), b = value(e.b);
        if (isNum(a) && isNum(b)) return arithmetic(e.op, a, b);
        const v = scope.op?.(e.op, a, b);
        if (v === undefined) throw new Fault(`"${e.op}" cannot combine these`);
        return v;
      }
      case "index": {
        const of = value(e.of), i = plain(value(e.i), "the number in brackets");
        const v = Array.isArray(of) ? of[i] : of?.at?.(i);
        if (v === undefined) throw new Fault(`there is no [${i}] here`);
        return v;
      }
      case "get": {
        const of = value(e.of), v = of?.get?.(e.name);
        if (v === undefined) throw new Fault(`${e.of.name ? `"${e.of.name}"` : "this"} has no "${e.name}"`);
        return v;
      }
      case "call": {
        const args = e.args.map(value), named = {};
        for (const k of Object.keys(e.named)) named[k] = value(e.named[k]);
        if (Object.hasOwn(MATH, e.name)) return MATH[e.name](...args);
        return scope.call(e.name, args, named, e.at);
      }
    }
  } catch (err) {
    if (err instanceof Fault && !err.line) { err.file = e.at?.file; err.line = e.at?.line; }
    if (!(err instanceof Fault) && !err.at) err.at = e.at;
    throw err;
  }
  throw new Fault("this cannot be worked out", e.at);
}

/** Changes a parameter's value in the text, leaving everything else, comments included, as it is. */
export function setParam(text, file, name, value) {
  const s = parse(text, file).statements.find(s => s.type === "param" && s.name === name);
  if (!s) throw new Fault(`there is no parameter "${name}"`, { file });
  if (s.expr.e !== "value" && s.expr.e !== "neg") throw new Fault(`"${name}" is a formula; change what it is made from`, { file, line: s.line });
  return text.slice(0, s.span[0]) + value + text.slice(s.span[1]);
}
