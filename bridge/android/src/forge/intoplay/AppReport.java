package forge.intoplay;

/** What the app's report asks of the engine. In its package, which keeps the rest to itself. */
public final class AppReport {
    private AppReport() {
    }

    public static String pace() {
        return Pace.summary();
    }

    /** Where others on the same Wi-Fi open the table. */
    public static String address(final int port) {
        com.google.gson.JsonArray a = BridgeGui.lanAddresses();
        return a.size() == 0 ? "" : a.get(0).getAsString() + ":" + port;
    }
}
