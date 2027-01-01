package forge.intoplay.android.http;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

public final class HttpRequest {
    final URI uri;
    final Map<String, String> headers;
    final Duration timeout;
    final byte[] body;

    private HttpRequest(final Builder b) {
        uri = b.uri;
        headers = b.headers;
        timeout = b.timeout;
        body = b.body;
    }

    public static Builder newBuilder(final URI uri) {
        return new Builder(uri);
    }

    public static final class BodyPublishers {
        private BodyPublishers() {
        }

        public static byte[] ofString(final String s) {
            return s.getBytes(StandardCharsets.UTF_8);
        }
    }

    public static final class Builder {
        private final URI uri;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private Duration timeout = Duration.ofSeconds(30);
        private byte[] body;

        private Builder(final URI uri) {
            this.uri = uri;
        }

        public Builder header(final String name, final String value) {
            headers.put(name, value);
            return this;
        }

        public Builder timeout(final Duration d) {
            timeout = d;
            return this;
        }

        public Builder GET() {
            body = null;
            return this;
        }

        public Builder POST(final byte[] b) {
            body = b;
            return this;
        }

        public HttpRequest build() {
            return new HttpRequest(this);
        }
    }
}
