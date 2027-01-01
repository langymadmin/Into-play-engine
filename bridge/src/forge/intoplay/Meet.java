package forge.intoplay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Where two devices that cannot see each other are introduced.
 *
 * <p>A table can be on another device than the one that serves the website: a tablet
 * with the engine inside, in another house. Its relay page (the app's far.html) says
 * here that it is there and which open tables wait on it; a guest leaves a note for it
 * with how they can be reached, and gets one back. From then on the two talk directly
 * (WebRTC) and nothing of the game passes here.
 *
 * <pre>
 *   POST /meet   { key, tables: [{room, host, format}], send: [{to, data}], list: true }
 *     key      a secret the device made up; others only see an id made from it
 *     tables   what waits on it; left out, it is only somebody asking
 *     send     notes for others, by their id
 *     list     tell me which tables wait
 *   ->           { ok, id, mail: [{from, data}], tables: [{far, room, host, format, open, since}] }
 * </pre>
 *
 * Kept in memory, for half a minute after the last word from a device.
 */
final class Meet {
    private static final long GONE_MS = 30_000;
    private static final int MOST = 300, NOTES = 12, LONGEST = 20_000, ALL = 4_000_000;

    private static final class Box {
        long at;
        JsonArray tables = new JsonArray();
        final Map<String, Long> since = new HashMap<>();
        final ArrayDeque<JsonObject> mail = new ArrayDeque<>();
    }

    private static final Map<String, Box> BOXES = new HashMap<>();
    private static int held;

    private Meet() { }

    static synchronized JsonObject answer(final String body) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        JsonObject q;
        try {
            q = JsonParser.parseString(body).getAsJsonObject();
        } catch (RuntimeException e) {
            return o;
        }
        String key = word(q, "key", 64);
        if (!key.matches("[A-Za-z0-9-]{24,64}")) {
            return o;
        }
        long now = System.currentTimeMillis();
        BOXES.values().removeIf(b -> {
            boolean gone = now - b.at > GONE_MS;
            if (gone) {
                b.mail.forEach(m -> held -= size(m));
            }
            return gone;
        });
        String id = id(key);
        Box mine = BOXES.get(id);
        if (mine == null) {
            if (BOXES.size() >= MOST) {
                return o;
            }
            mine = new Box();
            BOXES.put(id, mine);
        }
        mine.at = now;
        if (q.has("tables") && q.get("tables").isJsonArray()) {
            tables(mine, id, q.getAsJsonArray("tables"), now);
        }
        if (q.has("send") && q.get("send").isJsonArray()) {
            for (JsonElement e : q.getAsJsonArray("send")) {
                if (e.isJsonObject()) {
                    post(id, e.getAsJsonObject());
                }
            }
        }
        o.addProperty("ok", true);
        o.addProperty("id", id);
        JsonArray mail = new JsonArray();
        for (JsonObject m; (m = mine.mail.poll()) != null;) {
            held -= size(m);
            mail.add(m);
        }
        o.add("mail", mail);
        if (q.has("list")) {
            JsonArray all = new JsonArray();
            BOXES.values().forEach(b -> all.addAll(b.tables));
            o.add("tables", all);
        }
        return o;
    }

    private static void tables(final Box mine, final String id, final JsonArray said, final long now) {
        JsonArray list = new JsonArray();
        java.util.Set<String> rooms = new java.util.HashSet<>();
        for (JsonElement e : said) {
            if (!e.isJsonObject() || list.size() >= 4) {
                continue;
            }
            JsonObject t = e.getAsJsonObject(), x = new JsonObject();
            String room = word(t, "room", 8);
            if (!room.matches("\\d{4}")) {
                continue;
            }
            rooms.add(room);
            x.addProperty("far", id);
            x.addProperty("room", room);
            x.addProperty("host", word(t, "host", 24));
            x.addProperty("format", word(t, "format", 30));
            x.addProperty("open", true);
            x.addProperty("since", (now - mine.since.computeIfAbsent(room, r -> now)) / 1000);
            list.add(x);
        }
        mine.since.keySet().retainAll(rooms);
        mine.tables = list;
    }

    private static void post(final String from, final JsonObject note) {
        Box to = BOXES.get(word(note, "to", 32));
        String data = word(note, "data", LONGEST + 1);
        if (to == null || data.isEmpty() || data.length() > LONGEST || to.mail.size() >= NOTES || held + data.length() > ALL) {
            return;
        }
        JsonObject m = new JsonObject();
        m.addProperty("from", from);
        m.addProperty("data", data);
        to.mail.add(m);
        held += size(m);
    }

    private static int size(final JsonObject m) {
        return m.get("data").getAsString().length();
    }

    private static String word(final JsonObject o, final String name, final int most) {
        JsonElement e = o.get(name);
        String s = e != null && e.isJsonPrimitive() ? e.getAsString().trim() : "";
        return s.length() > most ? s.substring(0, most) : s;
    }

    private static String id(final String key) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(("meet " + key).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
