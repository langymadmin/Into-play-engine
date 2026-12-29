#!/usr/bin/env node
// A Commander game that outlives the engine: the board, and what Forge's own
// state text leaves out — the commander tax and commander damage.
//
//   node bridge/resume.mjs play   ws://localhost:8199/play   then kill the engine,
//   node bridge/resume.mjs resume ws://localhost:8199/play   start it again
//
// `play` prints what the resumed game must show; `resume` checks it (it is
// kept in bridge/saves/resume-test.json). Exits 1 when they differ.
import { readFileSync, writeFileSync, mkdirSync } from "node:fs";

const [mode, url = "ws://localhost:8199/play"] = process.argv.slice(2);
const KEPT = "bridge/saves/resume-test.json";
const last = {}, prompt = {}, buttons = {};
let question = null;
const ws = new WebSocket(url);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
// One answer to each prompt: the buttons are spent until they are sent again.
const send = (o) => { if (["ok", "cancel", "card"].includes(o.t)) buttons[o.player] = null; ws.send(JSON.stringify(o)); };
ws.addEventListener("message", (e) => {
  const m = JSON.parse(e.data);
  last[m.t] = m;
  if (m.t === "prompt") prompt[m.player] = m.text;
  if (m.t === "buttons") buttons[m.player] = m;
  if (["choose", "confirm"].includes(m.t) && !m.revealOnly) question = m;
  if (m.t === "answered") question = null;
});
await new Promise((r) => ws.addEventListener("open", r));
const board = async () => { last.board = null; send({ t: "board" }); for (let i = 0; i < 60 && !last.board; i++) await sleep(50); return last.board; };
const sum = (b) => {
  const me = b.seats[0], them = b.seats[1];
  return { turn: b.turn, casts: me.commanders?.map((c) => `${c.name} x${c.cast}`), damage: JSON.stringify((them.commanderDamage || []).map((d) => Object.values(d))),
    battlefield: me.battlefield.map((c) => c.name).sort().join(","), hand: me.hand.length, life: [me.life, them.life] };
};

if (mode === "play") {
  send({ t: "start", deck: [{ name: "Plains", count: 59 }], first: "me", deckName: "Hound", commanders: ["Isamaru, Hound of Konda"], opponents: ["Mark"] });
  const end = Date.now() + 40000;
  let struck = 0;
  while (Date.now() < end) {
    await sleep(150);
    if (last.through) { const q = last.through; last.through = null; send({ t: "choose", id: q.id, picked: (q.attackers || []).map((a) => ({ attacker: a.id, n: a.power })) }); continue; }
    if (last.blocks) { const q = last.blocks; last.blocks = null; send({ t: "choose", id: q.id, picked: [] }); continue; }
    if (question) { const q = question; question = null; send({ t: "choose", id: q.id, picked: [q.t === "confirm" ? 1 : 0] }); continue; }
    const p = prompt["Into Play"] || "", b = buttons["Into Play"];
    if (!b?.okEnabled && !b?.cancelEnabled) continue;
    const s = await board();
    if (buttons["Into Play"] !== b) continue; // it moved on while we looked
    const me = s?.seats?.[0];
    if (!me) { send({ t: "ok", player: "Into Play" }); continue; }
    if (struck && /^Priority/.test(p) && (s.seats[1].commanderDamage || []).length) break;
    if (/Pay Mana/.test(p)) { send({ t: b.okEnabled ? "ok" : "cancel", player: "Into Play" }); continue; }
    if (/attack/i.test(p) && b.cancel === "Alpha Strike" && b.cancelEnabled && !me.battlefield.some((c) => c.attacking)) { struck = 1; send({ t: "cancel", player: "Into Play" }); continue; }
    if (/^Priority/.test(p) && /Main phase, precombat/.test(p) && /Stack: Empty/.test(p) && s.turnPlayer === "Into Play") {
      const ids = new Set(last.playable?.ids || []);
      const land = me.hand.find((c) => ids.has(c.id));
      const dog = me.commanders?.find((c) => c.zone === "Command" && ids.has(c.id));
      if (land) { send({ t: "card", cardId: land.id, player: "Into Play" }); continue; }
      if (dog) { send({ t: "card", cardId: dog.id, player: "Into Play" }); continue; }
    }
    send({ t: "ok", player: "Into Play" });
  }
  await sleep(500);
  const was = sum(await board());
  mkdirSync("bridge/saves", { recursive: true });
  writeFileSync(KEPT, JSON.stringify(was));
  console.log("  before", JSON.stringify(was));
  if (!/x1/.test(String(was.casts)) || was.damage === "[]") { console.log("  FAIL the commander was not cast and did not connect"); process.exit(1); }
} else {
  for (let i = 0; i < 40 && !last.idle; i++) await sleep(50);
  if (!last.idle?.saved) { console.log("  FAIL no saved game was offered"); process.exit(1); }
  send({ t: "resume" });
  for (let i = 0; i < 100 && !(last.open && Object.keys(prompt).length); i++) await sleep(100);
  await sleep(1500);
  const was = JSON.parse(readFileSync(KEPT, "utf8")), now = sum(await board());
  console.log("  before", JSON.stringify(was));
  console.log("  after ", JSON.stringify(now));
  const bad = Object.keys(was).filter((k) => JSON.stringify(was[k]) !== JSON.stringify(now[k]));
  if (bad.length) { console.log(`  FAIL differs: ${bad.join(", ")}`); process.exit(1); }
  console.log("  the same game");
}
process.exit(0);
