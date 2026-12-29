#!/usr/bin/env node
// New cards, from Forge into Into Play — without touching the engine you play
// on until the new one has been played by the robots.
//
//   node bridge/update.mjs look      is there anything new? (a second)
//   node bridge/update.mjs           fetch, merge, build, test, switch over
//   node bridge/update.mjs prepare   the same, stopping before the switch
//   node bridge/update.mjs install   switch over to what `prepare` made
//   node bridge/update.mjs again     build and test what is in the side folder as it
//                                    is - after a merge finished by hand
//   node bridge/update.mjs undo      back to the engine before the last update
//
// Forge publishes cards almost daily. Building it the usual way (Maven) takes
// 25 minutes; the four modules we need are plain Java and every library they
// use is already in engine/, so the compiler alone does it in seconds.
//
// The work happens in a second checkout beside this one (into-play-engine-next,
// branch "next"): the engine reads its card scripts straight from its folder,
// so a merge here would change the rules under a running game.
//
// It stops, saying why, when Forge changed something our own patches touch, or
// a test does not pass. That needs hands (Claude's), and nothing has changed
// for the engine you play on.
//
// Progress goes to bridge/logs/update.json too, for Start-Into-Play to show.
import { execFileSync, spawn } from "node:child_process";
import { cpSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, rmSync, writeFileSync, openSync, readSync, closeSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const MAIN = resolve(process.env.INTO_PLAY_ENGINE || join(dirname(fileURLToPath(import.meta.url)), ".."));
const NEXT = join(dirname(MAIN), "into-play-engine-next");
const LOGS = join(MAIN, "bridge", "logs");
const UPSTREAM = "https://github.com/Card-Forge/forge.git";
const MODULES = ["forge-core", "forge-game", "forge-ai", "forge-gui"];
const PORT = 8190;
const JAR = "forge-into-play.jar";
const mode = process.argv[2] || "all";
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

mkdirSync(LOGS, { recursive: true });
const started = Date.now();
function say(step, text, extra = {}) {
  console.log(`${String(Math.round((Date.now() - started) / 1000)).padStart(4)}s  ${text}`);
  writeFileSync(join(LOGS, "update.json"), JSON.stringify({ step, text, at: Date.now(), ...extra }));
}
class Stop extends Error { constructor(text, extra) { super(text); this.extra = extra; } }

const git = (dir, ...a) => execFileSync("git", ["-c", "core.safecrlf=false", ...a], { cwd: dir, encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], maxBuffer: 1 << 27 }).trim();
const tries = (f) => { try { return f(); } catch { return null; } };

// ------------------------------------------------------------------- java
/** ARM64 (0xAA64) or x64, read from the program itself. */
function machine(exe) {
  const f = openSync(exe, "r"); const b = Buffer.alloc(4096); readSync(f, b, 0, 4096, 0); closeSync(f);
  return b.readUInt16LE(b.readUInt32LE(60) + 4);
}
/** A JDK 17 or newer, the computer's own kind first: an emulated one is several times slower. */
function jdk() {
  const win = process.platform === "win32";
  if (!win) return process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin") : dirname(execFileSync("sh", ["-c", "command -v javac"], { encoding: "utf8" }).trim());
  const found = ["C:\\Program Files\\Microsoft", "C:\\Program Files\\Eclipse Adoptium", "C:\\Program Files\\Java"]
    .flatMap((d) => (existsSync(d) ? readdirSync(d).map((n) => join(d, n, "bin")) : []))
    .filter((b) => existsSync(join(b, "javac.exe")));
  if (!found.length) throw new Stop("No Java development kit found (winget install Microsoft.OpenJDK.21).");
  const arm = /ARM/i.test(process.env.PROCESSOR_IDENTIFIER || "");
  return found.find((b) => arm && machine(join(b, "java.exe")) === 0xaa64) || found[0];
}
const exe = (n) => (process.platform === "win32" ? `${n}.exe` : n);
const SEP = process.platform === "win32" ? ";" : ":";

function sources(dir) {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? sources(join(dir, e.name)) : e.name.endsWith(".java") ? [join(dir, e.name)] : []));
}
function compile(bin, out, classpath, files) {
  mkdirSync(out, { recursive: true });
  const q = (s) => `"${s.replace(/\\/g, "/")}"`;
  const list = join(NEXT, "build-local", "args.txt");
  writeFileSync(list, [`-cp ${q(classpath.join(SEP))}`, `-d ${q(out)}`, ...files.map(q)].join("\n"));
  try {
    execFileSync(join(bin, exe("javac")), ["-J-Xmx2g", "-nowarn", "-proc:none", "-encoding", "UTF-8", "--release", "17", `@${list}`], { cwd: NEXT, encoding: "utf8", stdio: "pipe", maxBuffer: 1 << 27 });
  } catch (e) {
    const errors = String(e.stderr || e.message).split("\n").filter((l) => /error:/.test(l));
    writeFileSync(join(LOGS, "update-errors.txt"), String(e.stderr || e.message));
    throw new Stop(`The new Forge does not fit our code yet (${errors.length} place${errors.length === 1 ? "" : "s"}): ${errors.slice(0, 3).map((l) => l.replace(/^.*[\\/]/, "").trim()).join("; ")}`, { needsHands: true });
  }
}

// ------------------------------------------------------------------ steps
function look() {
  if (tries(() => git(MAIN, "remote", "get-url", "upstream")) === null) git(MAIN, "remote", "add", "upstream", UPSTREAM);
  git(MAIN, "fetch", "-q", "upstream", "master");
  const behind = Number(git(MAIN, "rev-list", "--count", "into-play..upstream/master"));
  writeFileSync(join(LOGS, "update-looked.txt"), new Date().toISOString());
  const base = git(MAIN, "merge-base", "into-play", "upstream/master");
  const cards = git(MAIN, "diff", "--name-status", "--diff-filter=A", base, "upstream/master", "--", "forge-gui/res/cardsfolder").split("\n").filter(Boolean).length;
  return { behind, cards };
}

function merge() {
  say("merge", "Putting Forge's changes together with ours…");
  if (git(MAIN, "rev-parse", "--abbrev-ref", "HEAD") !== "into-play") throw new Stop("The engine folder is not on its usual branch (into-play).", { needsHands: true });
  if (git(MAIN, "status", "--porcelain", "--untracked-files=no")) throw new Stop("The engine folder has unsaved changes of its own.", { needsHands: true });
  if (existsSync(NEXT)) {
    if (git(NEXT, "status", "--porcelain", "--untracked-files=no")) throw new Stop(`${NEXT} has unsaved work in it.`, { needsHands: true });
    const mine = Number(git(NEXT, "rev-list", "--count", "--no-merges", "next", "^into-play", "^upstream/master"));
    if (mine) throw new Stop(`A merge finished by hand is waiting in ${NEXT}: "again" builds and tests it.`, { needsHands: true });
    git(NEXT, "checkout", "-q", "-B", "next", "into-play");
  } else {
    git(MAIN, "worktree", "prune");
    git(MAIN, "worktree", "add", "-q", "-B", "next", NEXT, "into-play");
  }
  try {
    git(NEXT, "merge", "-q", "--no-edit", "upstream/master");
  } catch {
    const files = git(NEXT, "diff", "--name-only", "--diff-filter=U").split("\n").filter(Boolean);
    git(NEXT, "merge", "--abort");
    throw new Stop(`Forge changed the same lines as we did in ${files.length} file${files.length === 1 ? "" : "s"}: ${files.map((f) => f.split("/").pop()).join(", ")}`, { needsHands: true, files });
  }
}

function build() {
  say("build", "Building it…");
  const bin = jdk();
  const out = join(NEXT, "build-local");
  rmSync(out, { recursive: true, force: true });
  mkdirSync(join(out, "engine"), { recursive: true });
  // Everything Forge uses, from the engine we have. A library Forge has only
  // just started to use would show as a missing package below.
  for (const f of readdirSync(join(MAIN, "engine"))) if (f.endsWith(".jar") && !f.startsWith("forge-")) cpSync(join(MAIN, "engine", f), join(out, "engine", f));
  const libs = readdirSync(join(out, "engine")).map((f) => join(out, "engine", f));
  const cls = join(out, "cls");
  compile(bin, cls, libs, MODULES.flatMap((m) => sources(join(NEXT, m, "src", "main", "java"))));
  for (const m of MODULES) { const r = join(NEXT, m, "src", "main", "resources"); if (existsSync(r)) cpSync(r, cls, { recursive: true }); }
  execFileSync(join(bin, exe("jar")), ["--create", "--file", join(out, "engine", JAR), "-C", cls, "."], { stdio: "pipe" });
  compile(bin, join(out, "engine"), [join(out, "engine", JAR), ...libs], sources(join(NEXT, "bridge", "src")));
  return bin;
}

/** One engine from the new build; {code, stop}. */
async function engine(bin, port, name) {
  const log = join(LOGS, `update-${name}.log`);
  const fd = openSync(log, "w");
  const dir = join(NEXT, "build-local", "engine");
  const p = spawn(join(bin, exe("java")), ["-Xmx1500m", "-cp", [join(dir, "*"), dir].join(SEP), "forge.intoplay.BridgeMain", "forge-gui/res", String(port)], { cwd: NEXT, stdio: ["ignore", fd, fd], windowsHide: true });
  const read = () => readFileSync(log, "utf8");
  for (let i = 0; i < 180 && !/bridge listening/.test(read()); i++) { if (p.exitCode !== null) break; await sleep(500); }
  if (!/bridge listening/.test(read())) { p.kill(); throw new Stop(`The new engine does not start (see bridge/logs/update-${name}.log).`, { needsHands: true }); }
  return { code: /code (\d{4})/.exec(read())?.[1], read, stop: () => new Promise((r) => { p.once("exit", r); p.kill(); setTimeout(r, 4000); }) };
}
function robot(args) {
  return new Promise((r) => {
    let out = "";
    const p = spawn(process.execPath, args, { cwd: NEXT, windowsHide: true });
    p.stdout.on("data", (d) => { out += d; }); p.stderr.on("data", (d) => { out += d; });
    p.on("exit", (code) => r({ ok: code === 0, out }));
  });
}

async function test(bin) {
  say("test", "The robots are playing on it: two tablets, and against paper cards…");
  const saves = join(NEXT, "bridge", "saves");
  const runs = {
    "two tablets": async () => {
      const e = await engine(bin, PORT, "tablets");
      const r = await robot(["bridge/two-tablets.mjs", `ws://localhost:${PORT}/play`, "50", "--code", e.code]);
      await e.stop(); return { ...r, tripped: /tripped/.test(e.read()) };
    },
    "paper cards": async () => {
      const e = await engine(bin, PORT + 1, "paper");
      const r = await robot(["bridge/bolt-client.mjs", `ws://localhost:${PORT + 1}/play`, "50"]);
      await e.stop(); return { ...r, tripped: /tripped/.test(e.read()) };
    },
    "a game resumed": async () => {
      let e = await engine(bin, PORT + 2, "resume");
      const a = await robot(["bridge/resume.mjs", "play", `ws://localhost:${PORT + 2}/play`]);
      await e.stop();
      if (!a.ok) return a;
      e = await engine(bin, PORT + 2, "resume");
      const b = await robot(["bridge/resume.mjs", "resume", `ws://localhost:${PORT + 2}/play`]);
      await e.stop(); return b;
    },
  };
  const results = await Promise.all(Object.entries(runs).map(async ([name, run]) => ({ name, ...(await run()) })));
  rmSync(saves, { recursive: true, force: true });
  writeFileSync(join(LOGS, "update-tests.txt"), results.map((r) => `=== ${r.name}: ${r.ok && !r.tripped ? "held" : "FAILED"}\n${r.out}`).join("\n"));
  const bad = results.filter((r) => !r.ok || r.tripped);
  results.forEach((r) => console.log(`       ${r.ok && !r.tripped ? "held  " : "FAILED"}  ${r.name}`));
  if (bad.length) throw new Stop(`The new engine does not play right yet: ${bad.map((r) => r.name).join(", ")} (see bridge/logs/update-tests.txt).`, { needsHands: true });
}

async function inUse() {
  try { return (await fetch("http://localhost:8099/engine.json", { signal: AbortSignal.timeout(1500) })).ok; } catch { return false; }
}

const READY = join(LOGS, "update-ready.json");
async function install() {
  const made = tries(() => JSON.parse(readFileSync(READY, "utf8")));
  const from = join(NEXT, "build-local", "engine");
  if (!made || !existsSync(join(from, JAR))) throw new Stop("There is no update ready to install.");
  if (git(NEXT, "rev-parse", "HEAD") !== made.commit) throw new Stop("What was tested is not what is there now: prepare it again.", { needsHands: true });
  if (await inUse()) throw new Stop("Into Play is running. Stop it first (the Stop Into Play icon).");
  say("install", "Switching over…");
  const was = git(MAIN, "rev-parse", "HEAD");
  git(MAIN, "merge", "-q", "--ff-only", made.commit);
  // The engine we had, whole, for `undo`.
  const old = join(MAIN, "engine-previous");
  rmSync(old, { recursive: true, force: true });
  mkdirSync(old);
  renameSync(join(MAIN, "engine"), join(old, "engine"));
  if (existsSync(join(MAIN, "engine-override"))) renameSync(join(MAIN, "engine-override"), join(old, "engine-override"));
  writeFileSync(join(old, "commit.txt"), was);
  cpSync(from, join(MAIN, "engine"), { recursive: true });
  rmSync(READY, { force: true });
  const pushed = tries(() => { git(MAIN, "push", "-q", "origin", "into-play"); return true; });
  say("done", `Installed: ${made.cards} new cards.${pushed ? "" : " (Not uploaded to GitHub; the next push will.)"}`, { done: true });
}

async function undo() {
  const old = join(MAIN, "engine-previous");
  if (!existsSync(join(old, "commit.txt"))) throw new Stop("There is no earlier engine to go back to.");
  if (await inUse()) throw new Stop("Into Play is running. Stop it first (the Stop Into Play icon).");
  if (git(MAIN, "status", "--porcelain", "--untracked-files=no")) throw new Stop("The engine folder has unsaved changes of its own.", { needsHands: true });
  // The folder goes back to the old state as it stands; the branch stays where
  // it is, so nothing made since is lost.
  git(MAIN, "switch", "-q", "--detach", readFileSync(join(old, "commit.txt"), "utf8").trim());
  const now = join(MAIN, "engine-undone");
  rmSync(now, { recursive: true, force: true });
  renameSync(join(MAIN, "engine"), now);
  renameSync(join(old, "engine"), join(MAIN, "engine"));
  if (existsSync(join(old, "engine-override"))) renameSync(join(old, "engine-override"), join(MAIN, "engine-override"));
  rmSync(old, { recursive: true, force: true });
  say("done", "Back to the engine from before the update. Tell Claude what went wrong before updating again.", { done: true });
}

try {
  if (mode === "undo") await undo();
  else if (mode === "install") await install();
  else {
    say("look", "Looking for new cards…");
    const { behind, cards } = look();
    if (!behind) say("done", "Nothing new.", { done: true, behind: 0 });
    else if (mode === "look") say("done", `${cards} new cards (${behind} changes in Forge).`, { done: true, behind, cards });
    else {
      if (mode !== "again") merge();
      else if (git(NEXT, "status", "--porcelain", "--untracked-files=no")) throw new Stop(`${NEXT} has unsaved work in it.`, { needsHands: true });
      const bin = build();
      await test(bin);
      writeFileSync(READY, JSON.stringify({ commit: git(NEXT, "rev-parse", "HEAD"), cards, at: Date.now() }));
      if (mode === "prepare" || mode === "again") say("ready", `Ready to install: ${cards} new cards.`, { done: true, ready: true, cards });
      else await install();
    }
  }
} catch (e) {
  say("stopped", e instanceof Stop ? e.message : `Stopped: ${e.message.split("\n")[0]}`, { done: true, failed: true, ...(e.extra || {}) });
  if (!(e instanceof Stop)) writeFileSync(join(LOGS, "update-errors.txt"), String(e.stack));
  process.exit(1);
}
