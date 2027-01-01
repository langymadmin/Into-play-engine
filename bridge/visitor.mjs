// A visitor to an open table that waits may join it and nothing else.
//   node bridge/visitor.mjs ws://localhost:8161/play     (an engine with nothing on it)
const url = process.argv[2], wait = (ms) => new Promise((r) => setTimeout(r, ms));
function screen(q) {
  const ws = new WebSocket(`${url}?${q}`), got = [];
  ws.onmessage = (e) => got.push(JSON.parse(e.data));
  return { got, say: (o) => ws.send(JSON.stringify(o)), close: () => ws.close(), ready: new Promise((r, no) => { ws.onopen = r; ws.onerror = no; }), last: (t) => got.filter((m) => m.t === t).at(-1) };
}
const deck = [{ name: "Mountain", count: 40 }, { name: "Shock", count: 20 }], id = () => crypto.randomUUID().replaceAll("-", "");
const host = screen(`device=${id()}`);
await host.ready; await wait(500);
host.say({ t: "start", versus: true, deck, first: "me", deckName: "Host", commanders: [], name: "Ann", open: true, format: "Test" });
await wait(1500);
const room = host.last("room")?.room;
if (!host.last("lobby")?.youHost || !room) { console.log("NOT STARTED: the host is not waiting", host.got.map((m) => m.t)); process.exit(2); }
const guest = screen(`device=${id()}&room=${room}&open=1`);
await guest.ready; await wait(700);
const before = host.got.length;
for (const o of [{ t: "start", versus: true, deck, name: "Eve", open: true }, { t: "start", deck, first: "me", deckName: "Eve" }, { t: "resume" }, { t: "concede" }, { t: "ok" }, { t: "report", note: "x" }]) { guest.say(o); await wait(250); }
await wait(1500);
const list = await fetch(url.replace(/^ws/, "http").replace("/play", `/lobby?id=${id()}&hide=1`)).then((r) => r.json());
const held = list.tables.length === 1 && list.tables[0].host === "Ann" && host.got.length === before && !guest.last("reported");
guest.say({ t: "join", deck, deckName: "Guest", commanders: [], name: "Bob" });
await wait(5000);
guest.say({ t: "ok" }); host.say({ t: "ok" });
await wait(3000);
guest.say({ t: "ping", at: 1 });
await wait(500);
const plays = Boolean(guest.last("you")) && Boolean(guest.last("prompt")) && Boolean(guest.last("pong"));
console.log(held ? "held: the visitor changed nothing" : "BAD: the visitor got through", "|", plays ? "and joined and plays" : "BAD: could not join or play");
host.say({ t: "leave" }); await wait(300); host.close(); guest.close();
process.exit(held && plays ? 0 : 1);
