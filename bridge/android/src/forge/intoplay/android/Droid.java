package forge.intoplay.android;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** The few things of a PC's Java that the bridge uses and Android lacks; build.py points its copy here. */
public final class Droid {
    private Droid() {
    }

    public static String readString(final Path p) throws IOException {
        return readString(p, StandardCharsets.UTF_8);
    }

    public static String readString(final Path p, final Charset as) throws IOException {
        return new String(Files.readAllBytes(p), as);
    }

    public static Path writeString(final Path p, final String text, final Charset as) throws IOException {
        return Files.write(p, text.getBytes(as));
    }

    public static String hex(final byte[] b, final int from, final int to) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < to; i++) {
            s.append(Character.forDigit((b[i] >> 4) & 15, 16)).append(Character.forDigit(b[i] & 15, 16));
        }
        return s.toString();
    }

    /** What IGuiBase answers by itself: InvocationHandler.invokeDefault is not there to ask it. */
    public static Object usual(final Method m) {
        if ("isTutorialBoardReady".equals(m.getName())) {
            return Boolean.TRUE;
        }
        Class<?> r = m.getReturnType();
        if (r.isEnum()) {
            return r.getEnumConstants()[0];
        }
        return r == boolean.class ? Boolean.FALSE : null;
    }

    /** URLDecoder and URLEncoder take a charset itself only since Android 13. */
    public static String decode(final String s, final java.nio.charset.Charset c) {
        try {
            return java.net.URLDecoder.decode(s, c.name());
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String encode(final String s, final java.nio.charset.Charset c) {
        try {
            return java.net.URLEncoder.encode(s, c.name());
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
