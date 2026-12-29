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

    private static final Deque<String> wire = new ArrayDeque<>();

    /** One message to ({@code in} false) or from a screen; cut short, the newest kept. */
    static void wire(final String seat, final boolean in, final String json) {
        String line = LocalDateTime.now().format(CLOCK) + (in ? " <- " : " -> ") + seat + " "
                + (json.length() > KEEP_CHARS ? json.substring(0, KEEP_CHARS) + "…" : json);
        synchronized (wire) {
            wire.addLast(line);
            while (wire.size() > KEEP_MESSAGES) {
                wire.removeFirst();
            }
        }
    }

    /** Writes a report; the folder's name, or null when it could not be. */
    static synchronized String write(final Game game, final String seat, final JsonObject in) {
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
            synchronized (wire) {
                put(to, "messages.txt", String.join("\n", wire));
            }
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
        // The newest set the engine knows, so "are the new cards in?" has an answer.
        try {
            forge.card.CardEdition newest = null;
            for (forge.card.CardEdition e : forge.StaticData.instance().getEditions()) {
                if (e.getDate() != null && !e.getDate().after(new java.util.Date())
                        && (newest == null || e.getDate().after(newest.getDate()))) {
                    newest = e;
                }
            }
            if (newest != null) {
                o.addProperty("newestSet", newest.getName());
                o.addProperty("newestSetDate", new java.text.SimpleDateFormat("yyyy-MM-dd").format(newest.getDate()));
            }
        } catch (RuntimeException e) {
            // Cards still loading.
            o.addProperty("loading", true);
        }
        return o;
    }
}
