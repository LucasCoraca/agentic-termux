// The plugin as on a phone: started with the few variables the Android app gives it, and its viewer in Chromium, which
// Android's WebView is, with a phone's screen and touches.
//   node tests/design3d/phone.mjs CHROME DESIGN_FOLDER [PICTURES_FOLDER]     DESIGN3D_LIB must hold the downloads.
import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";

const [chrome, folder, shots] = process.argv.slice(2), home = mkdtempSync(join(tmpdir(), "design3d-phone-")), name = basename(folder);
const wait = ms => new Promise(r => setTimeout(r, ms));
const ok = (what, yes, more = "") => { console.log(`${yes ? "ok    " : "FAILED"} ${what}${yes ? "" : " " + more}`); if (!yes) process.exitCode = 1; };
const server = spawn(process.execPath, [fileURLToPath(new URL("../../../plugins/design3d/mcp.mjs", import.meta.url))], { cwd: home, env: { HOME: home, PATH: dirname(process.execPath), TMPDIR: home, LANG: "en_US.UTF-8", TERM: "dumb", DESIGN3D_LIB: process.env.DESIGN3D_LIB }, stdio: ["pipe", "pipe", "inherit"] });
const waiting = new Map(); let id = 0;
createInterface({ input: server.stdout }).on("line", l => { const m = JSON.parse(l); waiting.get(m.id)?.(m.result ?? m); });
const rpc = (method, params) => new Promise(r => { waiting.set(++id, r); server.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n"); });
const tool = async (n, args) => (await rpc("tools/call", { name: n, arguments: { design: name, ...args } })).content;
let browser;
try {
  await rpc("initialize", { protocolVersion: "2025-06-18", capabilities: {} });
  const files = readdirSync(folder).sort((a, b) => rank(a) - rank(b));
  function rank(f) { return f.endsWith(".part") ? 0 : f.endsWith(".asm") ? 1 : 2; }
  let last;
  await tool("plan", { purpose: "Try the viewer", moves: true, carries_load: true, if_it_breaks: "damage", guesses: ["a guess"], bought: [], loads: [{ name: "push", newtons: 20, toward: "down", from: "a finger" }, { name: "knock", newtons: 20, toward: "sideways", from: "a hand" }], numbers: [{ what: "travel", value: "30 deg", how: "drawn" }], material: "PETG", print_side: "bottom down", target: 2 });
  for (const f of files) last = await tool("write", { file: f, content: readFileSync(join(folder, f), "utf8") });
  ok("the design builds", !/NOT|mistake/.test(last[0].text), last[0].text);
  const url = /http:\S+/.exec((await tool("show", {}))[0].text)[0];

  browser = spawn(chrome, ["--headless", "--no-sandbox" /* it only opens our own local page */, "--no-first-run", "--remote-debugging-port=0", `--user-data-dir=${join(home, "chrome")}`, "--use-angle=swiftshader", "--enable-unsafe-swiftshader", "about:blank"], { stdio: ["ignore", "ignore", "pipe"] });
  const address = await new Promise((done, fail) => { let t = ""; browser.stderr.on("data", d => { t += d; const m = /ws:\/\/\S+/.exec(t); if (m) done(m[0]); }); browser.on("exit", () => fail(new Error(t))); });
  const pages = await (await fetch(`http://${new URL(address).host}/json`)).json(), ws = new WebSocket(pages.find(p => p.type === "page").webSocketDebuggerUrl);
  await new Promise(r => ws.addEventListener("open", r));
  const calls = new Map(), errors = []; let n = 0;
  ws.addEventListener("message", e => { const m = JSON.parse(e.data); if (m.id) calls.get(m.id)?.(m.result ?? m.error); else if (m.method === "Runtime.exceptionThrown") errors.push(m.params.exceptionDetails.exception?.description ?? m.params.exceptionDetails.text); else if (m.method === "Log.entryAdded" && m.params.entry.level === "error" && !/favicon/.test(m.params.entry.url ?? "")) errors.push(m.params.entry.text); });
  const cdp = (method, params = {}) => new Promise(r => { calls.set(++n, r); ws.send(JSON.stringify({ id: n, method, params })); });
  const js = async e => (await cdp("Runtime.evaluate", { expression: e, awaitPromise: true, returnByValue: true })).result?.value;
  const until = async (what, e, s = 25) => { for (const end = Date.now() + s * 1000; Date.now() < end; await wait(150)) if (await js(`!!(${e})`)) return ok(what, true); ok(what, false, errors.join("; ") + (await js("document.body.innerText")).slice(0, 400)); };
  const shot = async f => { if (shots) writeFileSync(join(shots, f + ".png"), Buffer.from((await cdp("Page.captureScreenshot")).data, "base64")); };
  const tap = async (x, y) => { await cdp("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x, y }] }); await cdp("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] }); await wait(250); };
  const press = async text => { const p = await js(`(()=>{const b=[...document.querySelectorAll("button")].find(b=>b.textContent===${JSON.stringify(text)});b.scrollIntoView({block:"center"});const r=b.getBoundingClientRect();return [r.x+r.width/2,r.y+r.height/2]})()`); await tap(...p); };
  await cdp("Runtime.enable"); await cdp("Log.enable"); await cdp("Page.enable");
  await cdp("Emulation.setDeviceMetricsOverride", { width: 390, height: 760, deviceScaleFactor: 2.6, mobile: true });
  await cdp("Emulation.setTouchEmulationEnabled", { enabled: true, maxTouchPoints: 5 });
  console.log("       " + (await cdp("Browser.getVersion")).product);
  await cdp("Page.navigate", { url });
  await until("the model is drawn", "window.design3d&&design3d.ready()");
  await wait(400); await shot("phone-model");
  ok("nothing is wider than the screen", await js("document.documentElement.scrollWidth<=innerWidth"));
  const small = await js(`[...document.querySelectorAll("button,select")].filter(b=>b.offsetParent&&b.getBoundingClientRect().height<40).map(b=>b.textContent.slice(0,20)).join()`);
  ok("buttons are large enough for a finger", !small || /^[A-Z]/.test(small) === false, small);
  const from = await js("JSON.stringify(design3d.camera())");
  await cdp("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x: 120, y: 250 }] });
  for (let x = 130; x < 280; x += 15) await cdp("Input.dispatchTouchEvent", { type: "touchMove", touchPoints: [{ x, y: 250 }] });
  await cdp("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  await wait(300);
  const turned = await js("JSON.stringify(design3d.camera())");
  ok("a finger turns the design", from !== turned);
  const pinch = d => [{ x: 195 - d, y: 260, id: 0 }, { x: 195 + d, y: 260, id: 1 }];
  await cdp("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: pinch(30) });
  for (let d = 40; d < 110; d += 10) await cdp("Input.dispatchTouchEvent", { type: "touchMove", touchPoints: pinch(d) });
  await cdp("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  await wait(300);
  const far = s => { const [a, b] = JSON.parse(s); return Math.hypot(...a.map((v, i) => v - b[i])); };
  ok("two fingers zoom", far(await js("JSON.stringify(design3d.camera())")) < far(turned) * 0.8);
  await press("Fit");
  if (await js(`[...document.querySelectorAll("#tabs button")].some(b=>b.textContent==="Try it")`)) {
    await press("Try it");
    await until("physics starts", `document.querySelector("#scenes button.main")&&!document.querySelector("#scenes button.main").disabled`);
    await js(`document.querySelector("#scenes button.main").click()`);
    await wait(1100); await shot("phone-try");
    await until("the scene ends as expected", `document.querySelector("#panel [role=status] li.good")&&!document.querySelector("#panel [role=status] li.bad")`);
  }
  const tab = t => js(`[...document.querySelectorAll("#tabs button")].some(b=>b.textContent==="${t}")`);
  if (files.includes("build_it.tab.txt")) {
    await press("Build it");
    await press("Start building"); await press("Next"); await wait(1200);
    ok("the assembly steps play", /Step 2 of/.test(await js("document.getElementById('panel').innerText")) && await js("design3d.state.hidden.size") > 0);
    await shot("phone-build");
  }
  if (files.some(f => f.endsWith(".test.txt"))) {
    const said = (await tool("stress", {}))[0].text;
    ok("the stress test runs", /safety factor/.test(said), said);
    await until("its result appears by itself", `design3d.state.saved.tests.length`);
    await wait(300); await press("Stress test"); await wait(500);
    ok("the stress is shown", /Highest stress/.test(await js("document.getElementById('panel').innerText")));
    await shot("phone-tests");
    await press("Model"); await wait(200);
  }
  // Printing.
  await press("Build it");
  if (files.includes("build_it.tab.txt")) await press("Print");
  await until("the parts lie on the bed", `/Filament, about/.test(document.getElementById("panel").innerText)`);
  await wait(300); await shot("phone-print");
  const saved = await js(`(async()=>{const a=document.querySelector("a.save"),r=await fetch(a.href),b=new Uint8Array(await r.arrayBuffer());return [r.headers.get("content-disposition"),b.length,b[0]]})()`);
  ok("a file can be saved", /attachment; filename=.*\.3mf/.test(saved[0]) && saved[1] > 500 && saved[2] === 80, String(saved));
  // A stress test made by hand: hold the bottom, push the first flat top.
  const at = async (part, p) => js(`(()=>{const c=design3d.screen(${JSON.stringify(p)});return c})()`);
  const add = async (kind, p) => { await press(kind); await tap(...await at(0, p)); };
  await press("Stress test"); await press("New test");
  await until("a new test is ready", `/Name/.test(document.getElementById("panel").innerText)`);
  const body = await js(`(()=>{const m=design3d.state.view.meshes.find(m=>m.file===design3d.state.saved.parts[0].file);return m.box})()`), mid = [0, 1].map(k => (body[0][k] + body[1][k]) / 2);
  await js(`document.querySelector('#views select').value="bottom";document.querySelector('#views select').onchange()`); await wait(300);
  await add("Clamp", [body[1][0] - 4, mid[1], body[0][2]]);
  await until("a clamp is placed", `[...document.querySelectorAll(".load strong")].some(e=>e.textContent==="Held")`);
  await js(`document.querySelector('#views select').value="right";document.querySelector('#views select').onchange()`); await wait(300);
  await add("Force", [body[1][0], mid[1], body[0][2] + 4]);
  await until("the quick result comes by itself", `/Quick result/.test(document.getElementById("panel").innerText)`, 40);
  const factor = () => js(`Number(/safety factor ([\\d.]+)/.exec(document.getElementById("panel").innerText)[1])`), before = await factor();
  await js(`(()=>{const s=document.querySelector('input[aria-label="All loads"]');s.value=2;s.oninput()})()`);
  ok("twice the load halves the safety factor", Math.abs((await factor()) * 2 / before - 1) < 0.02, `${before} ${await factor()}`);
  const spot = `document.querySelectorAll(".load").length&&JSON.stringify(design3d.test().loads[0].on)`, was = await js(spot), grip = await at(0, [body[1][0], mid[1], body[0][2] + 4]);
  await cdp("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x: grip[0], y: grip[1] }] });
  for (let d = 5; d <= 30; d += 5) await cdp("Input.dispatchTouchEvent", { type: "touchMove", touchPoints: [{ x: grip[0] + d, y: grip[1] }] });
  await cdp("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] }); await wait(200);
  ok("a force can be dragged", was !== await js(spot), was);
  await until("it is calculated again", `/Quick result/.test(document.getElementById("panel").innerText)`, 40);
  await js(`document.querySelector("details summary").click()`); await wait(200); await shot("phone-stress");
  await press("Save and run in full");
  await until("the full result is kept", `/^Result$/m.test(document.getElementById("panel").innerText)`, 60);
  ok("the agent hears of it", /set up the stress test "Test \d"/.test((await tool("open", {}))[0].text));
  // Back in the model: a face pulled by hand, and parts hidden.
  await press("Model"); await js(`document.querySelector('#views select').value="right";document.querySelector('#views select').onchange()`); await wait(300);
  const wide = await js("design3d.state.view.size[0]");
  await tap(...await at(0, [body[1][0], mid[1], body[0][2] + 4])); await press("Pull this face");
  await js(`(()=>{const s=document.querySelector('input[aria-label="Pull the face"]');s.value=2;s.onchange({target:s})})()`);
  await until("the pulled face is shown", `!document.querySelector("#picked button.main").disabled`);
  await shot("phone-pull"); await press("Keep");
  await until("and kept", `Math.abs(design3d.state.saved.size[0]-${wide}-2)<0.01`);
  ok("the agent hears of that too", /pulled out by 2 mm/.test((await tool("open", {}))[0].text));
  await press("Stress test"); await wait(300);
  ok("the test is now out of date", /has changed since this result/.test(await js("document.getElementById('panel').innerText")));
  await press("Model");
  if (await js("design3d.state.parts.length>1")) {
    await press("Only this"); await wait(100);
    const said = await js(`[...document.querySelectorAll("#views button")].find(b=>/hidden/.test(b.textContent)&&!b.hidden)?.textContent`), n = await js("design3d.state.parts.length");
    ok("the hidden parts are counted", said === `Show all (${n - 1} hidden)`, said); await press(said);
    ok("and shown again", await js("design3d.state.hidden.size===0"));
  }
  ok("no errors on the page", !errors.length, errors.join("; "));
} finally {
  browser?.kill(); server.stdin.end(); await wait(400);
  rmSync(home, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
}
process.exit();
