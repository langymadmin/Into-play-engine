// Robots that play whole games on the real screen of a phone, by looking and tapping, and write
// down what goes wrong: crashes, a game that stands still, cards lit and then refused, choices
// given as names, things under other things, mana that is not counted, a wrong picture.
//
//   node sim.mjs --port 8171 --decks decks.json --mode paper|versus --out dir
//        [--opponents 3] [--pick 0,1,2] [--games 40] [--par 3] [--minutes 4] [--turns 14] [--seed 1]
//
// The engine on that port must serve an app built with VITE_ROBOT=1. Paper: the robot plays the
// deck and also says what the cardboard opponent does ("Effect"). Versus: two screens, two decks.
// Card pictures are kept in <out>/../cards, and nothing but Scryfall is asked for anything.
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync, appendFileSync, mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
const arg = (n, d) => { const i = process.argv.indexOf(`--${n}`); return i < 0 ? d : process.argv[i + 1]; };
const port = +arg("port", 8171), mode = arg("mode", "paper"), out = arg("out", "out"), par = +arg("par", 3), minutes = +arg("minutes", 4), turns = +arg("turns", 14), W = +arg("w", 412), H = +arg("h", 915);
const all = JSON.parse(readFileSync(arg("decks", "decks.json"))), pick = arg("pick") ? arg("pick").split(",").map(Number) : all.map((_, i) => i), games = Math.min(+arg("games", 999), mode === "paper" ? pick.length : Math.floor(pick.length / 2) || 1);
const others = ["Left", "Across", "Right"].slice(0, +arg("opponents", 0)); // paper cards: a table of Commander
const wait = (ms) => new Promise((r) => setTimeout(r, ms)), eyes = readFileSync(new URL("./eyes.js", import.meta.url), "utf8"), cardsDir = join(out, "..", "cards");
mkdirSync(out, { recursive: true }); mkdirSync(cardsDir, { recursive: true });
const rng = (a) => () => { a |= 0; a = (a + 0x6d2b79f5) | 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };

// ---- a browser, spoken to directly
const exe = ["C:/Program Files/Google/Chrome/Application/chrome.exe", "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe"].find(existsSync);
const browser = spawn(exe, ["--headless=new", "--remote-debugging-port=0", `--user-data-dir=${mkdtempSync(join(tmpdir(), "ipsim-"))}`, "--no-first-run", "--mute-audio", "--disable-background-timer-throttling", "--disable-backgrounding-occluded-windows", "--disable-renderer-backgrounding", "--disable-extensions", "about:blank"], { stdio: ["ignore", "ignore", "pipe"] });
const wsUrl = await new Promise((ok, no) => { let s = ""; browser.stderr.on("data", (d) => { s += d; const m = /ws:\/\/\S+/.exec(s); if (m) ok(m[0]); }); setTimeout(() => no(new Error(`no browser: ${s}`)), 20000); });
const cdp = new WebSocket(wsUrl), waiting = new Map(), hears = new Map(); let nr = 0;
await new Promise((r) => { cdp.onopen = r; });
cdp.onmessage = (e) => { const m = JSON.parse(e.data); if (m.id) { const w = waiting.get(m.id); waiting.delete(m.id); if (m.error) w?.no(new Error(m.error.message)); else w?.ok(m.result); } else hears.get(m.sessionId)?.(m); };
const call = (method, params = {}, sessionId) => new Promise((ok, no) => { const id = ++nr; waiting.set(id, { ok, no }); cdp.send(JSON.stringify({ id, method, params, sessionId })); setTimeout(() => { if (waiting.delete(id)) no(new Error(`${method}: no answer`)); }, 20000); });

// ---- card pictures and names: each asked for once, kept, and one after the other
let line = Promise.resolve();
async function kept(rq) {
  const key = createHash("sha1").update(rq.url + (rq.postData || "")).digest("hex"), f = join(cardsDir, key);
  if (existsSync(f)) return { type: readFileSync(`${f}.t`, "utf8"), body: readFileSync(f) };
  const ask = async () => { const r = await fetch(rq.url, { method: rq.method, body: rq.postData, headers: { accept: "*/*", "user-agent": "card-table-test/1.0", ...(rq.postData ? { "content-type": "application/json" } : {}) }, signal: AbortSignal.timeout(15000) }); if (!r.ok) throw new Error(r.status); return { type: r.headers.get("content-type") || "", body: Buffer.from(await r.arrayBuffer()) }; };
  const api = /\/\/api\./.test(rq.url), got = api ? await (line = line.catch(() => {}).then(() => wait(110)).then(ask)) : await ask();
  writeFileSync(f, got.body); writeFileSync(`${f}.t`, got.type);
  return got;
}

const faults = new Map(); // one line per kind of fault, with how often and where first
let shots = 0;
async function screen(name, log) {
  const { browserContextId } = await call("Target.createBrowserContext"), { targetId } = await call("Target.createTarget", { url: "about:blank", browserContextId }), { sessionId } = await call("Target.attachToTarget", { targetId, flatten: true });
  const on = (m, p) => call(m, p, sessionId), s = { name, errors: [] };
  hears.set(sessionId, async (m) => {
    if (m.method === "Runtime.exceptionThrown") { const d = m.params.exceptionDetails; s.errors.push(`${d.exception?.description || d.text}`.split("\n").slice(0, 2).join(" ").slice(0, 260)); }
    if (m.method === "Fetch.requestPaused") {
      const { requestId, request } = m.params;
      try {
        if (!/scryfall/.test(request.url)) throw new Error("not for robots");
        if (request.method === "OPTIONS") { await on("Fetch.fulfillRequest", { requestId, responseCode: 204, responseHeaders: [{ name: "access-control-allow-origin", value: "*" }, { name: "access-control-allow-headers", value: "*" }] }); return; }
        const g = await kept(request);
        await on("Fetch.fulfillRequest", { requestId, responseCode: 200, responseHeaders: [{ name: "content-type", value: g.type }, { name: "access-control-allow-origin", value: "*" }], body: g.body.toString("base64") });
      } catch { on("Fetch.failRequest", { requestId, errorReason: "Failed" }).catch(() => {}); }
    }
  });
  await on("Runtime.enable"); await on("Page.enable");
  await on("Fetch.enable", { patterns: [{ urlPattern: "https://*" }] });
  await on("Emulation.setDeviceMetricsOverride", { width: W, height: H, deviceScaleFactor: 1, mobile: false });
  await on("Page.addScriptToEvaluateOnNewDocument", { source: eyes });
  s.js = async (x) => { const r = await on("Runtime.evaluate", { expression: x, returnByValue: true, awaitPromise: true }); if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || "js"); return r.result.value; };
  s.look = () => s.js("window.__robot ? window.__robot.look() : { none: true }");
  s.tap = async (p, why) => { if (!p) return; const [x, y] = p; log(`${name} tap ${Math.round(x)},${Math.round(y)} ${why}`); await on("Input.dispatchMouseEvent", { type: "mousePressed", x, y, button: "left", clickCount: 1 }); await wait(40); await on("Input.dispatchMouseEvent", { type: "mouseReleased", x, y, button: "left", clickCount: 1 }); };
  s.wheel = () => on("Input.dispatchMouseEvent", { type: "mouseWheel", x: W / 2, y: H * 0.5, deltaX: 0, deltaY: 420 }).catch(() => {});
  s.type = (t) => on("Input.insertText", { text: t });
  s.go = (u) => on("Page.navigate", { url: u });
  s.shot = async (f) => { const r = await on("Page.captureScreenshot", { format: "jpeg", quality: 55 }); writeFileSync(f, Buffer.from(r.data, "base64")); };
  s.close = () => call("Target.disposeBrowserContext", { browserContextId }).catch(() => {});
  return s;
}

const text = (d) => [`Name: ${d.name}`, ...(d.commanders.length ? ["Commander", ...d.commanders.map((c) => `1 ${c}`), "", "Deck"] : []), ...d.cards.map((c) => `${c.count} ${c.name}`)].join("\n");
async function sit(s, d, extra, at = "") {
  await s.go(`http://localhost:${port}/?ui=3`); await wait(1200);
  const base = { cards: d.cards, side: d.side };
  await s.js(`localStorage.setItem("ip3.playing", ${JSON.stringify(JSON.stringify({ id: "", name: d.name, format: null, cards: d.cards, commanders: d.commanders, side: d.side, base, lines: {} }))}); localStorage.setItem("ip3.start", ${JSON.stringify(JSON.stringify({ text: text(d), first: "toss", opponents: [], duel: /duel/i.test(d.format), autostart: true, ...extra }))}); localStorage.setItem("ip3.handSaid", "here"); 1`);
  await s.go(`http://localhost:${port}/?ui=3${at}`); await wait(1500);
}

// ---- one robot
const NEVER = /^[−+-]\d+ life|phantom: |leave|concede|report|new game|rematch|full screen|sign in|talk|language|italiano|español|send|my games|home|phone|resume/i;
function player(s, d, rand, say, seen) {
  // Piles and cards that only look: one look, then away.
  const any = (l) => l[Math.floor(rand() * l.length)];
  let last = "", same = 0, since = Date.now(), tried = new Map(), steps = 0, note = null, mana = null, moments = new Map(), lastLit = null, over = { title: "", n: 0 }, lastTurn = 0, sided = false, paying = null, late = null;
  const fault = async (kind, what, more = "") => say(s, kind, what, more);
  return async () => {
    const o = await s.look().catch(() => null); steps++;
    if (!o) return "wait";
    for (const e of s.errors.splice(0)) if (!/Failed to fetch|NetworkError|Load failed|not for robots|ResizeObserver|firebase|auth\//i.test(e)) await fault("error in the page", e);
    if (o.crash) { await fault("the screen broke", o.text || ""); return "end"; }
    if (o.none || o.lobby || o.idle) return "wait";
    if (o.fatal) { await fault("the engine stopped", String(o.fatal).slice(0, 200)); return "end"; }
    if (o.gameOver || o.turn > turns) return "end";
    if (!sided && d.side.length && o.sent.length && (sided = true) && !o.sent.at(-1).side) await fault("the sideboard never reached the engine", "", "Karn and the wishes find nothing");
    if (o.turn !== lastTurn) { lastTurn = o.turn; tried.clear(); }
    for (const l of o.tell || []) if (/could not|exception|null object|engine/i.test(l)) await fault("the engine could not do it", l.replace(/\d+/g, "#").slice(0, 200));
    // A note of cards milled or exiled is there for seconds, not for good.
    if (o.notes.length) { if (note?.t !== o.notes[0]) note = { t: o.notes[0], at: Date.now() }; else if (Date.now() - note.at > 14000) { await fault("a note of cards never leaves", o.notes[0].replace(/\d+/g, "#")); return "end"; } } else note = null;
    // Mana: a land tapped for it has to show.
    if (mana && Date.now() - mana.at > 1300) { const c = o.field.find((x) => x.id === mana.id); if (c?.tapped && !mana.asked && !o.stack.length && !o.ask?.pay && !o.question && !o.over && o.step === mana.step && o.pips <= mana.pips && o.pool <= mana.pool) await fault("a land was tapped and no mana shows", c.name, `shown ${o.pips}, in the pool ${o.pool}`); mana = null; }
    // Lit, tapped, and then "nothing it can do".
    for (const r of o.refused) if (lastLit?.id === r.id && Date.now() - lastLit.at < 4000) await fault("lit as playable, then refused", lastLit.name);
    if (steps % 12 === 0) { for (const b of await s.js("window.__robot.pictures()").catch(() => [])) await fault("a wrong picture on the board", b); if (!o.over && !o.question && o.mine) { await wait(400); const un = await s.js("window.__robot.reach()").catch(() => []); await wait(500); const still = un.length ? await s.js("window.__robot.reach()").catch(() => []) : []; const hid = [...new Set(un.filter((x) => still.includes(x)))].map((u) => u.replace(/\d+/g, "#").slice(0, 30)); if (hid.length) await fault("cannot be touched", hid.length > 3 ? `${hid.slice(0, 3).join(", ")} and ${hid.length - 3} more` : hid.join(", "), `while: ${(o.ask?.text || "").split("\n").pop().slice(0, 80)}`); } }
    // The same moment again (after taking back): the same things can be played.
    if (o.mine && !o.over && !o.select && !o.question && !o.stack.length && /^Priority/.test(o.ask?.text || "")) { await wait(0); const names = [...o.hand, ...o.field].filter((c) => o.playable.includes(c.id)).map((c) => c.name).sort().join(", "), was = moments.get(o.fp); if (was == null) moments.set(o.fp, { names, steps }); else if (was.names !== names && steps - was.steps > 2) { const miss = was.names.split(", ").filter((n) => !names.split(", ").includes(n)); if (miss.length && late === o.fp) await fault("the same moment, but this can no longer be played", miss.join(", "), "after taking back"); late = late === o.fp ? null : o.fp; } }
    // Choices.
    if (o.over || o.select || o.question) {
      const cards = [...(o.select?.cards || []).map((c) => c.name), ...(o.question?.options || []).filter((x) => x.cardId).map((x) => String(x.label).replace(/ \(\d+\)$/, ""))], bare = [...(o.over?.acts || []).filter((a) => a.bare), ...(o.over ? [] : o.loose)].filter((a) => cards.includes(a.w)).filter(() => !o.loose.some((b) => /their card on the table|name it/i.test(b.w)));
      if (bare.length > 1) await fault("cards to choose from, given as names", (o.question?.title || o.ask?.text || "").split("\n").filter(Boolean).pop()?.replace(/\d+/g, "#").slice(0, 120) || "", bare.map((b) => b.w).slice(0, 4).join(", "));
      const kind = `${o.over?.kind || "on the board"} ${o.question?.kind || ""}`.trim(), head = (o.question?.title || o.ask?.text?.split("\n").filter(Boolean).pop() || o.over?.title || "").replace(/["“].*?["”]|\d+/g, "#").slice(0, 60), key = `${kind}|${head}`;
      if (!seen.has(key)) { seen.set(key, 0); await wait(500); const f = `q${String(++shots).padStart(3, "0")}.jpg`; await s.shot(join(out, f)).catch(() => {}); appendFileSync(join(out, "questions.txt"), `${f}\t${key}\t${d.name}\n`); }
      seen.set(key, seen.get(key) + 1);
    }
    // Standing still?
    if (o.now !== last) { last = o.now; same = 0; since = Date.now(); } else same++;
    if (!o.mine && !o.over && !o.question) return Date.now() - since > 75000 ? "idle" : "wait";
    if (same > 30 && Date.now() - since > 25000) { await fault("the game stands still", `${o.over?.kind || ""} ${(o.question?.title || o.ask?.text || "").replace(/\d+/g, "#").slice(0, 110)}`, `ring: ${o.ring.says}`); return "end"; }

    // ---- what to do
    if (o.over && same > 8 && same % 6 === 0) await s.wheel();
    if (o.over) {
      const t = o.over.title.slice(0, 30); over = over.title === t ? { title: t, n: over.n + 1 } : { title: t, n: 0 };
      const can = o.over.acts.filter((a) => a.p && !NEVER.test(a.w)), done = can.filter((a) => /^(done|ok|take|choose|confirm|cast|to hand|ready|yes|keep|seen it|that's all|continue)\b|chosen/i.test(a.w) && !/needed/.test(a.w)), back = can.filter((a) => /^(cancel|back|none|no\b|close|✕|×|not now|later)/i.test(a.w)), rest = can.filter((a) => !done.includes(a) && !back.includes(a));
      // A name to type (Petrified Hamlet, Cavern of Souls): one that is sure to be there.
      if (o.over.field?.p && !o.over.field.v && same < 20 && !/search library/i.test(o.over.title)) { await s.tap(o.over.field.p, "the name field"); await s.type(/land/i.test(o.question?.title || "") ? "Swamp" : /type/i.test(o.question?.title || "") ? "Human" : "Opt"); return 900; }
      // A card being read: a tap beside it puts it away.
      if (o.over.acts.some((a) => /^rotate for/i.test(a.w))) { await s.tap(W > H ? [12, H / 2] : [W / 2, H - 12], "put the card away"); return 500; }
      if (/'s life$|^your life/i.test(o.over.title)) { await s.tap([W / 2, H * 0.45], "close the life buttons"); return 400; }
      if (/^(their|your) (lands|graveyard|exile|library|command)/i.test(o.over.title)) { const x = o.over.acts.find((a) => /^(close|✕|×)/i.test(a.w) && a.p); await s.tap(x?.p || [W / 2, H - 12], "close the pile"); return 400; }
      if (!can.length) { if (same > 6) { const nowhere = o.over.acts.filter((a) => !a.p).map((a) => a.w).slice(0, 3); if (o.over.acts.length) await fault("a question whose answers cannot be touched", `${o.over.kind} ${t}`, nowhere.join(", ")); } return "wait"; }
      const r = rand(), a = done.length && r < 0.4 + over.n * 0.08 ? any(done) : rest.length && (r < 0.93 || !back.length) && over.n < 24 ? any(rest) : any(back.length ? back : can);
      await s.tap(a.p, `[${t}] ${a.w}`); return 260;
    }
    const show = o.loose.find((b) => /^show my hand here$/i.test(b.w)); if (show) { await s.tap(show.p, show.w); return 900; }
    if (o.pad) { await s.tap([W / 2, H * 0.4], "close the life buttons"); return 400; }
    const button = (w) => w && o.loose.find((b) => b.w === w);
    if (o.pick && o.select === null ? true : o.pick) {
      const ids = o.select?.cards.map((c) => c.id) || o.hand.map((c) => c.id), c = any(ids), at = await s.js(`window.__robot.card(${c})`), go = o.loose.find((b) => /^(done|discard|to bottom)$/i.test(b.w));
      if (go && rand() < 0.5) { await s.tap(go.p, go.w); return 400; }
      if (at?.p) await s.tap(at.p, "a card of the hand"); else if (same > 8) await fault("cannot be touched", "a card of the hand, asked for"); return 260;
    }
    if (o.select) {
      const spell = o.select.stack?.length && o.loose.filter((b) => o.stack.includes(b.w)); if (spell?.length) { await s.tap(any(spell).p, "that spell"); return 500; }
      const left = o.select.cards.filter((c) => !o.lit.includes(c.id)), named = o.loose.filter((b) => o.select.cards.some((c) => c.name === b.w) || /^(their card|opponent|player|phantom|you$|me$|a player|a creature|a permanent|confirm|done|ok)/i.test(b.w));
      if (o.ask?.okOn && (o.lit.length >= Math.max(1, o.select.min) || rand() < 0.15) && o.ring.next) { await s.tap(o.ring.next, `ring: ${o.ring.says}`); return 500; }
      if (left.length && rand() < 0.8) { const c = any(left), at = await s.js(`window.__robot.card(${c.id})`); if (at?.p) { await s.tap(at.p, `aim at ${c.name}`); return 450; } }
      if (named.length) { const b = any(named); await s.tap(b.p, b.w); return 450; }
      const life = await s.js(`(() => { const l = [...document.querySelectorAll("[data-life]")]; for (const e of l) { const p = window.__robot.point('[data-life="' + e.dataset.life + '"]'); if (p && Math.random() < .6) return p; } return null; })()`);
      if (life && (o.versus || !o.select.cards.length) && rand() < 0.5) { await s.tap(life, "a player"); return 450; }
      if (same > 5 && o.ring.alt) { await s.tap(o.ring.alt, `ring side: ${o.ring.altSays}`); return 500; }
      if (same > 9) { const c = button(o.ask?.cancel); if (c) { await s.tap(c.p, c.w); return 500; } }
      return 300;
    }
    const big = [button(o.ask?.ok), button(o.ask?.cancel)].filter(Boolean);
    if (big.length) { const keep = o.loose.find((b) => /^(keep|play)$/i.test(b.w)); const b = keep && rand() < 0.85 ? keep : any(big); await s.tap(b.p, b.w); return 700; }
    const seenIt = o.loose.find((b) => /^seen it$/i.test(b.w)); if (seenIt && rand() < 0.8) { await s.tap(seenIt.p, seenIt.w); return 400; }
    const extra = o.loose.filter((b) => /^(done|seen it|✕|×|close|dismiss)/i.test(b.w) && !NEVER.test(b.w));
    if (extra.length && rand() < 0.5) { await s.tap(any(extra).p, "put away"); return 300; }
    // Not enough to pay with: given up, as a player would.
    if (o.ask?.pay || /pay mana cost/i.test(o.ask?.text || "")) { const k = `${o.turn}${o.step}${o.ask.text.slice(0, 30)}`; paying = paying?.k === k ? { k, n: paying.n + 1 } : { k, n: 0 }; if (paying.n > 14 && o.ring.alt) { await s.tap(o.ring.alt, `ring side: ${o.ring.altSays}`); return 700; } }
    if (o.ask?.pay) { if (rand() < 0.75 && o.ask.okOn && o.ring.next) { await s.tap(o.ring.next, "pay"); return 600; } const l = any(o.playable.length ? o.playable : o.lit); const at = l && await s.js(`window.__robot.card(${l})`); if (at?.p) { await s.tap(at.p, "pay with this"); return 450; } if (same > 10 && o.ring.alt) await s.tap(o.ring.alt, "stop paying"); else if (o.ring.next) await s.tap(o.ring.next, "pay"); return 600; }
    if (/hold/i.test(o.ring.altSays || "") && rand() < 0.15) { await s.tap(o.ring.alt, "hold"); return 400; }
    if (/attack with all/i.test(o.ring.altSays || "") && rand() < 0.75) { await s.tap(o.ring.alt, "attack with all"); return 600; }
    const all2 = o.loose.find((b) => /^attack with all$/i.test(b.w)); if (all2 && rand() < 0.7) { await s.tap(all2.p, all2.w); return 600; }
    if (!o.versus && !/declare/i.test(o.step || "") && rand() < 0.06) { const e = o.loose.find((b) => /^(effect|their effect…)$/i.test(b.w)); if (e) { await s.tap(e.p, "their effect"); return 500; } }
    if (o.rewind > 0 && !o.stack.length && rand() < 0.03) { const e = o.loose.find((b) => /take back/i.test(b.w)); if (e) { await s.tap(e.p, e.w); return 1500; } }
    const mine = o.whose === o.me, can = [...o.hand.map((c) => ({ ...c, hand: true })), ...o.field].filter((c) => o.playable.includes(c.id) && (tried.get(c.id) || 0) < (c.hand ? 2 : 1)), land = can.find((c) => c.hand && /land/i.test(c.types || ""));
    const want = mine && land ? land : can.length && rand() < (mine ? 0.85 : 0.25) ? any(can.filter((c) => c.hand).length && rand() < 0.75 ? can.filter((c) => c.hand) : can) : rand() < 0.07 && mine && !o.stack.length ? any(o.field.filter((c) => /land/i.test(c.types || "") && !c.tapped).concat([null])) : null;
    if (want) {
      tried.set(want.id, (tried.get(want.id) || 0) + 1);
      const at = await s.js(`window.__robot.card(${want.id})`);
      if (at?.p) {
        if (!want.hand && want.makes && /land/i.test(want.types || "") && !want.tapped) mana = { id: want.id, at: Date.now(), pips: o.pips, pool: o.pool, step: o.step };
        if (o.playable.includes(want.id)) lastLit = { ...want, at: Date.now() };
        await s.tap(at.p, `${want.hand ? "hand" : "table"}: ${want.name}`);
        if (want.hand) { await wait(380); const p = await s.js(`window.__robot.point("[data-hand-says] button")`); if (p) await s.tap(p, `play ${want.name}`); }
        return 650;
      }
      if (at?.covered && want.hand) await fault("cannot be touched", "a card of the hand that can be played");
      return 200;
    }
    if (o.ring.next) { mana = null; await s.tap(o.ring.next, `ring: ${o.ring.says}`); return 420; }
    if (same > 12) await fault("the ring cannot be touched", o.ring.says);
    return 300;
  };
}

const started = Date.now(), summary = [];
async function game(n) {
  const rand = rng(+arg("seed", 1) * 1000 + n), log = [], put = (l) => { log.push(l); if (log.length > 400) log.shift(); }, seen = game.seen ||= new Map();
  const ds = mode === "paper" ? [all[pick[n]]] : [all[pick[2 * n]], all[pick[2 * n + 1]]], names = ds.map((d) => `${d.name} (${d.format})`).join(" vs ");
  const say = async (s, kind, what, more) => {
    const key = `${kind}: ${what}`, f = faults.get(key); put(`!! ${key}`);
    if (f) { f.n++; f.where.add(names); return; }
    const shot = `f${String(faults.size + 1).padStart(3, "0")}.jpg`; faults.set(key, { n: 1, where: new Set([names]), more, shot });
    await s.shot(join(out, shot)).catch(() => {});
    writeFileSync(join(out, shot.replace("jpg", "txt")), `${key}\n${more}\n${names}\n\n${log.slice(-40).join("\n")}\n`);
  };
  const ss = []; let end = "time", t = Date.now(), moved = 0;
  try {
    for (const i of ds.keys()) ss.push(await screen(ds.length > 1 ? "AB"[i] : "A", put));
    await sit(ss[0], ds[0], mode === "paper" ? { versus: false, ...(others.length ? { opponents: others, duel: false } : null) } : { versus: true, playerName: `Ann${n}`, open: false });
    if (ss[1]) {
      let room; for (let i = 0; i < 40 && !room?.code; i++) { await wait(400); room = (await ss[0].look().catch(() => null))?.room; }
      if (!room?.code) throw new Error("no room");
      await sit(ss[1], ds[1], { versus: true, playerName: `Bob${n}` }, `&room=${room.room}&code=${room.code}`);
    }
    let live = 0; for (let i = 0; i < 60 && !live; i++) { await wait(500); const o = await ss[0].look().catch(() => null); live = o && !o.none && !o.lobby && o.life != null; if (i === 20 && o?.none) put(JSON.stringify(o).slice(0, 200)); }
    if (!live) { await say(ss[0], "the game never began", mode, JSON.stringify(await ss[0].look().catch(() => ({}))).slice(0, 300)); throw new Error("never began"); }
    t = Date.now();
    const robots = ss.map((s, i) => player(s, ds[i], rand, say, seen));
    await Promise.race(robots.map(async (step) => { while (Date.now() - t < minutes * 60000) { const r = await step(); if (r === "end") { end = "over"; return; } if (r === "idle") { end = "nobody is asked"; await say(ss[0], "nobody is asked anything", mode, ""); return; } if (r !== "wait") moved++; await wait(r === "wait" ? 350 : r); } }));
  } catch (e) { end = `failed: ${e.message}`; }
  const o = ss[0] && await ss[0].look().catch(() => null);
  dead = /^failed/.test(end) || !moved ? dead + 1 : 0;
  summary.push(`${names}: ${end}, turn ${o?.turn ?? "?"}, ${moved} taps, ${Math.round((Date.now() - t) / 1000)} s`);
  writeFileSync(join(out, `game${String(n).padStart(2, "0")}.log`), `${names}\n${end}\n${log.join("\n")}\n`);
  // Given up, so that the engine can let go of the table.
  if (ss[0]) { await ss[0].js('window.__robot.ws?.send(JSON.stringify({ t: "concede" })); 1').catch(() => {}); await wait(400); }
  for (const s of ss) await s.close();
  report();
}
function report() {
  const l = [...faults].sort((a, b) => b[1].n - a[1].n).map(([k, f]) => `${f.shot}  ${f.n}x in ${f.where.size} games  ${k}${f.more ? `  (${f.more})` : ""}  e.g. ${[...f.where][0]}`);
  writeFileSync(join(out, "report.txt"), `${mode}, ${summary.length} games, ${Math.round((Date.now() - started) / 60000)} min, ${shots} different questions\n\n${l.join("\n")}\n\n${summary.join("\n")}\n`);
}
// Five games in a row that never begin: the engine is gone, and the rest would say nothing.
let dead = 0, next = 0;
await Promise.all(Array.from({ length: par }, async (_, i) => { await wait(i * 1500); while (next < games && dead < 5) await game(next++); }));
report(); console.log(readFileSync(join(out, "report.txt"), "utf8").slice(0, 6000));
browser.kill(); process.exit(0);
