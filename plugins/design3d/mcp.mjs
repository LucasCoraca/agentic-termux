// The plugin's MCP server: how the agent, on Android and on Linux, reaches the designs. Speaks JSON lines on stdin and stdout.
import { createInterface } from "node:readline";
import { readFileSync } from "node:fs";
import { next } from "./lib/process.mjs";
import { address } from "./lib/server.mjs";
import { stop } from "./lib/kernel.mjs";
import { explain, project, tasks } from "./lib/tasks.mjs";

const say = m => process.stdout.write(JSON.stringify(m) + "\n");
const text = description => ({ type: "string", description }), DESIGN = text("The design's short name, like phone-clamp."), FILE = text("One file of the design; without it, the whole design.");
const tool = (name, description, properties, required, readOnly) => ({ name, description, inputSchema: { type: "object", properties, required }, annotations: { readOnlyHint: !!readOnly } });
const items = (description, properties, required) => ({ type: "array", description, items: { type: "object", properties, required } }), word = { type: "string" };
const TOOLS = [
  tool("plan", "Start here for every new design, before any shape. Say what it must do, what you guessed, the loads and the bought parts; later the numbers, material, pass mark and review. Send only what is new; lists are replaced. Every answer of these tools ends with NEXT: the one thing to do next. Do that.", {
    design: DESIGN, title: text("The design's title for the user, when it is new."),
    purpose: text("What it must do, in one sentence."), moves: { type: "boolean", description: "A part must turn or slide." }, carries_load: { type: "boolean", description: "Anything rests on it, hangs from it, pulls or pushes it." },
    placed: { type: "string", enum: ["stands", "fastened", "hangs", "held"], description: "stands: loose on a table or floor; check then looks whether it falls over." },
    if_it_breaks: { type: "string", enum: ["nothing", "damage", "injury"], description: "The worst that can happen when it breaks." },
    guesses: { type: "array", items: word, description: "Everything you decided that the user did not say." },
    loads: items("Who pushes, how hard, from where. The sideways and off-centre ones too.", { name: word, newtons: { type: "number", description: "1 kg pulls with 9.8" }, newton_metres: { type: "number", description: "Instead, for a twist." }, toward: text("down, sideways …"), from: text("Who or what makes it."), breaks: text("What happens if it gives way.") }, ["name", "toward", "from"]),
    holds: items("The real things it holds, carries or goes onto: a phone, a bottle, a rail. Size as width x height x thickness. [] when there are none.", { name: word, size: word, source: { type: "string", enum: ["standard", "measured", "looked up", "user", "guess"] } }, ["name", "size", "source"]),
    bought: items("What must be bought for it: screws, bearings, springs. [] when there are none.", { name: word, size: word, source: { type: "string", enum: ["standard", "measured", "looked up", "user", "guess"] } }, ["name", "size", "source"]),
    numbers: items("For mechanisms: lever ratio, spring force, travel.", { what: word, value: word, how: word }, ["what", "value", "how"]),
    material: text("Like PETG."), print_side: text("Which side is down on the printer, and why."), target: { type: "number", description: "The safety factor to reach: at least 2, and 4 when it could injure." },
    review: items("What a reviewer found.", { risk: word, answer: text("What you did about it.") }, ["risk", "answer"]), reviewer: { type: "string", enum: ["sub-agent", "self"] },
    reason: text("Only when a load or the target goes down: why the plan was wrong. The user sees it."),
  }, ["design"]),
  tool("help", "The design language and file formats. Read \"language\" before writing your first .part or .asm file, \"objects\" to put the real thing in that it is for, \"assemblies\" before joints, \"tests\" before a stress test, \"tabs\" before a .tab.txt.", { topic: { type: "string", enum: ["language", "features", "objects", "assemblies", "checks", "tests", "tabs", "example"] } }, [], true),
  tool("write", "Create or replace one file of a design, build it, and see the result: figures and a picture. Files: NAME.part (one solid), NAME.asm (parts joined), NAME.test.txt (a stress test), try_it.tab.txt and build_it.tab.txt. Empty content removes a test or a tab. A new design needs its plan first.", { design: DESIGN, file: text("The file's name, like clamp.part."), content: text("The whole file."), title: text("The design's title, when it is new.") }, ["design", "file", "content"]),
  tool("edit", "Change a piece of one file and rebuild. old_text must be in the file exactly once.", { design: DESIGN, file: text("The file."), old_text: text("What is there now."), new_text: text("What takes its place.") }, ["design", "file", "old_text", "new_text"]),
  tool("open", "See a design as it is now, with what the user changed or commented in the viewer; or read one of its files. Without a design: the list of designs. Call this first when you come back to a design.", { design: DESIGN, file: FILE }, [], true),
  tool("look", "A picture of the design. Real objects are drawn like grey glass, room that must stay empty in red.", { design: DESIGN, file: FILE, view: { type: "string", enum: ["home", "front", "back", "left", "right", "top", "bottom", "behind", "under"] }, section: { type: "string", enum: ["x", "y", "z"], description: "Cut it open across this axis." }, at: { type: "number", description: "Where the cut is, 0 to 1." }, explode: { type: "number", description: "0 to 1: how far the parts are pulled apart." }, joints: { type: "object", description: "Joint positions in deg or mm, like {\"pivot\": 20}." } }, ["design"], true),
  tool("measure", "Exact figures. Ask with names from the design: mass, volume, size(x), clearance(arm, base), clearance(body.top, pocket.floor), min_wall(arm), overhang(arm).", { design: DESIGN, file: FILE, what: { type: "array", items: { type: "string" } }, joints: { type: "object", description: "Joint positions in deg or mm." } }, ["design", "what"], true),
  tool("check", "Whether it does its work: the real objects fit and stay in place, room that must be empty is, a design that stands does not fall over. Also runs the design's check lines, moves the joints through their ranges looking for collisions, and says how each part prints.", { design: DESIGN, bed: { type: "array", items: { type: "number" }, description: "The printer's space in mm, like [220, 220, 250]." } }, ["design"], true),
  tool("stress", "Run a stress test written as NAME.test.txt, or all of them.", { design: DESIGN, test: text("The test's name, without .test.txt.") }, ["design"]),
  tool("export", "Write a file for the user: step, stl, 3mf, dxf (flat parts) or png.", { design: DESIGN, file: FILE, format: { type: "string", enum: ["step", "stl", "3mf", "dxf", "png"] }, path: text("Where to, a file or folder. Without it, in the design's folder."), draft: { type: "boolean", description: "Only when the user asks for the file before the design is finished." } }, ["design", "format"]),
  tool("versions", "List the versions that were kept, or go back to one.", { design: DESIGN, restore: { type: "integer", description: "The version to go back to." } }, ["design"]),
  tool("finish", "Call this when you think the design is done. It says which steps are still open, or what to tell the user.", { design: DESIGN }, ["design"]),
  tool("show", "Bring the design up in the app, beside the chat, where the user can turn it, cut it open, move it and test it. It follows every change by itself, so once is enough.", { design: DESIGN }, ["design"], true),
];
const INSTRUCTIONS = readFileSync(new URL("./skills/3d-design/SHORT.md", import.meta.url), "utf8");

async function call(name, args) {
  if (!TOOLS.some(t => t.name === name)) throw new Error(`there is no tool ${name}`);
  if (name === "show" && !process.env.AGENT_VIEWS) { project(args.design); return { text: `Open this in the browser tool: ${await address(args.design)}\nIt works only on this device while the agent runs. It follows every change by itself. What the user changes or comments there reaches you with your next call here.` + next(project(args.design)) }; }
  if (name === "show") { project(args.design); return { text: "The user has the design in front of them now, in the app itself; do not open it in the browser tool. What they change or comment there reaches you with your next call here." + next(project(args.design)) }; }
  if (process.env.AGENT_VIEWS && args.design) await address(args.design).catch(() => {}); // The app's own view then uses this process's kernel.
  return tasks[name === "open" && !args.design ? "list" : name](args);
}
// One change at a time for each design; questions may overlap.
let last = Promise.resolve();
createInterface({ input: process.stdin }).on("line", async line => {
  let m;
  try { m = JSON.parse(line); } catch { return; }
  if (m.id === undefined) return;
  const reply = result => say({ jsonrpc: "2.0", id: m.id, result });
  switch (m.method) {
    case "initialize": return reply({ protocolVersion: m.params?.protocolVersion ?? "2025-06-18", capabilities: { tools: {} }, serverInfo: { name: "design3d", version: "1.3.0" }, instructions: INSTRUCTIONS });
    case "ping": return reply({});
    case "tools/list": return reply({ tools: TOOLS });
    case "tools/call": {
      const { name, arguments: args = {} } = m.params ?? {}, work = () => call(name, args).then(r => {
        const content = [{ type: "text", text: r.text }];
        if (r.picture) content.push({ type: "image", data: r.picture.toString("base64"), mimeType: "image/png" });
        return { content };
      }).catch(e => { if (e.inside) process.stderr.write(e.inside + "\n"); return { content: [{ type: "text", text: explain(e) }], isError: true }; });
      const run = TOOLS.find(t => t.name === name)?.annotations.readOnlyHint ? work() : last = last.then(work);
      return reply(await run);
    }
    default: say({ jsonrpc: "2.0", id: m.id, error: { code: -32601, message: "unknown method" } });
  }
}).on("close", () => { stop(); process.exit(0); });
