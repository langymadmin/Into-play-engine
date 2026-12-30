#!/usr/bin/env node
// Between games, played by a robot: two players concede, ask for a rematch, say
// no, choose new decks, drop and come back, and leave. What has to hold: each
// thing one of them does reaches the other one's screen.
//
//   node bridge/between-games.mjs [ws://localhost:8199/play] --code 1234
//
// Also "Take back": it undoes the player's last action, not one moment.

const args = process.argv.slice(2);
const url = args.find((a) => a.startsWith("ws")) || "ws://localhost:8199/play";
const code = args.includes("--code") ? args[args.indexOf("--code") + 1] : "";
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const fails = [];
const check = (ok, what) => { console.log(ok ? `  ok      ${what}` : `  FAIL    ${what}`); if (!ok) fails.push(what); };
const deck = (land, spell) => [{ name: land, count: 30 }, { name: spell, count: 30 }];

class Screen {
  constructor(name, query = "") { Object.assign(this, { name, query, last: {}, all: [] }); }
  async open() {
    this.last = {};
    this.ws = new WebSocket(`${url}?code=${this.code || code}${this.query}`);
    this.ws.addEventListener("message", (e) => {
      const m = JSON.parse(String(e.data));
      this.last[m.t] = m; this.all.push(m);
      if (m.t === "room") this.code = m.code; // each player's own, once a game is dealt
      if (m.t === "buttons" || m.t === "prompt") (this[m.t] ||= {})[m.player] = m;
      if (m.t === "confirm" && m.id != null) this.send({ t: "choose", id: m.id, picked: [1] });
      if (m.t === "fatal") check(false, `${this.name}: the engine stopped: ${m.text}`);
    });
    await new Promise((r, j) => { this.ws.addEventListener("open", r); this.ws.addEventListener("error", j); });
    return this;
  }
  send(o) { this.ws.send(JSON.stringify(o)); }
  /** The next message of this kind that fits, from now on. */
  async next(t, fits = () => true, ms = 9000) {
    const from = this.all.length;
    for (let i = 0; i < ms / 40; i++) { const m = this.all.slice(from).find((x) => x.t === t && fits(x)); if (m) return m; await sleep(40); }
    return null;
  }
  get me() { return this.last.board?.seats?.find((s) => s.name === this.name); }
  ok() { this.send({ t: "ok", player: this.name }); }
}
const did = async (act, ...waits) => { const p = Promise.all(waits); act(); return p; };

const ann = await new Screen("Ann").open(), bob = await new Screen("Bob").open();
// Whatever an earlier robot left on the table.
ann.send({ t: "endTable", code });
await sleep(400);
const phone = new Screen("Ann", "&role=hand&seat=Ann");
ann.send({ t: "start", versus: true, deck: deck("Forest", "Grizzly Bears"), deckName: "Bears", first: "me", name: "Ann" });
await bob.next("lobby", () => true, 3000);
const [you] = await did(() => bob.send({ t: "join", deck: deck("Mountain", "Hill Giant"), deckName: "Giants", name: "Bob", code }), ann.next("you"), bob.next("you"));
// Nobody sat down: then nothing below says anything about the game.
if (!you) { console.log(`NOT RUN: no game was dealt (${bob.last.denied ? "the code was refused: pass --code, as the engine printed it" : "no answer to the join"})`); process.exit(2); }
check(you?.host === true && bob.last.you?.host === false, "each knows whose table it is");
check(ann.code !== bob.code && ann.code !== code && bob.code !== code, "each player has a code of their own, and the one to join with is spent");
phone.code = ann.code;
await phone.open();
const peek = new Screen("peek", "&role=hand&seat=Ann");
peek.code = bob.code; await peek.open(); await sleep(500);
check(!JSON.stringify(peek.all).includes('"Forest"'), "the other player's code does not open this player's hand");
peek.ws.close();
ann.send({ t: "declare", what: "draw", n: 1 });
check(/nothing moves by hand/.test((await ann.next("tell"))?.lines?.join() || ""), "between two players nothing is declared by hand");

// Up to Ann's first main phase, then a land: taken back, and the land is in hand again.
const settle = async (stop, ms = 12000) => { for (let i = 0; i < ms / 120; i++) { if (stop()) return true; for (const s of [ann, bob]) { if (i % 4 === 0) s.send({ t: "board" }); const p = s.prompt?.[s.name]?.text || "", b = s.buttons?.[s.name]; if (/keep/i.test(p) && b?.okEnabled) s.ok(); } await sleep(120); } return false; };
await settle(() => /MAIN1/.test(JSON.stringify(ann.last.phase || {})) && ann.buttons?.Ann?.okEnabled && !/keep/i.test(ann.prompt?.Ann?.text || ""));
await sleep(500);
const land = ann.me?.hand?.find((c) => c.name === "Forest"), held = ann.me?.hand?.length;
if (land) {
  ann.send({ t: "card", cardId: land.id, player: "Ann" });
  await settle(() => ann.me?.battlefield?.length === 1, 4000);
  const [asked, told] = await did(() => ann.send({ t: "rewind" }), bob.next("rewindAsk", () => true, 1500), bob.next("tell"));
  check(!asked && /before Forest/.test(told?.lines?.join() || ""), `a land just played comes back at once, and is told ("${told?.lines}")`);
  check(await settle(() => !ann.me?.battlefield?.length && ann.me?.hand?.length === held, 6000), "it is in hand again");
  ann.send({ t: "card", cardId: land.id, player: "Ann" });
  await settle(() => ann.me?.battlefield?.length === 1, 4000);
  // Something the other player has seen happen: they are asked.
  await sleep(300);
  ann.send({ t: "cancel", player: "Ann" }); // End Turn
  await settle(() => bob.last.board?.turnPlayer === "Bob" && bob.buttons?.Bob?.okEnabled, 8000);
  await sleep(500);
  const [ask] = await did(() => ann.send({ t: "rewind" }), bob.next("rewindAsk"));
  check(/Turn 1/.test(ask?.where || ""), `a turn ended by mistake: the other player is asked ("${ask?.where}")`);
  bob.send({ t: "rewindAnswer", yes: true });
  check(await settle(() => ann.last.board?.turnPlayer === "Ann" && ann.buttons?.Ann?.okEnabled, 8000), "and it is that turn again");
} else check(true, "(no land in the opening hand: take back not tried)");

let [ask, said] = await did(() => ann.send({ t: "next", what: "rematch" }), bob.next("nextAsk"), ann.next("nextSaid"));
check(ask?.who === "Ann" && ask.what === "rematch" && ask.over === false && said?.said === "asked", "a rematch in the middle of a game is asked of the other player");
[said] = await did(() => bob.send({ t: "nextAnswer", yes: false }), ann.next("nextSaid"));
check(said?.said === "no" && said.who === "Bob", "and a no is told");

const [a1, b1] = await did(() => bob.send({ t: "concede" }), ann.next("gameOver"), bob.next("gameOver"));
check(a1?.winner === "Ann" && a1.conceded === "Bob" && b1?.conceded === "Bob", "a concession reaches both, with who conceded");

await sleep(400);
[ask] = await did(() => bob.send({ t: "next", what: "rematch" }), ann.next("nextAsk"));
check(ask?.over === true, "a rematch after the game is asked");
let [o1, o2, p1] = await did(() => ann.send({ t: "nextAnswer", yes: true }), ann.next("you"), bob.next("you"), phone.next("open"));
check(o1?.dealt && o2?.dealt, "both are dealt the rematch");
check(Boolean(p1), "and the phone comes along");
await settle(() => ann.me?.hand?.length === 7 && bob.me?.hand?.length === 7, 8000);
check(ann.me?.hand?.every((c) => ["Forest", "Grizzly Bears"].includes(c.name)) && ann.me.hand.length === 7, "with the same decks");
check(ann.last.board?.turnPlayer === "Bob" || /Bob.*first/i.test(ann.prompt?.Ann?.text || "") || (await settle(() => ann.last.board?.turnPlayer === "Bob", 5000)), "and whoever lost goes first");

// A screen that drops: said, and said again when it is back.
[said] = await did(() => bob.ws.close(), ann.next("away"));
check(said?.on === true && said.who === "Bob", "a dropped connection is told");
[said] = await did(() => ann.send({ t: "next", what: "new" }), ann.next("nextSaid"));
check(said?.said === "away", "asking someone who is away says so");
bob.query = "&seat=Bob";
const back = ann.next("away");
await bob.open();
ask = bob.last.nextAsk || await bob.next("nextAsk", () => true, 3000);
check(ask?.what === "new", "and they are asked when they are back");
check((await back)?.on === false, "being back is told");

let [r1, r2] = await did(() => bob.send({ t: "nextAnswer", yes: true }), ann.next("regroup"), bob.next("regroup"));
check(r1?.host === true && r2?.host === false && r1.who === "Bob", "yes to a new game: both choose decks");
[r2] = await did(() => ann.send({ t: "ready", deck: deck("Swamp", "Gray Ogre"), deckName: "Ogres", first: "them" }), bob.next("regroup"));
check(r2?.theyReady === true && !r2.ready, "one being ready is told");
const re = ann.next("regroup", () => true, 1);
const stranger = new WebSocket(url), heard = await new Promise((r) => { stranger.onmessage = (e) => r(JSON.parse(String(e.data))); setTimeout(() => r(null), 3000); });
stranger.close();
check(heard?.t === "denied", "a stranger opening the address meanwhile gets nothing");
check(bob.last.room?.room === ann.last.room?.room && bob.code !== ann.code, "after a rematch and a reconnect the codes are still their own");
ann.ws.close(); ann.query = "&seat=Ann"; await ann.open();
check((ann.last.regroup || await ann.next("regroup"))?.ready === true, "a reload while choosing comes back to it");
await re;
[o1, o2] = await did(() => bob.send({ t: "ready", deck: deck("Plains", "Savannah Lions"), deckName: "Lions" }), ann.next("you"), bob.next("you"));
await settle(() => ann.me?.hand?.length === 7, 8000);
check(o1?.dealt && ann.me?.hand?.every((c) => ["Swamp", "Gray Ogre"].includes(c.name)), "both ready: dealt, with the new decks");

// Into the game a little, so that there is something to keep.
await settle(() => [ann, bob].some((s) => /MAIN1/.test(JSON.stringify(s.last.phase || {})) && s.buttons?.[s.name]?.okEnabled && !/keep/i.test(s.prompt?.[s.name]?.text || "")), 9000);
await sleep(700);
const [left, idle] = await did(() => bob.send({ t: "leave" }), ann.next("left"), bob.next("idle"));
check(left?.who === "Bob" && left.host === true, "leaving is told to the one who stays");
check(idle?.saved?.versus === true, "and the game cut short is kept, to finish later");

console.log(fails.length ? `\n${fails.length} did not hold` : "\nall held");
process.exit(fails.length ? 1 : 0);
