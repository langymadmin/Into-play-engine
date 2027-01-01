package forge.intoplay;

import com.google.gson.JsonObject;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;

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
 * <h2>Many tables</h2>
 *
 * This is only the front door. A socket says who it is in its address, and is
 * handed to a {@link Table}, which it stays with:
 * <pre>
 *   room, code   that table, with its key; without the right key, turned away
 *   device       a secret the browser keeps: the table this device opened, or a
 *                new one. Nobody else's screen can end up there.
 *   last         the room it was at before; tried first, forgotten if it is gone
 *   code alone   the table with that code (the test clients)
 *   nothing      the first table, which the engine opens for itself
 * </pre>
 */
public final class BridgeServer {

    /**
     * Tables at once. What a table holds is mostly the moments its game can be
     * taken back to, each a copy of the whole game: 2 to 4 MB with two
     * 60-card decks, more in Commander. MOMENTS is what all tables have between them.
     */
    private static final int MOST = Integer.getInteger("intoplay.tables", 20);
    private static final int MOMENTS = 120;
    /** Nobody connected and nothing being played: gone after this. */
    private static final long EMPTY_MS = Long.getLong("intoplay.emptyMs", 2 * 60_000);
    /** A game nobody has come back to: kept on disk, off the table. */
    private static final long LEFT_MS = 12 * 60 * 60_000L;

    private static final SecureRandom RNG = new SecureRandom();
    private static volatile BridgeServer running;

    private final int port;
    private final Path saves;
    private final boolean startOnConnect;
    private final BiFunction<Table, BridgeGui, Consumer<JsonObject>> run;
    private final EventLoopGroup boss = new NioEventLoopGroup(1), work = new NioEventLoopGroup();
    private final List<Table> tables = new CopyOnWriteArrayList<>();
    /** For whoever does not say who they are. Never closed. */
    private final Table first;

    /** @param run0 deals and plays a game at a table, on the game's own thread, until it is over */
    public BridgeServer(final int port0, final Path saves0, final boolean startOnConnect0,
                        final BiFunction<Table, BridgeGui, Consumer<JsonObject>> run0) {
        port = port0;
        saves = saves0;
        startOnConnect = startOnConnect0;
        run = run0;
        first = open("", saves);
        running = this;
        System.out.println("room " + first.room + " · code " + first.code);
    }

    public void start() throws InterruptedException {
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
                                .addLast(new Usher());
                    }
                });
        b.bind(port).sync();
        long often = Math.min(60_000, EMPTY_MS);
        work.scheduleWithFixedDelay(this::tidy, often, often, TimeUnit.MILLISECONDS);
        System.out.println("bridge listening on ws://localhost:" + port + "/play");
    }

    /** Shows each socket to its table, once, and leaves it there. */
    private final class Usher extends ChannelInboundHandlerAdapter {
        @Override
        public void userEventTriggered(final ChannelHandlerContext ctx, final Object evt) throws Exception {
            if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete hs) {
                Map<String, String> q = query(hs.requestUri());
                Object at = tableFor(q);
                if (at instanceof Table t) {
                    ctx.pipeline().addAfter(ctx.name(), "table", t.new Handler());
                    ctx.fireUserEventTriggered(evt);
                    ctx.pipeline().remove(this);
                } else {
                    JsonObject no = new JsonObject();
                    no.addProperty("t", "denied");
                    no.addProperty("why", String.valueOf(at));
                    if ("hand".equals(q.get("role"))) {
                        no.addProperty("hand", true);
                    }
                    ctx.channel().writeAndFlush(new TextWebSocketFrame(no.toString()));
                }
                return;
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
            // A screen that was turned away has nothing to say here.
            io.netty.util.ReferenceCountUtil.release(msg);
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
            System.out.println("socket error: " + cause);
            ctx.close();
        }
    }

    /** The table this address leads to, or why it leads to none ("code", "full"). */
    private synchronized Object tableFor(final Map<String, String> q) {
        String room = q.getOrDefault("room", ""), code = q.getOrDefault("code", ""), last = q.getOrDefault("last", "");
        String device = q.getOrDefault("device", "");
        if (!device.matches("[A-Za-z0-9-]{16,64}")) {
            device = "";
        }
        // Asked for by name: that one, or none.
        if (!room.isEmpty()) {
            Table t = at(room);
            String uri = "?" + pairs(q);
            if (t != null && !t.codeIn(uri) && !q.containsKey("open") && tooMany(room)) {
                return "wait";
            }
            if (t != null && t.letsIn(uri)) {
                return t;
            }
            miss(room);
            // One who had a seat there: it may be opened again in a moment.
            return q.containsKey("open") || t == null && q.containsKey("seat") ? "gone" : "code";
        }
        // Where it was before, if it still has the key to it: its own table, a
        // phone's hand, or a seat that is being kept for it. Somebody else's
        // table with nothing left there for this screen is not one to end up at.
        Table before = last.isEmpty() ? null : at(last);
        if (before != null && before.letsIn("?" + pairs(q)) && !tooMany(last)
                && (before.device.equals(device) || "hand".equals(q.get("role")) || before.keeps(q.get("seat")))) {
            return before;
        }
        if (last.isEmpty() && device.isEmpty() && !code.isEmpty()) {
            for (Table t : tables) {
                if (t.knows(code)) {
                    return t;
                }
            }
        }
        // A phone holds a hand at somebody's table: it never opens one.
        if ("hand".equals(q.get("role"))) {
            return "code";
        }
        if (device.isEmpty()) {
            return first;
        }
        for (Table t : tables) {
            if (t.device.equals(device)) {
                return t;
            }
        }
        if (tables.size() >= MOST && !makeRoom()) {
            return "full";
        }
        return open(device, folderOf(device));
    }

    private Table at(final String room) {
        for (Table t : tables) {
            if (t.room.equals(room)) {
                return t;
            }
        }
        return null;
    }

    private Table open(final String device, final Path folder) {
        String room, code;
        do {
            room = String.valueOf(1000 + RNG.nextInt(9000));
        } while (at(room) != null);
        do {
            code = String.format("%04d", RNG.nextInt(10000));
        } while (used(code));
        // A game for two that was cut short: the table it was played at, for both to find again.
        JsonObject keys = device.isEmpty() ? null : Saves.keysIn(folder);
        if (keys != null && at(keys.get("room").getAsString()) == null && !used(keys.get("code").getAsString())) {
            room = keys.get("room").getAsString();
            code = keys.get("code").getAsString();
        } else {
            keys = null;
        }
        Table t = new Table(device, room, code, folder, work, startOnConnect, run);
        t.takeBack(keys);
        tables.add(t);
        if (!device.isEmpty()) {
            System.out.println("table " + room + ": opened, " + tables.size() + " in all");
        }
        return t;
    }

    /**
     * Where a device's unfinished game is kept: a folder of its own, named so
     * that it does not give the device's secret away. The one save there was
     * before tables had owners goes to the first device that comes.
     */
    private Path folderOf(final String device) {
        Path mine;
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(device.getBytes(StandardCharsets.UTF_8));
            mine = saves.resolve(java.util.HexFormat.of().formatHex(h, 0, 8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        if (!first.inUse() && !Files.exists(mine)) {
            for (String name : List.of(Saves.STATE_FILE, Saves.SETUP_FILE)) {
                try {
                    if (Files.exists(saves.resolve(name))) {
                        Files.createDirectories(mine);
                        Files.move(saves.resolve(name), mine.resolve(name));
                    }
                } catch (java.io.IOException e) {
                    System.out.println("save: " + e);
                }
            }
        }
        return mine;
    }

    /**
     * One table fewer, if there is one that was really left: nothing played and
     * nobody there for a moment (one just opened has no screen at it yet), or a
     * game nobody has come back to for ten minutes. Idle ones first, then
     * whichever was left longest ago; its game is kept on disk.
     */
    private boolean makeRoom() {
        Table go = tables.stream().filter(t -> t != first && t.emptyFor() > (t.inUse() ? 10 * 60_000 : 10_000))
                .min(Comparator.comparing(Table::inUse).thenComparing(t -> -t.emptyFor())).orElse(null);
        if (go == null) {
            return false;
        }
        shut(go);
        return true;
    }

    private void shut(final Table t) {
        tables.remove(t);
        t.close();
        System.out.println("table " + t.room + ": closed, " + tables.size() + " left");
    }

    private synchronized void tidy() {
        try {
            for (Table t : tables) {
                if (t != first && t.emptyFor() > (t.inUse() ? LEFT_MS : EMPTY_MS)) {
                    shut(t);
                }
            }
        } catch (RuntimeException e) {
            System.out.println("tidy: " + e); // the next one still comes
        }
    }

    private boolean used(final String code) {
        return tables.stream().anyMatch(t -> t.knows(code));
    }

    /** A code nobody has. */
    static String newCode() {
        String c;
        do {
            c = String.format("%04d", RNG.nextInt(10000));
        } while (running != null && running.used(c));
        return c;
    }

    static Table table(final String room) {
        BridgeServer s = running;
        return s == null || room == null || room.isEmpty() ? null : s.at(room);
    }

    static List<Table> all() {
        BridgeServer s = running;
        return s == null ? List.of() : s.tables;
    }

    /**
     * Four digits are soon guessed by a machine that may go on trying: after a
     * dozen wrong ones in a minute a room takes no more until the minute is over.
     */
    private static final int GUESSES = 12;
    private final Map<String, long[]> wrong = new java.util.concurrent.ConcurrentHashMap<>();

    private void miss(final String room) {
        long now = System.currentTimeMillis();
        wrong.values().removeIf(w -> now - w[0] > 60_000);
        if (at(room) != null) {
            wrong.computeIfAbsent(room, r -> new long[] {now, 0})[1]++;
        }
    }

    private boolean tooMany(final String room) {
        long[] w = wrong.get(room);
        return w != null && System.currentTimeMillis() - w[0] <= 60_000 && w[1] >= GUESSES;
    }

    /** For /room/check: is there such a room, is the code right, and what is there to join. */
    static JsonObject check(final String room, final String code) {
        BridgeServer s = running;
        Table t = s == null ? null : s.at(room);
        boolean wait = t != null && s.tooMany(room);
        if (t == null || wait || !t.knows(code)) {
            if (t != null && !wait) {
                s.miss(room);
            }
            JsonObject no = new JsonObject();
            no.addProperty("ok", false);
            no.addProperty("wait", wait);
            return no;
        }
        return t.check(code);
    }

    /** How many moments one table may remember now: all of them while there are few tables, never fewer than eight. */
    static int moments() {
        BridgeServer s = running;
        long playing = s == null ? 1 : Math.max(1, s.tables.stream().filter(Table::inUse).count());
        return (int) Math.max(8, Math.min(Rewind.KEEP, MOMENTS / playing));
    }

    /** How many tables there are, and at how many somebody is playing. */
    static JsonObject count() {
        BridgeServer s = running;
        JsonObject o = new JsonObject();
        o.addProperty("open", s == null ? 0 : s.tables.stream().filter(t -> t != s.first || t.inUse() || t.emptyFor() == 0).count());
        o.addProperty("playing", s == null ? 0 : s.tables.stream().filter(Table::inUse).count());
        return o;
    }

    /** What an address asks for, after its "?". */
    static Map<String, String> query(final String uri) {
        Map<String, String> q = new HashMap<>();
        int at = uri == null ? -1 : uri.indexOf('?');
        if (at >= 0) {
            for (String kv : uri.substring(at + 1).split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0) {
                    q.put(kv.substring(0, eq), URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
        }
        return q;
    }

    private static String pairs(final Map<String, String> q) {
        return "code=" + q.getOrDefault("code", "") + "&device=" + q.getOrDefault("device", "") + (q.containsKey("open") ? "&open=1" : "");
    }
}
