// The "Plan" tab: what the agent took for granted, and how far it is.
import { el } from "./tabs.js";

const amount = l => l.newtons ? `${l.newtons} N` : `${l.newton_metres} Nm`;
const HARM = { nothing: "nothing bad happens", damage: "something is damaged", injury: "somebody could be hurt" };
export const line = p => !p ? "" : p.now ? `Step ${p.now} of ${p.steps.length}: ${p.steps[p.now - 1].title}` : "All steps are done";
export function planPanel(panel, p) {
  const { plan } = p, group = (title, ...what) => what.length ? [el("h2", {}, title), ...what] : [], items = list => el("ul", {}, ...list.map(x => el("li", {}, x)));
  panel.replaceChildren(
    el("p", { class: "now" }, line(p)),
    el("div", { class: "stages", "aria-hidden": "true" }, ...p.stages.map((_, i) => { const mine = p.steps.filter(s => s.stage === i && !s.soft); return el("span", { class: mine.every(s => s.ok) ? "ok" : mine.some(s => s.n === p.now) ? "now" : "" }); })),
    ...(plan.purpose ? [el("p", {}, plan.purpose)] : []),
    ...(plan.guesses?.length ? group("Guessed", el("p", { class: "soft" }, "Say in the chat what is wrong."), items(plan.guesses)) : []),
    ...(plan.bought?.length ? group("Must fit", items(plan.bought.map(b => `${b.name}: ${b.size}${b.source === "guess" ? " (a guess)" : ""}`))) : []),
    ...(plan.loads?.length ? group("Loads", items(plan.loads.map(l => `${l.name}: ${amount(l)} ${l.toward}, from ${l.from}`)), el("p", { class: "soft" }, `If it breaks, ${HARM[plan.if_it_breaks]}.${plan.target ? ` It must hold ${plan.target} times these loads.` : ""}`)) : []),
    ...(plan.loosened?.length ? group("Made easier to pass", items(plan.loosened)) : []),
    ...p.stages.flatMap((name, i) => group(name, el("ul", { class: "steps" }, ...p.steps.filter(s => s.stage === i).map(s => el("li", { class: s.n === p.now ? "now" : s.skip ? "skip" : s.ok ? "ok" : "" }, s.title, el("span", { class: "said" }, s.skip ? " (not needed)" : s.ok ? " (done)" : ""))))))); }
