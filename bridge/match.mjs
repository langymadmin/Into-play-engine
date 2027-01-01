// A best of three between two players, and a take back that brings a Saga back with what it had gained.
//   node bridge/match.mjs ws://localhost:8181/play      (an engine with nothing on it)
const url = process.argv[2] || "ws://localhost:8181/play", wait = (ms) => new Promise((r) => setTimeout(r, ms)), id = () => crypto.randomUUID().replaceAll("-", "");
function screen(q) { const ws = new WebSocket(`${url}?${new URLSearchParams(q)}`), got = []; ws.onmessage = (e) => got.push(JSON.parse(e.data)); return { got, say: (o) => ws.send(JSON.stringify(o)), last: (t) => got.filter((m) => m.t === t).at(-1), all: (t) => got.filter((m) => m.t === t), ready: new Promise((r) => { ws.onopen = r; }) }; }
let bad = 0;
const ok = (what, yes, more = "") => { console.log(`${yes ? "  ok " : "  BAD"} ${what}${yes ? "" : ` ${more}`}`); if (!yes) bad++; };
const until = async (f, ms = 9000) => { for (let t = 0; t < ms && !f(); t += 100) await wait(100); return Boolean(f()); };
const deck = [{ name: "Mountain", count: 40 }, { name: "Shock", count: 20 }], side = [{ name: "Shadowspear", count: 1 }, { name: "Pyroblast", count: 2 }];
const a = screen({ device: id() });
await a.ready; await wait(500);
a.say({ t: "start", versus: true, deck, side, first: "me", deckName: "A", commanders: [], name: "Ann", open: true, format: "Modern", bestOf: 3 });
await until(() => a.last("lobby"));
const list = await fetch(`${url.replace(/^ws/, "http").replace("/play", "")}/lobby?id=${id()}&hide=1`).then((r) => r.json());
ok("the list says best of three", list.tables[0]?.bestOf === 3, JSON.stringify(list.tables[0]));
const b = screen({ device: id(), room: a.last("room").room, open: 1 });
await b.ready; await until(() => b.last("lobby"));
b.say({ t: "join", deck, side, deckName: "B", commanders: [], name: "Bob" });
ok("dealt", await until(() => a.last("you") && b.last("you")));
async function lose(x, n) {
  await wait(1500);
  const before = a.all("gameOver").length;
  x.say({ t: "concede" });
  await until(() => a.all("gameOver").length > before);
  return a.last("gameOver")?.match;
}
async function next(from) {
  const g = a.all("you").length;
  from.say({ t: "next", what: "side" });
  const asked = await until(() => a.last("regroup")?.side && b.last("regroup")?.side, 5000);
  for (const x of [a, b]) x.say({ t: "ready", deck, side, deckName: "X", commanders: [], first: "toss" });
  return asked && await until(() => a.all("you").length > g);
}
let m = await lose(b);
ok("game 1 to Ann, the match goes on", m?.wins?.Ann === 1 && m?.wins?.Bob === 0 && m.over === false, JSON.stringify(m));
const asks = b.all("nextAsk").length;
ok("game 2 follows without asking", await next(a) && b.all("nextAsk").length === asks);
const begins = (x) => x.got.slice(x.got.findLastIndex((g) => g.t === "regroup")).some((g) => g.t === "prompt" && /lost the last game[\s\S]*play or draw/i.test(g.text));
await until(() => begins(a) || begins(b), 4000);
ok("whoever lost says who begins", begins(b) && !begins(a), JSON.stringify(b.got.slice(-4)).slice(0, 500));
m = await lose(a);
ok("game 2 to Bob: one each", m?.wins?.Ann === 1 && m?.wins?.Bob === 1 && m.over === false, JSON.stringify(m));
ok("game 3", await next(b));
m = await lose(a);
ok("game 3 to Bob: the match is his", m?.wins?.Bob === 2 && m.over === true, JSON.stringify(m));
a.say({ t: "next", what: "rematch" });
ok("a rematch is asked for again", await until(() => b.all("nextAsk").length > asks, 4000));
b.say({ t: "nextAnswer", yes: true }); await wait(2500);
m = await lose(b);
ok("and begins at nothing", m?.wins?.Ann === 1 && m?.wins?.Bob === 0, JSON.stringify(m));
console.log(bad ? `${bad} BAD` : "all ok"); process.exit(bad ? 1 : 0);
