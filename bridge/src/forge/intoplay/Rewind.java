package forge.intoplay;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import forge.game.Game;
import forge.game.GameSnapshot;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.List;

/**
 * "Take that back" — the kitchen-table undo, for casual games.
 *
 * <p>Forge's own undo only reaches back as far as mana taps, which is the
 * right rule for a tournament and the wrong one for testing a deck at a table,
 * where "wait, I meant the other land" is normal. This keeps a short history
 * of the game — one moment per step in which something could be done — and
 * puts the game back to the moment the player picks.
 *
 * <p>Taken with Forge's own {@link GameSnapshot} (the full copy its
 * experimental restore uses), at the one safe moment there is: when a seat is
 * about to be asked what to do with priority — nothing half-cast, nothing
 * half-resolved. Being asked again in the same step with nothing changed
 * (priority going round) is the same moment; a new step, or anything done,
 * is a new one. So "pass the turn" can be taken back too.
 *
 * <p>Going back is not done underneath the game while it waits for someone
 * (in a two-player game that was the other player, and nothing visibly moved).
 * The waiting is ended instead ({@link Signal}), and {@code BridgeMain.playOn}
 * restores the moment and restarts the game loop there, with priority to
 * whoever had it then — the way a crash is recovered from.
 *
 * <p>What it does not do: hidden information stays as it was — the library
 * keeps its order, so taking back a draw and drawing again draws the same
 * card. Their cardboard is theirs to take back at the table.
 */
final class Rewind {

    /** At most, each a full copy of the game; how many there is room for is the engine's to say. */
    static final int KEEP = Integer.getInteger("intoplay.rewinds", 40);

    /** Each moment's own number. Never a position: the list is trimmed from the
     *  front while a player is still deciding, and a position would by then
     *  mean another moment. */
    private int nextId = 1;

    private final class Entry {
        final int id = nextId++;
        final GameSnapshot snapshot;
        final String key;
        /** The stack instances in it — removed from the game on restore if not here. */
        final java.util.Set<Integer> stackIds;
        /** Who was about to get priority. */
        final String priority;
        final int turn;
        final String step;
        final String whose;
        /** What had just happened, as the game log says it. */
        final String after;
        /** The libraries, in order: a card drawn or looked for since is not nothing. */
        String libraries;
        /** Who put the top of the stack there, or null when it is empty. */
        String topOf;
        /** What had been counted by then, which Forge's copy leaves out. */
        Tally tally;
        /** What each seat chose here, when it was really asked: a card's name, or "" for passing. */
        final java.util.Map<String, String> chose = new java.util.HashMap<>();

        Entry(final GameSnapshot snapshot0, final String key0, final java.util.Set<Integer> stackIds0, final String priority0,
              final int turn0, final String step0, final String whose0, final String after0) {
            snapshot = snapshot0;
            key = key0;
            stackIds = stackIds0;
            priority = priority0;
            turn = turn0;
            step = step0;
            whose = whose0;
            after = after0;
        }

        String label() {
            return "Turn " + turn + " · " + step + (whose == null ? "" : " (" + whose + "'s turn)");
        }
    }

    private final List<Entry> history = new ArrayList<>();
    private volatile Game forGame;
    /** How many moments there are, to be read without waiting for anybody: see {@link #available}. */
    private volatile int held;

    /** Thrown out of a seat's wait for priority to go back (see playOn). */
    static final class Signal extends RuntimeException {
        Signal() {
            super("going back", null, false, false);
        }
    }

    /** The moment asked for (its id), and what to tell everyone. */
    private Integer pending;
    private String pendingSaid;
    /** Someone is waiting for priority right now — the only time going back can start. */
    volatile boolean inPriority;
    /** Who that is. */
    volatile String waitingSeat;
    /**
     * Who is choosing attackers or blockers. No priority to stop in, but the
     * very next thing after it is one: the choice is closed as it stands and
     * the game goes back from there.
     */
    volatile String declaring;

    /** Every moment remembered is saved too, for "Resume the last game". */
    private final Saves saves;
    private final java.util.function.IntSupplier keep;

    Rewind(final Saves saves0, final java.util.function.IntSupplier keep0) {
        saves = saves0;
        keep = keep0;
    }

    /** This game is over: nothing to go back to, and its copies are most of what a table holds. */
    synchronized void forget(final Game game) {
        if (game == forGame) {
            history.clear();
            held = 0;
            forGame = null;
            cancelRequest();
        }
    }

    /** On the game thread, as a seat is given priority. */
    synchronized void remember(final Game game) {
        if (game != forGame) {
            history.clear();
            held = 0;
            forGame = game;
            pending = null;
        }
        try {
            forge.game.phase.PhaseHandler ph = game.getPhaseHandler();
            String step = ph.getPhase() == null ? "the start" : ph.getPhase().nameForUi;
            String key = signature(game) + "#" + ph.getPhase();
            Entry top = history.isEmpty() ? null : history.get(history.size() - 1);
            // The same moment, asked again (priority going round between the
            // players): nothing new to copy or save. A full copy of the game
            // at every pass was most of the engine's work in a two-player game.
            if (top != null && top.key.equals(key)) {
                return;
            }
            GameSnapshot snap = new GameSnapshot(game);
            snap.makeCopy();
            // On disk too, for "Resume the last game".
            saves.snapshot(game);
            java.util.Set<Integer> ids = new java.util.HashSet<>();
            for (SpellAbilityStackInstance si : game.getStack()) {
                ids.add(si.getId());
            }
            Player pr = ph.getPriorityPlayer();
            String after = "";
            try {
                List<forge.game.GameLogEntry> log = game.getGameLog().getLogEntries(null);
                // The newest thing DONE — not a step changing or mana floating.
                if (log != null) {
                    for (forge.game.GameLogEntry le : log) {
                        forge.game.GameLogEntryType ty = le.type();
                        if (ty != forge.game.GameLogEntryType.PHASE && ty != forge.game.GameLogEntryType.TURN
                                && ty != forge.game.GameLogEntryType.MANA && ty != forge.game.GameLogEntryType.INFORMATION) {
                            after = le.message();
                            break;
                        }
                    }
                }
            } catch (RuntimeException e) {
                after = "";
            }
            Entry e = new Entry(snap, key, ids, pr == null ? null : pr.getName(), ph.getTurn(), step,
                    ph.getPlayerTurn() == null ? null : ph.getPlayerTurn().getName(), after);
            e.tally = new Tally(game);
            StringBuilder lib = new StringBuilder();
            for (Player p : game.getPlayers()) {
                p.getCardsIn(ZoneType.Library).forEach(c -> lib.append(c.getId()).append(','));
                lib.append('|');
            }
            e.libraries = lib.toString();
            if (!game.getStack().isEmpty() && game.getStack().peek().getActivatingPlayer() != null) {
                e.topOf = game.getStack().peek().getActivatingPlayer().getName();
            }
            history.add(e);
            for (int most = keep.getAsInt(); history.size() > most;) {
                history.remove(0);
            }
            held = history.size();
        } catch (RuntimeException e) {
            // Experimental in Forge; a snapshot that fails costs one moment,
            // never the game.
            System.out.println("rewind: snapshot failed: " + e);
        }
    }

    /**
     * What a seat did with the present moment: something played or activated,
     * or (null or empty) a pass. Only when it was really asked; the engine
     * passes many moments by itself.
     */
    synchronized void chose(final Game game, final String seat, final List<forge.game.spellability.SpellAbility> what) {
        if (game != forGame || history.isEmpty()) {
            return;
        }
        String name = "";
        if (what != null && !what.isEmpty()) {
            Card c = what.get(0).getHostCard();
            name = c == null || c.isFaceDown() || what.get(0).isCastFaceDown() ? "a face-down card" : c.getName();
        }
        history.get(history.size() - 1).chose.put(seat, name);
    }

    /**
     * Something their cardboard did, said by hand while this seat has priority: an
     * action like any other, to be taken back by itself. The moment before it
     * is the present one, and what came after is remembered as the next.
     */
    void declared(final Game game, final String seat, final String what, final Runnable enact) {
        boolean mine = inPriority && seat.equals(waitingSeat);
        if (mine) {
            remember(game);
        }
        // Not while holding this: it may ask the player something (a trigger's target),
        // and everybody who sends a board would wait for that answer, the answer itself too.
        enact.run();
        synchronized (this) {
            if (mine && game == forGame && !history.isEmpty()) {
                Entry before = history.get(history.size() - 1);
                remember(game);
                if (history.get(history.size() - 1) != before) {
                    before.chose.put(seat, what);
                }
            }
        }
    }

    /**
     * The moment a seat's last action was made in: a tap on "Take back". Not
     * simply one moment back: with a creature just resolved, that is the
     * creature still on the stack, and it would only resolve again. Letting
     * one's own spell resolve is therefore no action of its own; playing
     * something is, and so is passing (the step, the turn, or their spell).
     * -1 when there is none.
     */
    synchronized int lastActionOf(final Game game, final String seat) {
        if (game != forGame) {
            return -1;
        }
        for (int i = history.size() - 2; i >= 0; i--) {
            Entry e = history.get(i);
            String did = e.chose.get(seat);
            if (did != null && !(did.isEmpty() && seat.equals(e.topOf))) {
                return e.id;
            }
        }
        return -1;
    }

    /**
     * Whether going back there touches only this seat: the same turn and step,
     * nobody else has chosen anything since, and no library has moved. A land
     * just played or tapped: no need to ask the other player for that.
     */
    synchronized boolean onlyOurs(final int id, final String seat) {
        int i = indexOf(id);
        if (i < 0) {
            return false;
        }
        Entry from = history.get(i), now = history.get(history.size() - 1);
        if (from.turn != now.turn || !java.util.Objects.equals(from.step, now.step) || !java.util.Objects.equals(from.libraries, now.libraries)) {
            return false;
        }
        for (int k = i; k < history.size(); k++) {
            if (history.get(k).chose.keySet().stream().anyMatch(s -> !s.equals(seat))) {
                return false;
            }
        }
        return true;
    }

    /** That moment in words: "before Grizzly Bears, turn 3". */
    synchronized String actionLabel(final int id, final String seat) {
        int i = indexOf(id);
        if (i < 0) {
            return null;
        }
        Entry e = history.get(i);
        String did = e.chose.get(seat);
        return did == null || did.isEmpty() ? e.label() : "before " + did + ", turn " + e.turn;
    }

    /** How many moments can be gone back to. Every board says it, from any thread: it waits for nobody. */
    int available(final Game game) {
        return game == forGame ? Math.max(0, held - 1) : 0;
    }

    /** The moments to go back to, newest first (not the present one). */
    synchronized JsonArray list(final Game game) {
        JsonArray a = new JsonArray();
        if (game != forGame) {
            return a;
        }
        for (int i = history.size() - 2; i >= 0; i--) {
            Entry e = history.get(i);
            JsonObject o = new JsonObject();
            o.addProperty("i", e.id);
            o.addProperty("turn", e.turn);
            o.addProperty("step", e.step);
            if (e.whose != null) {
                o.addProperty("whose", e.whose);
            }
            // What was done since: the moment after this one says it.
            Entry next = history.get(i + 1);
            if (next.after != null && !next.after.isEmpty() && !next.after.equals(e.after)) {
                o.addProperty("undoes", next.after);
            }
            o.addProperty("label", e.label());
            a.add(o);
        }
        return a;
    }


    synchronized String labelOf(final int id) {
        int i = indexOf(id);
        return i < 0 ? null : history.get(i).label();
    }

    private int indexOf(final int id) {
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i).id == id) {
                return i;
            }
        }
        return -1;
    }

    /** Nobody could be released to go back: forget it was asked. */
    synchronized void cancelRequest() {
        pending = null;
        pendingSaid = null;
    }

    /** Ask to go back to a moment; the seat waiting for priority is released next. */
    synchronized boolean request(final Game game, final int id, final String said) {
        int i = indexOf(id);
        if (game != forGame || i < 0 || i >= history.size() - 1) {
            return false;
        }
        pending = id;
        pendingSaid = said;
        return true;
    }

    /** Still not gone back (the engine would not let the choice be closed): the wish is dropped, once. */
    synchronized boolean giveUp(final int id) {
        if (pending == null || pending != id) {
            return false;
        }
        cancelRequest();
        return true;
    }

    synchronized boolean isPending() {
        return pending != null;
    }

    /**
     * On the game thread, out of the game loop (playOn): put the game back to
     * the moment asked for and make it the present one. Returns what to tell
     * the players, or null if it could not be done.
     */
    synchronized String goToPending(final Game game) {
        Integer id = pending;
        String said = pendingSaid;
        pending = null;
        pendingSaid = null;
        int i = id == null ? -1 : indexOf(id);
        if (game != forGame || i < 0) {
            return null;
        }
        Entry target = history.get(i);
        while (history.size() > i + 1) {
            history.remove(history.size() - 1);
        }
        held = history.size();
        target.chose.clear(); // chosen again from here
        return restore(game, target) ? (said != null ? said : "Back to " + target.label() + ".") : null;
    }

    /**
     * The engine threw in the middle of the game loop (a rules corner Forge
     * gets wrong). Rather than end the game, put it back to the last moment
     * remembered and carry on. Each call goes one moment further back, so a
     * moment that throws again is left behind. Returns the step it went back
     * to, or null if there is none.
     */
    synchronized String recover(final Game game) {
        if (game != forGame || history.isEmpty()) {
            return null;
        }
        Entry target = history.remove(history.size() - 1);
        held = history.size();
        return restore(game, target) ? target.step : null;
    }

    /** Restore a moment and hand priority back exactly there, for mainGameLoop. */
    private boolean restore(final Game game, final Entry target) {
        try {
            target.snapshot.restoreGameState(game);
            // Forge's restore adds what the stack is missing but never removes
            // what it has extra — it was written to roll back a cast in progress.
            List<SpellAbilityStackInstance> now = new ArrayList<>();
            game.getStack().forEach(now::add);
            for (SpellAbilityStackInstance si : now) {
                if (!target.stackIds.contains(si.getId())) {
                    game.getStack().remove(si);
                }
            }
            target.tally.putBack(game);
            forge.game.phase.PhaseHandler ph = game.getPhaseHandler();
            fixCombat(ph);
            Player who = null;
            for (Player p : game.getPlayers()) {
                if (p.getName().equals(target.priority)) {
                    who = p;
                }
            }
            ph.setPriority(who != null ? who : ph.getPlayerTurn());
            java.lang.reflect.Field f = forge.game.phase.PhaseHandler.class.getDeclaredField("givePriorityToPlayer");
            f.setAccessible(true);
            f.setBoolean(ph, true);
            game.getAction().checkStateEffects(true);
            game.updateStackForView();
            game.updateCombatForView();
            game.updatePhaseForView();
            game.updateTurnForView();
            game.updatePlayerTurnForView();
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.out.println("rewind: restore failed: " + e);
            e.printStackTrace(System.out);
            return false;
        }
    }

    /**
     * Forge's restore ends whatever combat there was and copies back only a
     * combat the snapshot had. Put back in a combat step without one, the next
     * step (declare attackers) reached for it and the game stopped. A combat
     * step always has one: an empty one is right.
     */
    private static void fixCombat(final forge.game.phase.PhaseHandler ph) {
        if (ph.getCombat() == null && ph.getPhase() != null && ph.getPlayerTurn() != null
                && java.util.EnumSet.of(forge.game.phase.PhaseType.COMBAT_BEGIN, forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS,
                        forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS, forge.game.phase.PhaseType.COMBAT_FIRST_STRIKE_DAMAGE,
                        forge.game.phase.PhaseType.COMBAT_DAMAGE, forge.game.phase.PhaseType.COMBAT_END).contains(ph.getPhase())) {
            ph.setCombat(new forge.game.combat.Combat(ph.getPlayerTurn()));
        }
    }

    /** What counts as "something happened": everything but the step. */
    private static String signature(final Game game) {
        StringBuilder b = new StringBuilder();
        b.append(game.getPhaseHandler().getTurn()).append('|');
        for (Player p : game.getPlayers()) {
            b.append(p.getName()).append(':').append(p.getLife()).append(':')
                    .append(p.getCounters()).append(':').append(p.getManaPool().totalMana()).append(':')
                    .append(p.getLandsPlayedThisTurn()).append('|');
            for (ZoneType z : new ZoneType[] {ZoneType.Hand, ZoneType.Library, ZoneType.Battlefield,
                    ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command}) {
                b.append(z.name().charAt(0));
                for (Card c : p.getCardsIn(z)) {
                    b.append(c.getId());
                    if (z == ZoneType.Battlefield) {
                        b.append(c.isTapped() ? 't' : 'u').append(c.getCounters()).append(c.getDamage());
                    }
                    b.append(',');
                }
            }
        }
        for (SpellAbilityStackInstance si : game.getStack()) {
            b.append('s').append(si.getSourceCard() == null ? 0 : si.getSourceCard().getId());
        }
        return b.toString();
    }
}
