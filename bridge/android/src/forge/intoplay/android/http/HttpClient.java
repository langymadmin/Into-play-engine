package forge.intoplay.android.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.util.Map;

/** What the bridge uses of java.net.http, which Android does not have. */
public final class HttpClient {
    public enum Redirect { NEVER, NORMAL }

    private final Duration connect;
    private final boolean follow;

    private HttpClient(final Duration connect, final boolean follow) {
        this.connect = connect;
        this.follow = follow;
    }

    public static Builder newBuilder() {
        return new Builder();
    }

    public static HttpClient newHttpClient() {
        return newBuilder().build();
    }

    public <T> HttpResponse<T> send(final HttpRequest ask, final HttpResponse.BodyHandler<T> as) throws IOException, InterruptedException {
        HttpURLConnection c = (HttpURLConnection) ask.uri.toURL().openConnection();
        try {
            c.setInstanceFollowRedirects(follow);
            c.setConnectTimeout((int) connect.toMillis());
            c.setReadTimeout((int) ask.timeout.toMillis());
            for (Map.Entry<String, String> h : ask.headers.entrySet()) {
                c.setRequestProperty(h.getKey(), h.getValue());
            }
            if (ask.body != null) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(ask.body);
                }
            }
            int status = c.getResponseCode();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            try (InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream()) {
                byte[] b = new byte[16384];
                for (int n; in != null && (n = in.read(b)) > 0;) {
                    all.write(b, 0, n);
                }
            }
            return new HttpResponse<>(status, as.read(all.toByteArray()), c.getHeaderFields());
        } finally {
            c.disconnect();
        }
    }

    public static final class Builder {
        private Duration connect = Duration.ofSeconds(15);
        private boolean follow;

        public Builder connectTimeout(final Duration d) {
            connect = d;
            return this;
        }

        public Builder followRedirects(final Redirect r) {
            follow = r == Redirect.NORMAL;
            return this;
        }

        public HttpClient build() {
            return new HttpClient(connect, follow);
        }
    }
}
