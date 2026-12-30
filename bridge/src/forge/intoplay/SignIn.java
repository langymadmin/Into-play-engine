package forge.intoplay;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Signing in with Google without leaving this address.
 *
 * <p>Firebase's sign-in page lives at the project's own address, and a browser
 * that keeps sites apart forgets there where the sign-in came from ("missing
 * initial state"). So the page is served from here as well (AppFiles passes
 * /__/auth and /__/firebase on), and the app uses it from here, but only once
 * Google lets it: the address has to be on the list of the project's OAuth
 * client (https://&lt;host&gt;/__/auth/handler). That is asked here, so that adding
 * it there is all there is to do, and until then the old way goes on working.
 */
final class SignIn {
    private SignIn() { }

    /** Where Firebase keeps those pages, and the client they sign in with: both public, in every copy of the app. */
    static final String PAGES = "https://into-play.firebaseapp.com";
    private static final String KEY = "AIzaSyCE4st1wO6AOhiNc2Aw1mkfoFp6j_rWAtI";
    private static final long AGAIN_MS = 60_000;

    private static final java.util.Map<String, Long> NO = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> YES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(8)).build();
    private static volatile String client;

    /** May this address be signed in from? Asked of Google at most once a minute until it is. */
    static boolean here(final String host) {
        if (host == null || !host.matches("[a-z0-9.-]+\\.[a-z]{2,}")) {
            return false; // a local address, or one with a port, never is
        }
        if (YES.contains(host)) {
            return true;
        }
        Long asked = NO.get(host);
        if (asked != null && System.currentTimeMillis() - asked < AGAIN_MS || NO.size() > 50 && asked == null) {
            return false;
        }
        NO.put(host, System.currentTimeMillis());
        try {
            if (client == null) {
                HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create("https://identitytoolkit.googleapis.com/v1/accounts:createAuthUri?key=" + KEY))
                        .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"providerId\":\"google.com\",\"continueUri\":\"" + PAGES + "/__/auth/handler\"}")).build(),
                        HttpResponse.BodyHandlers.ofString());
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("client_id=([^&\"\\\\]+)").matcher(r.body());
                if (!m.find()) {
                    return false;
                }
                client = m.group(1);
            }
            HttpResponse<Void> g = HTTP.send(HttpRequest.newBuilder(URI.create("https://accounts.google.com/o/oauth2/v2/auth?client_id=" + client
                    + "&response_type=code&scope=openid&redirect_uri=" + URLEncoder.encode("https://" + host + "/__/auth/handler", StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.discarding());
            String to = g.headers().firstValue("location").orElse("");
            boolean ok = g.statusCode() / 100 == 3 && to.contains("/signin/") && !to.contains("error");
            if (ok) {
                YES.add(host);
                NO.remove(host);
            }
            return ok;
        } catch (Exception e) {
            return false;
        }
    }
}
