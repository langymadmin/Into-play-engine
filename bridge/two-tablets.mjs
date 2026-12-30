#!/usr/bin/env node
// Tablet against tablet, played by a robot.
//
// Two players on their own sockets, and a phone holding the first one's hand,
// play a game to its end or to the time limit. The other clients here only
// cover one tablet against cardboard, so everything about two real players was
// found out by two real players.
//
//   node bridge/two-tablets.mjs [ws://localhost:8199/play] [seconds] [--code 1234]
//
// What has to hold, besides the game not stopping:
//   - nothing sent to one player names a card the other has in hand or library.
//     The decks share no card, so any such name is a leak. A name that becomes
//     public within a few seconds was only a message ahead of the board.
//   - "Take back" to a chosen moment goes there, once the other player allows it
//   - "Hold" reaches both players and the phone
//   - a tablet that drops comes back to its own seat with the code
//   - a problem report is written
//
// Exits 1 with the reasons when something did not hold.

const args = process.argv.slice(2);
const url = args.find((a) => a.startsWith("ws")) || "ws://localhost:8199/play";
const budget = Number(args.find((a) => /^\d+$/.test(a)) || 50) * 1000;
let code = args.includes("--code") ? args[args.indexOf("--code") + 1] : "";

const DECK = {
  Ann: { land: "Forest", cards: ["Grizzly Bears", "Llanowar Elves", "Giant Growth", "Trained Armodon", "Craw Wurm", "Rampant Growth", "Elvish Visionary", "Runeclaw Bear", "Garruk's Companion", "Centaur Courser", "Kalonian Tusker", "Spined Wurm", "Wall of Vines"] },
  Bob: { land: "Mountain", cards: ["Lightning Bolt", "Shock", "Goblin Piker", "Hill Giant", "Raging Goblin", "Mons's Goblin Raiders", "Fire Elemental", "Volcanic Hammer", "Goblin Chariot", "Jackal Pup", "Canyon Minotaur", "Earth Elemental", "Lava Spike", "Gray Ogre"] },
};
const listOf = (who) => [{ name: DECK[who].land, count: 24 }, ...DECK[who].cards.map((name) => ({ name, count: 3 }))];

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const started = Date.now();
const fails = [];
const fail = (s) => { fails.push(s); console.log(`  FAIL    ${s}`); };
const log = (...a) => console.log(`  ${String(Math.round((Date.now() - started) / 100) / 10).padStart(5)}s`, ...a);

const codes = {};
/** One screen: its socket, and the last of each message. */
class Screen {
  constructor(name, who, query = "") { Object.assign(this, { name, who, query, last: {}, count: {}, bytes: 0, acted: 0, seen: 0 }); }
  async open() {
    const mine = codes[this.who] || code, q = [mine && `code=${mine}`, this.query].filter(Boolean).join("&");
    this.ws = new WebSocket(q ? `${url}?${q}` : url);
    this.ws.addEventListener("message", (e) => this.on(String(e.data)));
    await new Promise((r, j) => { this.ws.addEventListener("open", r); this.ws.addEventListener("error", () => j(new Error(`${this.name} could not connect`))); });
    return this;
  }
  send(o) { if (this.ws.readyState === 1) this.ws.send(JSON.stringify(o)); }
  on(raw) {
    const m = JSON.parse(raw);
    this.seen += 1; this.bytes += raw.length;
    this.count[m.t] = (this.count[m.t] || 0) + 1;
    if (m.t === "room") { if (code) codes[this.who] = m.code; else code = m.code; } // each player's own, once a game is dealt
    if (m.t === "fatal") fail(`${this.name}: the engine stopped: ${m.text || raw.slice(0, 200)}`);
    if (m.t === "tell" && /tripped|could not/i.test(raw)) fail(`${this.name} was told: ${m.lines}`);
    if ((m.t === "prompt" || m.t === "buttons") && m.player) (this[m.t] ||= {})[m.player] = m;
    if (["choose", "confirm", "options", "order", "manipulate", "input", "damage", "divide", "through"].includes(m.t) && m.id != null && !m.revealOnly) this.question = m;
    if (m.t === "answered" && this.question?.id === m.id) this.question = null;
    this.last[m.t] = m;
    if (this.who && playing) watch(this, raw, m);
  }
}

// ---------------------------------------------------------------- leaks
let playing = false;
const shown = { Ann: new Map(), Bob: new Map() }; // name -> when everyone could first see it
const show = (who, name) => { if (shown[who] && !shown[who].has(name)) shown[who].set(name, Date.now()); };
const AHEAD_MS = 5000; // a message may be this far ahead of its owner's board
const suspects = []; // {screen, name, raw, at}
const other = (who) => (who === "Ann" ? "Bob" : "Ann");

function watch(screen, raw, m) {
  // A player's own board says which of their cards the table can see.
  if (m.t === "board" && !screen.query.includes("role=hand")) {
    const mine = m.seats?.find((s) => s.name === screen.who);
    for (const z of ["battlefield", "graveyard", "exile", "command"]) (mine?.[z] || []).forEach((c) => show(screen.who, c.name));
    (m.stack || []).forEach((c) => show(c.controller, c.name));
  }
  const them = other(screen.who);
  for (const name of [...DECK[them].cards, DECK[them].land]) {
    if (!shown[them].has(name) && raw.includes(name)) suspects.push({ screen: screen.name, them, name, raw: raw.slice(0, 220), at: Date.now() });
  }
}

// ---------------------------------------------------------------- playing
const seatIn = (s, who = s.who) => s.last.board?.seats?.find((x) => x.name === who);

/** One decision for this player, if it is theirs to make. */
function act(s) {
  const q = s.question;
  if (q) {
    s.question = null;
    const n = q.t === "confirm" ? [1] : q.t === "order" ? (q.options || []).map((o) => o.i)
      : (q.options || []).slice(0, Math.max(1, q.min || 0)).map((o) => o.i ?? 0);
    s.send({ t: "choose", id: q.id, picked: n });
    return "answer";
  }
  const b = s.buttons?.[s.who], p = s.prompt?.[s.who]?.text || "";
  if (!b || (!b.okEnabled && !b.cancelEnabled && !/discard|target|Select/i.test(p))) return null;
  const me = seatIn(s);
  if (/Pay Mana/i.test(p)) { s.send({ t: b.okEnabled ? "ok" : "cancel", player: s.who }); return "pay"; }
  if (/discard/i.test(p) && !b.okEnabled) {
    const c = me?.hand?.[s.acted % Math.max(1, me.hand.length)];
    if (c) s.send({ t: "card", cardId: c.id, player: s.who });
    return "discard";
  }
  if (/target/i.test(p) && !/^Priority/.test(p)) {
    if (b.okEnabled) { s.send({ t: "ok", player: s.who }); return "target"; }
    const can = s.last.targeting?.cards || [];
    if (can.length && s.acted % 2) s.send({ t: "card", cardId: can[0].id, player: s.who });
    else if (/Player|Any/i.test(JSON.stringify(s.last.targeting?.valid || ""))) s.send({ t: "seat", name: other(s.who), player: s.who });
    else if (can.length) s.send({ t: "card", cardId: can[0].id, player: s.who });
    else s.send({ t: "cancel", player: s.who });
    return "target";
  }
  if (/^Priority/.test(p)) {
    const myTurn = s.last.board?.turnPlayer === s.who;
    const ids = new Set(s.last.playable?.ids || []);
    // From the hand only: a land or an elf offers its mana for ever.
    const card = /Stack: Empty/.test(p) && myTurn ? me?.hand?.find((c) => ids.has(c.id) && c.id !== s.tried) : null;
    if (card) { s.tried = card.id; s.plays = (s.plays || 0) + 1; s.send({ t: "card", cardId: card.id, player: s.who }); return "play"; }
    s.tried = null;
    s.send({ t: "ok", player: s.who });
    return "pass";
  }
  if (/attack/i.test(p) && b.cancel === "Alpha Strike" && b.cancelEnabled && !s.struck) { s.struck = true; s.send({ t: "cancel", player: s.who }); return "attack"; }
  s.struck = false;
  s.send({ t: b.okEnabled ? "ok" : "cancel", player: s.who });
  return "ok";
}

async function playUntil(screens, done, ms, what) {
  const end = Date.now() + ms;
  let quiet = Date.now();
  while (Date.now() < end) {
    if (done()) return true;
    let moved = false;
    for (const s of screens) {
      // Only once per thing said to it: a decision needs a new prompt.
      if (s.actedAt === s.seen) continue;
      s.actedAt = s.seen;
      s.send({ t: "board" });
      await sleep(25);
      if (act(s)) { s.acted += 1; moved = true; await sleep(35); }
    }
    if (moved) quiet = Date.now();
    if (Date.now() - quiet > 12000) { fail(`nobody could move for 12 s (${what}); Ann: "${ann.prompt?.Ann?.text?.slice(0, 80)}" Bob: "${bob.prompt?.Bob?.text?.slice(0, 80)}"`); return false; }
    await sleep(15);
  }
  return done();
}

async function until(cond, ms = 5000) {
  const end = Date.now() + ms;
  while (Date.now() < end) { if (cond()) return true; await sleep(40); }
  return cond();
}

// ---------------------------------------------------------------- the game
const ann = new Screen("Ann's tablet", "Ann");
let bob = new Screen("Bob's tablet", "Bob", "x=b");
let phone;

try {
  await ann.open();
  await until(() => ann.last.idle || ann.last.room);
  ann.send({ t: "start", versus: true, deck: listOf("Ann"), first: "me", deckName: "Green", name: "Ann" });
  await until(() => ann.last.lobby);
  await bob.open();
  bob.send({ t: "join", deck: listOf("Bob"), deckName: "Red", name: "Bob", code });
  if (!(await until(() => ann.buttons?.Ann && bob.last.open, 15000))) throw new Error("the game was not dealt");
  phone = await new Screen("Ann's phone", "Ann", "role=hand&seat=Ann").open();
  playing = true;
  log("dealt; the phone holds Ann's hand");

  const turn = () => ann.last.board?.turn || 0;
  const over = () => Boolean(ann.last.gameOver || bob.last.gameOver);
  await playUntil([ann, bob], () => over() || turn() >= 4, budget * 0.45, "the first turns");
  log(`turn ${turn()}; Ann played ${ann.plays || 0}, Bob ${bob.plays || 0}`);

  // Hold: whoever has priority keeps it, and everyone is told.
  bob.send({ t: "hold", on: true });
  if (!(await until(() => ann.last.hold && bob.last.hold && phone.last.hold))) fail("Hold did not reach every screen");
  else log("hold reaches both tablets and the phone");

  // Take back, to a chosen moment.
  if (!over()) {
    await playUntil([ann, bob], () => over() || (ann.buttons?.Ann?.okEnabled && /^Priority/.test(ann.prompt?.Ann?.text || "")), 8000, "to a quiet moment");
    ann.last.rewindList = null;
    ann.send({ t: "rewindList" });
    await until(() => ann.last.rewindList);
    const items = ann.last.rewindList?.items || [];
    const to = items.find((x) => x.turn < turn()) || items[items.length - 1];
    if (!to) fail("no moment to take back to");
    else {
      const before = turn();
      ann.send({ t: "rewind", to: to.i });
      if (!(await until(() => bob.last.rewindAsk))) fail("Bob was not asked about the take-back");
      bob.last.tell = null;
      bob.send({ t: "rewindAnswer", yes: true });
      await until(() => /went back/.test(JSON.stringify(bob.last.tell || "")));
      ann.last.board = null;
      ann.send({ t: "board" });
      await until(() => ann.last.board);
      if (turn() !== to.turn) fail(`took back to "${to.label}" but the game is on turn ${turn()}`);
      else log(`took back from turn ${before} to ${to.label}`);
    }
  }

  // A dropped tablet comes back to its seat.
  bob.ws.close();
  await sleep(300);
  const back = await new Screen("Bob's tablet, back", "Bob", "seat=Bob").open();
  if (!(await until(() => back.last.open && back.buttons))) fail("Bob's tablet did not come back to the game");
  else log("Bob's tablet dropped and came back to its seat");
  Object.assign(back, { plays: bob.plays, acted: bob.acted });
  bob = back;

  // How far away the engine is, and a report.
  const t0 = Date.now();
  ann.send({ t: "ping", at: t0 });
  if (!(await until(() => ann.last.pong?.at === t0))) fail("no answer to a ping");
  ann.send({ t: "report", note: "two-tablets.mjs: a test, nothing is wrong" });
  if (!(await until(() => ann.last.reported?.ok))) fail("the problem report was not written");
  else log(`report written (${ann.last.reported.where}); round trip ${Date.now() - t0} ms at most`);

  await playUntil([ann, bob], over, Math.max(5000, budget - (Date.now() - started) - 4000), "the rest of the game");
  log(over() ? "played to the end" : `still going at turn ${turn()} when time was up`);
  if (turn() < 4 && !over()) fail(`only reached turn ${turn()}`);
  if (!(ann.plays > 1 && bob.plays > 1)) fail(`cards were hardly played: Ann ${ann.plays || 0}, Bob ${bob.plays || 0}`);

  // What was named before it was public, and stayed hidden.
  for (const s of [ann, bob]) s.send({ t: "board" });
  await sleep(500);
  const leaks = suspects.filter((x) => !(shown[x.them].get(x.name) - x.at < AHEAD_MS));
  const seenLeak = new Set();
  leaks.forEach((x) => { const k = x.screen + x.name; if (!seenLeak.has(k)) { seenLeak.add(k); fail(`${x.screen} was sent ${x.them}'s hidden ${x.name}: ${x.raw}`); } });
  const early = suspects.length - leaks.length;
  log(`${seenLeak.size} hidden cards named${early ? ` (${early} messages were ahead of the board)` : ""}`);
  for (const s of [ann, bob, phone]) log(`${s.name}: ${s.seen} messages, ${Math.round(s.bytes / 1024)} KB`);
} catch (e) {
  fail(e.message);
}
console.log(fails.length ? `\n  ${fails.length} thing(s) did not hold` : "\n  everything held");
process.exit(fails.length ? 1 : 0);
