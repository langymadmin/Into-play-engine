package forge.intoplay;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.game.Game;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The game in progress, on disk — so a crash, a reboot or a dropped network
 * does not cost the match. "Resume the last game" deals it again from here.
 *
 * <p>Two files in bridge/saves: how the game was started (the decks, the names,
 * one player or two — the very messages the screens sent) and Forge's own
 * {@link forge.game.GameState} text, the format of the test scenarios, written
 * at every moment the game is remembered for a take-back (someone about to
 * get priority, nothing half-done). A game that ends normally deletes them.
 *
 * <p>What comes back is the board, the hands, libraries, graveyards, exile,
 * the command zone, life, counters, the turn and the step. What does not:
 * anything on the stack, "until end of turn" effects, and the take-back
 * history — it starts again from the resumed moment.
 */
final class Saves {

    private Saves() { }

    // One folder per port: a test engine beside the real one never touches
    // the real one's save.
    private static Path DIR = Paths.get("bridge", "saves", "8099");
    static Path STATE = DIR.resolve("last-state.txt");
    private static Path SETUP = DIR.resolve("last-setup.json");

    /** At startup: this engine's port. */
    static void forPort(final int port) {
        DIR = Paths.get("bridge", "saves", String.valueOf(port));
        STATE = DIR.resolve("last-state.txt");
        SETUP = DIR.resolve("last-setup.json");
    }

    /** Being dealt from a save: no coin toss, no mulligans (BridgeMain). */
    static volatile boolean resuming;

    private static Game savingFor;

    /** A game against the table begins: its start message. */
    static synchronized void begin(final Game game, final JsonObject setup) {
        JsonObject o = new JsonObject();
        o.addProperty("versus", false);
        o.add("setup", strip(setup));
        write(game, o);
    }

    /** A two-player game begins: each player's name and start message. */
    static synchronized void beginVersus(final Game game, final String nameA, final JsonObject a,
                                         final String nameB, final JsonObject b, final String first) {
        JsonObject o = new JsonObject();
        o.addProperty("versus", true);
        o.addProperty("nameA", nameA);
        o.addProperty("nameB", nameB);
        o.add("a", strip(a));
        o.add("b", strip(b));
        write(game, o);
    }

    private static JsonObject strip(final JsonObject setup) {
        JsonObject s = setup == null ? new JsonObject() : setup.deepCopy();
        s.remove("resume");
        s.remove("code");
        return s;
    }

    private static void write(final Game game, final JsonObject o) {
        // A resumed game keeps its save until it writes its own first state. A
        // new one must not: until its first save, "resume" would put the last
        // game's board under this game's decks.
        savingFor = game;
        if (!resuming) {
            try {
                Files.deleteIfExists(STATE);
            } catch (java.io.IOException e) {
                System.out.println("save: " + e);
            }
        } else {
            // What restoreCommand is about to put back, kept through this
            // rewrite of the file it is in.
            JsonObject was = setup();
            for (String k : new String[] {"command", "turn"}) {
                if (was != null && was.has(k)) {
                    o.add(k, was.get(k));
                }
            }
        }
        o.addProperty("at", System.currentTimeMillis());
        try {
            Files.createDirectories(DIR);
            Files.writeString(SETUP, o.toString(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            System.out.println("save: " + e);
        }
    }

    /** On the game thread, when Rewind remembers a new moment. */
    static synchronized void snapshot(final Game game) {
        if (game != savingFor || game.isGameOver() || game.getPhaseHandler().getPhase() == null) {
            return;
        }
        // Only at a settled moment: with a spell on the stack the save would
        // come back without it (Forge's state format has no stack).
        if (!game.getStack().isEmpty()) {
            return;
        }
        try {
            forge.game.GameState gs = new forge.game.GameState();
            gs.initFromGame(game);
            String text = gs.toString();
            Path tmp = DIR.resolve("last-state.tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, STATE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            // The save now says which turn it is, for the offer on the screen.
            JsonObject o = setup();
            if (o != null) {
                o.add("command", command(game));
                o.addProperty("turn", game.getPhaseHandler().getTurn());
                o.addProperty("at", System.currentTimeMillis());
                Files.writeString(SETUP, o.toString(), StandardCharsets.UTF_8);
            }
        } catch (java.io.IOException | RuntimeException e) {
            // Saving is a convenience: never the game's problem.
            System.out.println("save: snapshot failed: " + e);
        }
    }

    /** What Forge's state text leaves out of a Commander game: how often each
     *  commander was cast (the tax) and the damage it has dealt to whom. */
    private static JsonObject command(final Game game) {
        JsonObject all = new JsonObject();
        for (forge.game.player.Player p : game.getPlayers()) {
            JsonObject casts = new JsonObject();
            for (forge.game.card.Card c : p.getCommanders()) {
                casts.addProperty(c.getName(), p.getCommanderCast(c));
            }
            JsonObject damage = new JsonObject();
            for (java.util.Map.Entry<forge.game.card.Card, Integer> e : p.getCommanderDamage()) {
                damage.addProperty(e.getKey().getOwner().getName() + "|" + e.getKey().getName(), e.getValue());
            }
            JsonObject o = new JsonObject();
            o.add("casts", casts);
            o.add("damage", damage);
            all.add(p.getName(), o);
        }
        return all;
    }

    /** After the state is applied: the commanders' tax and damage, put back. */
    static synchronized void restoreCommand(final Game game) {
        // The state sets the turn without telling the view: the screens said
        // "turn 1" until the next one.
        game.updateTurnForView();
        game.updatePhaseForView();
        game.updatePlayerTurnForView();
        JsonObject s = setup();
        JsonObject all = s == null ? null : s.getAsJsonObject("command");
        if (all == null) {
            return;
        }
        for (forge.game.player.Player p : game.getPlayers()) {
            JsonObject o = all.getAsJsonObject(p.getName());
            if (o == null) {
                continue;
            }
            JsonObject casts = o.getAsJsonObject("casts");
            JsonObject damage = o.getAsJsonObject("damage");
            for (forge.game.card.Card c : p.getCommanders()) {
                int n = casts.has(c.getName()) ? casts.get(c.getName()).getAsInt() : 0;
                for (int i = p.getCommanderCast(c); i < n; i++) {
                    p.incCommanderCast(c);
                }
            }
            for (forge.game.player.Player from : game.getPlayers()) {
                for (forge.game.card.Card c : from.getCommanders()) {
                    String k = from.getName() + "|" + c.getName();
                    if (damage.has(k)) {
                        p.addCommanderDamage(c, damage.get(k).getAsInt());
                    }
                }
            }
            // The screen reads the damage from the view, whose updater Forge
            // keeps to itself.
            try {
                java.lang.reflect.Method m = forge.game.player.PlayerView.class
                        .getDeclaredMethod("updateCommanderDamage", forge.game.player.Player.class);
                m.setAccessible(true);
                m.invoke(p.getView(), p);
            } catch (ReflectiveOperationException e) {
                System.out.println("save: commander damage is right but not shown: " + e);
            }
        }
    }

    /** The game being saved is about to be ended by the table, not finished: keep its save. */
    private static Game keepGame;

    static synchronized void keepNext() {
        keepGame = savingFor;
    }

    /** The game ended (someone won, or it was conceded): nothing to resume. */
    static synchronized void over(final Game game) {
        if (game != savingFor) {
            return;
        }
        if (game == keepGame) {
            keepGame = null;
            savingFor = null;
            return;
        }
        savingFor = null;
        try {
            Files.deleteIfExists(STATE);
            Files.deleteIfExists(SETUP);
        } catch (java.io.IOException e) {
            System.out.println("save: " + e);
        }
    }

    /** The saved start, or null when there is no game to resume. */
    static synchronized JsonObject setup() {
        try {
            if (!Files.exists(STATE) || !Files.exists(SETUP)) {
                return null;
            }
            return JsonParser.parseString(Files.readString(SETUP, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    /** What the screen shows about it: {versus, names, turn, at}, or null. */
    static JsonObject offer() {
        JsonObject s = setup();
        if (s == null) {
            return null;
        }
        JsonObject o = new JsonObject();
        boolean versus = s.has("versus") && s.get("versus").getAsBoolean();
        o.addProperty("versus", versus);
        if (versus) {
            o.addProperty("vs", s.get("nameA").getAsString() + " vs " + s.get("nameB").getAsString());
        } else {
            JsonObject st = s.getAsJsonObject("setup");
            if (st != null && st.has("deckName")) {
                o.addProperty("deck", st.get("deckName").getAsString());
            }
        }
        if (s.has("turn")) {
            o.addProperty("turn", s.get("turn").getAsInt());
        }
        if (s.has("at")) {
            o.addProperty("at", s.get("at").getAsLong());
        }
        return o;
    }
}
