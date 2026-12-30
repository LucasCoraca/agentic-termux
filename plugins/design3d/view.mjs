// Shown by the apps in their own window: prints the address of the pages and serves them until its input ends.
import { address } from "./lib/server.mjs";
import { stop } from "./lib/kernel.mjs";

process.stdout.write(await address(null, true) + "\n");
const end = () => { stop(); process.exit(0); };
process.stdin.on("end", end).on("error", end).resume();
