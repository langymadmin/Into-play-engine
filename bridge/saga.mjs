// What a card has gained stays after a take back: Urza's Saga, after its first chapter, makes mana.
//   node bridge/saga.mjs ws://localhost:8161/play      (state: bridge/states/saga.txt)
const ws = new WebSocket(`${process.argv[2] || "ws://localhost:8161/play"}?device=${crypto.randomUUID().replaceAll("-", "")}`), ME = "Into Play", last = {}, wait = (ms) => new Promise((r) => setTimeout(r, ms));
let n = 0, heard = 0;
const send = (o) => ws.send(JSON.stringify(o)), me = () => last.board?.seats?.find((s) => s.name === ME) || {}, find = (name) => [...(me().hand || []), ...(me().battlefield || [])].find((c) => c.name === name);
ws.onmessage = (e) => {
  const m = JSON.parse(e.data); heard = Date.now();
  last[m.t] = m;
  if (m.t === "confirm" && m.id != null) send({ t: "choose", id: m.id, picked: [1] });
  if (m.t === "abilities" && m.id != null) { n = m.options.length; send({ t: "choose", id: m.id, picked: [0] }); }
};
const quiet = async (ms = 700, most = 9000) => { for (let t = 0; t < most; t += 100) { await wait(100); if (Date.now() - heard > ms) return; } };
const through = async () => { for (let i = 0; i < 8; i++) { await quiet(); send({ t: "board" }); await quiet(300); if (!(last.board?.stack || []).length) return; send({ t: "ok", player: ME }); } };
const tap = async (name) => { const c = find(name); if (!c) throw new Error(`no ${name}`); send({ t: "card", cardId: c.id, player: ME }); await through(); };
await new Promise((r) => { ws.onopen = r; }); await wait(500);
send({ t: "start", deck: [{ name: "Wastes", count: 60 }], first: "me", deckName: "S", commanders: [], opponents: [] });
await quiet(1500, 20000);
if (/keep/i.test(last.buttons?.ok || last.prompt?.text || "")) { send({ t: "ok", player: ME }); await quiet(1500); }
send({ t: "board" }); await quiet();
await tap("Urza's Saga");
// It leaves, and the take back brings it in again: another object of the same card.
send({ t: "declare", what: "graveyard", cardId: find("Urza's Saga").id }); await through();
send({ t: "board" }); await quiet();
console.log("gone:", !(me().battlefield || []).some((c) => c.name === "Urza's Saga"));
send({ t: "rewind" }); await quiet(1200); send({ t: "board" }); await quiet();
console.log("back:", last.tell?.lines?.[0], "| counters", JSON.stringify(find("Urza's Saga")?.counters));
await tap("Urza's Saga"); send({ t: "board" }); await quiet();
const ok = find("Urza's Saga")?.tapped && me().mana?.C === 1;
console.log(ok ? "  ok  the Saga makes mana after a take back" : `  BAD tapped ${find("Urza's Saga")?.tapped}, mana ${JSON.stringify(me().mana)}`);
process.exit(ok ? 0 : 1);
