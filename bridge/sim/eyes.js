// Runs inside the page, before it loads: what a robot sees of the game screen, and where it can tap.
// Needs a build made with VITE_ROBOT=1 (window.__ip3: the state, and where the board's cards are).
(() => {
  const R = (window.__robot = { refused: [], sent: [], pics: {}, seen: {} });
  const Real = window.WebSocket;
  window.WebSocket = class extends Real { send(d) { R.ws = this; try { const m = JSON.parse(d); if (m.t !== "board") R.sent.push(m.t === "start" || m.t === "join" ? { t: m.t, side: (m.side || []).reduce((n, c) => n + c.count, 0) } : { t: m.t }); if (R.sent.length > 40) R.sent.shift(); } catch { /* not ours */ } super.send(d); } };
  window.addEventListener("ip3-rejected", (e) => R.refused.push({ id: e.detail?.cardId, at: Date.now() }));
  const st = () => window.__ip3?.state || null, seat = (s) => (s?.board?.seats || []).find((x) => x.name === s.me) || {};
  // A point of it that a finger would reach, or null.
  const point = (e) => {
    const r = e.getBoundingClientRect();
    if (r.width < 6 || r.height < 6 || r.bottom < 4 || r.right < 4 || r.top > innerHeight - 4 || r.left > innerWidth - 4) return null;
    for (const [a, b] of [[0.5, 0.5], [0.3, 0.3], [0.7, 0.7], [0.15, 0.5], [0.5, 0.12], [0.88, 0.88], [0.5, 0.9]]) {
      const x = r.left + r.width * a, y = r.top + r.height * b, t = x > 0 && y > 0 && x < innerWidth && y < innerHeight && document.elementFromPoint(x, y);
      if (t && (e === t || e.contains(t))) return [x, y];
    }
    return null;
  };
  const shown = (e) => { const s = getComputedStyle(e), r = e.getBoundingClientRect(); return s.visibility !== "hidden" && s.display !== "none" && +s.opacity > 0.05 && r.width > 6 && r.height > 6; };
  const word = (e) => (e.getAttribute("aria-label") || e.textContent || "").replace(/\s+/g, " ").trim().slice(0, 70);
  const TAP = "button,[role=button],[role=checkbox],[data-pick],[data-option],[data-card],[data-number-wedge],[data-pile-card],[data-trigger],[data-commander-to]";
  const overlays = () => [...document.querySelectorAll("[data-ip-ask],[data-ip-overlay],[role=dialog],[data-sideboard],[data-card-pick]")].filter(shown);
  R.point = (sel) => { const e = document.querySelector(sel); return e && point(e); };
  R.card = (id) => {
    const el = document.querySelector(`[data-hand-card="${id}"],[data-their-id="${id}"],[data-commander="${id}"]`);
    if (el && shown(el)) { const p = point(el); return p ? { p, el: true } : { covered: true }; }
    const r = window.__ip3?.cardRect?.current?.(id);
    if (!r) return null;
    for (const [a, b] of [[0.5, 0.5], [0.12, 0.5], [0.12, 0.85], [0.5, 0.9], [0.85, 0.5]]) { const x = r.x + r.w * a, y = r.y + r.h * b; if (document.elementFromPoint(x, y)?.tagName === "CANVAS") return { p: [x, y] }; }
    return { covered: true };
  };
  const reach = () => [...document.querySelectorAll("[data-hand-fan],[data-hand-card],button,[role=button]")].filter((e) => !e.closest("[data-their-id],[data-piles],[data-stack-id]")).filter((e) => { const s = getComputedStyle(e), r = e.getBoundingClientRect(); return shown(e) && r.width > 8 && r.height > 8 && r.top < innerHeight - 6 && r.left < innerWidth - 6 && r.bottom > 6 && r.right > 6 && (s.pointerEvents !== "none" || e.matches("[data-hand-card],[data-hand-fan]")); }).filter((e) => !point(e)).map((e) => e.dataset.handCard ? "a hand card" : word(e));
  const pool = (o) => Object.values(o || {}).reduce((n, v) => n + v, 0);
  const sign = (c) => `${c.name}${c.attachedTo || ""}${c.tapped ? "T" : ""}${JSON.stringify(c.counters || {})}`;
  R.look = () => {
    const s = st(), o = { crash: /hit a problem|Something broke/i.test(document.body.innerText.slice(0, 4000)) };
    if (!s) return { ...o, none: true, text: document.body.innerText.slice(0, 120) };
    const m = seat(s), ask = s.ask, mine = Boolean(ask?.ready && (ask.player === s.me || !s.versus) && !/^Waiting for/.test(ask.text || "")), over = overlays(), top = over[over.length - 1];
    Object.assign(o, {
      me: s.me, versus: s.versus, turn: s.board?.turn || s.turn || 0, whose: s.turnPlayer, step: s.step, mine, lobby: s.lobby ? { host: s.lobby.youHost, full: s.lobby.full } : null, room: s.room || null, idle: s.idle, fatal: s.fatal || null, gameOver: s.gameOver ? { winner: s.gameOver.winner } : null,
      ask: ask ? { text: String(ask.text || "").slice(0, 300), ok: ask.ok, cancel: ask.cancel, okOn: ask.okEnabled, cancelOn: ask.cancelEnabled, pay: Boolean(ask.pay) } : null,
      life: m.life, hand: (m.hand || []).map((c) => ({ id: c.id, name: c.name, types: c.types })), field: (m.battlefield || []).map((c) => ({ id: c.id, name: c.name, tapped: c.tapped, types: c.types, makes: Boolean(c.makes) })),
      playable: s.playable || [], lit: s.highlighted || [], stack: (s.board?.stack || []).map((x) => x.name || x.text || "").slice(0, 6), pool: pool(m.mana), rewind: s.board?.rewind || 0,
      select: s.select ? { min: s.select.min, max: s.select.max, cards: (s.select.cards || []).map((c) => ({ id: c.id, name: c.name })), valid: s.select.valid, stack: s.select.stack } : null,
      question: s.question ? { kind: s.question.kind || s.question.t, id: s.question.id, title: String(s.question.title || s.question.message || s.question.text || "").slice(0, 160), options: (s.question.options || []).map((x) => ({ label: x.label, cardId: x.cardId })).slice(0, 60) } : null,
      tell: s.tell || null, refused: R.refused.splice(0), sent: R.sent.filter((x) => x.side != null),
      pips: [...document.querySelectorAll("[aria-label^='White '],[aria-label^='Blue '],[aria-label^='Black '],[aria-label^='Red '],[aria-label^='Green '],[aria-label^='Colorless ']")].filter((e) => e.tagName === "SPAN" && shown(e)).reduce((n, e) => n + (parseInt(e.textContent, 10) || 0), 0),
      notes: [...document.querySelectorAll("[data-zone-note]")].map((e) => e.textContent.slice(0, 60)),
      pick: Boolean(document.querySelector('[data-hand-fan="pick"]')),
    });
    o.fp = [o.turn, o.whose, o.step, o.life, o.stack.length, o.pool, (m.hand || []).map((c) => c.name).sort().join(), (m.battlefield || []).map(sign).sort().join(), (m.graveyard || []).length, (m.exile || []).length, m.landsPlayed, m.spellsTurn, mine].join("|");
    o.now = [o.fp, o.question?.id, ask?.at, o.lit.join(), o.select && o.select.cards.length, top && word(top).slice(0, 40)].join("|");
    if (top) {
      const els = [...top.querySelectorAll(TAP)].filter((e) => shown(e) && !e.disabled && !e.closest("[data-peek]"));
      const field = [...top.querySelectorAll("input:not([type=checkbox]):not([type=range])")].find(shown);
      o.over = { title: word(top), field: field ? { p: point(field), v: field.value } : null, kind: [...top.attributes].map((a) => a.name).filter((n) => n.startsWith("data-")).concat([...top.querySelectorAll("*")].slice(0, 40).flatMap((e) => [...e.attributes].map((a) => a.name)).filter((n) => /^data-(card-pick|options|number|yes-no|pile-sheet|trigger-order|pay|commander-where|blocks|split|sideboard)$/.test(n))).filter((v, i, a) => a.indexOf(v) === i).join(" "),
        acts: els.map((e) => ({ w: word(e), p: point(e), on: e.getAttribute("aria-checked") === "true" || e.getAttribute("aria-pressed") === "true", bare: e.getBoundingClientRect().height < e.getBoundingClientRect().width && !e.matches("[data-pick],[data-card],[data-pile-card],[data-trigger]") && !e.querySelector("img,canvas,svg image,[data-card-tile]") })) };
    }
    o.pad = Boolean([...document.querySelectorAll("button")].find((b) => /^[−-]5$/.test(b.textContent.trim()) && shown(b)));
    o.loose = [...document.querySelectorAll("button")].filter((e) => shown(e) && !e.closest("[data-their-id],[data-piles],[data-stack-id],[data-ip-ring],[data-hand-fan],[data-peek]")).map((e) => ({ w: word(e), p: point(e) })).filter((b) => b.p);
    o.ring = { next: R.point("[data-ring-next]"), alt: R.point("[data-ring-alt]"), altSays: document.querySelector("[data-ring-alt]")?.getAttribute("aria-label") || null, says: document.querySelector("[data-ring-next]")?.getAttribute("aria-label") || document.querySelector("[data-ring-next]")?.textContent || "" };
    return o;
  };
  R.reach = () => (overlays().length || document.querySelector("[data-zone-note]") ? [] : reach());
  // One picture that two cards of different names have been drawn with.
  R.pictures = () => {
    const s = st(), names = new Map((s?.board?.seats || []).flatMap((x) => x.battlefield || []).filter((c) => !c.faceDown && !c.copy).map((c) => [String(c.id), c.name])), bad = [];
    for (const [id, uri] of window.__ip3?.cardRect?.pics?.() || []) { const n = names.get(String(id)); if (!n || !uri || /back/.test(uri)) continue; const was = (R.pics[uri] ||= n); if (was !== n) bad.push(`${n} drawn as ${was}`); }
    return bad;
  };
})();
