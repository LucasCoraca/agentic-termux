# The design files

## Language
One statement per line. The first line is `partdown 3`. A file holds one block. Every length needs a unit (`5 mm`, `2 cm`), every angle too (`15 deg`); only 0 and plain factors go without. Names are lowercase, defined above their use, and used once.

```
partdown 3
part "Wall hook" {
  material "PETG"                  // PLA PETG ABS ASA TPU PC PA12 Resin Steel "Aluminium 6061" Oak Plywood …
  color "#e2592b"
  made by print(walls: 4, infill: 40)
  param width = 24 mm in 12 mm..40 mm "Width"     // becomes a slider: give the main sizes a range
  param reach = 35 mm in 20 mm..60 mm "Reach"
  let tall = reach + 25 mm                        // a named formula: a value, a point or a list
  sketch plate on xy { outline = rect([width, tall], round: 4 mm) }
  back = extrude(plate, 6 mm)
  sketch side on yz { outline = polygon([-24 mm, 6 mm], [-12 mm, 6 mm], [-18 mm, reach], [-24 mm, reach]) }
  arm = extrude(side, width, both: true)          // both: half to each side of the plane
  screw = hole(back.end, at: [0, tall / 2 - 12 mm], clears: "M4", head: "flat")
  // why: the corner carries the whole load
  inner = fillet(edges(back.end, arm.sides), 3 mm)
  frame wall = place(origin: [0, 0, 0], z: [0, 0, -1])
  check min_wall >= 2 mm
}
```

Axes: x right, y away from you, z up. A solid by itself (`back = extrude(…)`) is added to the part. `cut(…)` and `hole(…)` take away. `a - b` and `a + b` work on solids. Statements run in order. A bare `name = value` or an explicit `let name = value` names a formula, a point or a list for the lines below to use; it is not a feature and is not built.

Sketch planes: `xy` (x, y; grows up +z), `yz` (y, z; grows +x), `zx` (z, x; grows +y), a flat face like `back.end`, or a frame. In a sketch the line `outline = …` is used, else the last one.

## Features
In a sketch:
- `circle([x, y], d: 8 mm)`, `rect([w, h], at: [x, y], round: 2 mm)` (centred; `from: [x, y]` gives its lower left corner), `slot([x1, y1], [x2, y2], d: 5 mm)`, `ellipse(size: [w, h])`
- `polygon([x, y], [x, y], …)`, `polygon(sides: 6, across: 10 mm)`
- `path([x, y], line([x, y]), arc([x, y], through: [x, y]), spline([x, y], …))`, closed by itself
- `gear(24, module: 1.5 mm)`
- combine with `+ - *`; `round(a, 3 mm)`, `bevel(a, 2 mm)`, `offset(a, 1 mm)`, `move(a, [x, y])`, `turn(a, 30 deg)`, `mirror(a, across: x)`, `row(a, count: 3, step: [10 mm, 0])`, `ring(a, count: 6)`

Solids:
- `extrude(sketch, 10 mm)` with `both: true`, `back: true` (the other way), `twist: 30 deg` or `taper: 5 deg`
- `revolve(sketch, axis: y)` turns the outline around the sketch's own x or y; the outline stays on one side of it
- `loft(sketch1, sketch2)`, `tube([x, y, z], [x, y, z], …, d: 10 mm, wall: 1 mm, bend: 15 mm)`
- `box([x, y, z], at: [x, y, z])` (at is the middle of its bottom), `cylinder(d: 10 mm, length: 20 mm, at: […], on: frame)`, `sphere(d: 10 mm, at: […])`
- `spring(d: 20 mm, wire: 2 mm, turns: 6, length: 40 mm)`, `gear(24, module: 2 mm, width: 10 mm, bore: 5 mm, helix: 20 deg)`
- `import("file.step")`

Changes:
- `hole(face, at: [x, y], d: 5 mm, depth: 10 mm)`; without depth it goes through. Instead of d: `thread: "M4"` (to be tapped; threads are not drawn) or `clears: "M4"` (a screw passes). `head: "flat"` or `head: "cap"` sinks the screw's head; `sink: 9 mm, sink_depth: 4 mm` any other.
- `cut(box(…))`, `fillet(edges(…), 2 mm)`, `chamfer(edges(…), 1 mm)`, `shell(body.top, 2 mm)` hollows and leaves that face open
- `row(feature, count: 4, step: [20 mm, 0, 0])`, `ring(feature, count: 6, around: z)`, `pattern(feature, spin(place(origin: [30 mm, 0, 0]), count: 5))`, `mirror(feature, across: yz)`, `move(feature, [x, y, z])`, `turn(feature, 90 deg, around: x)`
- `box([w, d, h], on: FACE)` and `cylinder(on: FACE, …)` stand on any face, slanted ones too. `sin(20 deg)`, `cos`, `tan` can be used in every size.
- `move` and `turn` make another solid; one that has a name already stays too. To place a single solid, do it in one line: `panel = move(turn(extrude(outline, 5 mm), 60 deg, around: x), [0, 10 mm, 5 mm])`. A slanted side is easier drawn as a `polygon` on `yz` and extruded across.

Faces: an extrude has `.start`, `.end` and `.sides`; everything has `.top .bottom .left .right .front .back`: the outermost flat face looking that way (front is −y, towards you). A hole has `.wall` and `.floor`. On `.start` and `.end`, [0, 0] is the sketch's own origin. On other faces it is the middle of the face, with x to the right and y up as you look at it from the front or top.
Edges: `edges(body.end)` are the edges around a face; `edges(body.end, body.sides)` those between two; add `concave: true` or `along: z`. Round and chamfer last, from large to small; if one does not fit, use a smaller size.

Frames are points with directions, for joints: `frame pin = place(origin: [x, y, z], z: [1, 0, 0])`, `frame pin = axis(bore)`.

## Objects
Start with the real object, where it should be, and build against its sides. Then no slanted position has to be calculated, whatever the tilt.
```
  param lean = 15 deg in 0 deg..30 deg "How far it leans back"
  thing meter = item([60 mm, 90 mm, 25 mm], at: [0, 0, 50 mm], tilt: lean, mass: 200 g)   // [width, height, thickness]; at is the middle of its foot
  cheek = box([25 mm, 40 mm, 4 mm], on: meter.left)                  // [across, up along that side, thick]
  pad = box([20 mm, 10 mm, 4 mm], on: meter.front, at: [0, 30 mm, 0])  // at: moves it on that side
  post = drop(cylinder(on: meter.left, d: 8 mm, length: 6 mm))       // drop() fills everything under a solid, down to the table at z = 0
```
`cut(meter, gap: 0.4 mm)` cuts a pocket of exactly its shape, tilted like it, with that much room around it (not under its foot); `cut(NAME)` works for `free` room too.
`on:` a side makes a solid that touches it and grows away from it. An object against a shape that exists already is placed with `stands:` and `leans:`, below.

What the part is for (the phone, the bottle, the board) is drawn like glass, `check` tells whether it fits, and it is never printed.
```
  let seat = facing(body, [0, 0, 1])                // the flat face that looks most nearly up; of several, the largest
  let rest = facing(body, [0, -1, 0.3])             // one that looks towards you and a little up
  thing book = item([150 mm, 210 mm, 25 mm], stands: seat, leans: rest, mass: 600 g)   // [width, height, thickness]
  free hand = box([90 mm, 40 mm, 30 mm], at: [0, -30 mm, 40 mm])                       // room that must stay empty
```
`item([width, height, thickness], stands: FACE)` stands upright on a face; with `leans: FACE` it leans back against that face. The turning is worked out for you. Anything of another shape: `thing jar = item(cylinder(d: 70 mm, length: 90 mm, at: [0, 0, 8 mm]), mass: 400 g)`.
An object has sides that other things can be put on, wherever it leans: `.top .bottom .left .right .front .back`, looking out of it. A cable that is plugged in below: `free plug = cylinder(on: book.bottom, d: 12 mm, length: 30 mm)`.
`check` then says whether it fits, whether something stops its foot from sliding, whether the free room is empty and has a way out, and, when the plan says it "stands", at which push it falls over.

## Assemblies
```
partdown 3
assembly "Lever on a base" {
  use base = part("base.part")
  use lever = part("lever.part", length: 70 mm)     // gives a param another value
  use screws = part("m4.part", copies: 4)           // screws[0] … screws[3]
  joint pivot = revolute(base.pivot, lever.pivot, limit: -20 deg..60 deg, at: 0 deg)
  joint s0 = fixed(base.hole_a, screws[0].head)
  check no_collisions()
  check clearance(base, lever) >= 0.3 mm
}
```
A joint puts the second frame onto the first: same point, z along z, x along x. `flip: true` turns the second around, for two faces that look at each other. `fixed` (also `turn:`, `gap:`), `revolute` turns around z, `prismatic` slides along z (`limit: 0 mm..40 mm`), `threaded(…, pitch: 1.25 mm)` turns and advances. Every part needs one way back to the first part. The last joint of a loop, like the fourth pin of a four-bar linkage, is `close(a.pin, b.pin)`; joints in a loop without `at:` then follow the others.
Put `kind "bolt"` in screws and `made by buy("shop part")` in bought parts.

## Checks
`check no_collisions()` moves every joint through its limits; `until: [[pad, stop]]` names pairs that may touch. `clearance(a, b) >= 0.3 mm`, `mass < 200 g`, `min_wall >= 1.2 mm`, `overhang <= 45 deg` or `overhang(down: "left") <= 45 deg`, `size(x) <= 200 mm`, `bolts_on(a, b) >= 4`. The measure tool takes the same words.
Gaps for printed parts: 0.2 mm on each side to push together, 0.3 to 0.4 mm to turn or slide, 0.1 mm for a tight press.

## Tests
A stress test is `NAME.test.txt`, in JSON. Coordinates are the part's own, in mm; forces in N; 1 kg pulls with 9.8 N.
```
{"title": "Bag on the hook", "part": "hook.part",
 "hold": ["screw.wall", "back.start"],
 "loads": [{"name": "5 kg bag", "on": "arm.top", "force": [0, -50, 0]}],
 "target": 3, "duration": "long"}
```
`"table"` in `hold` is what stands on the table. The name of a `thing` in `on` is where it touches the part: the best place for its weight and for pushes on it.
Mind which face is meant: `.end` of an extrude is where the sketch was pushed to, which may be the side of the thing. `on` and `hold` name faces, a spot: `{"at": [0, -18, 30], "within": 6}`, or the one face through a point: `{"face": [0, -18, 30]}`. Instead of `force` a load may have `"pressure": 0.2` (MPa, into the face) or `"twist": 5` (Nm, around the middle of the face; around the axis of a round wall). `duration` is "short", "long" or "repeated". Printed parts are judged as if pulled across their layers.

## Tabs
`try_it.tab.txt` lets the user move the mechanism. Values are text with units. Joint names come from the .asm.
```
{"title": "Try it", "physics": 1, "result": "simulated", "about": "Press the lever.",
 "let": {"rate": "2 N/mm", "arm": "20 mm"},
 "joints": {"pivot": {"spring": "rate * arm * arm / 1 rad", "rest": "0 deg", "friction": "0.01 Nm"}},
 "contact": [["lever", "stop"]], "flexible": {"coil": {"length": "33 mm - pivot * 20 mm / 1 rad"}},
 "readouts": [{"label": "Angle", "value": "pivot"}, {"label": "Push at the tip", "value": "pivot_force / 70 mm"}],
 "props": [{"shape": "box", "at": [0, 0, -10], "size": [300, 200, 20], "color": "#b08d62"}],
 "scenes": [{"title": "Press", "moves": [{"t": 0.2, "drive": "pivot", "to": "30 deg", "over": 0.8, "hold": 0.5, "most": "2 Nm"}],
   "expect": ["max(pivot) >= 29 deg", "end(pivot) <= 2 deg", "force(pivot) <= 1 Nm"]}]}
```
A spring at a distance `arm` from a hinge gives `rate * arm * arm / 1 rad`. `most` is the hardest the hand pushes: Nm for hinges, N for slides. `expect` takes min, max, end and force of a joint. `flexible` draws a spring at another length along its own z; its force comes only from `joints`. `contact` pairs touch as simple convex shapes. With `"result": "animated"` nothing is computed: tell the user so.

`build_it.tab.txt` tells how to make it. Every part of the assembly is added exactly once.
```
{"title": "Build it", "about": "About an hour.",
 "buy": [{"name": "M4×20 screw", "count": 4, "note": "countersunk"}], "tools": ["2.5 mm hex key"],
 "making": [{"name": "Base", "note": "print with its bottom down"}],
 "steps": [{"title": "Put the base on the table", "note": "Screw holes up.", "moves": [{"add": "base", "from": "+z"}]},
           {"title": "Fit the lever", "note": "", "moves": [{"add": "lever", "from": "+z", "by": "slide", "with": "hand"}]}]}
```

## Example
A hinged clamp in two parts:
```
partdown 3
part "Jaw" {
  material "PETG"
  param length = 60 mm in 40 mm..90 mm "Jaw length"
  param pin = 5 mm
  sketch side on yz { outline = round(circle(d: 16 mm) + rect([length, 10 mm], at: [length / 2, 0]), 1.5 mm) }
  body = extrude(side, 14 mm, both: true)
  bore = hole(body.right, d: pin + 0.3 mm)
  soft = chamfer(edges(body.start + body.end, body.sides), 0.8 mm)
  frame pivot = place(origin: [0, 0, 0], z: [1, 0, 0], x: [0, 1, 0])
}
```
