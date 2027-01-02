// Giving up while "did they block?" is open: the game ends, and the engine still has tables for others.
//   node bridge/giveup.mjs ws://localhost:8161/play      (state: bridge/states/karn.txt)
const url = process.argv[2] || "ws://localhost:8161/play", ME = "Into Play", wait = (ms) => new Promise((r) => setTimeout(r, ms));
function screen() { const ws = new WebSocket(`${url}?device=${crypto.randomUUID().replaceAll("-", "")}`), s = { last: {}, heard: 0, say: (o) => ws.send(JSON.stringify(o)) }; ws.onmessage = (e) => { const m = JSON.parse(e.data); s.last[m.t] = m; s.heard = Date.now(); }; s.open = new Promise((r) => { ws.onopen = () => r(true); setTimeout(() => r(false), 6000); }); return s; }
const quiet = async (s, ms = 900, most = 9000) => { for (let t = 0; t < most; t += 100) { await wait(100); if (Date.now() - s.heard > ms) return; } };
const a = screen(); await a.open; await wait(400);
a.say({ t: "start", deck: [{ name: "Wastes", count: 60 }], first: "me", deckName: "S", commanders: [], opponents: [] }); await quiet(a, 1500);
a.say({ t: "stops", steps: ["MAIN1", "COMBAT_DECLARE_ATTACKERS", "MAIN2", "END_OF_TURN"] }); a.say({ t: "ok", player: ME }); await quiet(a, 1500);
for (let i = 0; i < 12 && !(a.last.through || a.last.blocks); i++) {
  const ask = a.last.prompt?.text || "";
  if (/attack/i.test(ask) && !/^Priority/.test(ask)) { a.say({ t: "board" }); await quiet(a, 500); for (const c of a.last.board.seats.find((s) => s.name === ME).battlefield.filter((x) => /Frogmite|Memnite/.test(x.name) && !x.attacking)) { a.say({ t: "card", cardId: c.id, player: ME }); await quiet(a, 400); } }
  a.say({ t: "ok", player: ME }); await quiet(a, 700);
}
console.log((a.last.through || a.last.blocks) ? "  asked what got through" : "  BAD never asked");
delete a.last.gameOver; a.say({ t: "concede" }); await quiet(a, 1500, 6000);
const over = Boolean(a.last.gameOver); console.log(over ? "  ok  given up" : "  BAD the game never ended");
const b = screen(); await b.open; await wait(1500); b.say({ t: "start", deck: [{ name: "Wastes", count: 60 }], first: "me", deckName: "S", commanders: [], opponents: [] }); for (let i = 0; i < 60 && !b.last.prompt; i++) await wait(100);
console.log(b.last.prompt ? "  ok  somebody else gets a table" : "  BAD nobody gets a table any more"); process.exit(over && b.last.prompt ? 0 : 1);
