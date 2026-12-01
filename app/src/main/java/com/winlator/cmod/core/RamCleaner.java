package com.winlator.cmod.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Automatic RAM cleaner while a game runs (Gato626).
 *
 * Idea and native pressure pulse from Winlator Mali's RAM Booster (GunaCharanTeja, MIT):
 * when system RAM use passes the profile's threshold, a short pulse of anonymous memory
 * makes Android evict background apps and push cold pages to zRAM; the pulse is then
 * released. Before pulsing it checks that the memory really belongs to OTHER apps, so it
 * never squeezes the game itself into swap.
 */
public final class RamCleaner {
    private static final String TAG = "RamCleaner";

    public static final String[] PROFILE_LABELS = {
            "Desligado", "Suave (90%)", "Balanceado (85%)", "Agressivo (80%)", "Máximo (75%)"};
    private static final int[] THRESHOLDS = {0, 90, 85, 80, 75};
    /** Share of total RAM one pulse may claim, per profile. */
    private static final float[] INTENSITY = {0f, 0.15f, 0.22f, 0.30f, 0.38f};

    private static final long COOLDOWN_MS = 30_000;
    private static final long SATURATION_BACKOFF_MS = 180_000;
    private static final long ESSENTIAL_OS_BYTES = 700L << 20;   // system_server, SurfaceFlinger...
    private static final long MIN_RECLAIMABLE_BYTES = 150L << 20;
    private static final long MAX_PULSE_BYTES = 1536L << 20;

    private static native boolean nativePressure(long targetBytes, int chunkSleepMs, int holdMs);

    static {
        System.loadLibrary("winlator");
    }

    public interface Listener {
        void onCleaned(long freedBytes, int usagePercent);
        /** Over the threshold but nothing was done; {@code reason} is shown in the sidebar. */
        default void onSkipped(String reason) {}
    }

    private final Context context;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private ScheduledExecutorService executor;
    private volatile int profile = 0;
    private volatile Listener listener;
    private long lastPulseMs = 0;
    private long backoffUntilMs = 0;
    private int emptyPulses = 0;

    public RamCleaner(Context context) {
        this.context = context.getApplicationContext();
    }

    public static int clampProfile(int p) {
        return Math.max(0, Math.min(p, THRESHOLDS.length - 1));
    }

    public void setListener(Listener l) { listener = l; }

    public int getProfile() { return profile; }

    public synchronized void setProfile(int p) {
        profile = clampProfile(p);
        emptyPulses = 0;
        backoffUntilMs = 0;
        if (profile == 0) {
            stop();
        } else if (executor == null) {
            executor = Executors.newSingleThreadScheduledExecutor();
            executor.scheduleWithFixedDelay(this::check, 5, 2, TimeUnit.SECONDS);
            Log.i(TAG, "started, threshold " + THRESHOLDS[profile] + "%");
        }
    }

    public synchronized void stop() {
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    /** Current system RAM use in percent, or -1. */
    public static int usagePercent() {
        long[] m = readMemInfo();
        return m[0] > 0 ? (int) ((m[0] - m[1]) * 100 / m[0]) : -1;
    }

    private void check() {
        try {
            int p = profile;
            if (p == 0 || busy.get()) return;
            long now = System.currentTimeMillis();
            if (now < backoffUntilMs || now - lastPulseMs < COOLDOWN_MS) return;

            long[] mem = readMemInfo();
            long total = mem[0], avail = mem[1];
            if (total <= 0) return;
            int usage = (int) ((total - avail) * 100 / total);
            if (usage < THRESHOLDS[p]) return;

            // Memory that is not ours (app + Wine/box64 processes). On Android only our own
            // processes are readable in /proc, so their RSS sum is "us".
            long ours = ownMemoryBytes();
            long reclaimable = (total - avail) - ours - ESSENTIAL_OS_BYTES;
            if (reclaimable < MIN_RECLAIMABLE_BYTES) {
                Log.d(TAG, "RAM " + usage + "% but it is the game's own memory; not pulsing");
                skipped(String.format(Locale.US,
                        "RAM %d%%: quase toda do jogo (%d MB), outros apps j\u00e1 est\u00e3o no m\u00ednimo.",
                        usage, ours >> 20));
                lastPulseMs = now - COOLDOWN_MS / 2;   // re-check in ~15 s, not every 2 s
                return;
            }

            long floor = (long) (total * 0.13f);                     // never go below 13% free
            long target = (long) (total * INTENSITY[p]);
            target = Math.min(target, Math.min(reclaimable, MAX_PULSE_BYTES));
            target = Math.min(target, avail - floor);
            if (target < (64L << 20)) {
                skipped("RAM " + usage + "%: pouca RAM livre pra limpar com seguran\u00e7a.");
                return;
            }

            lastPulseMs = now;
            pulse(target, usage);
        } catch (Throwable t) {
            Log.w(TAG, "check failed", t);
        }
    }

    private void pulse(long target, int usageBefore) {
        if (!busy.compareAndSet(false, true)) return;
        try {
            long availBefore = readMemInfo()[1];
            Log.i(TAG, "RAM " + usageBefore + "%: pulse " + (target >> 20) + " MB");
            nativePressure(target, 35, 3000);
            Thread.sleep(2000);
            long[] after = readMemInfo();
            long freed = after[1] - availBefore;
            int usageAfter = after[0] > 0 ? (int) ((after[0] - after[1]) * 100 / after[0]) : -1;
            if (freed < (15L << 20)) {
                if (++emptyPulses >= 2) {
                    backoffUntilMs = System.currentTimeMillis() + SATURATION_BACKOFF_MS;
                    emptyPulses = 0;
                    Log.i(TAG, "nothing left to free; pausing 3 min");
                    skipped("Nada mais pra liberar agora; tenta de novo em 3 min.");
                }
                return;
            }
            emptyPulses = 0;
            Log.i(TAG, String.format(Locale.US, "freed %d MB (now %d%%)", freed >> 20, usageAfter));
            Listener l = listener;
            if (l != null) {
                final long f = freed;
                ui.post(() -> l.onCleaned(f, usageAfter));
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            busy.set(false);
        }
    }

    private void skipped(String reason) {
        Listener l = listener;
        if (l != null) ui.post(() -> l.onSkipped(reason));
    }

    /**
     * Memory used by the app and the game (Wine/box64/FEX processes). PSS from smaps_rollup
     * splits shared pages between the processes that map them; plain RSS counted every shared
     * library and buffer once per Wine process and made the game look far bigger than it is,
     * which kept the cleaner from ever acting. Falls back to RSS when smaps_rollup is missing.
     */
    private static long ownMemoryBytes() {
        long sum = 0;
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return 0;
        for (File f : procs) {
            String name = f.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            long pss = readPssKb(new File(f, "smaps_rollup"));
            if (pss >= 0) { sum += pss << 10; continue; }
            try (BufferedReader r = new BufferedReader(new FileReader(new File(f, "statm")))) {
                String line = r.readLine();
                if (line == null) continue;
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) sum += Long.parseLong(parts[1]) * 4096L;
            } catch (Exception ignored) {}
        }
        return sum;
    }

    private static long readPssKb(File smapsRollup) {
        try (BufferedReader r = new BufferedReader(new FileReader(smapsRollup))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("Pss:")) return kb(line);
            }
        } catch (Exception ignored) {}
        return -1;
    }

    /** {MemTotal, MemAvailable} in bytes. */
    private static long[] readMemInfo() {
        long total = 0, avail = 0;
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("MemTotal:")) total = kb(line) << 10;
                else if (line.startsWith("MemAvailable:")) avail = kb(line) << 10;
                if (total > 0 && avail > 0) break;
            }
        } catch (Exception ignored) {}
        return new long[]{total, avail};
    }

    private static long kb(String line) {
        try {
            String rest = line.substring(line.indexOf(':') + 1).trim();
            int sp = rest.indexOf(' ');
            return Long.parseLong(sp > 0 ? rest.substring(0, sp) : rest);
        } catch (Exception e) {
            return 0;
        }
    }

}
