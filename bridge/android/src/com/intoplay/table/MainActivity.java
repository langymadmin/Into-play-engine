package com.intoplay.table;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * A test: Forge, the bridge and the Into Play screen in one app, to learn
 * whether a tablet can run the engine itself, how fast, and in how much memory.
 *
 * <p>The engine runs in this process and serves the screen on localhost, as it
 * does on a PC. The line at the top keeps the numbers; a tap shows them all.
 */
public final class MainActivity extends Activity {
    private static final int PORT = 8099;
    private static final ArrayDeque<String> LOG = new ArrayDeque<>();
    // The engine lives as long as the process, which outlives the activity.
    private static boolean started;
    private static volatile String failed = "";
    private static volatile String stage = "Starting";
    private static volatile long unpackMs, readyMs, peakMb, freeBeforeMb, lowestFreeMb = Long.MAX_VALUE;
    private static volatile int trims;
    private static volatile int games;
    private static volatile String others = "";
    private static long startedAt;
    private static int batteryStart = -1, batteryNow, hottest, heatMost, away, heapMost;
    /** One line a minute: minutes, memory, engine, free, battery, heat. */
    private static final java.util.ArrayList<String> MINUTES = new java.util.ArrayList<>();
    private int shownGames;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView line;
    private WebView web;
    private boolean shown;

    @Override
    protected void onCreate(final Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(13, 43, 42));
        web = new WebView(this);
        web.setVisibility(View.INVISIBLE);
        web.setBackgroundColor(Color.rgb(13, 43, 42));
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        line = new TextView(this);
        line.setTextColor(Color.rgb(255, 244, 220));
        line.setTextSize(20);
        line.setGravity(Gravity.CENTER);
        line.setPadding(24, 8, 24, 8);
        line.setOnClickListener(v -> report());
        root.addView(line, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(final WebView v, final WebResourceRequest ask) {
                if ("localhost".equals(ask.getUrl().getHost())) {
                    return false;
                }
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(ask.getUrl().toString())));
                return true;
            }
        });
        if (!started) {
            started = true;
            startedAt = SystemClock.elapsedRealtime();
            freeBeforeMb = freeMb();
            final File home = new File(getFilesDir(), "home");
            final File tmp = getCacheDir();
            // Forge recurses deeply; Android's default stack is small.
            new Thread(null, () -> run(home, tmp), "engine", 64L << 20).start();
        }
        tick();
    }

    private void run(final File home, final File tmp) {
        try {
            long t0 = SystemClock.elapsedRealtime();
            PrintStream log = new PrintStream(new Tail(), true, "UTF-8");
            System.setOut(log);
            System.setErr(log);
            unpack(home);
            unpackMs = SystemClock.elapsedRealtime() - t0;
            stage = "Loading the cards";
            System.setProperty("java.io.tmpdir", tmp.getAbsolutePath());
            System.setProperty("user.home", home.getAbsolutePath());
            // Fewer moments to take back to: each is a copy of the game.
            System.setProperty("intoplay.rewinds", "20");
            System.setProperty("intoplay.home", home.getAbsolutePath());
            System.setProperty("intoplay.app", new File(home, "app").getAbsolutePath());
            long t1 = SystemClock.elapsedRealtime();
            new Thread(() -> {
                while (failed.isEmpty()) {
                    try (Socket k = new Socket()) {
                        k.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
                        readyMs = SystemClock.elapsedRealtime() - t1;
                        return;
                    } catch (IOException e) {
                        SystemClock.sleep(200);
                    }
                }
            }, "until ready").start();
            forge.intoplay.BridgeMain.main(new String[] {new File(home, "forge-gui/res").getAbsolutePath(), String.valueOf(PORT)});
        } catch (Throwable e) {
            e.printStackTrace();
            failed = String.valueOf(e);
        }
    }

    /** The cards and the screen, out of the app once for each version of it. */
    private void unpack(final File home) throws Exception {
        String version = String.valueOf(getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime);
        File mark = new File(home, "version.txt");
        if (mark.exists() && version.equals(new String(java.nio.file.Files.readAllBytes(mark.toPath()), StandardCharsets.UTF_8))) {
            return;
        }
        stage = "Unpacking (only the first time)";
        String base = home.getCanonicalPath() + File.separator;
        byte[] b = new byte[1 << 16];
        try (InputStream raw = getAssets().open("pack.zip"); ZipInputStream in = new ZipInputStream(raw)) {
            for (ZipEntry e; (e = in.getNextEntry()) != null;) {
                File f = new File(home, e.getName());
                if (!f.getCanonicalPath().startsWith(base)) {
                    throw new IOException("outside: " + e.getName());
                }
                if (e.isDirectory()) {
                    f.mkdirs();
                    continue;
                }
                f.getParentFile().mkdirs();
                try (OutputStream out = new BufferedOutputStream(new FileOutputStream(f))) {
                    for (int n; (n = in.read(b)) > 0;) {
                        out.write(b, 0, n);
                    }
                }
            }
        }
        java.nio.file.Files.write(mark.toPath(), version.getBytes(StandardCharsets.UTF_8));
    }

    private void tick() {
        long now = mineMb(), free = freeMb();
        peakMb = Math.max(peakMb, now);
        lowestFreeMb = Math.min(lowestFreeMb, free);
        sample(now, free);
        if (!failed.isEmpty()) {
            line.setText("The engine stopped: " + failed + "\n\nTap for the details");
        } else if (readyMs == 0) {
            line.setText(stage + "…");
        } else {
            if (!shown) {
                shown = true;
                line.setTextSize(11);
                line.setBackgroundColor(Color.argb(170, 0, 0, 0));
                line.setPadding(14, 3, 14, 3);
                line.setLayoutParams(new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
                web.setVisibility(View.VISIBLE);
                web.loadUrl("http://localhost:" + PORT + "/?ui=3");
            }
            if (others.isEmpty()) {
                others = forge.intoplay.AppReport.address(PORT);
            }
            boolean over = games > shownGames;
            line.setTextSize(over ? 17 : 11);
            line.setText(over ? "Game over  ·  tap here to send the report"
                    : (others.isEmpty() ? "No Wi-Fi: nobody else can join" : "On the same Wi-Fi, open " + others) + "  ·  tap for the report");
        }
        ui.postDelayed(this::tick, readyMs == 0 ? 500 : 3000);
    }

    private void sample(final long now, final long free) {
        Intent b = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            batteryNow = b.getIntExtra("level", 0) * 100 / Math.max(1, b.getIntExtra("scale", 100));
            hottest = Math.max(hottest, b.getIntExtra("temperature", 0));
            if (batteryStart < 0) {
                batteryStart = batteryNow;
            }
        }
        int heat = getSystemService(android.os.PowerManager.class).getCurrentThermalStatus();
        heatMost = Math.max(heatMost, heat);
        Runtime r = Runtime.getRuntime();
        int heap = (int) ((r.totalMemory() - r.freeMemory()) >> 20);
        heapMost = Math.max(heapMost, heap);
        long minute = (SystemClock.elapsedRealtime() - startedAt) / 60000;
        if (MINUTES.size() <= minute && MINUTES.size() < 600) {
            MINUTES.add(minute + " min: app " + now + ", engine " + heap + ", free " + free + " MB, battery " + batteryNow + "%, heat " + heat);
        }
    }

    private void report() {
        shownGames = games;
        final String all = text();
        new AlertDialog.Builder(this).setTitle("Into Play test").setMessage(all.length() > 6000 ? all.substring(0, 6000) + "…" : all)
                .setPositiveButton("Send", (d, w) -> startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Into Play report").putExtra(Intent.EXTRA_TEXT, all), "Send the report")))
                .setNeutralButton("Copy", (d, w) -> getSystemService(android.content.ClipboardManager.class)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Into Play report", all)))
                .setNegativeButton("Close", null).show();
    }

    private String text() {
        Runtime r = Runtime.getRuntime();
        StringBuilder t = new StringBuilder();
        t.append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(", Android ").append(Build.VERSION.RELEASE)
                .append("\nMemory of the device: ").append(memory().totalMem >> 20).append(" MB")
                .append("\nFree before / now / lowest: ").append(freeBeforeMb).append(" / ").append(freeMb()).append(" / ").append(lowestFreeMb).append(" MB")
                .append("\nThis app now / most: ").append(mineMb()).append(" / ").append(peakMb).append(" MB (the screen's own part not counted)")
                .append("\nEngine: ").append((r.totalMemory() - r.freeMemory()) >> 20).append(" of ").append(r.maxMemory() >> 20).append(" MB allowed")
                .append("\nUnpacking: ").append(secs(unpackMs)).append("   Loading: ").append(secs(readyMs))
                .append("\nEngine, most: ").append(heapMost).append(" MB")
                .append("\nPress to answer: ").append(forge.intoplay.AppReport.pace())
                .append("\nGames finished: ").append(games).append("   Minutes: ").append((SystemClock.elapsedRealtime() - startedAt) / 60000)
                .append("\nBattery: ").append(batteryStart).append("% to ").append(batteryNow).append("%, warmest ").append(hottest / 10.0).append(" °C")
                .append("\nHeat, worst (0 none, 2 slowed down, 4 critical): ").append(heatMost)
                .append("\nLeft the app: ").append(away).append(" times")
                .append("\nAndroid asked for memory back: ").append(trims).append(" times");
        if (!failed.isEmpty()) {
            t.append("\nStopped: ").append(failed);
        }
        t.append("\n\nEach minute:\n").append(String.join("\n", MINUTES));
        t.append("\n\nLast lines:\n");
        synchronized (LOG) {
            LOG.stream().skip(Math.max(0, LOG.size() - 150)).forEach(l -> t.append(l).append('\n'));
        }
        return t.toString();
    }

    private static String secs(final long ms) {
        return String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0);
    }

    private static long mineMb() {
        return Debug.getPss() >> 10;
    }

    private ActivityManager.MemoryInfo memory() {
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        getSystemService(ActivityManager.class).getMemoryInfo(m);
        return m;
    }

    private long freeMb() {
        return memory().availMem >> 20;
    }

    @Override
    public void onTrimMemory(final int level) {
        super.onTrimMemory(level);
        if (level != TRIM_MEMORY_UI_HIDDEN) {
            trims++;
        }
    }

    @Override
    public void onWindowFocusChanged(final boolean has) {
        super.onWindowFocusChanged(has);
        WindowInsetsController c = has ? getWindow().getInsetsController() : null;
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        away++;
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        web.destroy();
        super.onDestroy();
    }

    /** The engine's own words, the last of them kept for the report. */
    private static final class Tail extends OutputStream {
        private final java.io.ByteArrayOutputStream now = new java.io.ByteArrayOutputStream();

        @Override
        public synchronized void write(final int b) {
            if (b != '\n') {
                now.write(b);
                return;
            }
            String l = new String(now.toByteArray(), StandardCharsets.UTF_8);
            now.reset();
            android.util.Log.i("IntoPlay", l);
            if (l.startsWith("=== versus over") || l.startsWith("=== game over")) {
                games++;
            }
            synchronized (LOG) {
                LOG.add(l.length() > 300 ? l.substring(0, 300) : l);
                if (LOG.size() > 200) {
                    LOG.remove();
                }
            }
        }
    }
}
