package forge.intoplay;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

import forge.interfaces.IGameController;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * A WebSocket the client half of Into Play talks to.
 *
 * <p>Netty and Gson are already dependencies of forge-gui, so the bridge adds no
 * library to a GPL fork — worth keeping that way, since every dependency here is
 * one more thing to carry.
 *
 * <p>The protocol is deliberately small and self-describing. Every message is a
 * JSON object with a "t" field.
 *
 * <h2>Engine to client</h2>
 * <pre>
 *   {"t":"prompt",  "player":"…", "text":"…"}        something to read
 *   {"t":"buttons", "ok":"Play", "cancel":"Draw", …} what the two buttons mean
 *   {"t":"choose",  "id":7, "message":"…", "min":1, "max":1,
 *                   "options":[{"i":0,"label":"…"}]} a question, answer with id
 *   {"t":"confirm", "id":8, "text":"…", "yes":"…", "no":"…"}
 *   {"t":"options", "id":9, …} {"t":"input", "id":10, …}
 *   {"t":"order",   "id":11, "options":[…], "destFrom":n}
 *   {"t":"manipulate","id":12, "options":[…], "movable":[…]}
 *   {"t":"turn",    "player":"…"}
 *   {"t":"phase",   "step":"MAIN1", "group":1, "turnPlayer":"…", "stopsHere":true}
 *   {"t":"board",   "seats":[{"name":…,"life":…,"hand":[…],"battlefield":[…]}]}
 *   {"t":"cards"} {"t":"reveal"} {"t":"highlight"} {"t":"focus"}
 *   {"t":"combat"} {"t":"gameOver"} {"t":"alert"} {"t":"rejected"}
 * </pre>
 *
 * <h2>Client to engine</h2>
 * <pre>
 *   {"t":"ok","player":"…"}         press the first button for that seat
 *   {"t":"cancel","player":"…"}     press the second
 *   {"t":"choose","id":7,"picked":[0]}   answer prompt 7 (indices, or a string
 *                                        for an input prompt)
 *   {"t":"card","cardId":42}        tap a card: discard it, play it, cast it
 *   {"t":"seat","name":"…"}         tap a player
 *   {"t":"board"}                   send the table again
 *   {"t":"start","deck":[{"name":"…","count":4}],"first":"me|them|toss"}
 *                                   deal a game from this deck
 *   {"t":"start","deck":[{"name":"…","count":4}],"first":"me|them|toss"}
 *                                   deal a game from this deck
 *   {"t":"stops","steps":["UPKEEP","MAIN1"]}  wake me only at these steps
 *   {"t":"concede"}
 * </pre>
 *
 * <p>The asymmetry is the point and took a running game to discover: buttons are
 * fire-and-forget into {@link IGameController}, which releases a latch the engine
 * is blocked on, while "choose" carries an id because the engine thread is
 * parked waiting for that specific answer to be handed back.
 *
 * <h2>Threads</h2>
 *
 * Netty's event loop is the socket thread; the game runs on its own. Replies
 * therefore arrive on a different thread from the one that is blocked, which is
 * exactly what Forge requires — it throws if its input latch is awaited from the
 * thread it considers the UI.
 *
 * <p>Taps and presses go one step further, onto the input thread, because they
 * can themselves end in a question (see channelRead0) and the socket thread is
 * the only one that can deliver its answer.
 */
public final class BridgeServer {

    private final int port;
    private final BiConsumer<BridgeGui, JsonObject> onReady;
    private final boolean startOnConnect;
    /** Whether this connection's game has begun, so a second start is ignored. */
    private final AtomicBoolean started = new AtomicBoolean();
    private EventLoopGroup boss, work;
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

    /** Who wants what next ("rematch" or "new"), waiting for the other player's answer. */
    private volatile String nextFrom;
    private volatile String nextWhat;
    /** Both have agreed on a new game and are choosing decks: who is ready, with what. */
    private volatile java.util.Map<String, JsonObject> regroup;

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
        if (other == null || regroup != null || !("rematch".equals(what) || "new".equals(what))) {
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
        forge.game.Game last = BridgeMain.currentGame;
        if (versusOver && last != null && last.getOutcome() != null && !last.getOutcome().isDraw()
                && last.getOutcome().getWinningLobbyPlayer() != null) {
            first = otherSeat(last.getOutcome().getWinningLobbyPlayer().getName());
        }
        java.util.Map<String, Channel> screens = new java.util.HashMap<>(seatChannels);
        java.util.Map<Channel, String> phones = new java.util.HashMap<>(handSeat);
        java.util.Map<String, BridgeGui> old = new java.util.HashMap<>(seatGuis);
        if ("rematch".equals(what)) {
            System.out.println("versus: rematch, " + names.get(0) + " vs " + names.get(1));
            pair.values().forEach(s -> s.remove("resume"));
            endEverything();
            startPair(names.get(0), screens.get(names.get(0)), pair.get(names.get(0)),
                    names.get(1), screens.get(names.get(1)), pair.get(names.get(1)), first, phones, old);
            return;
        }
        System.out.println("versus: new game, " + names.get(0) + " and " + names.get(1) + " choose decks");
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
        regroup = null;
        endEverything();
        startPair(a, screens.get(a), host, b, screens.get(b), guest, firstOf(host, a, b), phones, java.util.Map.of());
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
    /** The two-player game's host: their seat and signed-in account (see check). */
    volatile String hostSeat;
    volatile String hostUid;
    /** The moment they asked to go back to. */
    private volatile int pendingRewindTo = -1;

    /**
     * A player asks to take back their last action. It goes back to before it
     * for both of them — so the other player is asked, told what it was, and
     * the game waits for nothing: they answer when they like (Allow / No).
     */
    private void askRewind(final forge.game.Game game, final String from, final int to, final String where) {
        BridgeGui asker = seatGuis.get(from);
        if (where == null || Rewind.available(game) <= 0) {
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
        final String choosing = Rewind.declaring;
        if (!Rewind.inPriority && choosing == null) {
            for (BridgeGui gg : guis) {
                gg.tell(java.util.List.of("Answer the question on screen first, then Take back works."));
            }
            return;
        }
        if (!Rewind.request(game, to, said)) {
            for (BridgeGui gg : guis) {
                gg.tell(java.util.List.of("That moment is no longer there to go back to."));
            }
            return;
        }
        String seat = Rewind.inPriority ? Rewind.waitingSeat : choosing;
        if (!Rewind.inPriority) {
            work.schedule(() -> {
                if (Rewind.giveUp(to)) {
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
                INPUT.execute(release::selectButtonOk);
                return;
            }
        }
        Rewind.cancelRequest();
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
    private static final java.util.concurrent.ExecutorService INPUT =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread th = new Thread(r, "intoplay-input");
                th.setDaemon(true);
                return th;
            });

    /**
     * @param onReady run once a client connects, with the gui it should drive.
     *                This is where a game gets started.
     */
    public BridgeServer(final int port0, final BiConsumer<BridgeGui, JsonObject> onReady0,
                        final boolean startOnConnect0) {
        port = port0;
        onReady = onReady0;
        startOnConnect = startOnConnect0;
        current = this;
        System.out.println("room " + ROOM + " · code " + CODE);
    }

    // ------------------------------------------------------------------
    // Room and code: how a second device finds and is let into this table.
    // ------------------------------------------------------------------
    //
    // A friend joining a two-player game, or a phone opening its hand, types
    // the room and the code on the landing page (no camera, no long link).
    // Both are four digits, made when the engine starts and kept while it
    // runs. The room says which table; the code is the key: a join, or a
    // phone, without it is turned away. Only the table screen is told the
    // code ({"t":"room"}); /room/check only answers yes or no.

    private static final java.security.SecureRandom RNG = new java.security.SecureRandom();
    static final String ROOM = String.valueOf(1000 + RNG.nextInt(9000));
    static final String CODE = String.format("%04d", RNG.nextInt(10000));
    static volatile BridgeServer current;

    private static String roomJson() {
        return "{\"t\":\"room\",\"room\":\"" + ROOM + "\",\"code\":\"" + CODE + "\"}";
    }

    /** A URI or message carrying the right code ("code=1234" / {"code":"1234"}). */
    static boolean codeIn(final String uri) {
        return uri != null && uri.matches(".*[?&]code=" + CODE + "(&.*)?$");
    }

    /** For /room/check: is this the room, is the code right, and what is there to join. */
    static JsonObject check(final String room, final String code, final String uid) {
        JsonObject o = new JsonObject();
        boolean ok = ROOM.equals(room) && CODE.equals(code);
        o.addProperty("ok", ok);
        if (ok && current != null) {
            o.addProperty("lobby", current.versusHost != null);
            forge.game.Game g = BridgeMain.currentGame;
            o.addProperty("game", current.started.get() && current.gui != null && !current.gui.hasEnded() && g != null);
            if (current.versusHost != null) {
                o.addProperty("host", nameOf(current.versusHost, "Player 1"));
            }
            // Two players: their names, so a phone entering by room and code
            // can say whose hand it is (one seat each).
            if (current.versusLive()) {
                o.addProperty("game", true);
                com.google.gson.JsonArray s = new com.google.gson.JsonArray();
                current.seatGuis.keySet().forEach(s::add);
                o.add("seats", s);
                // The host's own phone (signed in to the same account): their
                // seat, so it does not have to ask whose hand it is.
                if (uid != null && !uid.isEmpty() && uid.equals(current.hostUid) && current.hostSeat != null) {
                    o.addProperty("mine", current.hostSeat);
                }
            }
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
            gui = new BridgeGui(this::send);
        }
        BridgeGui old = gui;
        forge.game.Game running = BridgeMain.currentGame;
        if (started.get() && old != null) {
            System.out.println("new game: ending the one in progress");
            old.retire();
            if (running != null && !running.isGameOver()) {
                INPUT.execute(() -> {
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
            gui = new BridgeGui(this::send);
            gui.inheritStops(old);
            started.set(false);
        }
        begin(gui, setup);
    }

    /** Everything that is running stops: the single-screen game and a versus one. */
    private void endEverything() {
        BridgeGui old = gui;
        forge.game.Game running = BridgeMain.currentGame;
        java.util.List<BridgeGui> guis = new java.util.ArrayList<>(seatGuis.values());
        if (old != null) {
            guis.add(old);
        }
        for (BridgeGui g : guis) {
            g.retire();
        }
        if (running != null && !running.isGameOver()) {
            INPUT.execute(() -> {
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
    private static String idleJson() {
        JsonObject o = new JsonObject();
        o.addProperty("t", "idle");
        JsonObject saved = Saves.offer();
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
        JsonObject s = Saves.setup();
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
        // Resuming a two-player game: the second player only has to come back.
        if (versusHost != null && versusHost.has("resume")) {
            JsonObject sv = Saves.setup();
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
        versusHost = setup;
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
        JsonObject sv = host.has("resume") ? Saves.setup() : null;
        final JsonObject guestSetup;
        if (sv != null && sv.has("b")) {
            guestSetup = sv.getAsJsonObject("b").deepCopy();
            guestSetup.addProperty("name", sv.get("nameB").getAsString());
        } else {
            guestSetup = setup;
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
        // Who hosts, and their account when signed in (their phone, entering
        // by room and code, then goes straight to their hand).
        hostSeat = nameA;
        if (host.has("hostUid")) {
            hostUid = host.get("hostUid").getAsString();
        } else if (old.isEmpty() && phones.isEmpty()) {
            hostUid = null;
        }
        BridgeGui ga = new BridgeGui(json -> sendSeat(nameA, json));
        BridgeGui gb = new BridgeGui(json -> sendSeat(nameB, json));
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
            // The code too: the one who joined comes back with it, and pairs a phone.
            sendTablet(n, JsonParser.parseString(roomJson()).getAsJsonObject());
            sendTablet(n, you);
            announceSeatScreens(n);
        }
        System.out.println("versus: " + nameA + " vs " + nameB);
        versusOver = false;
        final Object mine = new Object();
        versusGame = mine;
        forge.util.ThreadUtil.invokeInGameThread(() -> {
            try {
                BridgeMain.runVersus(ga, new BridgeMain.JsonPair(nameA, host), gb, new BridgeMain.JsonPair(nameB, guestSetup), first);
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

    public BridgeGui gui() {
        return gui;
    }

    public void start() throws InterruptedException {
        boss = new NioEventLoopGroup(1);
        work = new NioEventLoopGroup();
        ServerBootstrap b = new ServerBootstrap();
        b.group(boss, work)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        ch.pipeline()
                                .addLast(new HttpServerCodec())
                                .addLast(new HttpObjectAggregator(1 << 20))
                                // checkStartsWith (the last true): "/play?role=hand"
                                // must reach the handshake too. The three-argument
                                // form's true is allowExtensions, and an exact path
                                // match silently dropped any query string.
                                .addLast(new WebSocketServerProtocolHandler("/play", null, true, 1 << 20, false, true))
                                // Forge's sound effects for the screen (GET /sound/x.mp3).
                                // The metagame for "What are they playing?" (GET /meta/...).
                                .addLast(new MetaService())
                                .addLast(new SoundFiles())
                                // The table screen itself, when started with -Dintoplay.app.
                                .addLast(new AppFiles())
                                .addLast(new Handler());
                    }
                });
        b.bind(port).sync();
        System.out.println("bridge listening on ws://localhost:" + port + "/play");
    }

    public void stop() {
        if (boss != null) boss.shutdownGracefully();
        if (work != null) work.shutdownGracefully();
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

    private final class Handler extends SimpleChannelInboundHandler<TextWebSocketFrame> {

        @Override
        public void userEventTriggered(final ChannelHandlerContext ctx, final Object evt) throws Exception {
            if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete hs) {
                // A second screen for the same game (the phone's hand): join,
                // do not start anything. It is told who sits where — the
                // "open" the tablet got when the game began — and asks for the
                // board itself, as every client does on connect.
                // Before the tablet has started anything it simply waits: the
                // game's messages reach it when there is a game.
                if (hs.requestUri() != null && hs.requestUri().contains("role=hand")) {
                    // A phone only with the room's code (in its pairing link, or
                    // typed on the landing page).
                    if (!codeIn(hs.requestUri())) {
                        ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\",\"hand\":true}"));
                        super.userEventTriggered(ctx, evt);
                        return;
                    }
                    // Versus: the phone of one player ("seat=Name") joins that
                    // player's seat and hears only what that player may see.
                    java.util.regex.Matcher hm = java.util.regex.Pattern.compile("[?&]seat=([^&]+)").matcher(hs.requestUri());
                    if (hm.find()) {
                        String seat = java.net.URLDecoder.decode(hm.group(1), java.nio.charset.StandardCharsets.UTF_8);
                        BridgeGui sg = seatGuis.get(seat);
                        if (sg != null) {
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
                    // Two players: a phone must say whose hand it is (its seat,
                    // from that player's own "Pair a phone"); without one it
                    // would hear the host's hand.
                    if (versusLive()) {
                        // With the code: whose hand could it be (the phone asks).
                        JsonObject d = new JsonObject();
                        d.addProperty("t", "denied");
                        d.addProperty("why", "seat");
                        d.addProperty("hand", true);
                        com.google.gson.JsonArray s = new com.google.gson.JsonArray();
                        seatGuis.keySet().forEach(s::add);
                        d.add("seats", s);
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(d.toString()));
                        super.userEventTriggered(ctx, evt);
                        return;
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
                java.util.regex.Matcher sm = java.util.regex.Pattern.compile("[?&]seat=([^&]+)").matcher(uri);
                if (sm.find() && !seatGuis.isEmpty()) {
                    String seat = java.net.URLDecoder.decode(sm.group(1), java.nio.charset.StandardCharsets.UTF_8);
                    BridgeGui sg = seatGuis.get(seat);
                    // Back to a seat: with the room's code (a seat name alone
                    // is easy to guess).
                    if (sg != null && !codeIn(uri)) {
                        ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\",\"game\":true}"));
                        super.userEventTriggered(ctx, evt);
                        return;
                    }
                    if (sg != null) {
                        lastSeatSeen = System.currentTimeMillis();
                        seatChannels.put(seat, ctx.channel());
                        channelSeat.put(ctx.channel(), seat);
                        System.out.println("versus: " + seat + " reconnected");
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(roomJson()));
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
                if (regroup != null && uri.contains("seat=") && codeIn(uri)) {
                    java.util.regex.Matcher rm = java.util.regex.Pattern.compile("[?&]seat=([^&]+)").matcher(uri);
                    String seat = rm.find() ? java.net.URLDecoder.decode(rm.group(1), java.nio.charset.StandardCharsets.UTF_8) : "";
                    if (pair.containsKey(seat)) {
                        seatChannels.put(seat, ctx.channel());
                        channelSeat.put(ctx.channel(), seat);
                        ctx.channel().writeAndFlush(new TextWebSocketFrame(roomJson()));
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
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(codeIn(uri) ? lobbyJson(false)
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
                    gui = null;
                }
                // A game is already running: this is the tablet coming back —
                // a reload, a screen that slept, a dropped Wi-Fi. Rejoin it,
                // as the phone does, rather than dealing a new one; "New game"
                // is a message ({"t":"start"}), never a side effect of a
                // connection.
                forge.game.Game running = BridgeMain.currentGame;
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
                gui = new BridgeGui(BridgeServer.this::send);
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
            Reports.wire(String.valueOf(channelSeat.getOrDefault(ctx.channel(), "")), true, frame.text());
            // The second player joining a waiting versus game.
            if ("join".equals(t)) {
                // Only with the room's code (typed on the landing page, or in
                // the host's link).
                if (!(in.has("code") && CODE.equals(in.get("code").getAsString()))) {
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
                gui = new BridgeGui(BridgeServer.this::send);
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
                if (!(in.has("code") && CODE.equals(in.get("code").getAsString()))) {
                    ctx.channel().writeAndFlush(new TextWebSocketFrame("{\"t\":\"denied\",\"why\":\"code\"}"));
                    return;
                }
                System.out.println("table: ended by its own screen");
                Saves.keepNext();
                tellLeft(ctx.channel());
                endEverything();
                versusHost = null;
                versusHostChannel = null;
                versusOver = true;
                gui = new BridgeGui(BridgeServer.this::send);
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
                    case "nextOff":
                        dropNext(seated);
                        return;
                    case "ready":
                        ready(seated, in);
                        return;
                    case "leave":
                        System.out.println("versus: " + seated + " left the table");
                        Saves.keepNext(); // a game cut short can be resumed
                        tellLeft(ctx.channel());
                        endEverything();
                        versusOver = true;
                        gui = new BridgeGui(BridgeServer.this::send);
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
                INPUT.execute(() -> {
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
                    break;
                case "cancel":
                    if (c != null) c.selectButtonCancel();
                    break;
                case "concede":
                    if (c != null) c.concede();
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
                    String where = Reports.write(BridgeMain.currentGame, seatOfGui(g), in);
                    JsonObject o = new JsonObject();
                    o.addProperty("t", "reported");
                    o.addProperty("ok", where != null);
                    o.addProperty("where", where == null ? "" : where);
                    g.sendJson(o);
                    break;
                }
                // The moments that can be gone back to, for the picker.
                case "rewindList": {
                    forge.game.Game game = BridgeMain.currentGame;
                    JsonObject o = new JsonObject();
                    o.addProperty("t", "rewindList");
                    JsonArray items = game == null ? new JsonArray() : Rewind.list(game);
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
                    forge.game.Game game = BridgeMain.currentGame;
                    if (game == null) {
                        break;
                    }
                    String actor = seatOfGui(g) == null ? BridgeMain.SEAT : seatOfGui(g);
                    int to = in.has("to") ? in.get("to").getAsInt() : Rewind.lastActionOf(game, actor);
                    if (to < 0) {
                        g.tell(java.util.List.of("Nothing to take back yet."));
                        break;
                    }
                    String mySeat = seatOfGui(g);
                    if (!seatGuis.isEmpty() && mySeat != null && !in.has("to") && Rewind.onlyOurs(to, mySeat)) {
                        goBack(game, to, mySeat + " went back to " + Rewind.actionLabel(to, mySeat) + ".",
                                new java.util.ArrayList<>(seatGuis.values()));
                        break;
                    }
                    if (!seatGuis.isEmpty() && mySeat != null) {
                        askRewind(game, mySeat, to, in.has("to") ? Rewind.labelOf(to) : Rewind.actionLabel(to, mySeat));
                        break;
                    }
                    goBack(game, to, "Back to " + (in.has("to") ? Rewind.labelOf(to) : Rewind.actionLabel(to, actor)) + ".", java.util.List.of(g));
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
                    forge.game.Game game = BridgeMain.currentGame;
                    if (game != null) {
                        goBack(game, to, from + " went back to " + Rewind.labelOf(to) + " — " + seatOf + " allowed it.",
                                new java.util.ArrayList<>(seatGuis.values()));
                    }
                    break;
                }
                // Something the opponent's cardboard did to our side, enacted
                // through the engine's own actions. See Declarations.
                case "declare":
                    Declarations.apply(BridgeMain.currentGame, g, BridgeMain.SEAT, in);
                    break;
                // The table, defined from the panel: {graveyardTypes, creatures,
                // addToGraveyard:[name], removeFromGraveyard:[id]}. See TheirSide.
                case "table": {
                    TheirSide side = TheirSide.current;
                    forge.game.Game game = BridgeMain.currentGame;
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
                        if (BridgeMain.currentForwarder != null) {
                            BridgeMain.currentForwarder.flush();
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
                            && TheirSide.current != null && BridgeMain.currentGame != null) {
                        final String seatName = in.has("seat") ? in.get("seat").getAsString() : null;
                        final IGameController ctl = c;
                        BridgeMain.currentGame.getAction().invoke(() -> {
                            forge.game.card.Card real = TheirSide.current.putOnBattlefieldFor(described, false, seatName);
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
                            INPUT.execute(() -> ctl.selectCard(forge.game.card.CardView.get(real), null, null));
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
