// Taking back is taking back everything: the turn's counts, counters, damage and
// "until end of turn" too, not only where the cards are.
//
//   node bridge/undo.mjs ws://localhost:8181/play      (state: bridge/states/undo.txt)
//
// Each thing is done, taken back and done again. After taking back, the table must
// read exactly as before; done again, exactly as the first time. (Sneaky Snacker
// stayed in the graveyard the second time: the cards drawn were still counted.)
const ws = new WebSocket(`${process.argv[2] || "ws://localhost:8181/play"}?device=undo-robot-00000001`);
const last = {}, sleep = (ms) => new Promise((r) => setTimeout(r, ms)), ME = "Into Play";
let bad = 0, aim = null, heard = 0;
const send = (o) => ws.send(JSON.stringify(o)), me = () => last.board?.seats?.find((s) => s.name === ME) || {};
const ok = (what, yes, more = "") => { console.log(`${yes ? "  ok " : "  BAD"} ${what}${yes ? "" : `  ${more}`}`); if (!yes) bad++; };
ws.onmessage = (e) => {
  const m = JSON.parse(e.data);
  m.n = ++heard;
  last[m.t] = m;
  if ((m.t === "prompt" || m.t === "buttons") && m.player) last[m.t + m.player] = m;
  if (m.t === "confirm" && m.id != null) send({ t: "choose", id: m.id, picked: [1] });
  if ((m.t === "choose" || m.t === "order" || m.t === "manipulate") && m.id != null && !m.revealOnly) {
    const n = Math.max(m.min ?? 0, m.t === "order" ? (m.options || []).length : 1);
    send({ t: "choose", id: m.id, picked: (m.options || []).slice(0, n).map((o) => o.i) });
  }
  if (m.t === "abilities" && m.id != null) send({ t: "choose", id: m.id, picked: [0] });
};
const cards = (l) => (l || []).map((c) => [c.name, c.tapped ? "T" : "", c.power ?? "", c.toughness ?? "", c.damage || "", JSON.stringify(c.counters || {}), c.sick ? "s" : ""].join("/")).sort();
const picture = () => { const s = me(); return JSON.stringify({ life: s.life, spells: s.spellsTurn, lands: s.landsPlayed, library: s.libraryCount ?? (s.library || []).length, hand: cards(s.hand), table: cards(s.battlefield), graveyard: cards(s.graveyard), them: (last.board?.seats || []).filter((x) => x.name !== ME).map((x) => x.life) }); };
const text = () => last[`prompt${ME}`]?.text || "", buttons = () => last[`buttons${ME}`], idle = () => /^Priority/i.test(text()) && !(last.board?.stack || []).length;
async function settle(ms = 9000) {
  let same = 0, was = "", hit = -9999;
  for (let t = 0; t < ms; t += 60) {
    if (t % 180 === 0) send({ t: "board" });
    const now = picture();
    same = idle() && now === was ? same + 1 : 0;
    if (same > 9) return true;
    was = now;
    // Whatever is on the way: a target, the cost, our own spell on the stack.
    if (aim && /^[\s\S]*Select (any )?target/.test(text())) {
      const c = (me().battlefield || []).find((x) => x.name === aim);
      if (c && t - hit > 700) { hit = t; send({ t: "card", cardId: c.id, player: ME }); }
    }
    if (t % 240 === 0 && buttons()?.okEnabled && (/pay|cost|mana/i.test(text()) || ((last.board?.stack || []).length && last.board.n > Math.max(buttons().n, last[`prompt${ME}`]?.n || 0)))) send({ t: "ok", player: ME });
    await sleep(60);
  }
  return false;
}
async function act(name, target) {
  aim = target || null; last.select = null;
  const c = [...(me().hand || []), ...(me().battlefield || [])].find((x) => x.name === name);
  if (!c) return false;
  send({ t: "card", cardId: c.id, player: ME });
  await sleep(350);
  return settle();
}
const undo = async () => {
  last.tell = null;
  send({ t: "rewind" });
  for (let i = 0; i < 80 && !/Back to/.test(last.tell?.lines?.[0] || ""); i++) await sleep(60);
  await sleep(250);
  return settle();
};

await new Promise((r) => (ws.onopen = r));
await sleep(400);
send({ t: "start", deck: [{ name: "Plains", count: 60 }], first: "me", deckName: "Undo", opponents: ["Cardboard"] });
for (let i = 0; i < 250 && !((me().hand || []).some((c) => c.name === "Concentrate") && idle()); i++) {
  if (i % 5 === 0) send({ t: "board" });
  if (/keep/i.test(text()) && buttons()?.okEnabled) send({ t: "ok", player: ME });
  await sleep(60);
}
await settle();
const only = process.argv[3];
for (const [name, target] of [["Concentrate"], ["Giant Growth", "Grizzly Bears"], ["Battlegrowth", "Grizzly Bears"], ["Shock", "Hill Giant"], ["Nissa, Voice of Zendikar"], ["Night's Whisper"]]) {
  if (only && only !== name) continue;
  const before = picture();
  const did = await act(name, target), first = picture();
  ok(`${name}: done`, did && first !== before, text());
  await undo(); if (process.env.SAY) console.log("      ", JSON.stringify(last.tell?.lines));
  ok(`${name}: taken back`, picture() === before, `\n      was ${before}\n      is  ${picture()}`);
  await act(name, target);
  ok(`${name}: done again, the same`, picture() === first, `\n      was ${first}\n      is  ${picture()}`);
  await undo(); if (process.env.SAY) console.log("      ", JSON.stringify(last.tell?.lines));
  ok(`${name}: and back`, picture() === before, "");
}
console.log(bad ? `${bad} wrong` : "all held");
process.exit(bad ? 1 : 0);
