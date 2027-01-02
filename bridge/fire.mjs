// A trigger set off by hand asks for its target: this table still answers meanwhile, and so do the others.
//   node bridge/fire.mjs ws://localhost:8161/play      (state: bridge/states/fire.txt)
const url = process.argv[2] || "ws://localhost:8161/play", ME = "Into Play", wait = (ms) => new Promise((r) => setTimeout(r, ms));
function screen() { const ws = new WebSocket(`${url}?device=${crypto.randomUUID().replaceAll("-", "")}`), s = { last: {}, heard: 0, say: (o) => ws.send(JSON.stringify(o)) }; ws.onmessage = (e) => { const m = JSON.parse(e.data); s.last[m.t] = m; s.heard = Date.now(); }; s.open = new Promise((r) => { ws.onopen = () => r(true); setTimeout(() => r(false), 6000); }); return s; }
const quiet = async (s, ms = 900, most = 9000) => { for (let t = 0; t < most; t += 100) { await wait(100); if (Date.now() - s.heard > ms) return; } }, start = { t: "start", deck: [{ name: "Wastes", count: 60 }], first: "me", deckName: "S", commanders: [], opponents: [] };
let bad = 0; const ok = (w, y) => { console.log(`${y ? "  ok " : "  BAD"} ${w}`); if (!y) bad++; };
const until = async (f, ms = 7000) => { for (let t = 0; t < ms && !f(); t += 100) await wait(100); return Boolean(f()); };
const a = screen(); await a.open; await wait(400); a.say(start); await quiet(a, 1500); a.say({ t: "ok", player: ME }); await quiet(a, 1500); a.say({ t: "board" }); await quiet(a);
const artist = a.last.board.seats.find((s) => s.name === ME).battlefield.find((c) => c.name === "Blood Artist");
a.say({ t: "declare", what: "triggers", cardId: artist.id }); await until(() => a.last.triggerList);
a.say({ t: "declare", what: "fire", cardId: artist.id, i: a.last.triggerList?.options?.[0]?.i ?? 0 });
ok("the trigger asks for a target", await until(() => a.last.targeting));
delete a.last.board; a.say({ t: "board" }); ok("this table still answers", await until(() => a.last.board));
const b = screen(); await b.open; await wait(800); b.say(start); ok("somebody else can play", await until(() => b.last.prompt));
a.say({ t: "seat", name: a.last.board?.offTable || "Phantom", player: ME }); ok("and the target is taken", await until(() => (a.last.board?.stack || []).length || a.last.targetingDone));
process.exit(bad ? 1 : 0);
