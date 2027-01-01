package forge.intoplay;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * The table screen itself, served by the engine: the app's built files
 * ({@code into-play/dist}), so one process is the whole thing — no dev server,
 * no second window. The tablet opens {@code http://localhost:8099/?ui=3}, a
 * phone {@code http://<this PC>:8099/?ui=3&view=hand}.
 *
 * <p>Only when started with {@code -Dintoplay.app=<folder>}; otherwise every
 * request that reaches here is answered 404, as before. The app's code is not
 * part of this repository — it is read from that folder at run time.
 *
 * <p>Last in the pipeline: everything the WebSocket upgrade, /meta and /sound
 * did not take. A path that is not a file is the app's own route, answered
 * with index.html.
 */
final class AppFiles extends SimpleChannelInboundHandler<FullHttpRequest> {

    static volatile Path dir;

    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"),
            Map.entry("js", "text/javascript; charset=utf-8"),
            Map.entry("mjs", "text/javascript; charset=utf-8"),
            Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("json", "application/json"),
            Map.entry("webmanifest", "application/manifest+json"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("webp", "image/webp"),
            Map.entry("gif", "image/gif"),
            Map.entry("ico", "image/x-icon"),
            Map.entry("woff", "font/woff"),
            Map.entry("woff2", "font/woff2"),
            Map.entry("ttf", "font/ttf"),
            Map.entry("mp3", "audio/mpeg"),
            Map.entry("wav", "audio/wav"),
            Map.entry("txt", "text/plain; charset=utf-8"));

    @Override
    protected void channelRead0(final ChannelHandlerContext ctx, final FullHttpRequest req) {
        String uri = req.uri();
        int q = uri.indexOf('?');
        if (q >= 0) {
            uri = uri.substring(0, q);
        }
        FullHttpResponse res = null;
        Path root = dir;
        // "Is this page the engine's?" - the app asks, so its homepage can
        // send a chosen deck to the engine's table instead of a Firebase game.
        // The landing page's "Enter room and code": yes or no, and whether
        // there is a game or a waiting player to join. Never the code itself.
        if ("/room/check".equals(uri)) {
            java.util.Map<String, String> qs = new java.util.HashMap<>();
            String raw = req.uri().contains("?") ? req.uri().substring(req.uri().indexOf('?') + 1) : "";
            for (String kv : raw.split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0) {
                    qs.put(kv.substring(0, eq), java.net.URLDecoder.decode(kv.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.copiedBuffer(
                    BridgeServer.check(qs.getOrDefault("room", "").trim(), qs.getOrDefault("code", "").trim()).toString(),
                    java.nio.charset.StandardCharsets.UTF_8));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            res.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
            root = null;
        }
        // Who is here, and which tables wait for a player: see Lobby.
        if (uri.equals("/lobby") || uri.startsWith("/lobby/")) {
            res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.copiedBuffer(
                    Lobby.answer(uri, BridgeServer.query(req.uri())).toString(), java.nio.charset.StandardCharsets.UTF_8));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            res.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
            root = null;
        }
        // Two devices on different networks are introduced here: see Meet. Asked from
        // the app too, whose pages come from the device itself.
        if ("/meet".equals(uri)) {
            res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.copiedBuffer(
                    Meet.answer(req.content().toString(java.nio.charset.StandardCharsets.UTF_8)).toString(), java.nio.charset.StandardCharsets.UTF_8));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            res.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
            res.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
            root = null;
        }
        // The pre-game check (v3 ReadySheet): how this engine is running.
        // Off the network thread: ?deep=1 asks the public address for itself.
        if ("/health.json".equals(uri)) {
            final boolean deep = req.uri().contains("deep=1");
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                        Unpooled.copiedBuffer((deep ? Reports.deepHealth() : Reports.health()).toString(), java.nio.charset.StandardCharsets.UTF_8));
                r.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                r.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
                r.headers().set(HttpHeaderNames.CONTENT_LENGTH, r.content().readableBytes());
                ctx.writeAndFlush(r).addListener(ChannelFutureListener.CLOSE);
            });
            return;
        }
        if (res == null && "/engine.json".equals(uri)) {
            res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                    Unpooled.copiedBuffer("{\"engine\":true}", java.nio.charset.StandardCharsets.UTF_8));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            res.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");
            root = null;
        }
        // Talking at the table: a pass for the voice service, only for the two who
        // sit there. The website makes it; this asks, so that the call's name is
        // never a player's to say.
        if (res == null && "/voice".equals(uri)) {
            final java.util.Map<String, String> qs = BridgeServer.query(req.uri());
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                String room = qs.getOrDefault("room", "").trim(), code = qs.getOrDefault("code", "").trim();
                com.google.gson.JsonObject known = BridgeServer.check(room, code);
                Table t = known.has("ok") && known.get("ok").getAsBoolean() ? BridgeServer.table(room) : null;
                String[] call = t == null ? null : t.voiceFor(code);
                FullHttpResponse r = call == null ? new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN) : voicePass(call[0], call[1]);
                r.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
                r.headers().set(HttpHeaderNames.CONTENT_LENGTH, r.content().readableBytes());
                ctx.writeAndFlush(r).addListener(ChannelFutureListener.CLOSE);
            });
            return;
        }
        // Google's sign-in from this address: see SignIn.
        if (res == null && "/signin.json".equals(uri)) {
            final String host = String.valueOf(req.headers().get(HttpHeaderNames.HOST));
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                        Unpooled.copiedBuffer("{\"here\":" + SignIn.here(host) + "}", java.nio.charset.StandardCharsets.UTF_8));
                r.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                r.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
                r.headers().set(HttpHeaderNames.CONTENT_LENGTH, r.content().readableBytes());
                ctx.writeAndFlush(r).addListener(ChannelFutureListener.CLOSE);
            });
            return;
        }
        if (res == null && (uri.startsWith("/__/auth/") || uri.startsWith("/__/firebase/")) && !uri.contains("..")) {
            final String page = req.uri();
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                FullHttpResponse r = passedOn(java.net.http.HttpRequest.newBuilder(java.net.URI.create(SignIn.PAGES + page)).GET());
                r.headers().set(HttpHeaderNames.CONTENT_LENGTH, r.content().readableBytes());
                ctx.writeAndFlush(r).addListener(ChannelFutureListener.CLOSE);
            });
            return;
        }
        // The app's own API routes live in the website's worker (Archidekt's
        // proxy among them): passed on to it, so the homepage served from here
        // works as on the website.
        // Off the network thread: the website can take seconds to answer.
        if (res == null && req.uri().startsWith("/api/archidekt/")) {
            final String apiUri = req.uri();
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                FullHttpResponse r = website(apiUri);
                r.headers().set(HttpHeaderNames.CONTENT_LENGTH, r.content().readableBytes());
                ctx.writeAndFlush(r).addListener(ChannelFutureListener.CLOSE);
            });
            return;
        }
        if (root != null) {
            Path f = null;
            try {
                String rel = java.net.URLDecoder.decode(uri, java.nio.charset.StandardCharsets.UTF_8).replaceFirst("^/+", "");
                Path p = root.resolve(rel).normalize();
                // Never outside the app folder.
                if (p.startsWith(root) && Files.isRegularFile(p)) {
                    f = p;
                }
            } catch (IllegalArgumentException e) { // bad %-escape, or a name Windows refuses
                f = null;
            }
            // The app's own routes; a missing asset (a dotted name) stays a 404.
            if (f == null && !uri.substring(uri.lastIndexOf('/') + 1).contains(".")) {
                f = root.resolve("index.html");
            }
            if (f != null && Files.isRegularFile(f)) {
                try {
                    byte[] bytes = Files.readAllBytes(f);
                    res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(bytes));
                    String name = f.getFileName().toString();
                    String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase();
                    res.headers().set(HttpHeaderNames.CONTENT_TYPE, TYPES.getOrDefault(ext, "application/octet-stream"));
                    // Vite names its bundles by content hash: those keep forever.
                    // index.html always comes fresh, so a rebuild shows at once.
                    res.headers().set(HttpHeaderNames.CACHE_CONTROL,
                            f.getParent().endsWith("assets") ? "max-age=31536000, immutable" : "no-cache");
                } catch (java.io.IOException e) {
                    res = null;
                }
            }
        }
        if (res == null) {
            res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND);
        }
        res.headers().set(HttpHeaderNames.CONTENT_LENGTH, res.content().readableBytes());
        ctx.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
    }

    /** Where the website's worker answers /api/* (override: -Dintoplay.website). */
    private static final String WEBSITE = System.getProperty("intoplay.website", "https://www.into-play.com");
    private static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newBuilder()
            .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
            .connectTimeout(java.time.Duration.ofSeconds(10)).build();

    private static FullHttpResponse voicePass(final String room, final String who) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("room", room);
        o.addProperty("identity", who);
        return passedOn(java.net.http.HttpRequest.newBuilder(java.net.URI.create(WEBSITE + "/api/livekit-token"))
                .header("Content-Type", "application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(o.toString())));
    }

    /** A GET passed on to the website's worker, its answer passed back. */
    private static FullHttpResponse website(final String uri) {
        return passedOn(java.net.http.HttpRequest.newBuilder(java.net.URI.create(WEBSITE + uri)).GET());
    }

    private static FullHttpResponse passedOn(final java.net.http.HttpRequest.Builder ask) {
        try {
            java.net.http.HttpResponse<byte[]> r = HTTP.send(ask.timeout(java.time.Duration.ofSeconds(25)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                    HttpResponseStatus.valueOf(r.statusCode()), Unpooled.wrappedBuffer(r.body()));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, r.headers().firstValue("content-type").orElse("application/json"));
            res.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");
            return res;
        } catch (Exception e) {
            return new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_GATEWAY);
        }
    }

    /** From {@code -Dintoplay.app}; logged so a wrong folder is easy to spot. */
    static void init() {
        String p = System.getProperty("intoplay.app");
        if (p == null || p.isBlank()) {
            return;
        }
        // Taken even when not built yet: the launcher builds it while the
        // cards load, and every request reads the folder afresh.
        dir = Paths.get(p).toAbsolutePath().normalize();
        System.out.println("serving the app from " + dir
                + (Files.isRegularFile(dir.resolve("index.html")) ? "" : " (not built yet - npm run build)"));
    }
}
