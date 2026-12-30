// Finding each other: who is here, open and private tables, invitations, and
// the codes that keep one player's hand from the other's.
//
//   node bridge/lobby.mjs [ws://localhost:8199/play]
//
// Exits 1 with the reasons when something did not hold.
const url = process.argv.slice(2).find((a) => a.startsWith("ws")) || "ws://localhost:8199/play", http = url.replace(/^ws/, "http").replace(/\/play.*/, "");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms)), run = Math.random().toString(16).slice(2, 10), secret = (who) => `lobby-${run}-${who}`.padEnd(20, "x");
const fails = [], ok = (yes, s) => { console.log(yes ? `  ok      ${s}` : `  FAIL    ${s}`); if (!yes) fails.push(s); };
const until = async (c, ms = 6000) => { for (let i = 0; i < ms / 40; i++) { if (c()) return true; await sleep(40); } return false; };
const get = async (path, q) => (await fetch(`${http}${path}?${new URLSearchParams(q)}`)).json();
const deck = (land, card) => [{ name: land, count: 24 }, { name: card, count: 36 }];
class Screen {
  constructor(query) { this.query = query; this.last = {}; this.all = []; }
  async open() {
    this.ws = new WebSocket(`${url}?${new URLSearchParams(this.query)}`);
    this.ws.addEventListener("message", (e) => { const m = JSON.parse(String(e.data)); this.last[m.t] = m; this.all.push(m); });
    await new Promise((r, j) => { this.ws.addEventListener("open", r); this.ws.addEventListener("error", j); });
    await until(() => this.all.length, 3000); await sleep(150);
    return this;
  }
  send(o) { this.ws.send(JSON.stringify(o)); }
  close() { this.ws.close(); return sleep(120); }
}
const A = secret("ann"), B = secret("bob"), C = secret("cy");
await get("/lobby", { id: A, name: "Ann" }); await get("/lobby", { id: B, name: "Bob" });
let l = await get("/lobby", { id: C, name: "Cy", hide: 1 });
ok(["Ann", "Bob"].every((n) => l.people.some((p) => p.name === n)), "whoever has the page open is on the list");
ok(!(await get("/lobby", { id: A, name: "Ann" })).people.some((p) => p.name === "Cy"), "and whoever hides is not");
ok(!JSON.stringify(l).includes(A), "nobody's secret is told");

// An open table.
const ann = await new Screen({ device: A }).open();
ann.send({ t: "start", versus: true, open: true, format: "Pauper", archetype: "Elves", deck: deck("Forest", "Llanowar Elves"), deckName: "E", first: "me", name: "Ann" });
await until(() => ann.last.lobby);
const at = ann.last.room;
l = await get("/lobby", { id: B, name: "Bob" });
const open = l.tables.find((t) => t.host === "Ann");
ok(open?.open && open.room === at.room && open.format === "Pauper" && !JSON.stringify(l).includes(at.code), "an open table is on the list, without its code");
const nosy = await new Screen({ device: C, role: "hand", room: at.room, open: 1 }).open();
ok(nosy.last.denied, "an open table does not open its host's hand");
const bob = await new Screen({ device: B, room: open.room, open: 1 }).open();
ok(bob.last.lobby?.host === "Ann", "joined with a tap, no code");
bob.send({ t: "join", deck: deck("Mountain", "Hill Giant"), deckName: "G", name: "Bob", format: "Pauper" });
ok(await until(() => bob.last.open && ann.last.open, 15000), "and dealt");
ok(!JSON.stringify(bob.all).includes("Elves\"") || !bob.all.some((m) => m.t !== "board" && JSON.stringify(m).includes("\"archetype\"")), "what the other one plays is not told while playing");
ok(bob.last.room.code !== ann.last.room.code && ann.last.room.code !== at.code, "each has a code of their own now");
const late = await new Screen({ device: C, room: open.room, open: 1 }).open();
ok(late.last.denied?.why === "gone" && !late.last.board, "whoever comes too late is told it is gone");
l = await get("/lobby", { id: C, name: "Cy" });
ok(!l.tables.some((t) => t.host === "Ann") && l.playing.some((p) => p.players.includes("Ann") && p.players.includes("Bob") && p.format === "Pauper"), "it is off the list, and the two are playing");
const cheat = await new Screen({ device: B, role: "hand", room: open.room, code: bob.last.room.code, seat: "Ann" }).open();
cheat.send({ t: "board" }); await sleep(500);
ok(!cheat.last.board?.seats?.find((s) => s.name === "Ann")?.hand?.length, "Bob's code does not show Ann's hand");
const phone = await new Screen({ device: secret("ph"), role: "hand", room: open.room, code: ann.last.room.code }).open();
phone.send({ t: "board" });
ok(await until(() => phone.last.board?.seats?.find((s) => s.name === "Ann")?.hand?.length), "Ann's code alone opens Ann's hand");
bob.send({ t: "kind", archetype: "Giants", format: "Pauper" });
await sleep(200);
ok(!JSON.stringify(ann.all).includes("Giants\""), "what a deck is told to be waits for the end");
bob.send({ t: "concede" });
await until(() => ann.last.gameOver && bob.last.gameOver);
ok(ann.last.gameOver?.decks?.find((d) => d.name === "Bob")?.archetype === "Giants" && bob.last.gameOver?.decks?.find((d) => d.name === "Ann")?.archetype === "Elves", "after the game each is told what the other played");
bob.send({ t: "leave" }); await until(() => ann.last.left);
const again = await new Screen({ device: B, room: open.room, code: bob.last.room.code }).open();
ok(again.last.denied, "the code of a game that is over opens nothing");
await Promise.all([ann, bob, nosy, late, cheat, phone, again].map((s) => s.close()));

// A private one, and an invitation to it.
const host = await new Screen({ device: A }).open();
host.send({ t: "start", versus: true, format: "Modern", deck: deck("Forest", "Llanowar Elves"), deckName: "E", first: "me", name: "Ann" });
await sleep(400);
const { room, code } = host.last.room;
l = await get("/lobby", { id: B, name: "Bob" });
const shut = l.tables.find((t) => t.host === "Ann");
ok(shut && !shut.open && !shut.room, "a private table is seen, but not its room");
ok((await new Screen({ device: B, room, open: 1 }).open()).last.denied, "and not joined without its code");
let mine = await get("/lobby", { id: A, name: "Ann", room, code });
const to = mine.people.find((p) => p.name === "Bob");
await get("/lobby/invite", { id: A, room, code: "nope", to: to.key });
ok(!(await get("/lobby", { id: B, name: "Bob" })).invites.length, "only the table itself can invite to it");
await get("/lobby/invite", { id: A, room, code, to: to.key });
l = await get("/lobby", { id: B, name: "Bob" });
ok(l.invites[0]?.host === "Ann" && l.invites[0].code === code, "an invitation brings the code along");
await get("/lobby/decline", { id: B, room });
mine = await get("/lobby", { id: A, name: "Ann", room, code });
ok(mine.people.find((p) => p.name === "Bob")?.asked === "no" && !(await get("/lobby", { id: B, name: "Bob" })).invites.length, "a no is told, and not asked again");
for (let i = 0; i < 13; i++) await get("/room/check", { room, code: "none" });
ok((await get("/room/check", { room, code })).wait === true, "after a dozen wrong codes the room takes no more for a while");
host.send({ t: "cancelVersus" }); await sleep(200); await host.close();
console.log(fails.length ? `\n${fails.length} did not hold` : "\nall held");
process.exit(fails.length ? 1 : 0);
