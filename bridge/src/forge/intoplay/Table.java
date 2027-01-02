package forge.intoplay;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

import forge.interfaces.IGameController;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * One table: its room and code, the screens at it, and everything about the
 * game they play. The engine holds many, each unaware of the others
 * ({@link BridgeServer} opens them and brings each screen to its own); what
 * they share is Forge's card database, which nobody writes to.
 *
 * <h2>Threads</h2>
 *
 * Netty's event loop is the socket thread; the game runs on its own. Replies
 * therefore arrive on a different thread from the one that is blocked, which is
 * exactly what Forge requires — it throws if its input latch is awaited from the
 * thread it considers the UI.
 *
 * <p>Taps and presses go one step further, onto the table's input thread,
 * because they can themselves end in a question (see channelRead0) and the
 * socket thread is the only one that can deliver its answer. One such thread for
 * each table: a question at one must not hold up the taps at another.
 */
final class Table {

    // ------------------------------------------------------------------
    // What a table owns. Nothing of one is reachable from another: whatever
    // needs its game, its save or its take-back history is handed the table.
    // ------------------------------------------------------------------

    /** The device that opened it ("" for one that did not say), which always gets it back. */
    final String device;
    final Saves saves;
    final Rewind rewind;
    /** The newest messages to and from its screens, for a report. */
    final Reports.Wire wire = new Reports.Wire();
    final Pace pace = new Pace();
    /** The game being played, for declarations that arrive over the socket. */
    volatile forge.game.Game game;
    /**
     * Its event forwarder, which batches events until the engine next waits for
     * input. A declaration changes the game without changing the input, so its
     * events (the log lines, a card leaving the battlefield) sat in the buffer
     * until something else happened. Declarations flush it themselves.
     */
    volatile forge.gui.control.GameEventForwarder forwarder;
    /**
     * The seats that sit across the table, whose cards are cardboard: one for
     * each opponent, named by the player ("Mark", "Anna"), so "each opponent"
     * counts right and every life total is a real engine player. offTable is
     * the first of them: the one "their table", blocks and the "who goes
     * first" answer refer to. Empty between two real players.
     */
    volatile String offTable = "Phantom";
    volatile java.util.List<String> opponents = java.util.List.of("Phantom");
    volatile TheirSide theirSide;
    volatile CardboardBlocks blocks;

    boolean isOffTable(final String name) {
        return name != null && opponents.contains(name);
    }

    private final BiConsumer<BridgeGui, JsonObject> onReady;
    private final boolean startOnConnect;
    /** Whether this connection's game has begun, so a second start is ignored. */
    private final AtomicBoolean started = new AtomicBoolean();
    private final java.util.concurrent.ScheduledExecutorService work;
    private volatile Channel client;
    private volatile BridgeGui gui;

    // Two real players (see BridgeMain.runVersus): the host waiting for the
    // second player, then one gui and one screen per player.
    private volatile JsonObject versusHost;
    private volatile Channel versusHostChannel;
    private final java.util.Map<String, BridgeGui> seatGuis = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Channel> seatChannels = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<Channel, String> channelSeat = new java.util.concurrent.ConcurrentHashMap<>();
    /** The two-player game has reached its end (or failed). */
    private volatile boolean versusOver;
    /** Which two-player game that is about: an old one ends after the next has begun. */
    private volatile Object versusGame;
    /** What each player of it plays, for a rematch: name to start message, host first. */
    private volatile java.util.LinkedHashMap<String, JsonObject> pair = new java.util.LinkedHashMap<>();

    /**
     * A two-player game still being played: not over, and at least one of
     * its players still connected. A finished or abandoned one (both screens
     * closed) does not keep the table "full" — the next screen starts fresh.
     */
    private boolean versusLive() {
        if (seatGuis.isEmpty() || versusOver) {
            return false;
        }
        if (seatChannels.values().stream().anyMatch(c -> c != null && c.isActive())) {
            return true;
        }
        // Nobody connected: tablets asleep, a dropped Wi-Fi, a player
        // reloading. Kept for ten minutes, so they can come back to it.
        return System.currentTimeMillis() - lastSeatSeen < ABANDONED_MS;
    }

    // ------------------------------------------------------------------
    // Take-backs between two players: asked, not taken.
    // ------------------------------------------------------------------

    /** Which seat a two-player gui speaks for (null for a single-screen game). */
    private String seatOfGui(final BridgeGui g) {
        for (java.util.Map.Entry<String, BridgeGui> e : seatGuis.entrySet()) {
            if (e.getValue() == g) {
                return e.getKey();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Between games, two players: a rematch or a new game is asked of the
    // other one, and leaving is told. Nobody is left looking at a game that
    // the other one has walked away from.
    // ------------------------------------------------------------------

    /** Both change cards with their sideboards: the same match, so whoever lost goes first. */
    private volatile boolean siding;
    private volatile String sideFirst;
    /** Who wants what next ("rematch", "side": the same with sideboards, or "new"), waiting for the other player's answer. */
    private volatile String nextFrom;
    private volatile String nextWhat;
    /** Both have agreed on a new game and are choosing decks: who is ready, with what. */
    private volatile java.util.Map<String, JsonObject> regroup;

    /** Best of one or three, as the host said, and the games each has won. */
    private volatile int bestOf = 1;
    private final java.util.Map<String, Integer> wins = new java.util.concurrent.ConcurrentHashMap<>();
    /** The game whose end is in `wins` already: both screens are told of it. */
    private volatile forge.game.Game counted;

    private static int bestOf(final JsonObject setup) {
        return setup != null && setup.has("bestOf") && setup.get("bestOf").isJsonPrimitive() && setup.get("bestOf").getAsInt() == 3 ? 3 : 1;
    }

    /** A match that is not decided: the next game is part of it, and nobody is asked whether. */
    private boolean matchGoesOn() {
        return bestOf > 1 && wins.values().stream().noneMatch(n -> n > bestOf / 2);
    }

    /** {"bestOf":3,"wins":{"Ann":1,"Bob":0},"over":false}, for the end of a game and for a screen that comes back. */
    private synchronized JsonObject match(final forge.game.Game over) {
        if (over != null && over != counted && over.isGameOver() && over.getOutcome() != null) {
            counted = over;
            if (!over.getOutcome().isDraw() && over.getOutcome().getWinningLobbyPlayer() != null) {
                wins.merge(over.getOutcome().getWinningLobbyPlayer().getName(), 1, Integer::sum);
            }
        }
        JsonObject o = new JsonObject(), w = new JsonObject();
        o.addProperty("bestOf", bestOf);
        pair.keySet().forEach(n -> w.addProperty(n, wins.getOrDefault(n, 0)));
        o.add("wins", w);
        o.addProperty("over", !matchGoesOn());
        return o;
    }

    private String otherSeat(final String seat) {
        return pair.keySet().stream().filter(s -> !s.equals(seat)).findFirst().orElse(null);
    }

    /** To a player's tablet only: a question for two is asked once, not on the phone as well. */
    private boolean sendTablet(final String seat, final JsonObject o) {
        Channel c = seat == null ? null : seatChannels.get(seat);
        if (c == null || !c.isActive()) {
            return false;
        }
        c.writeAndFlush(new TextWebSocketFrame(o.toString()));
        return true;
    }

    private static JsonObject says(final String t, final String who) {
        JsonObject o = new JsonObject();
        o.addProperty("t", t);
        o.addProperty("who", who);
        return o;
    }

    private JsonObject nextAsk() {
        JsonObject o = says("nextAsk", nextFrom);
        o.addProperty("what", nextWhat);
        o.addProperty("over", versusOver);
        return o;
    }

    private void wantNext(final String from, final String what) {
        String other = otherSeat(from);
        if (other == null || regroup != null || !("rematch".equals(what) || "new".equals(what) || "side".equals(what))) {
            return;
        }
        // The next game of a match is agreed already.
        if ("side".equals(what) && versusOver && matchGoesOn()) {
            nextWhat = what;
            goNext();
            return;
        }
        // Both asked for the same: agreed.
        if (other.equals(nextFrom) && what.equals(nextWhat)) {
            goNext();
            return;
        }
        nextFrom = from;
        nextWhat = what;
        JsonObject said = says("nextSaid", other);
        said.addProperty("what", what);
        said.addProperty("said", sendTablet(other, nextAsk()) ? "asked" : "away");
        sendTablet(from, said);
    }

    private void answerNext(final String by, final boolean yes) {
        String from = nextFrom;
        if (from == null || from.equals(by)) {
            return;
        }
        if (yes) {
            goNext();
            return;
        }
        JsonObject said = says("nextSaid", by);
        said.addProperty("what", nextWhat);
        said.addProperty("said", "no");
        nextFrom = null;
        nextWhat = null;
        sendTablet(from, said);
    }

    /** The one who asked thinks better of it: the question goes away over there. */
    private void dropNext(final String from) {
        if (from.equals(nextFrom)) {
            nextFrom = null;
            nextWhat = null;
            sendTablet(otherSeat(from), says("nextOff", from));
        }
    }

    private synchronized void goNext() {
        String what = nextWhat;
        nextFrom = null;
        nextWhat = null;
        java.util.List<String> names = new java.util.ArrayList<>(pair.keySet());
        if (what == null || names.size() != 2) {
            return;
        }
        // Whoever lost goes first; a game stopped half way is tossed for.
        String first = null;
        forge.game.Game last = Table.this.game;
        if (versusOver && last != null && last.getOutcome() != null && !last.getOutcome().isDraw()
                && last.getOutcome().getWinningLobbyPlayer() != null) {
            first = otherSeat(last.getOutcome().getWinningLobbyPlayer().getName());
        }
        java.util.Map<String, Channel> screens = new java.util.HashMap<>(seatChannels);
        java.util.Map<Channel, String> phones = new java.util.HashMap<>(handSeat);
        java.util.Map<String, BridgeGui> old = new java.util.HashMap<>(seatGuis);
        // Anything but the next game of the match begins a new one.
        if (!"side".equals(what) || !matchGoesOn()) {
            wins.clear();
        }
        if ("rematch".equals(what)) {
            System.out.println("versus: rematch, " + names.get(0) + " vs " + names.get(1));
            pair.values().forEach(s -> s.remove("resume"));
            endEverything();
            startPair(names.get(0), screens.get(names.get(0)), pair.get(names.get(0)),
                    names.get(1), screens.get(names.get(1)), pair.get(names.get(1)), first, phones, old);
            return;
        }
        siding = "side".equals(what);
        sideFirst = siding && first != null ? "asks:" + first : null;
        System.out.println("versus: " + (siding ? "sideboards, " : "new game, ") + names.get(0) + " and " + names.get(1) + " choose decks");
        endEverything();
        // The seats stay theirs while they choose, through a reload too.
        names.forEach(n -> {
            Channel c = screens.get(n);
            if (c != null) {
                seatChannels.put(n, c);
                channelSeat.put(c, n);
            }
        });
        phones.forEach((c, n) -> {
            handSeat.put(c, n);
            channelSeat.put(c, n);
        });
        regroup = new java.util.concurrent.ConcurrentHashMap<>();
        names.forEach(this::sendRegroup);
    }

    private void sendRegroup(final String seat) {
        java.util.Map<String, JsonObject> r = regroup;
        if (r == null) {
            return;
        }
        JsonObject o = says("regroup", otherSeat(seat));
        o.addProperty("you", seat);
        o.addProperty("host", seat.equals(hostSeat));
        o.addProperty("ready", r.containsKey(seat));
        o.addProperty("theyReady", r.containsKey(otherSeat(seat)));
        o.addProperty("side", siding);
        if (bestOf > 1) {
            o.add("match", match(null));
        }
        sendSeat(seat, o.toString());
    }

    /** A deck chosen for the new game ("off": still choosing after all). Both there: dealt. */
    private synchronized void ready(final String seat, final JsonObject in) {
        java.util.Map<String, JsonObject> r = regroup;
        if (r == null) {
            return;
        }
        if (in.has("off")) {
            r.remove(seat);
        } else {
            JsonObject s = in.deepCopy();
            s.addProperty("name", seat);
            r.put(seat, s);
        }
        if (r.size() < 2) {
            pair.keySet().forEach(this::sendRegroup);
            return;
        }
        java.util.List<String> names = new java.util.ArrayList<>(pair.keySet());
        String a = names.get(0), b = names.get(1);
        java.util.Map<String, Channel> screens = new java.util.HashMap<>(seatChannels);
        java.util.Map<Channel, String> phones = new java.util.HashMap<>(handSeat);
        JsonObject host = r.get(a), guest = r.get(b);
        host.addProperty("bestOf", bestOf);
        regroup = null;
        endEverything();
        startPair(a, screens.get(a), host, b, screens.get(b), guest, siding && sideFirst != null ? sideFirst : firstOf(host, a, b), phones, java.util.Map.of());
    }

    /**
     * This screen is done with the two-player game (it left, or starts
     * something else): the other player's screen is told, not left hanging.
     */
    private void tellLeft(final Channel by) {
        String gone = channelSeat.get(by);
        seatChannels.forEach((seat, c) -> {
            if (c != by && c.isActive()) {
                String who = gone != null ? gone : otherSeat(seat);
                JsonObject o = says("left", who == null ? "The other player" : who);
                o.addProperty("host", seat.equals(hostSeat));
                sendSeat(seat, o.toString());
            }
        });
        nextFrom = null;
        nextWhat = null;
        regroup = null;
        // While choosing decks there is no game whose end lets go of the seats.
        if (seatGuis.isEmpty()) {
            seatChannels.clear();
            channelSeat.clear();
            handSeat.clear();
        }
    }

    /** Who asked to take back, waiting for the other player's answer. */
    private volatile String pendingRewindFrom;
    /** The two-player game's host. */
    volatile String hostSeat;
    /** The moment they asked to go back to. */
    private volatile int pendingRewindTo = -1;

    /**
     * A player asks to take back their last action. It goes back to before it
     * for both of them — so the other player is asked, told what it was, and
     * the game waits for nothing: they answer when they like (Allow / No).
     */
    private void askRewind(final forge.game.Game game, final String from, final int to, final String where) {
        BridgeGui asker = seatGuis.get(from);
        if (where == null || rewind.available(game) <= 0) {
            if (asker != null) {
                asker.tell(java.util.List.of("Nothing to take back yet."));
            }
            return;
        }
        String other = seatGuis.keySet().stream().filter(s -> !s.equals(from)).findFirst().orElse(null);
        if (other == null) {
            return;
        }
        pendingRewindFrom = from;
        pendingRewindTo = to;
        JsonObject o = new JsonObject();
        o.addProperty("t", "rewindAsk");
        o.addProperty("from", from);
        o.addProperty("where", where);
        sendSeat(other, o.toString());
        if (asker != null) {
            asker.tell(java.util.List.of("Asked " + other + " to let you go back to " + where + "…"));
        }
    }

    /**
     * Go back to a moment: asked of Rewind, then whoever the game is waiting
     * on for priority is released, and BridgeMain.playOn restores the moment
     * and starts the game again from there (every screen is redrawn then).
     */
    private void goBack(final forge.game.Game game, final int to, final String said, final java.util.List<BridgeGui> guis) {
        final String choosing = rewind.declaring;
        if (!rewind.inPriority && choosing == null) {
            for (BridgeGui gg : guis) {
                gg.tell(java.util.List.of("Answer the question on screen first, then Take back works."));
            }
            return;
        }
        if (!rewind.request(game, to, said)) {
            for (BridgeGui gg : guis) {
                gg.tell(java.util.List.of("That moment is no longer there to go back to."));
            }
            return;
        }
        String seat = rewind.inPriority ? rewind.waitingSeat : choosing;
        if (!rewind.inPriority) {
            work.schedule(() -> {
                if (rewind.giveUp(to)) {
                    guis.forEach(gg -> gg.tell(java.util.List.of("Finish this choice first, then Take back works.")));
                }
            }, 4, java.util.concurrent.TimeUnit.SECONDS);
        }
        java.util.List<BridgeGui> all = new java.util.ArrayList<>(seatGuis.values());
        if (gui != null) {
            all.add(gui);
        }
        for (BridgeGui gg : all) {
            IGameController c = seat == null ? null : gg.controllerFor(seat);
            if (c != null) {
                final IGameController release = c;
                input.execute(release::selectButtonOk);
                return;
            }
        }
        rewind.cancelRequest();
    }

    /** When a player's screen was last connected (see versusLive). */
    private volatile long lastSeatSeen;
    private static final long ABANDONED_MS = 10 * 60 * 1000;

    private String fullJson(final boolean withSeats) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "lobby");
        o.addProperty("full", true);
        o.addProperty("players", seatGuis.size());
        // With the code: the seats, so a player on another device (or with
        // a cleared browser) can take theirs back.
        if (withSeats) {
            com.google.gson.JsonArray s = new com.google.gson.JsonArray();
            (regroup != null ? pair : seatGuis).keySet().forEach(s::add);
            o.add("seats", s);
        }
        return o.toString();
    }

    private void sendSeat(final String seat, final String json) {
        Channel c = seatChannels.get(seat);
        if (c != null && c.isActive()) {
            c.writeAndFlush(new TextWebSocketFrame(json));
        }
        // That player's phone, holding their hand.
        handSeat.forEach((ch, s) -> {
            if (s.equals(seat) && ch.isActive()) {
                ch.writeAndFlush(new TextWebSocketFrame(json));
            }
        });
    }

    /** Versus: each phone and the player whose hand it holds. */
    private final java.util.Map<Channel, String> handSeat = new java.util.concurrent.ConcurrentHashMap<>();

    /** Versus: tell a player's tablet how many phones hold their hand. */
    private void announceSeatScreens(final String seat) {
        long n = handSeat.values().stream().filter(seat::equals).count();
        Channel c = seatChannels.get(seat);
        if (c != null && c.isActive()) {
            c.writeAndFlush(new TextWebSocketFrame("{\"t\":\"screens\",\"hands\":" + n + "}"));
        }
    }

    private static String nameOf(final JsonObject setup, final String fallback) {
        String n = setup != null && setup.has("name") && !setup.get("name").isJsonNull() ? setup.get("name").getAsString().trim() : "";
        return n.isEmpty() ? fallback : (n.length() > 24 ? n.substring(0, 24) : n);
    }

    /** Messages that drive Forge's input, and so may end up waiting on a question. */
    private static final java.util.Set<String> ON_INPUT_THREAD =
            java.util.Set.of("ok", "cancel", "concede", "card", "stackItem", "seat", "offTable", "declare");

    /**
     * One thread, so taps reach Forge in the order they were made. Not named
     * "Game…": ThreadUtil.isGameThread() goes by that prefix, and this thread
     * stands where desktop Forge's EDT does, not where the game runs.
     */
    private final java.util.concurrent.ExecutorService input;

    /**
     * @param onReady run when a game is to be dealt, with the gui it should drive
     * @param saved   the folder this table's unfinished game is kept in
     */
    Table(final String device0, final String room0, final String code0, final java.nio.file.Path saved,
          final java.util.concurrent.ScheduledExecutorService work0, final boolean startOnConnect0,
          final java.util.function.BiFunction<Table, BridgeGui, java.util.function.Consumer<JsonObject>> run) {
        device = device0;
        room = room0;
        code = code0;
        saves = new Saves(saved);
        rewind = new Rewind(saves, BridgeServer::moments);
        work = work0;
        startOnConnect = startOnConnect0;
        onReady = (g, setup) -> run.apply(this, g).accept(setup);
        input = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread th = new Thread(r, "intoplay-input-" + room);
            th.setDaemon(true);
            return th;
        });
    }

    /** Every socket at this table, whatever it is here for. */
    private final java.util.Set<Channel> sockets = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile long lastSeen = System.currentTimeMillis();

    /** A game under way, or two players choosing decks for one. */
    boolean inUse() {
        forge.game.Game g = game;
        return regroup != null || versusHost != null || (started.get() && g != null && g.getAge() != forge.game.GameStage.GameOver); // not isGameOver(): that waits for the game
    }

    /** Is this one of the two players' seats, with a game or the next one still to come back to? */
    boolean keeps(final String seat) {
        return seat != null && (versusLive() && seatGuis.containsKey(seat) || regroup != null && pair.containsKey(seat));
    }

    /** How long nobody has been connected; 0 while somebody is. */
    long emptyFor() {
        return sockets.isEmpty() ? System.currentTimeMillis() - lastSeen : 0;
    }

    /** Nobody is coming back: what was being played is kept on disk, and the threads let go. */
    void close() {
        saves.keepNext();
        endEverything();
        input.shutdown();
    }

    // ------------------------------------------------------------------
    // Room and code: how a second device finds and is let into this table.
    // ------------------------------------------------------------------
    //
    // A friend joining a two-player game, or a phone opening its hand, types
    // the room and the code on the landing page (no camera, no long link).
    // Both are four digits, made when the table is opened and kept while it
    // is there. The room says which table; the code is the key: a join, or a
    // phone, without it is turned away. Only the table screen is told the
    // code ({"t":"room"}); /room/check only answers yes or no.

    final String room;
    //
    // Between two players each has a code of their own, told to them when the
    // game is dealt: it opens their seat and their hand, and not the other
    // player's. The one the friend joined with is spent then.

    volatile String code;
    private final java.util.Map<String, String> seatCodes = new java.util.concurrent.ConcurrentHashMap<>();
    /** The host lets anybody in who is here (see Lobby), not only who has the code. */
    private volatile boolean openTable;
    private volatile long waitingSince;

    /** What opens this table and its two seats: kept with the game (Saves.keysIn). */
    JsonObject keys() {
        JsonObject o = new JsonObject(), seats = new JsonObject();
        o.addProperty("room", room);
        o.addProperty("code", code);
        seatCodes.forEach(seats::addProperty);
        o.add("seats", seats);
        JsonObject won = new JsonObject();
        wins.forEach(won::addProperty);
        o.add("wins", won);
        return o;
    }

    void takeBack(final JsonObject keys) {
        if (keys != null && keys.has("seats")) {
            keys.getAsJsonObject("seats").entrySet().forEach(e -> seatCodes.put(e.getKey(), e.getValue().getAsString()));
            if (keys.has("wins")) {
                keys.getAsJsonObject("wins").entrySet().forEach(e -> wins.put(e.getKey(), e.getValue().getAsInt()));
            }
        }
    }

    /**
     * The other player of a game that was cut short, here before it goes on: by
     * the key to their seat. They wait, and sit down as soon as it is taken up.
     */
    private volatile Channel returning;

    /** Whether this screen is that player. */
    private boolean comesBack(final String uri) {
        String seat = seatOfCode(BridgeServer.query(uri).get("code"));
        JsonObject s = seat == null || !seatGuis.isEmpty() || regroup != null ? null : saves.setup();
        return s != null && s.has("nameB") && seat.equals(s.get("nameB").getAsString());
    }

    private String waitHostJson() {
        JsonObject s = saves.setup(), o = new JsonObject();
        o.addProperty("t", "waitHost");
        o.addProperty("who", s != null && s.has("nameA") ? s.get("nameA").getAsString() : "");
        return o.toString();
    }

    private String roomJson() {
        return roomJson(null);
    }

    private String roomJson(final String seat) {
        String c = seat == null ? code : seatCodes.getOrDefault(seat, code);
        return "{\"t\":\"room\",\"room\":\"" + room + "\",\"code\":\"" + c + "\"}";
    }

    /** A URI or message carrying the right code ("code=1234" / {"code":"1234"}). */
    boolean codeIn(final String uri) {
        // The device that opened the table needs no code to it.
        return uri != null && (code.equals(BridgeServer.query(uri).get("code")) || ownDevice(uri));
    }

    private boolean ownDevice(final String uri) {
        return !device.isEmpty() && device.equals(BridgeServer.query(uri).get("device"));
    }

    /** Whose code this is, between two players. */
    private String seatOfCode(final String c) {
        return seatCodes.entrySet().stream().filter(e -> e.getValue().equals(c)).map(java.util.Map.Entry::getKey).findFirst().orElse(null);
    }

    /** The seat this address may take, between two players: with that seat's code, or as the table's own device. */
    private String seatIn(final String uri) {
        String by = seatOfCode(BridgeServer.query(uri).get("code"));
        return by != null ? by : ownDevice(uri) ? hostSeat : null;
    }

    boolean knows(final String c) {
        return c != null && (code.equals(c) || seatOfCode(c) != null);
    }

    /** The two players' voice call (see AppFiles /voice): a name nobody could guess, new for every pair. */
    private volatile String voice = java.util.UUID.randomUUID().toString();

    /**
     * The call at this table and who is asking to be in it, for the seat whose code
     * this is; null for anybody else. The other player is told, to join as well.
     * The voice service hears a number for each player, not a name.
     */
    String[] voiceFor(final String given) {
        String seat = seatOfCode(given);
        if (seat == null || pair.size() != 2) {
            return null;
        }
        JsonObject o = new JsonObject();
        o.addProperty("t", "voice");
        o.addProperty("who", seat);
        pair.keySet().stream().filter(s -> !s.equals(seat)).forEach(s -> sendSeat(s, o.toString()));
        return new String[] {"ip3-" + voice, seat.equals(hostSeat) ? "player-1" : "player-2"};
    }

    /** May this address come in at all? */
    boolean letsIn(final String uri) {
        java.util.Map<String, String> q = BridgeServer.query(uri);
        return knows(q.get("code")) || ownDevice(uri) || (q.containsKey("open") && openTable && waiting());
    }

    /** A host is here, waiting for a second player. */
    boolean waiting() {
        Channel c = versusHostChannel;
        return versusHost != null && c != null && c.isActive();
    }

    /** The same, for the list of tables: an open one with its room, to join it by. */
    JsonObject waitingFor() {
        JsonObject o = new JsonObject(), h = versusHost;
        o.addProperty("host", nameOf(h, "Player 1"));
        o.addProperty("format", h == null ? "" : word(h, "format"));
        o.addProperty("bestOf", bestOf(h));
        o.addProperty("open", openTable);
        o.addProperty("since", (System.currentTimeMillis() - waitingSince) / 1000);
        if (openTable) {
            o.addProperty("room", room);
        }
        return o;
    }

    /** Two players at a game, or null; also when one of them would rather not be seen. */
    com.google.gson.JsonArray players() {
        if (!versusLive() && regroup == null
                || pair.values().stream().anyMatch(s -> s.has("hidden") && s.get("hidden").getAsBoolean())) {
            return null;
        }
        com.google.gson.JsonArray a = new com.google.gson.JsonArray();
        pair.keySet().forEach(a::add);
        return a.size() == 2 ? a : null;
    }

    /** What the two of them play, as the host's screen said. */
    String format() {
        JsonObject h = hostSeat == null ? null : pair.get(hostSeat);
        return h == null ? "" : word(h, "format");
    }

    /** A short text a screen sent along. */
    private static String word(final JsonObject o, final String key) {
        String s = o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString().trim() : "";
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    /**
     * The game is over: what each of the two played, as their own screen named
     * it. Not before, and never the list.
     */
    void addDecks(final JsonObject o) {
        if (seatGuis.isEmpty()) {
            return;
        }
        com.google.gson.JsonArray a = new com.google.gson.JsonArray();
        pair.forEach((name, setup) -> {
            JsonObject d = new JsonObject();
            d.addProperty("name", name);
            d.addProperty("archetype", word(setup, "archetype"));
            d.addProperty("format", word(setup, "format"));
            a.add(d);
        });
        o.add("decks", a);
        if (bestOf > 1) {
            o.add("match", match(game));
        }
    }

    /** For /room/check, asked with this table's room and code: what there is to join. */
    JsonObject check(final String given) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        // Between two players the code says whose it is.
        String seat = seatOfCode(given);
        if (seat != null) {
            o.addProperty("lobby", false);
            o.addProperty("game", true);
            o.addProperty("seat", seat);
            return o;
        }
        o.addProperty("lobby", versusHost != null);
        forge.game.Game g = game;
        o.addProperty("game", started.get() && gui != null && !gui.hasEnded() && g != null);
        if (versusHost != null) {
            o.addProperty("host", nameOf(versusHost, "Player 1"));
        }
        return o;
    }

    /**
     * Begin this connection's game, once. On Forge's own pool, not a thread of
     * ours — see the handshake below for why that is not a detail.
     */
    private void begin(final BridgeGui g, final JsonObject setup) {
        if (!started.compareAndSet(false, true)) {
            System.out.println("a game is already running on this connection");
            return;
        }
        forge.util.ThreadUtil.invokeInGameThread(() -> onReady.accept(g, setup));
    }

    /**
     * Deal a game — ending the one in progress first, if there is one, in the
     * same Java process. Cards take half a minute to load; a new game should
     * not.
     *
     * <p>The old game is retired (its gui goes quiet and lets go of any
     * question it is parked on) and every seat concedes, so its thread runs to
     * "game over" on its own. The new game gets a fresh gui, so nothing the old
     * one still says on its way out reaches the screen.
     */
    private void newGame(final JsonObject setup) {
        // From a versus game (or its lobby) back to a game against the table.
        if (!seatGuis.isEmpty() || versusHost != null) {
            endEverything();
            versusHost = null;
            versusHostChannel = null;
            gui = new BridgeGui(this, this::send);
        }
        BridgeGui old = gui;
        forge.game.Game running = Table.this.game;
        if (started.get() && old != null) {
            System.out.println("new game: ending the one in progress");
            old.retire();
            if (running != null && !running.isGameOver()) {
                input.execute(() -> {
                    for (forge.game.player.Player p : running.getPlayers()) {
                        try {
                            IGameController c = old.controllerFor(p.getName());
                            if (c != null) {
                                c.concede();
                            }
                        } catch (RuntimeException e) {
                            System.out.println("concede " + p.getName() + ": " + e);
                        }
                    }
                });
            }
            gui = new BridgeGui(this, this::send);
            gui.inheritStops(old);
            started.set(false);
        }
        begin(gui, setup);
    }

    /** Everything that is running stops: the single-screen game and a versus one. */
    private void endEverything() {
        BridgeGui old = gui;
        forge.game.Game running = Table.this.game;
        java.util.List<BridgeGui> guis = new java.util.ArrayList<>(seatGuis.values());
        if (old != null) {
            guis.add(old);
        }
        for (BridgeGui g : guis) {
            g.retire();
        }
        if (running != null && running.getAge() != forge.game.GameStage.GameOver) {
            input.execute(() -> {
                for (forge.game.player.Player p : running.getPlayers()) {
                    for (BridgeGui g : guis) {
                        try {
                            IGameController c = g.controllerFor(p.getName());
                            if (c != null) {
                                c.concede();
                                break;
                            }
                        } catch (RuntimeException e) {
                            System.out.println("concede " + p.getName() + ": " + e);
                        }
                    }
                }
            });
        }
        seatGuis.clear();
        seatChannels.clear();
        channelSeat.clear();
        handSeat.clear();
        started.set(false);
    }

    /** No game here — and, when there is one on disk, the offer to resume it. */
    private String idleJson() {
        JsonObject o = new JsonObject();
        o.addProperty("t", "idle");
        JsonObject saved = saves.offer();
        if (saved != null) {
            o.add("saved", saved);
        }
        return o.toString();
    }

    /**
     * "Resume the last game". Against the table: dealt again from the save at
     * once. Two players: this screen hosts it, as for a new game, and the
     * other player joins with the room and code — their seat, name and deck
     * come from the save, whatever they pick.
     */
    private void resume(final Channel ch) {
        JsonObject s = saves.setup();
        if (s == null) {
            ch.writeAndFlush(new TextWebSocketFrame(idleJson()));
            return;
        }
        if (s.has("versus") && s.get("versus").getAsBoolean()) {
            JsonObject a = s.getAsJsonObject("a").deepCopy();
            a.addProperty("name", s.get("nameA").getAsString());
            a.addProperty("resume", true);
            hostVersus(ch, a);
            return;
        }
        JsonObject setup = s.getAsJsonObject("setup").deepCopy();
        setup.addProperty("resume", true);
        client = ch;
        newGame(setup);
    }

    private String lobbyJson(final boolean youHost) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "lobby");
        o.addProperty("host", nameOf(versusHost, "Player 1"));
        o.addProperty("youHost", youHost);
        o.addProperty("open", openTable);
        o.addProperty("format", word(versusHost, "format"));
        o.addProperty("bestOf", bestOf(versusHost));
        // Resuming a two-player game: the second player only has to come back.
        if (versusHost != null && versusHost.has("resume")) {
            JsonObject sv = saves.setup();
            o.addProperty("resume", true);
            if (sv != null && sv.has("nameB")) {
                o.addProperty("guest", sv.get("nameB").getAsString());
            }
        }
        // Where the second player's device should go (a QR on the host's screen).
        o.add("addresses", BridgeGui.lanAddresses());
        return o.toString();
    }

    /** The first player: their deck and name, waiting for the second. */
    private void hostVersus(final Channel ch, final JsonObject setup) {
        endEverything();
        // Taken up again: each keeps the key they had.
        if (!setup.has("resume")) {
            seatCodes.clear();
        }
        openTable = setup.has("open") && setup.get("open").getAsBoolean() && !setup.has("resume");
        waitingSince = System.currentTimeMillis();
        versusHost = setup;
        voice = java.util.UUID.randomUUID().toString();
        versusHostChannel = ch;
        client = ch;
        System.out.println("versus: " + nameOf(setup, "Player 1") + " is waiting for a second player");
        ch.writeAndFlush(new TextWebSocketFrame(roomJson()));
        ch.writeAndFlush(new TextWebSocketFrame(lobbyJson(true)));
        // Anyone already connected (the second device opened first) is shown
        // the lobby too.
        for (Channel j : joined) {
            j.writeAndFlush(new TextWebSocketFrame(lobbyJson(false)));
        }
        Channel back = returning;
        returning = null;
        if (back != null && back.isActive()) {
            if (setup.has("resume")) {
                joinVersus(back, new JsonObject());
            } else {
                back.writeAndFlush(new TextWebSocketFrame(lobbyJson(false)));
            }
        }
    }

    /** The second player arrives: deal, one gui and one screen each. */
    private void joinVersus(final Channel ch, final JsonObject setup) {
        JsonObject host = versusHost;
        Channel hostCh = versusHostChannel;
        if (host == null || hostCh == null) {
            ch.writeAndFlush(new TextWebSocketFrame(idleJson()));
            return;
        }
        // Resuming: the second player's name and deck are the saved ones.
        JsonObject sv = host.has("resume") ? saves.setup() : null;
        final JsonObject guestSetup;
        if (sv != null && sv.has("b")) {
            guestSetup = sv.getAsJsonObject("b").deepCopy();
            guestSetup.addProperty("name", sv.get("nameB").getAsString());
        } else {
            guestSetup = setup;
        }
        bestOf = bestOf(host);
        // A match taken up again goes on at its score (takeBack).
        if (sv == null) {
            wins.clear();
        }
        String a = nameOf(host, "Player 1");
        String b = nameOf(guestSetup, "Player 2");
        if (b.equalsIgnoreCase(a)) {
            b = b + " 2";
        }
        final String nameA = a, nameB = b;
        startPair(nameA, hostCh, host, nameB, ch, guestSetup, firstOf(host, nameA, nameB), java.util.Map.of(), java.util.Map.of());
    }

    private static java.util.Map<String, Channel> seatsOf(final String a, final Channel ca, final String b, final Channel cb) {
        java.util.Map<String, Channel> m = new java.util.HashMap<>();
        m.put(a, ca);
        m.put(b, cb);
        return m;
    }

    /** Who goes first, as the host chose: "me" is the host, "them" the guest. */
    private static String firstOf(final JsonObject host, final String a, final String b) {
        String f = host.has("first") ? host.get("first").getAsString() : "toss";
        return "me".equals(f) ? a : "them".equals(f) ? b : null;
    }

    /**
     * Deal a game for two, one gui and one screen each. A rematch brings each
     * player's phones and stops (`old` guis) along.
     */
    private void startPair(final String nameA, final Channel hostCh, final JsonObject host,
                           final String nameB, final Channel ch, final JsonObject guestSetup, final String first,
                           final java.util.Map<Channel, String> phones, final java.util.Map<String, BridgeGui> old) {
        java.util.LinkedHashMap<String, JsonObject> two = new java.util.LinkedHashMap<>();
        two.put(nameA, host);
        two.put(nameB, guestSetup);
        pair = two;
        nextFrom = null;
        nextWhat = null;
        regroup = null;
        hostSeat = nameA;
        // Each their own key from here on; the same ones through a rematch.
        if (!seatCodes.keySet().equals(java.util.Set.of(nameA, nameB))) {
            seatCodes.clear();
            seatCodes.put(nameA, BridgeServer.newCode());
            seatCodes.put(nameB, BridgeServer.newCode());
            code = BridgeServer.newCode();
        }
        BridgeGui ga = new BridgeGui(this, json -> sendSeat(nameA, json));
        BridgeGui gb = new BridgeGui(this, json -> sendSeat(nameB, json));
        seatGuis.put(nameA, ga);
        seatGuis.put(nameB, gb);
        for (java.util.Map.Entry<String, Channel> e : seatsOf(nameA, hostCh, nameB, ch).entrySet()) {
            // A screen that dropped comes back to its seat by itself.
            if (e.getValue() != null) {
                seatChannels.put(e.getKey(), e.getValue());
                channelSeat.put(e.getValue(), e.getKey());
            }
        }
        lastSeatSeen = System.currentTimeMillis();
        phones.forEach((c, n) -> {
            if (c.isActive()) {
                handSeat.put(c, n);
                channelSeat.put(c, n);
            }
        });
        for (BridgeGui g : java.util.List.of(ga, gb)) {
            g.setStops(java.util.List.of("MAIN1", "COMBAT_DECLARE_ATTACKERS", "MAIN2", "END_OF_TURN"));
        }
        ga.inheritStops(old.get(nameA));
        gb.inheritStops(old.get(nameB));
        gui = ga;
        versusHost = null;
        versusHostChannel = null;
        started.set(true);
        // Each screen is told which seat it is, to come back to it after a reconnect.
        for (String n : java.util.List.of(nameA, nameB)) {
            JsonObject you = new JsonObject();
            you.addProperty("t", "you");
            you.addProperty("seat", n);
            you.addProperty("host", n.equals(hostSeat));
            you.addProperty("dealt", true);
            // Their code too: to come back with, and to pair a phone.
            sendTablet(n, JsonParser.parseString(roomJson(n)).getAsJsonObject());
            sendTablet(n, you);
            announceSeatScreens(n);
        }
        System.out.println("versus: " + nameA + " vs " + nameB);
        versusOver = false;
        final Object mine = new Object();
        versusGame = mine;
        forge.util.ThreadUtil.invokeInGameThread(() -> {
            try {
                BridgeMain.runVersus(Table.this, ga, new BridgeMain.JsonPair(nameA, host), gb, new BridgeMain.JsonPair(nameB, guestSetup), first);
            } catch (Throwable t) {
                System.out.println("[versus ended] " + t);
                t.printStackTrace(System.out);
                ga.sendFatal(String.valueOf(t));
                gb.sendFatal(String.valueOf(t));
            } finally {
                // Over: its seats no longer make this table "full". Not when
                // the next one is already being played on them.
                if (versusGame == mine) {
                    versusOver = true;
                }
            }
        });
    }

    /**
     * Screens that joined the running game rather than starting one: the
     * phone's hand view ({@code /play?role=hand}). One seat, two screens — the
     * tablet shows the table, the phone shows the hand — and both hear
     * everything and may act: a card cast from the phone is the same tap as
     * one cast from the tablet.
     */
    private final java.util.Set<Channel> joined = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * How many phones hold the hand. The tablet turns its own hand row face
     * down while one does, and private choices (scry, a library search) are
     * made on the phone.
     */
    private void announceScreens() {
        send("{\"t\":\"screens\",\"hands\":" + joined.size() + "}");
    }

    /** A player's screen dropped, or is back: the other player sees why nothing moves. */
    private void presence(final String seat, final boolean here) {
        if (seat != null && pair.containsKey(seat)) {
            JsonObject o = says("away", seat);
            o.addProperty("on", !here);
            sendTablet(otherSeat(seat), o);
        }
    }

    private void send(final String json) {
        Channel c = client;
        if (c != null && c.isActive()) {
            c.writeAndFlush(new TextWebSocketFrame(json));
        }
        for (Channel j : joined) {
            if (j.isActive()) {
                j.writeAndFlush(new TextWebSocketFrame(json));
            }
        }
    }

    final class Handler extends SimpleChannelInboundHandler<TextWebSocketFrame> {
        /** Let in to look at an open table, or turned away: may join it, and say nothing else. */
        private volatile boolean visitor;

        @Override
        public void userEventTriggered(final ChannelHandlerContext ctx, final Object evt) throws Exception {
            if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete hs) {
                sockets.add(ctx.channel());
                java.util.Map<String, String> who = BridgeServer.query(hs.requestUri());
                visitor = who.containsKey("open") && !codeIn(hs.requestUri()) && seatOfCode(who.get("code")) == null;
                // A second screen for the same game (the phone's hand): join,
                // do not start anything. It is told who sits where — the
                // "open" the tablet got when the game began — and asks for the
                // board itself, as every client does on connect.
                // Before the tablet has started anything it simply waits: the
                // game's messages reach it when there is a game.
                if (hs.requestUri() != null && hs.requestUri().contains("role=hand")) {
                    // A phone only with the room's code (in its pairing link, or
                    // typed on the landing page).
                    // Versus: the phone of one player, by that player's own
                    // code, joins their seat and hears only what they may see.
                    String hand = seatOfCode(BridgeServer.query(hs.requestUri()).get("code"));
                    if (hand == null && (!codeIn(hs.requestUri()) || versusLive() || regroup != null)) {
                        visitor = true;
                        ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\",\"hand\":true}"));
                        super.userEventTriggered(ctx, evt);
                        return;
                    }
                    if (hand != null) {
                        final String seat = hand;
                        BridgeGui sg = seatGuis.get(seat);
                        if (sg == null) {
                            // They are choosing decks for the next game: its hand comes here.
                            handSeat.put(ctx.channel(), seat);
                            channelSeat.put(ctx.channel(), seat);
                            super.userEventTriggered(ctx, evt);
                            return;
                        } else {
                            handSeat.put(ctx.channel(), seat);
                            channelSeat.put(ctx.channel(), seat);
                            System.out.println("versus: " + seat + "'s phone joined");
                            for (String m : sg.catchUp()) {
                                ctx.channel().writeAndFlush(new TextWebSocketFrame(m));
                            }
                            announceSeatScreens(seat);
                            super.userEventTriggered(ctx, evt);
                            return;
                        }
                    }
                    joined.add(ctx.channel());
                    System.out.println("hand screen joined");
                    announceScreens();
                    if (gui != null) {
                        for (String m : gui.catchUp()) {
                            ctx.channel().writeAndFlush(new TextWebSocketFrame(m));
                        }
                    }
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                // Versus: a player's screen coming back ("seat=Name").
                String uri = hs.requestUri() == null ? "" : hs.requestUri();
                final String may = seatIn(uri);
                if (!seatGuis.isEmpty() && (may != null || BridgeServer.query(uri).containsKey("seat"))) {
                    String seat = may != null ? may : BridgeServer.query(uri).get("seat");
                    BridgeGui sg = seatGuis.get(seat);
                    // Back to a seat: with that player's own code (a name
                    // alone is easy to guess).
                    if (sg != null && may == null) {
                        visitor = true;
                        ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\",\"game\":true}"));
                        super.userEventTriggered(ctx, evt);
                        return;
                    }
                    if (sg != null) {
                        lastSeatSeen = System.currentTimeMillis();
                        seatChannels.put(seat, ctx.channel());
                        channelSeat.put(ctx.channel(), seat);
                        System.out.println("versus: " + seat + " reconnected");
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(roomJson(seat)));
                        JsonObject you = new JsonObject();
                        you.addProperty("t", "you");
                        you.addProperty("seat", seat);
                        you.addProperty("host", seat.equals(hostSeat));
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(you.toString()));
                        for (String m : sg.catchUp()) {
                            ctx.channel().writeAndFlush(new TextWebSocketFrame(m));
                        }
                        announceSeatScreens(seat);
                        presence(seat, true);
                        // Asked while they were away: asked now.
                        if (nextFrom != null && !nextFrom.equals(seat)) {
                            sendTablet(seat, nextAsk());
                        }
                        super.userEventTriggered(ctx, evt);
                        return;
                    }
                }
                // Choosing decks for the next game: back to that.
                if (regroup != null && may != null) {
                    final String seat = may;
                    if (pair.containsKey(seat)) {
                        seatChannels.put(seat, ctx.channel());
                        channelSeat.put(ctx.channel(), seat);
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(roomJson(seat)));
                        sendRegroup(seat);
                        presence(seat, true);
                        super.userEventTriggered(ctx, evt);
                        return;
                    }
                }
                // Anyone else opening the address meanwhile: the table is taken.
                if (regroup != null) {
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(codeIn(uri) ? fullJson(true)
                            : "{\"t\":\"denied\",\"why\":\"code\",\"game\":true}"));
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                // The other player of a game that was cut short, back before or
                // after the one whose table it is took it up again.
                if (comesBack(uri)) {
                    visitor = true; // until they are seated
                    if (versusHost != null && versusHost.has("resume")) {
                        joinVersus(ctx.channel(), new JsonObject());
                    } else if (versusHost != null) {
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(lobbyJson(false)));
                    } else {
                        returning = ctx.channel();
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(waitHostJson()));
                    }
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                // Versus: the host is waiting for a second player — this screen
                // may be that player. It is shown the lobby; nothing starts.
                // The host's own screen coming back while it waits (a reload):
                // it says so (host=1, with the code), and waits again.
                if (versusHost != null && uri.contains("host=1") && codeIn(uri)) {
                    versusHostChannel = ctx.channel();
                    client = ctx.channel();
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(roomJson()));
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(lobbyJson(true)));
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                if (versusHost != null && ctx.channel() != versusHostChannel) {
                    // ...with the code. Without it: asked for the room and code.
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(letsIn(uri) ? lobbyJson(false)
                            : "{\"t\":\"denied\",\"why\":\"code\",\"lobby\":true}"));
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                // A versus game is running and this screen is neither player:
                // it must not see a player's hand. Told so, and nothing more.
                if (versusLive()) {
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(fullJson(codeIn(uri))));
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                // A two-player game that is over or abandoned: let it go, and
                // this screen is a fresh table.
                if (!seatGuis.isEmpty()) {
                    System.out.println("versus: the last two-player game is over or abandoned - cleared");
                    endEverything();
                    seatCodes.clear();
                    gui = null;
                }
                // A game is already running: this is the tablet coming back —
                // a reload, a screen that slept, a dropped Wi-Fi. Rejoin it,
                // as the phone does, rather than dealing a new one; "New game"
                // is a message ({"t":"start"}), never a side effect of a
                // connection.
                forge.game.Game running = Table.this.game;
                // "Begun", not "Forge has a game object": through the coin toss
                // and the mulligans there is none yet (or currentGame is still
                // the last, finished one), and a reload there used to deal a
                // second game beside the first — leaving a phone that joined
                // later looking at the wrong one.
                boolean live = gui != null && started.get() && !gui.hasEnded();
                // A running game is only rejoined with the code — the table
                // that started it keeps it and sends it back; anyone else who
                // opens the address is asked for it rather than taking over.
                if (live && !codeIn(uri)) {
                    ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\",\"game\":true}"));
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                // Somebody else's table, with nothing there to join any more.
                if (BridgeServer.query(uri).containsKey("room") && !codeIn(uri)) {
                    ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"gone\"}"));
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                client = ctx.channel();
                ctx.channel().writeAndFlush(new TextWebSocketFrame(roomJson()));
                if (live) {
                    System.out.println("client reconnected to the running game");
                    for (String m : gui.catchUp()) {
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(m));
                    }
                    ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"screens\",\"hands\":" + joined.size() + "}"));
                    super.userEventTriggered(ctx, evt);
                    return;
                }
                gui = new BridgeGui(Table.this, Table.this::send);
                System.out.println("client connected");
                // A phone may have joined first.
                ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"screens\",\"hands\":" + joined.size() + "}"));
                // Starting the game here, rather than at boot, means the first
                // prompt cannot be sent before anyone is listening to hear it.
                //
                // On Forge's own pool, not a thread of ours, and that is not a
                // detail. ThreadUtil.isGameThread() is
                //
                //     Thread.currentThread().getName().startsWith("Game")
                //
                // and GameAction.invoke() consults it: on the game thread it
                // runs the work inline, otherwise it hands it to that pool. A
                // game running on a thread named anything else therefore sends
                // its own nested work away to a stranger — which is how paying
                // for a spell deadlocked. The engine parked in applyManaToCost
                // waiting for a latch that the mana ability, now executing on
                // an unrelated pool thread, never got far enough to release.
                // No exception, no log line, just a game that stops.
                started.set(false);
                if (startOnConnect) {
                    begin(gui, null);
                } else {
                    // No game here (a fresh engine, or the last one ended): a
                    // screen that reconnects with an old board must not keep
                    // drawing it as if it were live.
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(idleJson()));
                }
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        protected void channelRead0(final ChannelHandlerContext ctx, final TextWebSocketFrame frame) {
            final JsonObject in;
            try {
                in = JsonParser.parseString(frame.text()).getAsJsonObject();
            } catch (Exception e) {
                System.out.println("unparseable from client: " + frame.text());
                return;
            }
            final String t = in.has("t") ? in.get("t").getAsString() : "";
            if ("ok".equals(t) || "cancel".equals(t) || "card".equals(t) || "choose".equals(t)) {
                pace.pressed();
            }
            // The screen's heartbeat, so the tunnel keeps the socket open.
            // It says when it was sent, and gets that back: the screen's own
            // measure of how far away the engine is.
            if ("ping".equals(t)) {
                JsonObject pong = new JsonObject();
                pong.addProperty("t", "pong");
                if (in.has("at")) {
                    pong.add("at", in.get("at"));
                }
                ctx.channel().writeAndFlush(new TextWebSocketFrame(pong.toString()));
                return;
            }
            wire.add(String.valueOf(channelSeat.getOrDefault(ctx.channel(), "")), true, frame.text());
            if (visitor && !"join".equals(t)) {
                if (!channelSeat.containsKey(ctx.channel())) {
                    return;
                }
                visitor = false; // seated since
            }
            // The second player joining a waiting versus game.
            if ("join".equals(t)) {
                // With the table's code (typed, or in the host's link), or at
                // an open table without.
                if (!(openTable && waiting()) && !(in.has("code") && code.equals(in.get("code").getAsString()))) {
                    ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\"}"));
                    return;
                }
                joinVersus(ctx.channel(), in);
                return;
            }
            // The host gives up waiting ("Cancel" on the waiting screen).
            if ("cancelVersus".equals(t) && ctx.channel() == versusHostChannel) {
                System.out.println("versus: the host stopped waiting");
                versusHost = null;
                versusHostChannel = null;
                // Waiting retired the last gui (hostVersus ends everything): the
                // next game on this screen needs a fresh one, or it is dealt
                // but nothing of it reaches the screen.
                gui = new BridgeGui(Table.this, Table.this::send);
                started.set(false);
                client = ctx.channel();
                ctx.channel().writeAndFlush(new TextWebSocketFrame(idleJson()));
                return;
            }
            // The table's own screen ends whatever is being played here (a
            // two-player game left running, a host still waiting) to start
            // its own — with the room's code, so a passer-by cannot. The
            // game was saved as it went: it stays on offer to resume.
            if ("endTable".equals(t)) {
                String key = in.has("code") ? in.get("code").getAsString() : "";
                if (!code.equals(key) && !(hostSeat != null && key.equals(seatCodes.get(hostSeat)))) {
                    ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\"}"));
                    return;
                }
                System.out.println("table: ended by its own screen");
                saves.keepNext();
                tellLeft(ctx.channel());
                endEverything();
                seatCodes.clear();
                versusHost = null;
                versusHostChannel = null;
                versusOver = true;
                gui = new BridgeGui(Table.this, Table.this::send);
                client = ctx.channel();
                ctx.channel().writeAndFlush(new TextWebSocketFrame(roomJson()));
                ctx.channel().writeAndFlush(new TextWebSocketFrame(idleJson()));
                return;
            }
            // Between games (see wantNext): what this player wants, their
            // answer to the other's, their deck for the new one, or goodbye.
            String seated = channelSeat.get(ctx.channel());
            if (seated != null && pair.containsKey(seated)) {
                switch (t) {
                    case "next":
                        wantNext(seated, in.has("what") ? in.get("what").getAsString() : "");
                        return;
                    case "nextAnswer":
                        answerNext(seated, in.has("yes") && in.get("yes").getAsBoolean());
                        return;
                    // What their own deck is, told from its cards while the game
                    // goes on: the other one hears it when it is over (addDecks).
                    case "kind": {
                        JsonObject own = pair.get(seated);
                        own.addProperty("archetype", word(in, "archetype"));
                        own.addProperty("format", word(in, "format"));
                        return;
                    }
                    case "nextOff":
                        dropNext(seated);
                        return;
                    case "ready":
                        ready(seated, in);
                        return;
                    case "leave":
                        System.out.println("versus: " + seated + " left the table");
                        saves.keepNext(); // a game cut short can be resumed
                        tellLeft(ctx.channel());
                        endEverything();
                        seatCodes.clear();
                        versusOver = true;
                        gui = new BridgeGui(Table.this, Table.this::send);
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(idleJson()));
                        return;
                    default:
                        break;
                }
            }
            // "Resume the last game" (after a crash, a reboot, a lost network).
            if ("resume".equals(t)) {
                resume(ctx.channel());
                return;
            }
            // The host starting a game against a second player on their own
            // screen: wait for them.
            if ("start".equals(t) && in.has("versus") && in.get("versus").getAsBoolean()) {
                tellLeft(ctx.channel());
                hostVersus(ctx.channel(), in);
                return;
            }
            // Against the table: dealt to the screen that asked, which after a
            // game for two is not necessarily the one last spoken to.
            if ("start".equals(t)) {
                tellLeft(ctx.channel());
                client = ctx.channel();
            }
            // A versus player's screen speaks for its own gui only.
            String seatOf = channelSeat.get(ctx.channel());
            BridgeGui g = seatOf != null && seatGuis.containsKey(seatOf) ? seatGuis.get(seatOf) : gui;
            if (g == null) {
                return;
            }
            // A press may name the seat it is for. Omitting it means "whichever
            // seat was just given buttons", which is right for one screen and
            // wrong the moment the phone and the tablet both press.
            final IGameController c = in.has("player")
                    ? g.controllerFor(in.get("player").getAsString())
                    : g.controller();

            // Anything that hands control to Forge's input runs on the input
            // thread, never here. Tapping Mind Stone is why: selectCard reaches
            // getAbilityToPlay, which with two abilities ASKS — and the ask
            // parks its thread until {"t":"choose"} comes back. On this thread
            // that answer is the next frame on the same socket, which a parked
            // event loop can never read. The game froze with no error, and every
            // later tap queued behind it. Answers, board requests and stops stay
            // here: they never block, and an answer must not wait behind the
            // very tap that is waiting for it.
            if (ON_INPUT_THREAD.contains(t)) {
                input.execute(() -> {
                    try {
                        handle(g, t, in, c);
                    } catch (RuntimeException e) {
                        System.out.println("input " + t + " failed: " + e);
                    }
                });
            } else {
                handle(g, t, in, c);
            }
        }

        private void handle(final BridgeGui g, final String t, final JsonObject in, final IGameController c) {
            switch (t) {
                case "ok":
                    if (c != null) c.selectButtonOk();
                    g.pressed();
                    break;
                case "cancel":
                    if (c != null) c.selectButtonCancel();
                    g.pressed();
                    break;
                case "concede":
                    if (c != null) {
                        java.util.List<BridgeGui> all = new java.util.ArrayList<>(seatGuis.values());
                        all.add(g);
                        all.forEach(x -> x.conceding(true));
                        try {
                            c.concede();
                        } finally {
                            all.forEach(x -> x.conceding(false));
                        }
                    }
                    break;
                case "choose": {
                    int id = in.has("id") ? in.get("id").getAsInt() : -1;
                    JsonArray picked = in.has("picked") ? in.getAsJsonArray("picked") : new JsonArray();
                    if (!g.answer(id, picked)) {
                        // Usually a double click, or an answer that arrived
                        // after the game moved on. Not fatal, but not silent.
                        System.out.println("no prompt " + id + " was waiting for an answer");
                    }
                    break;
                }
                // Tapping a card. Unlike "choose" this carries no id, because
                // the engine never asked a question — it is waiting to be told
                // what the player touched, and decides for itself whether that
                // was legal. A discard, a land drop and a cast all arrive here.
                case "card": {
                    if (c == null) {
                        break;
                    }
                    forge.game.card.CardView cv = g.card(in.has("cardId") ? in.get("cardId").getAsInt() : -1);
                    if (cv == null) {
                        System.out.println("no such card: " + in);
                        break;
                    }
                    c.selectCard(cv, null, null);
                    break;
                }
                // A spell or ability tapped on the stack: aimed at.
                case "stackItem": {
                    forge.game.GameView gv = g.getGameView();
                    if (c == null || gv == null || gv.getStack() == null || !in.has("sid")) {
                        break;
                    }
                    int sid = in.get("sid").getAsInt();
                    for (forge.game.spellability.StackItemView si : gv.getStack()) {
                        if (si.getId() == sid) {
                            c.selectStackItem(si);
                            break;
                        }
                    }
                    break;
                }
                case "seat": {
                    if (c == null) {
                        break;
                    }
                    forge.game.player.PlayerView pv = g.player(
                            in.has("name") ? in.get("name").getAsString() : null);
                    if (pv != null) {
                        c.selectPlayer(pv, null);
                    }
                    break;
                }
                case "board":
                    g.sendBoard();
                    break;
                // The player's deck and who goes first. The game waits for this
                // rather than starting on connect, because until it arrives
                // there is no deck to deal from.
                case "start":
                    newGame(in);
                    break;
                // "Take that back": the game as it was before our last action
                // (see Rewind). Run on the game's own pool while our seat waits
                // for priority, as Forge's dev-mode state setup is.
                // "Hold": this player keeps priority to respond — the pass dial
                // stops on all their screens, and the other player is told
                // why nothing is happening.
                case "hold": {
                    JsonObject o = new JsonObject();
                    o.addProperty("t", "hold");
                    String seat = seatOfGui(g);
                    o.addProperty("seat", seat == null ? "" : seat);
                    o.addProperty("on", !in.has("on") || in.get("on").getAsBoolean());
                    if (seatGuis.isEmpty()) {
                        g.sendJson(o);
                    } else {
                        seatGuis.values().forEach(x -> x.sendJson(o.deepCopy()));
                    }
                    break;
                }
                // This player's tablet started the pass dial (or, with 0, one of
                // their screens has pressed): their other screens follow it.
                case "dial": {
                    JsonObject o = new JsonObject();
                    o.addProperty("t", "dial");
                    o.addProperty("seconds", in.has("seconds") ? in.get("seconds").getAsInt() : 0);
                    g.sendJson(o);
                    break;
                }
                // "Something went wrong": everything needed to look into it,
                // kept on this computer (see Reports).
                case "report": {
                    String where = Reports.write(wire, Table.this.game, seatOfGui(g), in);
                    JsonObject o = new JsonObject();
                    o.addProperty("t", "reported");
                    o.addProperty("ok", where != null);
                    o.addProperty("where", where == null ? "" : where);
                    g.sendJson(o);
                    break;
                }
                // The moments that can be gone back to, for the picker.
                case "rewindList": {
                    forge.game.Game game = Table.this.game;
                    JsonObject o = new JsonObject();
                    o.addProperty("t", "rewindList");
                    JsonArray items = game == null ? new JsonArray() : rewind.list(game);
                    items.forEach(it -> {
                        JsonObject io = it.getAsJsonObject();
                        if (io.has("undoes")) {
                            io.addProperty("undoes", g.redact(io.get("undoes").getAsString()));
                        }
                    });
                    o.add("items", items);
                    g.sendJson(o);
                    break;
                }
                // "Take that back": to the moment picked ("to"), or to before
                // this seat's own last action. Two players: the other one is asked first.
                case "rewind": {
                    forge.game.Game game = Table.this.game;
                    if (game == null) {
                        break;
                    }
                    String actor = seatOfGui(g) == null ? BridgeMain.SEAT : seatOfGui(g);
                    int to = in.has("to") ? in.get("to").getAsInt() : rewind.lastActionOf(game, actor);
                    if (to < 0) {
                        g.tell(java.util.List.of("Nothing to take back yet."));
                        break;
                    }
                    String mySeat = seatOfGui(g);
                    if (!seatGuis.isEmpty() && mySeat != null && !in.has("to") && rewind.onlyOurs(to, mySeat)) {
                        goBack(game, to, mySeat + " went back to " + rewind.actionLabel(to, mySeat) + ".",
                                new java.util.ArrayList<>(seatGuis.values()));
                        break;
                    }
                    if (!seatGuis.isEmpty() && mySeat != null) {
                        askRewind(game, mySeat, to, in.has("to") ? rewind.labelOf(to) : rewind.actionLabel(to, mySeat));
                        break;
                    }
                    goBack(game, to, "Back to " + (in.has("to") ? rewind.labelOf(to) : rewind.actionLabel(to, actor)) + ".", java.util.List.of(g));
                    break;
                }
                case "rewindAnswer": {
                    String seatOf = seatOfGui(g);
                    String from = pendingRewindFrom;
                    int to = pendingRewindTo;
                    pendingRewindFrom = null;
                    pendingRewindTo = -1;
                    if (from == null || seatOf == null || seatOf.equals(from)) {
                        break;
                    }
                    BridgeGui asker = seatGuis.get(from);
                    boolean yes = in.has("yes") && in.get("yes").getAsBoolean();
                    if (!yes) {
                        if (asker != null) {
                            asker.tell(java.util.List.of(seatOf + " said no — the game goes on as it is."));
                        }
                        break;
                    }
                    forge.game.Game game = Table.this.game;
                    if (game != null) {
                        goBack(game, to, from + " went back to " + rewind.labelOf(to) + " — " + seatOf + " allowed it.",
                                new java.util.ArrayList<>(seatGuis.values()));
                    }
                    break;
                }
                // Something the opponent's cardboard did to our side, enacted
                // through the engine's own actions. See Declarations.
                case "declare":
                    // Their cards are in the engine too: what they do, it does.
                    if (!seatGuis.isEmpty()) {
                        g.tell(java.util.List.of("The other player's cards are in the game too, so nothing moves by hand."));
                        break;
                    }
                    Declarations.apply(Table.this.game, g, BridgeMain.SEAT, in);
                    break;
                // The table, defined from the panel: {graveyardTypes, creatures,
                // addToGraveyard:[name], removeFromGraveyard:[id]}. See TheirSide.
                case "table": {
                    TheirSide side = theirSide;
                    forge.game.Game game = Table.this.game;
                    if (side == null || game == null) {
                        break;
                    }
                    game.getAction().invoke(() -> {
                        try {
                            side.apply(in);
                        } catch (RuntimeException e) {
                            // invoke's pool swallows exceptions; say it.
                            System.out.println("table failed: " + e);
                            e.printStackTrace(System.out);
                            g.tell(java.util.List.of("The engine could not apply that: " + e.getMessage()));
                        }
                        game.getAction().checkStateEffects(true);
                        if (forwarder != null) {
                            forwarder.flush();
                        }
                        g.sendBoard();
                        g.reshowPrompts();
                    });
                    break;
                }

                // The phase dial, as a message. Each named step is one the
                // player wants to be woken at; an empty list means all of them.
                case "stops": {
                    java.util.List<String> names = new java.util.ArrayList<>();
                    if (in.has("steps")) {
                        for (com.google.gson.JsonElement e : in.getAsJsonArray("steps")) {
                            names.add(e.getAsString());
                        }
                    }
                    g.setStops(names);
                    System.out.println("stops: " + names);
                    if (in.has("theirSteps")) {
                        java.util.List<String> theirs = new java.util.ArrayList<>();
                        for (com.google.gson.JsonElement e : in.getAsJsonArray("theirSteps")) {
                            theirs.add(e.getAsString());
                        }
                        g.setTheirStops(theirs);
                        System.out.println("their stops: " + theirs);
                    }
                    break;
                }
                // Aim the spell at something the engine cannot see. The whole
                // fork is for this message.
                //
                // Reaching into the live input is deliberate rather than lazy:
                // Forge's targeting state lives in InputSelectTargets — its own
                // target set, its min/max accounting, its OK button — and going
                // around it via sa.getTargets() would add the phantom while
                // leaving the input thinking nothing had been chosen.
                case "offTable": {
                    if (!(c instanceof forge.player.PlayerControllerHuman human)) {
                        break;
                    }
                    forge.gamemodes.match.input.Input in0 = human.getInputQueue().getInput();
                    if (!(in0 instanceof forge.gamemodes.match.input.InputSelectTargets targeting)) {
                        System.out.println("nothing is waiting for a target right now (" + in0 + ")");
                        break;
                    }
                    String described = in.has("describe")
                            ? in.get("describe").getAsString() : null;
                    // Their REAL card (Control Magic, Clone, Hostage Taker): it
                    // is put on their side first, quietly — it is already in
                    // play at the table — and then aimed at like any card,
                    // so what the spell does to it is real. On the game's
                    // pool, then back here to select it.
                    if (in.has("real") && in.get("real").getAsBoolean() && described != null
                            && theirSide != null && Table.this.game != null) {
                        final String seatName = in.has("seat") ? in.get("seat").getAsString() : null;
                        final IGameController ctl = c;
                        Table.this.game.getAction().invoke(() -> {
                            forge.game.card.Card real = theirSide.putOnBattlefieldFor(described, false, seatName);
                            if (real == null) {
                                g.tell(java.util.List.of("The engine doesn't know a card called \"" + described + "\"."));
                                return;
                            }
                            // The input fixed its candidates when targeting began,
                            // before this card existed. Added to that list — read
                            // and written by reflection, not patched — if the
                            // spell could really target it.
                            try {
                                java.lang.reflect.Field sf = forge.gamemodes.match.input.InputSelectTargets.class.getDeclaredField("sa");
                                sf.setAccessible(true);
                                forge.game.spellability.SpellAbility tsa = (forge.game.spellability.SpellAbility) sf.get(targeting);
                                java.lang.reflect.Field cf = forge.gamemodes.match.input.InputSelectTargets.class.getDeclaredField("choices");
                                cf.setAccessible(true);
                                @SuppressWarnings("unchecked")
                                java.util.List<forge.game.card.Card> choices = (java.util.List<forge.game.card.Card>) cf.get(targeting);
                                if (tsa != null && tsa.canTarget(real) && !choices.contains(real)) {
                                    // A copy: the list handed in may be read-only.
                                    java.util.List<forge.game.card.Card> more = new java.util.ArrayList<>(choices);
                                    more.add(real);
                                    cf.set(targeting, more);
                                }
                            } catch (ReflectiveOperationException | RuntimeException e) {
                                System.out.println("could not add the real card to the choices: " + e);
                            }
                            g.sendBoard();
                            input.execute(() -> ctl.selectCard(forge.game.card.CardView.get(real), null, null));
                        });
                        break;
                    }
                    String effect = targeting.selectOffTable(described);
                    if (effect == null) {
                        // A restriction even a phantom cannot satisfy. Say so
                        // rather than leaving the player wondering.
                        g.flashIncorrectAction();
                        System.out.println("the ability refused a phantom: " + described);
                        break;
                    }
                    g.offTableAimed(g.focus(), described, effect);
                    // Which ability this is decides whether there is something
                    // to remember (Parallax Wave) — see BridgeGui.noteExileWith.
                    // The input keeps its spell ability private; read, not patched.
                    try {
                        java.lang.reflect.Field f = forge.gamemodes.match.input.InputSelectTargets.class.getDeclaredField("sa");
                        f.setAccessible(true);
                        g.noteExileWith((forge.game.spellability.SpellAbility) f.get(targeting), described, effect);
                    } catch (ReflectiveOperationException e) {
                        System.out.println("could not read the targeting ability: " + e);
                    }
                    break;
                }
                default:
                    System.out.println("unknown message from client: " + t);
            }
        }

        @Override
        public void channelInactive(final ChannelHandlerContext ctx) {
            sockets.remove(ctx.channel());
            lastSeen = System.currentTimeMillis();
            if (seatChannels.containsValue(ctx.channel())) {
                lastSeatSeen = System.currentTimeMillis();
                presence(channelSeat.get(ctx.channel()), false);
            }
            channelSeat.remove(ctx.channel());
            String phoneOf = handSeat.remove(ctx.channel());
            if (phoneOf != null) {
                System.out.println("versus: " + phoneOf + "'s phone left");
                announceSeatScreens(phoneOf);
                return;
            }
            if (joined.remove(ctx.channel())) {
                System.out.println("hand screen disconnected");
                announceScreens();
                return;
            }
            if (client == ctx.channel()) {
                System.out.println("client disconnected");
                client = null;
            }
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
            System.out.println("socket error: " + cause);
            // A message that failed is not a dead connection: closing here left
            // the screen on "Connecting…" for good. Only a real I/O error closes.
            if (cause instanceof java.io.IOException) {
                ctx.close();
            } else {
                cause.printStackTrace(System.out);
            }
        }
    }
}
