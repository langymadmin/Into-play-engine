package forge.intoplay.android.http;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class HttpResponse<T> {
    private final int status;
    private final T body;
    private final Headers headers;

    HttpResponse(final int status, final T body, final Map<String, List<String>> headers) {
        this.status = status;
        this.body = body;
        this.headers = new Headers(headers);
    }

    public int statusCode() {
        return status;
    }

    public T body() {
        return body;
    }

    public Headers headers() {
        return headers;
    }

    public static final class Headers {
        private final Map<String, List<String>> all;

        Headers(final Map<String, List<String>> all) {
            this.all = all;
        }

        public Optional<String> firstValue(final String name) {
            return all.entrySet().stream().filter(e -> name.equalsIgnoreCase(e.getKey()) && !e.getValue().isEmpty())
                    .map(e -> e.getValue().get(0)).findFirst();
        }
    }

    public interface BodyHandler<T> {
        T read(byte[] bytes);
    }

    public static final class BodyHandlers {
        private BodyHandlers() {
        }

        public static BodyHandler<String> ofString() {
            return b -> new String(b, StandardCharsets.UTF_8);
        }

        public static BodyHandler<byte[]> ofByteArray() {
            return b -> b;
        }

        public static BodyHandler<Void> discarding() {
            return b -> null;
        }
    }
}
