package forge.intoplay;

import com.google.common.collect.Multimap;
import com.google.common.collect.Multiset;
import com.google.common.collect.Table;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardDamageHistory;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.zone.MagicStack;
import forge.game.zone.ZoneType;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * What a moment has counted: cards drawn and spells cast this turn, abilities
 * used once, counters, damage, what lasts until end of turn, extra turns.
 *
 * <p>Forge's {@link forge.game.GameSnapshot} puts every card back where it was,
 * but not these (its own TODOs say so): after taking back a draw of three, the
 * next one was the fourth card this turn, and Sneaky Snacker stayed where it was.
 *
 * <p>Going back happens within the same running game, so nothing has to be
 * translated into a copy: the values are read here as they are and written back
 * as they were. By reflection, because most have no way in from outside; a field
 * that Forge renames costs that one count, never the game.
 */
final class Tally {

    /** One field of one object, and what was in it. */
    private record Held(Field field, Object live, Object was) {
    }

    /** By card id: going back may put another object of the same card there. */
    private final Map<Integer, List<Held>> cards = new HashMap<>();
    private final Map<Integer, List<Held>> histories = new HashMap<>();
    private final Map<Object, List<Held>> rest = new java.util.IdentityHashMap<>();

    private static final java.util.Set<String> PLAYER = java.util.Set.of("lastDrawnCard", "diceRollsThisTurn", "discardedThisTurn",
            "sacrificedThisTurn", "playedLandsThisTurn", "attackedThisTurn", "attackedPlayersLastTurn", "attackedPlayersThisCombat",
            "spellsCastSinceBeginningOfLastTurn", "planeswalkedToThisTurn", "elementalBendThisTurn", "completedDungeons", "notes", "notedNum", "namedCard");
    private static final java.util.Set<String> GAME = java.util.Set.of("countersAddedThisTurn", "countersRemovedThisTurn",
            "leftBattlefieldThisTurn", "leftGraveyardThisTurn", "globalDamageHistory", "damageThisTurnLKI", "topLibsCast",
            "facedownWhileCasting", "numPiledGuessedSA", "monarch", "monarchBeginTurn", "initiative", "daytime");
    private static final java.util.Set<String> STACK = java.util.Set.of("thisTurnCast", "lastTurnCast", "thisTurnActivated",
            "triggerRepeats", "illegalAdditions");
    private static final java.util.Set<String> CARD = java.util.Set.of("monstrous", "renowned", "solved", "harnessed", "tributed",
            "saddled", "classLevel", "timesMutated", "planeswalkerAbilityActivated", "planeswalkerActivationLimitUsed",
            "hasBeenDealtDeathtouchDamage", "shieldCount", "discarded", "surveilled", "milled", "startedTheTurnUntapped",
            "numberTurnActivations", "numberGameActivations", "numberAbilityResolved", "damage", "counters",
            "chosenModesTurn", "chosenModesGame", "chosenModesYourCombat", "chosenModesYourLastCombat");

    /** Changes to a card are kept by when they came and which static ability they are from; 0 is none: "until end of turn". */
    private static final java.util.Set<String> UNTIL = java.util.Set.of("boostPT", "newPT", "changedCardKeywords", "changedCardTypes",
            "changedCardColors", "changedCardTraits", "hiddenExtrinsicKeywords");

    private static final Map<Class<?>, List<Field>> FIELDS = new java.util.concurrent.ConcurrentHashMap<>();

    Tally(final Game game) {
        for (Player p : game.getPlayers()) {
            rest.put(p, read(p, Player.class, f -> f.getType().isPrimitive() || PLAYER.contains(f.getName())));
        }
        rest.put(game, read(game, Game.class, f -> GAME.contains(f.getName())));
        rest.put(game.getStack(), read(game.getStack(), MagicStack.class, f -> STACK.contains(f.getName())));
        rest.put(game.getPhaseHandler(), read(game.getPhaseHandler(), PhaseHandler.class, f -> f.getName().startsWith("n") && f.getType() == int.class
                || f.getName().equals("planarDiceSpecialActionThisTurn") || f.getName().startsWith("extra") || f.getName().equals("playerPreviousTurn")));
        for (Card c : seen(game)) {
            cards.put(c.getId(), readCard(c));
            histories.put(c.getId(), read(c.getDamageHistory(), CardDamageHistory.class, f -> true));
        }
    }

    /** The libraries hold nothing that was counted, and are most of the cards. */
    private static Collection<Card> seen(final Game game) {
        List<Card> out = new ArrayList<>();
        for (Card c : game.getCardsInGame()) {
            if (c.getZone() != null && c.getZone().getZoneType() != ZoneType.Library) {
                out.add(c);
            }
        }
        return out;
    }

    private static List<Held> readCard(final Card c) {
        List<Held> l = read(c, Card.class, f -> CARD.contains(f.getName()) || UNTIL.contains(f.getName())
                || f.getName().endsWith("ThisTurn") || f.getName().endsWith("ThisCombat") || f.getName().equals("excessDamageThisTurnAmount"));
        l.addAll(read(c, GameEntity.class, f -> f.getName().equals("counters")));
        return l;
    }

    /** After Forge has put the cards back. */
    void putBack(final Game game) {
        rest.forEach((o, l) -> l.forEach(h -> write(o, h)));
        for (Card c : seen(game)) {
            List<Held> l = cards.get(c.getId());
            if (l == null) {
                continue;
            }
            for (Held h : l) {
                if (h.field().getName().equals("counters")) {
                    c.setCounters(com.google.common.collect.HashMultiset.create(counters(h.was())));
                } else if (UNTIL.contains(h.field().getName())) {
                    until(c, h);
                } else if (h.field().getName().equals("damage")) {
                    // Through the front door first, for the number that is shown.
                    c.setDamage(((List<?>) h.was()).stream().mapToInt(e -> (Integer) ((Object[]) e)[1]).sum());
                    write(c, h);
                } else {
                    write(c, h);
                }
            }
            histories.get(c.getId()).forEach(h -> write(c.getDamageHistory(), h));
            c.updateTypesForView();
            c.updateColorForView();
            c.updateAbilityTextForView();
            c.updatePTforView();
        }
    }

    @SuppressWarnings("unchecked")
    private static Collection<forge.game.card.CounterType> counters(final Object was) {
        return (Collection<forge.game.card.CounterType>) was;
    }

    /** Only what no static ability gives: those are worked out again by the engine. */
    @SuppressWarnings("unchecked")
    private static void until(final Card c, final Held h) {
        try {
            Table<Long, Long, Object> t = (Table<Long, Long, Object>) h.field().get(c);
            for (Long when : new ArrayList<>(t.column(0L).keySet())) {
                t.remove(when, 0L);
            }
            for (Object e : (List<?>) h.was()) {
                Object[] cell = (Object[]) e;
                if (Long.valueOf(0L).equals(cell[1])) {
                    // A card that left and came back is another object: what it had gained
                    // belongs to the old one, and could not be used from here (Urza's
                    // Saga, taken back from its last chapter, made no mana).
                    Object v = cell[2];
                    if (t != h.live()) {
                        if (v instanceof forge.game.card.ICardTraitChanges x) {
                            v = x.copy(c, false);
                        } else if (v instanceof forge.game.keyword.KeywordsChange x) {
                            v = x.copy(c, false);
                        }
                    }
                    t.put((Long) cell[0], 0L, v);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.out.println("tally: " + h.field().getName() + ": " + e);
        }
    }

    private static List<Held> read(final Object o, final Class<?> of, final Predicate<Field> which) {
        List<Held> out = new ArrayList<>();
        for (Field f : FIELDS.computeIfAbsent(of, Tally::fieldsOf)) {
            if (which.test(f)) {
                try {
                    Object v = f.get(o);
                    out.add(new Held(f, v, copy(v)));
                } catch (ReflectiveOperationException | RuntimeException e) {
                    System.out.println("tally: " + of.getSimpleName() + "." + f.getName() + ": " + e);
                }
            }
        }
        return out;
    }

    private static List<Field> fieldsOf(final Class<?> of) {
        List<Field> l = new ArrayList<>();
        for (Field f : of.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && !(f.getType().isPrimitive() && Modifier.isFinal(f.getModifiers()))) {
                try {
                    f.setAccessible(true);
                    l.add(f);
                } catch (RuntimeException e) {
                    System.out.println("tally: no way into " + f + ": " + e);
                }
            }
        }
        return l;
    }

    /** What was in a container, one level further down too; anything else as it is. */
    private static Object copy(final Object v) {
        if (v instanceof Table<?, ?, ?> t) {
            List<Object> l = new ArrayList<>();
            t.cellSet().forEach(e -> l.add(new Object[] {e.getRowKey(), e.getColumnKey(), inner(e.getValue())}));
            return l;
        }
        if (v instanceof Multimap<?, ?> m) {
            List<Object> l = new ArrayList<>();
            m.entries().forEach(e -> l.add(new Object[] {e.getKey(), e.getValue()}));
            return l;
        }
        if (v instanceof Map<?, ?> m) {
            List<Object> l = new ArrayList<>();
            m.forEach((k, x) -> l.add(new Object[] {k, inner(x)}));
            return l;
        }
        return v instanceof Collection<?> c ? new ArrayList<>(c) : v;
    }

    private static Object inner(final Object v) {
        if (v instanceof java.util.Stack<?> s) {
            java.util.Stack<Object> n = new java.util.Stack<>();
            n.addAll(s);
            return n;
        }
        if (v instanceof Multiset<?> s) {
            return com.google.common.collect.HashMultiset.create(s);
        }
        return v instanceof ArrayList<?> l ? new ArrayList<>(l) : v;
    }

    @SuppressWarnings("unchecked")
    private static void write(final Object o, final Held h) {
        try {
            boolean box = h.live() instanceof Table || h.live() instanceof Multimap || h.live() instanceof Map || h.live() instanceof Collection;
            if (!box) {
                if (!Modifier.isFinal(h.field().getModifiers())) {
                    h.field().set(o, h.was());
                }
                return;
            }
            Object now = h.field().get(o);
            if (now == null) {
                now = h.live();
                h.field().set(o, now);
            }
            List<Object> was = (List<Object>) h.was();
            if (now instanceof Table<?, ?, ?> t) {
                t.clear();
                was.forEach(e -> ((Table<Object, Object, Object>) t).put(((Object[]) e)[0], ((Object[]) e)[1], inner(((Object[]) e)[2])));
            } else if (now instanceof Multimap<?, ?> m) {
                m.clear();
                was.forEach(e -> ((Multimap<Object, Object>) m).put(((Object[]) e)[0], ((Object[]) e)[1]));
            } else if (now instanceof Map<?, ?> m) {
                m.clear();
                was.forEach(e -> ((Map<Object, Object>) m).put(((Object[]) e)[0], inner(((Object[]) e)[1])));
            } else {
                ((Collection<Object>) now).clear();
                ((Collection<Object>) now).addAll(was);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.out.println("tally: " + h.field().getName() + ": " + e);
        }
    }
}
