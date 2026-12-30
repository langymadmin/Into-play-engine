#!/usr/bin/env node
// Many tables in one engine, played at the same time by robots.
//
// Each table has two players with a card of their own that nobody else in the
// building plays, so any name that turns up at another table is a leak. One
// more table plays against cardboard. While they all play:
//
//   - nothing said at a table names a card or a player of another one
//   - a wrong code, an unknown room and a phone with no table are turned away
//   - a stranger gets a table of their own, not somebody's game
//   - a device comes back to its own table by its secret alone, and nobody
//     comes to it without that or the code
//   - the second player comes back to the seat kept for them, and to a table
//     of their own once they have none
//   - taking back at one table moves that one only, and so does leaving
//   - when all tables are taken the next one is told so, and nobody loses theirs
//   - every table gets somewhere, and answers quickly
//
//   node bridge/many-tables.mjs [ws://localhost:8199/play] [tables] [seconds]
//
// Exits 1 with the reasons when something did not hold.

const args = process.argv.slice(2);
const url = args.find((a) => a.startsWith("ws")) || "ws://localhost:8199/play";
const [TABLES = 8, SECONDS = 35] = args.filter((a) => /^\d+$/.test(a)).map(Number);
const CARDS = [["Forest", "Grizzly Bears"], ["Mountain", "Goblin Piker"], ["Forest", "Runeclaw Bear"], ["Mountain", "Raging Goblin"], ["Forest", "Llanowar Elves"], ["Mountain", "Mons's Goblin Raiders"],
  ["Forest", "Trained Armodon"], ["Mountain", "Hill Giant"], ["Plains", "Glory Seeker"], ["Swamp", "Walking Corpse"], ["Plains", "Savannah Lions"], ["Swamp", "Scathe Zombies"], ["Plains", "Silvercoat Lion"], ["Island", "Coral Merfolk"],
  ["Plains", "Soul Warden"], ["Island", "Merfolk of the Pearl Trident"], ["Forest", "Centaur Courser"], ["Mountain", "Canyon Minotaur"], ["Forest", "Elvish Mystic"], ["Mountain", "Jackal Pup"], ["Plains", "Elite Vanguard"], ["Swamp", "Bog Imp"], ["Island", "Wind Drake"], ["Island", "Fugitive Wizard"]];
if (TABLES * 2 > CARDS.length) throw new Error(`at most ${CARDS.length / 2} tables`);

const LETTER = "ABCDEFGHIJKL";
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const until = async (cond, ms = 8000) => { const end = Date.now() + ms; while (Date.now() < end) { if (cond()) return true; await sleep(30); } return Boolean(cond()); };
const t0 = Date.now(), fails = [];
const fail = (s) => { fails.push(s); console.log(`  FAIL    ${s}`); };
const ok = (yes, s) => (yes ? console.log(`  ok      ${s}`) : fail(s));
const log = (...a) => console.log(`  ${((Date.now() - t0) / 1000).toFixed(1).padStart(5)}s`, ...a);
const run = Math.random().toString(16).slice(2, 10);
const secret = (who) => `robot-${run}-${who}`.padEnd(20, "x");
const deck = ([land, card]) => [{ name: land, count: 24 }, { name: card, count: 36 }];
const health = async () => (await fetch(`${url.replace(/^ws/, "http").replace(/\/play.*/, "")}/health.json`)).json();

class Screen {
  constructor(who, query = {}) { Object.assign(this, { who, query, last: {}, seen: 0, heard: "", waits: [] }); }
  async open() {
    this.ws = new WebSocket(`${url}?${new URLSearchParams(this.query)}`);
    this.ws.addEventListener("message", (e) => this.on(String(e.data)));
    await new Promise((r, j) => { this.ws.addEventListener("open", r); this.ws.addEventListener("error", () => j(new Error(`${this.who} could not connect`))); });
    return this;
  }
  send(o) { if (this.ws.readyState === 1) this.ws.send(JSON.stringify(o)); }
  close() { this.ws.close(); return sleep(150); }
  on(raw) {
    const m = JSON.parse(raw);
    this.seen += 1;
    if (this.asked && m.t === "board") { this.waits.push(Date.now() - this.asked); this.asked = 0; }
    if (this.foreign) for (const n of this.foreign) if (raw.includes(n)) { fail(`${this.who} was told "${n}" of another table: ${raw.slice(0, 160)}`); this.foreign = null; break; }
    if (m.t === "fatal") fail(`${this.who}: the engine stopped: ${raw.slice(0, 200)}`);
    if (m.t === "tell" && /tripped/i.test(raw)) fail(`${this.who} was told: ${m.lines}`);
    if ((m.t === "prompt" || m.t === "buttons") && m.player) (this[m.t] ||= {})[m.player] = m;
    if (["choose", "confirm", "options", "order", "manipulate", "input", "damage", "divide", "through"].includes(m.t) && m.id != null && !m.revealOnly) this.question = m;
    if (m.t === "answered" && this.question?.id === m.id) this.question = null;
    this.last[m.t] = m;
  }
}

/** One decision for this player, if it is theirs to make. */
function act(s) {
  const q = s.question;
  if (q) {
    s.question = null;
    s.send({ t: "choose", id: q.id, picked: q.t === "confirm" ? [1] : q.t === "through" ? (q.attackers || []).map((a) => ({ attacker: a.id, n: a.power })) : (q.options || []).slice(0, Math.max(1, q.min || 0)).map((o) => o.i ?? 0) });
    return true;
  }
  const b = s.buttons?.[s.who], p = s.prompt?.[s.who]?.text || "", me = s.last.board?.seats?.find((x) => x.name === s.who);
  if (!b || (!b.okEnabled && !b.cancelEnabled && !/discard/i.test(p))) return false;
  if (/discard/i.test(p) && !b.okEnabled) { const c = me?.hand?.[0]; if (c) s.send({ t: "card", cardId: c.id, player: s.who }); return Boolean(c); }
  if (/^Priority/.test(p) && /Stack: Empty/.test(p) && s.last.board?.turnPlayer === s.who) {
    const can = new Set(s.last.playable?.ids || []), card = me?.hand?.find((c) => can.has(c.id) && c.id !== s.tried);
    if (card) { s.tried = card.id; s.plays = (s.plays || 0) + 1; s.send({ t: "card", cardId: card.id, player: s.who }); return true; }
  }
  if (/^Priority/.test(p)) s.tried = null;
  // Only early on: later one swing ends it, and a game has to last as long as the test.
  const them = s.last.board?.seats?.find((x) => x.name !== s.who);
  if (/attack/i.test(p) && b.cancel === "Alpha Strike" && b.cancelEnabled && !s.struck && them?.life > 12 && s.last.board.turn <= 6) { s.struck = true; s.send({ t: "cancel", player: s.who }); return true; }
  s.struck = false;
  s.send({ t: b.okEnabled ? "ok" : "cancel", player: s.who });
  return true;
}

/** Plays one table until told to stop. */
async function play(t) {
  while (!t.stop) {
    if (t.pause) { t.quiet = true; await sleep(20); continue; }
    t.quiet = false;
    for (const s of t.screens()) {
      if (s.actedAt === s.seen) continue;
      s.actedAt = s.seen; s.asked = Date.now();
      s.send({ t: "board" });
      await sleep(30);
      if (act(s)) await sleep(30);
    }
    const now = t.turn();
    if (now !== t.was) { t.was = now; t.movedAt = Date.now(); }
    await sleep(15);
  }
}

const tables = [];
try {
  const before = await health();
  // ---------------------------------------------------------------- opened together
  await Promise.all(Array.from({ length: TABLES }, async (_, i) => {
    const h = await new Screen(`Host-${LETTER[i]}`, { device: secret(`h${i}`) }).open();
    await until(() => h.last.room && h.last.idle);
    h.send({ t: "start", versus: true, deck: deck(CARDS[2 * i]), first: "me", deckName: `H${i}`, name: h.who });
    await until(() => h.last.lobby);
    const { room, code } = h.last.room, g = await new Screen(`Guest-${LETTER[i]}`, { device: secret(`g${i}`), room, code }).open();
    await until(() => g.last.lobby);
    g.send({ t: "join", deck: deck(CARDS[2 * i + 1]), deckName: `G${i}`, name: g.who, code });
    if (!(await until(() => h.buttons?.[h.who] && g.last.open, 25000))) throw new Error(`table ${i} was not dealt`);
    tables[i] = { i, h, g, room, code, screens: () => [tables[i].h, tables[i].g], turn: () => tables[i].h.last.board?.turn || 0, movedAt: Date.now() };
  }));
  const solo = await new Screen("Into Play", { device: secret("solo") }).open();
  await until(() => solo.last.idle);
  solo.send({ t: "start", deck: [{ name: "Forest", count: 24 }, { name: "Spined Wurm", count: 36 }], first: "me", deckName: "Solo", opponents: ["Cardboard"] });
  tables.push({ i: "solo", h: solo, room: solo.last.room.room, code: solo.last.room.code, screens: () => [solo], turn: () => solo.last.board?.turn || 0, movedAt: Date.now() });
  ok(new Set(tables.map((t) => t.room)).size === tables.length && new Set(tables.map((t) => t.code)).size === tables.length, `${tables.length} tables, each with a room and a code of its own`);
  // From here on, what belongs elsewhere must not be heard.
  const own = (i) => (i === "solo" ? ["Spined Wurm", "Cardboard"] : [CARDS[2 * i][1], CARDS[2 * i + 1][1], `Host-${LETTER[i]}`, `Guest-${LETTER[i]}`]);
  for (const t of tables) for (const s of t.screens()) s.foreign = tables.filter((x) => x !== t).flatMap((x) => own(x.i));
  const playing = tables.map(play);
  await sleep(SECONDS * 350);
  log(`turns: ${tables.map((t) => t.turn()).join(" ")}`);

  // ---------------------------------------------------------------- the door, while they play
  const [a, b, c] = tables;
  const says = async (query) => { const s = await new Screen("?", query).open(); await until(() => s.last.denied || s.last.idle || s.last.open || s.last.lobby, 4000); return s; };
  const wrong = await says({ device: secret("x1"), room: a.room, code: "none" });
  ok(wrong.last.denied && !wrong.last.board && !wrong.last.open, "a wrong code is turned away");
  const nowhere = await says({ device: secret("x2"), room: "0999", code: a.code });
  ok(nowhere.last.denied, "a room that isn't there is turned away, whatever the code");
  const phone = await says({ device: secret("x3"), role: "hand" });
  ok(phone.last.denied, "a phone with no table is turned away");
  const stranger = await says({ device: secret("x4") });
  ok(stranger.last.idle && !stranger.last.idle.saved && !tables.some((t) => t.room === stranger.last.room?.room), "a stranger gets an empty table of their own");
  const guess = await says({ device: secret("x5"), last: a.room, code: a.code, seat: "Nobody" });
  ok(guess.last.room && guess.last.room.room !== a.room, "someone with an old room and no seat there gets a table of their own");
  await Promise.all([wrong, nowhere, phone, stranger, guess].map((s) => s.close()));

  // ---------------------------------------------------------------- coming back
  await a.h.close();
  const h2 = await new Screen(a.h.who, { device: a.h.query.device, seat: a.h.who }).open();
  h2.foreign = a.h.foreign; a.h.foreign = null;
  ok(await until(() => h2.last.open && h2.last.room?.room === a.room), "the host's device comes back to its game by its secret alone");
  a.h = h2;
  await b.g.close();
  const g2 = await new Screen(b.g.who, { device: b.g.query.device, last: b.room, code: b.g.last.room.code, seat: b.g.who }).open();
  g2.foreign = b.g.foreign; b.g.foreign = null;
  ok(await until(() => g2.last.open && g2.last.room?.room === b.room), "the second player comes back to the seat kept for them");
  b.g = g2;
  const p = await new Screen("phone", { device: secret("p"), role: "hand", room: b.room, code: b.g.last.room.code, seat: b.g.who }).open();
  p.foreign = b.g.foreign;
  p.send({ t: "board" });
  ok(await until(() => p.last.board?.seats?.find((s) => s.name === b.g.who)?.hand), "a phone opens the hand at its own table");
  await p.close();

  // ---------------------------------------------------------------- no more room
  const extra = [];
  for (let k = 0; k < 40 && !extra.at(-1)?.last.denied; k++) extra.push(await says({ device: secret(`e${k}`) }));
  ok(extra.at(-1).last.denied?.why === "full", `${tables.length + extra.length} tables are too many, and the last one is told`);
  ok(tables.every((t) => t.h.ws.readyState === 1 && t.h.last.board), "nobody lost a table to make room");
  await Promise.all(extra.map((s) => s.close()));

  // ---------------------------------------------------------------- back at one table only
  const at = tables.map((t) => t.turn());
  a.pause = true; // as people do: nobody plays while they talk about it
  await until(() => a.quiet); await sleep(400);
  a.h.last.rewindList = null; a.h.send({ t: "rewindList" });
  await until(() => a.h.last.rewindList);
  const to = (a.h.last.rewindList?.items || []).find((x) => x.turn < a.turn());
  if (to) {
    a.h.send({ t: "rewind", to: to.i });
    await until(() => a.g.last.rewindAsk);
    a.g.send({ t: "rewindAnswer", yes: true });
    ok(await until(() => /went back/.test(JSON.stringify(a.g.last.tell || ""))), `one table went back to ${to.label} (${a.g.last.tell?.lines})`);
    ok(tables.slice(1).every((t, k) => t.turn() >= at[k + 1]), "and no other one did");
  } else log("too early for a take-back");
  a.pause = false; a.h.actedAt = a.g.actedAt = -1;
  const others = tables.filter((t) => t !== c), from = others.map((t) => t.turn());
  c.stop = true;
  c.g.send({ t: "leave" });
  ok(await until(() => c.h.last.left), "leaving one table is told there");
  await sleep(SECONDS * 450);
  log(`turns: ${tables.map((t) => t.turn()).join(" ")}`);
  ok(others.every((t, k) => t.turn() > from[k] || t.h.last.gameOver), "and the others play on");
  for (const t of others) if (Date.now() - t.movedAt > 15000 && !t.h.last.gameOver) fail(`table ${t.i} stood still: "${t.h.prompt?.[t.h.who]?.text?.slice(0, 90)}"`);

  // ---------------------------------------------------------------- how it went
  const still = (await health()).tables?.playing;
  const going = tables.filter((t) => t !== c && !t.screens().some((s) => s.last.gameOver)).length;
  ok(still === going && going > 0, `${still} games being played, and ${going} of ours have not ended`);
  const waits = tables.flatMap((t) => t.screens().flatMap((s) => s.waits)).sort((x, y) => x - y), after = await health();
  log(`answers: half within ${waits[waits.length >> 1]} ms, 99 in 100 within ${waits[Math.floor(waits.length * 0.99)]} ms (${waits.length})`);
  log(`memory in use: ${before.memoryUsedMb} MB before, ${after.memoryUsedMb} MB with ${after.tables?.playing} tables playing`);
  if (waits[Math.floor(waits.length * 0.99)] > 1500) fail("the engine is too slow with this many tables");
  tables.forEach((t) => { t.stop = true; });
  await Promise.all(playing);
  // Tables are left as they were found: closed.
  tables.forEach((t) => t.h.send({ t: "endTable", code: t.h.last.room.code }));
  ok(await until(() => tables.every((t) => t === c || t.h.last.idle)), "every table can be ended by its own screen");
  await Promise.all(tables.flatMap((t) => t.screens().map((s) => s.close())));
} catch (e) { fail(e.stack || String(e)); }
console.log(fails.length ? `\n${fails.length} did not hold` : "\nall held");
process.exit(fails.length ? 1 : 0);
