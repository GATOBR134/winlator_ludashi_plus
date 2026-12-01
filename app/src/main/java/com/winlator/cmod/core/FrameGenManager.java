package com.winlator.cmod.core;

public final class FrameGenManager {
    public static final String BACKEND_LSFG_NATIVE = "lsfg_native";
    public static final String BACKEND_WIN_FG_NATIVE = "win_fg_native";

    private FrameGenManager() {}

    // Fixed-rate backends (Gato626): "wfg_native_<fps>" runs WFG (WinNative, MIT) and
    // "lsfg_target_<fps>" runs LSFG with a target output rate. <fps> 0 = display rate.
    public static final String BACKEND_WFG_PREFIX = "wfg_native";
    public static final String BACKEND_LSFG_TARGET_PREFIX = "lsfg_target";
    public static final String[] FIXED_RATE_LABELS = {
            "WFG \u2192 taxa da tela", "WFG \u2192 60 FPS fixo", "WFG \u2192 45 FPS fixo", "WFG \u2192 30 FPS fixo",
            "LSFG \u2192 60 FPS fixo", "LSFG \u2192 45 FPS fixo", "LSFG \u2192 30 FPS fixo"};
    private static final String[] FIXED_RATE_BACKENDS = {
            "wfg_native_0", "wfg_native_60", "wfg_native_45", "wfg_native_30",
            "lsfg_target_60", "lsfg_target_45", "lsfg_target_30"};

    public static boolean isWfg(String backend) {
        return backend != null && backend.startsWith(BACKEND_WFG_PREFIX);
    }

    public static boolean isLsfgTarget(String backend) {
        return backend != null && backend.startsWith(BACKEND_LSFG_TARGET_PREFIX);
    }

    /** Target output rate of a fixed-rate backend, 0 for none or "display rate". */
    public static int targetFps(String backend) {
        if (!isWfg(backend) && !isLsfgTarget(backend)) return 0;
        try {
            return Math.max(0, Integer.parseInt(backend.substring(backend.lastIndexOf('_') + 1)));
        } catch (Exception e) {
            return 0;
        }
    }

    /** Backend for spinner entry {@code index} of {@link #FIXED_RATE_LABELS}. */
    public static String fixedRateBackend(int index) {
        return FIXED_RATE_BACKENDS[Math.max(0, Math.min(index, FIXED_RATE_BACKENDS.length - 1))];
    }

    /** Index into {@link #FIXED_RATE_LABELS} for a backend, or -1. */
    public static int fixedRateIndex(String backend) {
        for (int i = 0; i < FIXED_RATE_BACKENDS.length; i++)
            if (FIXED_RATE_BACKENDS[i].equals(backend)) return i;
        return isWfg(backend) ? 0 : -1;
    }

    public static String normalizeBackend(String backend) {
        if (isWfg(backend) || isLsfgTarget(backend)) return backend;
        if (BACKEND_WIN_FG_NATIVE.equalsIgnoreCase(backend)
                || "win_fg".equalsIgnoreCase(backend)
                || "bionic_fg".equalsIgnoreCase(backend)
                || "native_fg".equalsIgnoreCase(backend)) return BACKEND_WIN_FG_NATIVE;
        return BACKEND_LSFG_NATIVE;
    }

    public static void applyLaunchEnv(EnvVars envVars) {
        for (String name : envVars.toStringArray()) {
            String key = name.substring(0, name.indexOf('='));
            if (key.startsWith("LSFG_") || key.startsWith("WIN_FG_") || key.startsWith("BIONIC_FG_")) {
                envVars.remove(key);
            }
        }
        String layers = envVars.get("VK_INSTANCE_LAYERS");
        java.util.ArrayList<String> retained = new java.util.ArrayList<>();
        for (String layer : layers.split(":")) {
            if (!layer.isEmpty() && !layer.equals("VK_LAYER_LS_frame_generation")
                    && !layer.equals("VK_LAYER_WIN_framegen")) retained.add(layer);
        }
        if (retained.isEmpty()) envVars.remove("VK_INSTANCE_LAYERS");
        else envVars.put("VK_INSTANCE_LAYERS", String.join(":", retained));
        envVars.put("DISABLE_LSFG", "1");
        envVars.put("BIONIC_FG_DISABLE", "1");
        envVars.put("WIN_FG_DISABLE", "1");
    }
}
