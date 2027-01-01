package forge.intoplay;

import java.util.Arrays;

/**
 * How long the engine takes from a press to the next thing it asks or offers,
 * as the players feel it: the number that tells a slow tablet from a fast one.
 */
final class Pace {
    private static final int MOST = 4000;
    private static final long TOO_LONG = 30_000;
    private static final int[] TOOK = new int[MOST];
    private static int many;

    private volatile long pressed;

    /** A player did something. */
    void pressed() {
        pressed = System.nanoTime();
    }

    /** The table asks or offers the next thing. */
    void answered() {
        long p = pressed;
        if (p == 0) {
            return;
        }
        pressed = 0;
        long ms = (System.nanoTime() - p) / 1_000_000;
        if (ms < TOO_LONG) {
            synchronized (TOOK) {
                TOOK[many++ % MOST] = (int) ms;
            }
        }
    }

    /** Since the engine started, for a report. */
    static String summary() {
        int[] all;
        synchronized (TOOK) {
            all = Arrays.copyOf(TOOK, Math.min(many, MOST));
        }
        if (all.length == 0) {
            return "no presses yet";
        }
        Arrays.sort(all);
        return all.length + " presses, usually " + all[all.length / 2] + " ms, slow ones (1 in 20) " + all[all.length * 19 / 20]
                + " ms, slowest " + all[all.length - 1] + " ms";
    }
}
