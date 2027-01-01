// A saved game goes on as it was: nobody is asked again, or pays again, for what
// entered the battlefield long ago.
//
//   node bridge/resume.mjs start ws://localhost:8181/play     a game, until it is saved
//   (stop the engine; in bridge/saves/<port>/<device>/last-state.txt put p0life=32 and p0battlefield=
//   Sacred Foundry;Stomping Ground|Tapped;Cavern of Souls|ChosenType:Elf;Siege Rhino;
//   Nissa, Voice of Zendikar|Counters:LOYALTY=2;Void Winnower   and start it again)
//   node bridge/resume.mjs go ws://localhost:8181/play        resume, and compare
const [what, url] = process.argv.slice(2);
const ws = new WebSocket(`${url}?device=resume-robot-0000001`), last = {}, asked = [], sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const ME = "Into Play", me = () => last.board?.seats?.find((s) => s.name === ME) || {}, send = (o) => ws.send(JSON.stringify(o));
ws.onmessage = (e) => {
  const m = JSON.parse(e.data);
  last[m.t] = m;
  if (what === "go" && m.t === "prompt" && /\?/.test(m.text || "")) asked.push({ t: "prompt", text: `${m.card || ""}: ${m.text}` });
  if (m.id != null && m.t !== "event" && !asked.some((a) => a.id === m.id)) {
    asked.push({ id: m.id, t: m.t, text: m.title || m.text || m.message });
    send({ t: "choose", id: m.id, picked: [m.options?.[0]?.i ?? 0] });
  }
};
await new Promise((r, no) => { ws.onopen = r; ws.onerror = () => no(new Error("no engine there")); });
await sleep(500);
send(what === "start" ? { t: "start", deck: [{ name: "Forest", count: 60 }], first: "me", deckName: "Resume", opponents: ["Cardboard"] } : { t: "resume" });
for (let i = 0; i < 60; i++) {
  send({ t: "board" });
  if (what === "start" && /keep/i.test(last.prompt?.text || "")) send({ t: "ok", player: ME });
  if (/^Priority/i.test(last.prompt?.text || "") && i > 25) break;
  await sleep(150);
}
await sleep(600);
const s = me();
console.log(JSON.stringify({ started: Boolean(last.board), life: s.life, asked, table: (s.battlefield || []).map((c) => `${c.name}${c.tapped ? " (tapped)" : ""} ${JSON.stringify(c.counters || {})}`) }, null, 1));
if (what === "go") {
  const held = last.board && s.life === 32 && !asked.length && s.battlefield?.length === 6;
  console.log(held ? "held" : "BAD: it must be 32 life, six cards and no question");
  process.exit(held ? 0 : 1);
}
process.exit(0);
