// The language, the solids, joints, checks and stress, against figures worked out by hand.
//   DESIGN3D_LIB=… node tests/design3d/kernel.mjs [GROUP]
import { deepEqual, equal, match, ok, throws } from "node:assert/strict";
import { mkdtempSync, readdirSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Fault, parse, quantity, setParam } from "../../../plugins/design3d/lib/lang.mjs";
import { load } from "../../../plugins/design3d/lib/occ.mjs";
import { buildPart } from "../../../plugins/design3d/lib/part.mjs";
import { buildAssembly, solve } from "../../../plugins/design3d/lib/assembly.mjs";
import { collisions, distance, runChecks, thinnest } from "../../../plugins/design3d/lib/checks.mjs";
import { bulky, fits } from "../../../plugins/design3d/lib/fit.mjs";
import { meshOf } from "../../../plugins/design3d/lib/mesh.mjs";
import { Project } from "../../../plugins/design3d/lib/project.mjs";
import { readTest } from "../../../plugins/design3d/lib/testfile.mjs";
import { places, stress } from "../../../plugins/design3d/lib/stress.mjs";
import { pull } from "../../../plugins/design3d/lib/pull.mjs";
import { printed } from "../../../plugins/design3d/lib/printing.mjs";
import { verdict } from "../../../plugins/design3d/lib/loads.mjs";
import { stl } from "../../../plugins/design3d/lib/export.mjs";
import * as V from "../../../plugins/design3d/lib/vec.mjs";

await load();
const files = all => ({ read: n => { if (!(n in all)) throw new Fault(`there is no ${n}`); return all[n]; }, name: (n, e) => n.endsWith(e) ? n : n + e });
const part = (body, more = {}) => buildPart("t.part", files({ "t.part": `partdown 3\npart "T" {\n${body}\n}\n`, ...more }));
const asm = (body, parts) => buildAssembly("t.asm", files({ "t.asm": `partdown 3\nassembly "T" {\n${body}\n}\n`, ...Object.fromEntries(Object.entries(parts).map(([k, v]) => [k + ".part", `partdown 3\npart "${k}" {\n${v}\n}\n`])) }));
const near = (a, b, tolerance = 0.002) => ok(Math.abs(a - b) <= Math.abs(b) * tolerance + 1e-6, `${a} is not ${b}`);
const fault = (body, says, line) => throws(() => part(body), e => { ok(e instanceof Fault, e.stack); match(e.message, says); if (line) equal(e.line, line + 2); return true; });
const R = Math.PI;

const groups = {
  language() {
    fault("sketch s on xy { a = rect([5, 5 mm]) }\nb = extrude(s, 5 mm)", /needs a unit: write 5 mm/, 1);
    fault("a = box([5 mm, 5 mm, 5 deg])", /is in deg, but must be in mm/, 1);
    fault("a = box([1 mm + 2 g, 5 mm, 5 mm])", /different units/, 1);
    fault("a = box([1 mm, 5 mm, 5 mm])\na = box([1 mm, 5 mm, 5 mm])", /already defined/);
    fault("a = box([b, 5 mm, 5 mm])", /"b" is not defined/, 1);
    fault("a = box([5 mm, 5 mm, 5 mm]) b = 3", /one statement per line|expected/);
    fault("a = extrude(sketch on yz { o = rect([1 mm, 1 mm]) }, 5 mm)", /a sketch has a line of its own/, 1);
    fault("a = bax(3 mm)", /there is no bax\(\)/, 1);
    fault("a = box([1 mm/0, 5 mm, 5 mm])", /divides by zero/);
    fault("param w = 5 mm in 6 mm..9 mm\na = box([w, w, w])", /outside its range 6 mm\.\.9 mm/, 1);
    fault('material "Unobtainium"\na = box([5 mm, 5 mm, 5 mm])', /not a material I know/, 1);
    fault("a = constructor(3)", /there is no constructor/); fault("a = box.constructor", /not defined|has no/); fault("a = 5 toString", /unknown unit/);
    fault("a = " + "(".repeat(300) + "1" + ")".repeat(300), /nested too deeply/);
    throws(() => parse("partdown 4\npart \"T\" {}", "x"), /written in partdown 4, but this kernel reads partdown 3/);
    near(quantity(190, "N/mm").v, 190); near(quantity(1, "Nm/rad").v, 1000 * R / 180); near(quantity(2, "in").v, 50.8);
    const p = part("// why: a\nparam w = 10 mm in 5 mm..20 mm \"Width\"\nparam h = w * 0.5 // half\na = box([w, w, h])");
    deepEqual(p.params.map(x => [x.name, x.label, x.value, x.unit, x.min, x.max, x.formula]), [["w", "Width", 10, "mm", 5, 20, false], ["h", "h", 5, "mm", undefined, undefined, true]]);
    const t = 'partdown 3\npart "T" {\n  // why: keep\n  param w = 10 mm in 5 mm..20 mm "Width" // note\n  a = box([w, w, w])\n}\n';
    equal(setParam(t, "t", "w", "12.5 mm"), t.replace("= 10 mm", "= 12.5 mm"));
  },
  solids() {
    near(part("a = box([10 mm, 2 cm, 3 mm])").volume, 600);
    near(part("sketch s on xy { o = ring(circle([20 mm, 0], d: 5 mm), count: 6) + circle(d: 42 mm) }\na = extrude(s, 1 mm)").volume, 1385.4 + 6 * 7.5, 0.05);
    near(part("sketch s on xy { o = rect([4 mm, 6 mm], at: [10 mm, 0]) }\na = revolve(s, axis: y)").volume, 2 * R * 10 * 24);
    near(part("a = tube([0, 0, 0], [0, 0, 50 mm], [40 mm, 0, 50 mm], d: 8 mm, wall: 1 mm, bend: 10 mm)").volume, R * (16 - 9) * (40 + 30 + 10 * R / 2));
    near(part("a = spring(d: 20 mm, wire: 2 mm, turns: 6, length: 40 mm)").volume, R * Math.hypot(6 * 2 * R * 9, 38), 0.004);
    near(part("a = box([40 mm, 30 mm, 20 mm])\nh = shell(a.top, 2 mm)").volume, 24000 - 36 * 26 * 18);
    const g = part('material "POM"\na = gear(20, module: 2 mm, width: 10 mm, bore: 8 mm)');
    near(g.box[1][0], 22, 0.01); near(g.volume, (R * 400 - R * 16) * 10, 0.05);
    ok(part("a = gear(18, module: 2 mm, width: 10 mm, helix: 20 deg)").solids === 1);
    near(part("a = box([60 mm, 60 mm, 5 mm])\nh = ring(hole(a.top, at: [20 mm, 0], d: 4 mm), count: 6)").volume, 18000 - 6 * R * 4 * 5);
    near(part('a = box([60 mm, 60 mm, 10 mm])\nh = pattern(hole(a.top, at: [0, 0], thread: "M6", depth: 8 mm), spin(place(origin: [20 mm, 0, 10 mm]), count: 4))').volume, 36000 - 4 * R * 6.25 * 8);
    near(part("a = box([60 mm, 20 mm, 10 mm])\nh = mirror(hole(a.top, at: [20 mm, 0], d: 4 mm), across: yz)").volume, 12000 - 2 * R * 4 * 10);
    // Seats for screws: M4 countersunk, and a wider step.
    near(part("a = box([30 mm, 30 mm, 10 mm])\nh = hole(a.top, d: 5 mm, sink: 9 mm, sink_depth: 4 mm)").volume, 9000 - R * 20.25 * 4 - R * 6.25 * 6);
    near(part("a = box([20 mm, 20 mm, 20 mm])\nf = fillet(edges(a.top, a.right), 4 mm)").volume, 8000 - (16 - 4 * R) * 20);
    near(part("a = box([20 mm, 20 mm, 20 mm])\nf = chamfer(a.top, 1 mm)").volume, 8000 - 4 * 10 + 4 / 3, 0.001);
    near(part('use o = part("o.part", w: 12 mm)\na = mirror(o.body, across: yz, only: true)', { "o.part": 'partdown 3\npart "O" {\nparam w = 5 mm\na = box([w, 5 mm, 5 mm], at: [20 mm, 0, 0])\n}' }).box[0][0], -26);
    fault("a = box([20 mm, 20 mm, 20 mm])\nf = fillet(a.top, 15 mm)", /15 mm fillet does not fit on the edges of a\.top/, 2);
    fault("a = box([20 mm, 20 mm, 20 mm])\nh = hole(a.wall, d: 3 mm)", /"a" has no "wall"/, 2);
    const two = part("a = box([5 mm, 5 mm, 5 mm])\nb = box([5 mm, 5 mm, 5 mm], at: [20 mm, 0, 0])\nc = cut(box([1 mm, 1 mm, 1 mm], at: [50 mm, 0, 0]))");
    match(two.notes.map(n => n.text).join(), /"c" changes nothing: it misses the part.*2 pieces/);
  },
  joints() {
    const bar = "param l = 40 mm\nsketch s on xy { o = slot([0, 0], [l, 0], d: 8 mm) }\nb = extrude(s, 4 mm)\nframe a = place(origin: [0, 0, 0])\nframe e = place(origin: [l, 0, 0])";
    // A four-bar loop: each pin meets, for every angle of the crank.
    const m = asm('use base = part("bar.part", l: 60 mm)\nuse crank = part("bar.part", l: 20 mm)\nuse rod = part("bar.part", l: 60 mm)\nuse rock = part("bar.part", l: 40 mm)\n' +
      "joint j1 = revolute(base.a, crank.a, limit: 0 deg..360 deg, at: 60 deg)\njoint j2 = revolute(crank.e, rod.a)\njoint j3 = revolute(base.e, rock.a)\njoint j4 = close(rod.e, rock.e)", { bar });
    for (let v = 0; v <= 360; v += 30) {
      const s = solve(m, { j1: v }), at = (i, f) => V.apply(s.poses.get(m.instances[i]), f);
      m.last = s.values;
      ok(!s.open, `open at ${v}: ${s.open}`); ok(V.dist(at(2, [60, 0, 0]), at(3, [40, 0, 0])) < 0.001);
    }
    const nut = asm('use rod = part("bar.part")\nuse nut = part("bar.part")\njoint t = threaded(rod.a, nut.a, pitch: 2 mm, at: 720 deg)', { bar });
    near(V.originOf(nut.instances[1].pose)[2], 4);
    const flip = asm('use p = part("c.part")\nuse q = part("c.part")\njoint f = fixed(p.b.top, q.b.top, flip: true, gap: 1 mm)', { c: "b = box([10 mm, 10 mm, 5 mm])" });
    near(distance(flip.instances[0], flip.instances[1], flip), 1);
    throws(() => asm('use p = part("bar.part")\nuse q = part("bar.part")\njoint a = fixed(p.a, q.a)\njoint b = fixed(p.e, q.e)', { bar }), /"b" closes a loop.*close\(/s);
    throws(() => asm('use p = part("bar.part")\nuse q = part("bar.part")', { bar }), /q is not joined to anything/);
  },
  checks() {
    const c = { c: 'material "PLA"\nb = box([10 mm, 10 mm, 10 mm])\nframe f = place(origin: [0, 0, 0], z: [1, 0, 0])' };
    // Two cubes that meet when one slides: drawn 10 mm clear, inside each other near the start of the range.
    const a = asm('use p = part("c.part")\nuse q = part("c.part")\njoint s = prismatic(p.f, q.f, limit: 8 mm..30 mm, at: 20 mm)\ncheck no_collisions()\ncheck no_collisions(until: [[p, q]])\ncheck clearance(p, q) >= 10 mm\ncheck mass < 2.4 g\ncheck size(x) == 30 mm\ncheck clearance(p) > 1 mm\ncheck mass > 1 mm', c);
    const r = runChecks(a);
    deepEqual(r.map(x => x.ok), [false, true, true, false, true, null, null]);
    match(r[0].detail, /p and q overlap by 2 mm with s at 8 mm/); match(r[3].detail, /measured 2\.48 g/);
    equal(collisions(a).found.length, 0);
    near(thinnest(part("a = box([40 mm, 30 mm, 20 mm])\nh = shell(a.top, 1.5 mm)")).mm, 1.5);
    near(thinnest(part("a = box([40 mm, 40 mm, 10 mm])\nh = hole(a.top, at: [16 mm, 0], d: 6 mm)")).mm, 1, 0.03);
    const names = meshOf(part("a = box([10 mm, 10 mm, 10 mm])\nh = hole(a.top, d: 4 mm, depth: 5 mm)\nr = fillet(edges(a.top, a.right), 1 mm)")).groups.map(g => g.name);
    ok(["a", "h.wall", "h.floor", "r"].every(n => names.includes(n)), names.join());
  },
  objects() {
    const said = (body, stands = true) => Object.fromEntries(fits(part(body), { stands }).map(r => [r.text, r]));
    // A square post: it falls when the corner of its foot is under its middle, atan(10 / 100) and atan(10 / 20).
    let r = said('material "PLA"\na = box([20 mm, 20 mm, 200 mm])'); equal(said("a = box([20 mm, 20 mm, 200 mm])")["stands on a table"].ok, null); equal(r["stands on a table"].ok, false); match(r["stands on a table"].detail, /tilted by 6°/);
    match(said('material "PLA"\na = box([20 mm, 20 mm, 40 mm])')["stands on a table"].detail, /tilted by 27°/);
    // An L with a book against its upright wall: the push that lifts it about the back edge, from the weights alone.
    const L = 'material "PLA"\nbase = box([100 mm, 100 mm, 10 mm])\nwall = box([100 mm, 10 mm, 100 mm], at: [0, 45 mm, 10 mm])\nlip = box([100 mm, 5 mm, 10 mm], at: [0, 17 mm, 10 mm])\n', book = "thing book = item([60 mm, 150 mm, 20 mm], stands: facing(base, [0, 0, 1]), leans: facing(wall, [0, -1, 0]), mass: 300 g)\n";
    const p = part(L + book), tap = fits(p, { stands: true }).find(x => /tap/.test(x.text)), room = 50 - (p.mass * p.centre[1] + 300 * 30) / (p.mass + 300);
    match(tap.detail, /to the back/); near(+tap.detail.match(/with ([\d.]+) N/)[1], (p.mass + 300) * 9.81e-3 * room / (10 + 0.8 * 150), 0.03);
    r = said(L + book); ok(r["book fits"].ok, r["book fits"].detail);
    // The edge is 0.5 mm in front of the book; without it the foot slides away.
    match(said(L.replace(/lip = .*\n/, "") + book.replace("leans: facing(wall, [0, -1, 0])", "leans: facing(wall, [0, -1, 0])"))["book stays in place"].detail, /sliding off to the front/);
    match(said(L + "thing cup = item(cylinder(d: 20 mm, length: 30 mm, at: [0, 0, 5 mm]))")["cup fits"].detail, /inside the part by 5 mm/);
    match(said(L + "thing cup = item(cylinder(d: 20 mm, length: 30 mm, at: [0, -30 mm, 25 mm]))")["cup fits"].detail, /in the air, 15 mm/);
    const box5 = more => said(`a = box([50 mm, 50 mm, 50 mm])\ncut(box([30 mm, 30 mm, 30 mm], at: [0, 0, 10 mm]))\n${more}free hand = box([20 mm, 20 mm, 20 mm], at: [0, 0, 15 mm])`, false)["hand is free"];
    match(box5("").detail, /closed in/); ok(box5("cut(box([25 mm, 40 mm, 25 mm], at: [0, 20 mm, 12 mm]))\n").ok);
    match(bulky(part('material "PLA"\na = box([60 mm, 60 mm, 60 mm])')), /268 g, on average 20 mm/); equal(bulky(part('material "PLA"\na = box([200 mm, 100 mm, 4 mm])')), null);
    // An object that is placed first: 100 mm tall, tilted 30 deg, and what stands on its sides.
    const T = 'material "PLA"\nthing t = item([40 mm, 100 mm, 10 mm], at: [0, 0, 20 mm], tilt: 30 deg, mass: 100 g)\n', q = part(T + "back = box([40 mm, 60 mm, 5 mm], on: t.back, at: [0, 10 mm, 0])"), up = [0, 0.5, Math.sqrt(0.75)], way = [0, Math.sqrt(0.75), -0.5];
    V.sub(q.centre, V.add([0, 0, 20], V.add(V.mul(up, 60), V.mul(way, 7.5)))).forEach(d => ok(Math.abs(d) < 1e-3, `off by ${d}`));
    match(fits(q).find(r => r.ok === false).detail, /nothing is under it/);
    match(fits(part(T + "ledge = box([40 mm, 30 mm, 5 mm], on: t.bottom)\nback = box([40 mm, 60 mm, 5 mm], on: t.back)")).map(r => r.ok).join(), /^true$/);
    for (const [side, d] of [["left", [-22.5, 0]], ["right", [22.5, 0]]]) near(part(T + `s = box([10 mm, 10 mm, 5 mm], on: t.${side})`).centre[0], d[0]);
    // Everything under a tilted plate, against the sum: its shadow times the height, less nothing.
    near(part("s = drop(box([10 mm, 20 mm, 30 mm], at: [5 mm, 0, 40 mm]))").volume, 10 * 20 * 70);
    near(part("s = drop(cylinder(d: 10 mm, length: 5 mm, at: [0, 0, 20 mm]))").volume, R * 25 * 25);
    fault("a = box([5 mm, 5 mm, 5 mm])\na = a - a", /write the change by itself/);
    match(part("a = box([10 mm, 10 mm, 10 mm])\nb = box([5 mm, 5 mm, 5 mm], at: [0, 0, 13 mm])").notes[0].text, /"b" \(x -2\.5 to 2\.5, y .*\) is 3 mm away from the rest/);
    match(part("a = box([10 mm, 10 mm, 10 mm])\nb = box([10 mm, 10 mm, 5 mm], at: [10 mm, 0, 10 mm])").notes[0].text, /"b" .*only touched along an edge/);
    // A pocket of its shape: exactly its size with the gap on five sides, and then it fits.
    const block = T + "lump = box([80 mm, 60 mm, 60 mm], at: [0, 10 mm, 0])\n";
    match(fits(part(block)).find(r => !r.ok).detail, /in "lump".*cut\(t, gap: 0\.4 mm\)/);
    ok(!/"gone"/.test(fits(part(block + "gone = box([10 mm, 60 mm, 60 mm], at: [0, 10 mm, 0])\ncut(gone)")).find(r => !r.ok).detail));
    ok(fits(part(block + "cut(t, gap: 0.4 mm)")).every(r => r.ok), JSON.stringify(fits(part(block + "cut(t, gap: 0.4 mm)"))));
    near(part("thing t = item([10 mm, 20 mm, 5 mm], at: [0, 0, 10 mm], tilt: 0 deg)\nb = box([50 mm, 50 mm, 50 mm])\ncut(t, gap: 1 mm)").volume, 125000 - 12 * 7 * 21);
    near(part("free t = box([10 mm, 10 mm, 10 mm])\nb = box([20 mm, 20 mm, 20 mm])\ncut(t)").volume, 7000);
    // A solid may take the name of its sketch.
    near(part("sketch p on xy { o = rect([10 mm, 10 mm]) }\np = extrude(p, 5 mm)").volume, 500);
    // What is only looked at is not part of the solid; a copy that leaves the first one behind is said.
    equal(part(L + book).solids?.length ?? 1, part(L).solids?.length ?? 1); near(part(L + book).volume, part(L).volume);
    match(part("a = box([5 mm, 5 mm, 5 mm])\nb = move(a, [3 mm, 0, 0])").notes.map(n => n.text).join(), /"a" also stays where it was/);
    near(part("a = box([10 mm, 10 mm, 10 mm])\ncut(box([10 mm, 10 mm, 5 mm]))").volume, 500);
    fault("a = box([5 mm, 5 mm, 5 mm])\nmove(a, [3 mm, 0, 0])", /needs a name/);
  },
  stress() {
    const beam = part('material "Steel"\nsketch s on yz { o = rect([10 mm, 12 mm]) }\nb = extrude(s, 80 mm)');
    const t = f => readTest(JSON.stringify({ part: "t.part", hold: ["b.start"], loads: [{ name: "tip", on: "b.end", force: f }], target: 2 }), "t.test.txt");
    const r = stress(beam, t([0, 0, -300])), x = r.at[0];
    near(r.peak, 300 * (80 - x) * 6 / (10 * 144), 0.05);
    near(r.deflection, 300 * 80 ** 3 / (3 * 205000 * 1440) + 1.2 * 300 * 80 / (79457 * 120), 0.02);
    equal(r.pass, r.safety >= 2);
    near(stress(beam, t([12000, 0, 0])).peak, 100, 0.08);
    // Twisted: 16 T / (pi d^3), times the root of 3. Pressed: the same as the force it adds up to.
    const bar = part('material "Steel"\nb = cylinder(d: 20 mm, length: 80 mm)'), of = (p, load, hold = "b.bottom") => stress(p, readTest(JSON.stringify({ part: "t.part", hold: [hold], loads: [{ on: { face: [0, 0, 80] }, ...load }], target: 2 }), "t"));
    const turned = of(bar, { twist: 50 });
    near(turned.deflection, 50000 * 80 * 10 / (205000 / 2.58 * R * 20 ** 4 / 32), 0.08);
    // The highest point is where the twist goes in, a little above the figure for the bar itself.
    near(turned.peak, 16 * 50000 / (R * 8000) * Math.sqrt(3), 0.16);
    const post = part('material "Steel"\nb = box([10 mm, 12 mm, 80 mm])');
    near(of(post, { pressure: 100 }).peak, 100, 0.08);
    near(of(post, { pressure: 100 }).deflection, of(post, { force: [0, 0, -12000] }).deflection, 0.02);
    equal(stress(post, readTest('{"part":"t.part","hold":["b.bottom"],"loads":[{"on":"b.top","pressure":1}],"target":2}', "t"), true).quick, true);
    const bored = part("a = box([40 mm, 40 mm, 10 mm])\nh = hole(a.top, d: 12 mm)"), w = places(bored, { hold: [{ face: [6, 0, 5] }], loads: [] }).hold[0];
    near(Math.abs(w.axis[2]), 1); near(w.area, R * 12 * 10, 0.03);
    throws(() => places(bored, { hold: [{ face: [0, 0, 30] }], loads: [] }), /no face at/);
    deepEqual([1.9, 2, 40, 41].map(s => verdict(s, 2)), ["fail", "pass", "pass", "inconclusive"]);
    throws(() => readTest('{"part":"t.part","hold":["a"],"loads":[{"on":"b","force":[0,0,1],"twist":2}],"target":2}', "x"), /needs one of/);
    throws(() => readTest('{"part":"t.part","hold":[],"loads":[],"target":2}', "x"), /"hold" must list/);
  },
  pulling() {
    const text = body => `partdown 3\npart "T" {\n${body}\n}\n`, again = (t, q) => { const p = buildPart("t.part", files({ "t.part": t })); return { p, ...pull([p], t, q) }; }, built = t => buildPart("t.part", files({ "t.part": t }));
    // Out, a little more, then in, on a face with a hole and rounded corners.
    const a = text("let w = 40 mm\nsketch s on xy { o = rect([w, 30 mm], round: 5 mm) }\nb = extrude(s, 10 mm)\nh = hole(b.end, d: 8 mm)"), top = 1200 - (100 - R * 25) - R * 16;
    const one = again(a, { at: [15, 0, 10], out: [0, 0, 1], mm: 3 });
    near(built(one.text).volume, top * 13); match(one.text, /on b\.end/);
    const two = again(one.text, { at: [15, 0, 13], out: [0, 0, 1], mm: 2 });
    near(built(two.text).volume, top * 15); equal(two.text.split("hand1 =").length, 2); ok(!two.text.includes("hand2"));
    near(built(again(a, { at: [15, 0, 10], out: [0, 0, 1], mm: -4 }).text).volume, top * 6);
    near(built(again(a, { at: [15, 0, 0], out: [0, 0, -1], mm: 2 }).text).volume, top * 12);
    near(built(again(a, { at: [15, 0, 0], out: [0, 0, -1], mm: -2 }).text).volume, top * 8);
    // A side has no name of its own: 20 mm of it is flat.
    near(built(again(a, { at: [20, 0, 5], out: [1, 0, 0], mm: 5 }).text).volume, top * 10 + 20 * 10 * 5);
    throws(() => again(a, { at: [4, 0, 5], out: [-1, 0, 0], mm: 2 }), /only a flat face/);
    near(built(again(text("a = box([5 mm, 5 mm, 5 mm]) // }"), { at: [0, 0, 5], out: [0, 0, 1], mm: 5 }).text).volume, 250);
  },
  printing() {
    const p = part('material "PLA"\nmade by print(walls: 2, infill: 20)\na = box([100 mm, 60 mm, 20 mm])'), skin = 2 * (6000 + 2000 + 1200) * 0.9, g = printed(p);
    near(g.grams, (skin + (120000 - skin) * 0.2) * 1.24 / 1000, 0.002); equal(g.assumed, false);
    const file = stl(p, "left"), z = []; for (let i = 0; i < file.readUInt32LE(80); i++) for (let c = 0; c < 3; c++) z.push(file.readFloatLE(84 + i * 50 + 12 + c * 12 + 8));
    near(Math.max(...z), 100); near(Math.min(...z), 0);
  },
  versions() {
    process.env.DESIGN3D_HOME = mkdtempSync(join(tmpdir(), "design3d-"));
    try {
      const p = new Project("a-b"); p.create("A"); p.put("a.part", "1"); equal(p.keep("agent", "one"), 1); equal(p.keep("agent", "same"), 1);
      p.put("a.part", "2"); p.put("b.part", "x"); equal(p.keep("you", "two"), 2);
      p.put("a.part", "3"); equal(p.restore(1, "you"), 4); equal(p.read("a.part"), "1"); deepEqual(p.files(), ["a.part"]);
      p.restore(3, "you"); equal(p.read("a.part"), "3");
      const m = p.mark("t.test.txt"); p.put("x.tab.txt", "{}"); equal(p.mark("t.test.txt"), m); p.put("a.part", "4"); ok(p.mark("t.test.txt") !== m);
      new Project("typo"); deepEqual(readdirSync(process.env.DESIGN3D_HOME), ["a-b"]);
      for (const bad of ["../x", "a/b", "", ".hidden", "a b"]) throws(() => new Project(bad), /name is letters/);
      for (const bad of ["../x.part", ".feed.json", "x.sh", "a/b.part"]) throws(() => p.put(bad, ""), /is not a file of a design/);
    } finally { rmSync(process.env.DESIGN3D_HOME, { recursive: true }); }
  },
};
let failed = 0;
for (const [name, run] of Object.entries(groups)) {
  if (process.argv[2] && process.argv[2] !== name) continue;
  const t = performance.now();
  try { await run(); process.stderr.write(`ok      ${name} (${Math.round(performance.now() - t)} ms)\n`); } catch (e) { failed = 1; process.stderr.write(`FAILED  ${name}: ${e.message}\n${e.stack.split("\n").filter(l => /design3d\//.test(l)).slice(0, 5).join("\n")}\n`); }
}
process.exit(failed);
