package forge.intoplay;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Who is here, and which tables wait for a second player.
 *
 * <p>A home page that is open says so every few seconds ({@code /lobby}) and is
 * told the same about everybody else: a name, whether they are choosing a deck
 * or playing, and the tables that wait. Not heard from for a moment, they are
 * gone. Nothing is kept.
 *
 * <pre>
 *   /lobby?id=…&name=Ann[&hide=1][&room=1234&code=5678]
 *       id     a secret this page made up; others only ever see a key made from it
 *       hide   look without being seen
 *       room   this page's own table, waiting: with its code, who it asked answers here
 *   /lobby/invite?id=…&room=…&code=…&to=key    ask somebody to that table
 *   /lobby/decline?id=…&room=…                 no, thanks
 * </pre>
 *
 * An open table is joined by anybody here; a private one with its code, which
 * an invitation carries with it.
 */
final class Lobby {
    private static final long GONE_MS = 15_000;
    private static final int MOST = 300;

    private static final class Person {
        volatile String name;
        volatile String room = "";
        volatile boolean hidden;
        volatile long at;
        /** Tables they are asked to. */
        final java.util.Set<String> asked = ConcurrentHashMap.newKeySet();
        /** Tables they said no to. */
        final java.util.Set<String> refused = ConcurrentHashMap.newKeySet();
    }

    /** By key, not by secret. */
    private static final Map<String, Person> PEOPLE = new ConcurrentHashMap<>();

    private Lobby() { }

    static JsonObject answer(final String path, final Map<String, String> q) {
        JsonObject o = new JsonObject();
        String id = q.getOrDefault("id", "");
        if (!id.matches("[A-Za-z0-9-]{16,64}")) {
            o.addProperty("ok", false);
            return o;
        }
        String me = key(id);
        long now = System.currentTimeMillis();
        PEOPLE.values().removeIf(p -> now - p.at > GONE_MS);
        String room = q.getOrDefault("room", "");
        if ("/lobby/invite".equals(path)) {
            Table t = BridgeServer.table(room);
            Person to = PEOPLE.get(q.getOrDefault("to", ""));
            boolean ok = t != null && to != null && t.waiting() && t.code.equals(q.get("code"));
            if (ok) {
                to.refused.remove(room);
                to.asked.add(room);
            }
            o.addProperty("ok", ok);
            return o;
        }
        if ("/lobby/decline".equals(path)) {
            Person p = PEOPLE.get(me);
            if (p != null && p.asked.remove(room)) {
                p.refused.add(room);
            }
            o.addProperty("ok", true);
            return o;
        }
        Person mine = PEOPLE.get(me);
        if (mine == null && PEOPLE.size() < MOST) {
            mine = new Person();
            PEOPLE.put(me, mine);
        }
        Table own = BridgeServer.table(room);
        boolean hosting = own != null && own.waiting() && own.code.equals(q.get("code"));
        if (mine != null) {
            String n = q.getOrDefault("name", "").trim();
            mine.name = n.length() > 24 ? n.substring(0, 24) : n;
            mine.hidden = q.containsKey("hide");
            mine.room = hosting ? room : "";
            mine.at = now;
        }
        o.addProperty("ok", true);
        JsonArray people = new JsonArray();
        PEOPLE.forEach((k, p) -> {
            // Someone with a table that waits is on the list of tables.
            if (k.equals(me) || p.hidden || p.name.isEmpty() || !p.room.isEmpty()) {
                return;
            }
            JsonObject x = new JsonObject();
            x.addProperty("key", k);
            x.addProperty("name", p.name);
            if (hosting && (p.asked.contains(room) || p.refused.contains(room))) {
                x.addProperty("asked", p.refused.contains(room) ? "no" : "yes");
            }
            people.add(x);
        });
        o.add("people", people);
        JsonArray waiting = new JsonArray(), playing = new JsonArray(), invites = new JsonArray();
        for (Table t : BridgeServer.all()) {
            if (t.waiting() && !(hosting && t == own)) {
                JsonObject x = t.waitingFor();
                if (mine != null && mine.asked.contains(t.room)) {
                    x.addProperty("room", t.room);
                    x.addProperty("code", t.code);
                    invites.add(x);
                } else {
                    waiting.add(x);
                }
            }
            JsonArray two = t.players();
            if (two != null) {
                JsonObject g = new JsonObject();
                g.add("players", two);
                g.addProperty("format", t.format());
                playing.add(g);
            }
        }
        if (mine != null) {
            mine.asked.removeIf(r -> { Table t = BridgeServer.table(r); return t == null || !t.waiting(); });
        }
        o.add("tables", waiting);
        o.add("playing", playing);
        o.add("invites", invites);
        return o;
    }

    private static String key(final String id) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
