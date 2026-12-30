package forge.intoplay;

import com.google.gson.JsonObject;
import forge.game.Game;
import forge.game.GameLogEntry;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * "Something went wrong", pressed at the table: what is needed to look into it
 * afterwards, written to bridge/reports/&lt;when&gt; on this computer. Nothing is
 * sent anywhere.
 *
 * <p>A bug seen in a real game used to survive only as a sentence about it,
 * and the engine's log was overwritten at the next start. A report holds the
 * player's words, the game (Forge's state text: it can be loaded and played on
 * as a scenario), the game log, the last messages to and from every screen
 * with their times, and what the reporting screen thought was going on.
 */
final class Reports {

    private Reports() { }

    private static final Path DIR = Paths.get("bridge", "reports");
    private static final int KEEP_MESSAGES = 600;
    private static final int KEEP_CHARS = 700;
    private static final int KEEP_REPORTS = 60;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final long STARTED = System.currentTimeMillis();

    /** One table's newest messages. */
    static final class Wire {
        private final Deque<String> lines = new ArrayDeque<>();

        /** One message to ({@code in} false) or from a screen; cut short, the newest kept. */
        void add(final String seat, final boolean in, final String json) {
            String line = LocalDateTime.now().format(CLOCK) + (in ? " <- " : " -> ") + seat + " "
                    + (json.length() > KEEP_CHARS ? json.substring(0, KEEP_CHARS) + "…" : json);
            synchronized (lines) {
                lines.addLast(line);
                while (lines.size() > KEEP_MESSAGES) {
                    lines.removeFirst();
                }
            }
        }

        java.util.List<String> all() {
            synchronized (lines) {
                return new java.util.ArrayList<>(lines);
            }
        }
    }

    /** Writes a report; the folder's name, or null when it could not be. */
    static synchronized String write(final Wire wire, final Game game, final String seat, final JsonObject in) {
        try {
            String when = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
            Path to = DIR.resolve(when);
            Files.createDirectories(to);
            String note = in.has("note") ? in.get("note").getAsString() : "";
            put(to, "note.txt", (seat == null ? "" : seat + ": ") + note + "\n");
            JsonObject screen = in.deepCopy();
            screen.remove("t");
            screen.remove("note");
            put(to, "screen.json", screen.toString());
            put(to, "engine.json", health().toString());
            put(to, "messages.txt", String.join("\n", wire.all()));
            if (game != null) {
                try {
                    forge.game.GameState gs = new forge.game.GameState();
                    gs.initFromGame(game);
                    put(to, "state.txt", gs.toString());
                } catch (RuntimeException e) {
                    put(to, "state.txt", "# could not be written: " + e);
                }
                List<String> log = new ArrayList<>();
                for (GameLogEntry e : new ArrayList<>(game.getGameLog().getLogEntries(null))) {
                    log.add(e.type() + ": " + e.message());
                }
                Collections.reverse(log); // Forge gives the newest first
                put(to, "log.txt", String.join("\n", log));
            }
            Path engineLog = Paths.get("bridge", "logs", "engine.log");
            if (Files.exists(engineLog)) {
                byte[] b = Files.readAllBytes(engineLog);
                int from = Math.max(0, b.length - 200_000);
                Files.write(to.resolve("engine.log"), java.util.Arrays.copyOfRange(b, from, b.length));
            }
            trim();
            System.out.println("report: " + to);
            return when;
        } catch (java.io.IOException | RuntimeException e) {
            System.out.println("report failed: " + e);
            return null;
        }
    }

    private static void put(final Path dir, final String name, final String text) throws java.io.IOException {
        Files.writeString(dir.resolve(name), text, StandardCharsets.UTF_8);
    }

    /** The oldest go when there are too many: a stuck finger must not fill the disk. */
    private static void trim() throws java.io.IOException {
        List<Path> all = new ArrayList<>();
        try (java.util.stream.Stream<Path> s = Files.list(DIR)) {
            s.filter(Files::isDirectory).sorted().forEach(all::add);
        }
        for (int i = 0; i < all.size() - KEEP_REPORTS; i++) {
            try (java.util.stream.Stream<Path> s = Files.list(all.get(i))) {
                for (Path f : (Iterable<Path>) s::iterator) {
                    Files.deleteIfExists(f);
                }
            }
            Files.deleteIfExists(all.get(i));
        }
    }

    private static volatile forge.card.CardEdition playable;

    private static forge.card.CardEdition newestPlayable() {
        if (playable != null) {
            return playable;
        }
        try {
            forge.card.CardDb db = forge.StaticData.instance().getCommonCards();
            for (forge.card.CardEdition e : forge.StaticData.instance().getEditions()) {
                if (e.getDate() == null || (playable != null && !e.getDate().after(playable.getDate()))) {
                    continue;
                }
                int all = 0;
                int have = 0;
                for (forge.card.CardEdition.EditionEntry c : e.getCards()) {
                    all++;
                    if (db.contains(c.name())) {
                        have++;
                    }
                }
                // A handful of promos is not a set.
                if (all >= 50 && have >= all * 0.95) {
                    playable = e;
                }
            }
        } catch (RuntimeException e) {
            // Cards still loading.
            playable = null;
        }
        return playable;
    }

    /** With the public address (Setup-Tunnel.ps1's), asked for this very engine. */
    static JsonObject deepHealth() {
        JsonObject o = health();
        try {
            Path yml = Paths.get(System.getProperty("user.home"), ".cloudflared", "into-play.yml");
            if (Files.exists(yml)) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*-?\\s*hostname:\\s*(\\S+)")
                        .matcher(Files.readString(yml));
                if (m.find()) {
                    String host = m.group(1);
                    o.addProperty("address", host);
                    boolean ok = false;
                    try {
                        java.net.http.HttpResponse<String> r = java.net.http.HttpClient.newHttpClient().send(
                                java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://" + host + "/engine.json"))
                                        .timeout(java.time.Duration.ofSeconds(6)).build(),
                                java.net.http.HttpResponse.BodyHandlers.ofString());
                        ok = r.statusCode() == 200 && r.body().contains("\"engine\"");
                    } catch (java.io.IOException | IllegalArgumentException e) {
                        ok = false;
                    }
                    o.addProperty("addressOk", ok);
                }
            }
        } catch (java.io.IOException | InterruptedException e) {
            System.out.println("health: " + e);
        }
        return o;
    }

    /**
     * How this engine is running, for the pre-game check and every report.
     * {@code emulated}: an x64 Java on an ARM computer — several times slower,
     * the lag of 11 October 2026.
     */
    static JsonObject health() {
        JsonObject o = new JsonObject();
        String arch = System.getProperty("os.arch", "");
        String cpu = String.valueOf(System.getenv("PROCESSOR_IDENTIFIER"));
        o.addProperty("java", System.getProperty("java.version", ""));
        o.addProperty("arch", arch);
        o.addProperty("emulated", !arch.contains("aarch64")
                && (cpu.toLowerCase().contains("arm") || Boolean.getBoolean("intoplay.emulated")));
        o.addProperty("upMinutes", (System.currentTimeMillis() - STARTED) / 60_000);
        Runtime r = Runtime.getRuntime();
        o.addProperty("memoryUsedMb", (r.totalMemory() - r.freeMemory()) >> 20);
        o.addProperty("memoryMaxMb", r.maxMemory() >> 20);
        o.add("tables", BridgeServer.count());
        // "Are the new cards in?" - the newest set nearly all of whose cards the
        // engine can play. Knowing a set's list is not the same: that arrives
        // months before the cards.
        forge.card.CardEdition newest = newestPlayable();
        if (newest != null) {
            o.addProperty("newestSet", newest.getName());
            o.addProperty("newestSetDate", new java.text.SimpleDateFormat("yyyy-MM-dd").format(newest.getDate()));
        }
        return o;
    }
}
