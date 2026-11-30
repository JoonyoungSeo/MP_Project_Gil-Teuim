package com.gilteuim.logger.core;

/** One UI 버전 환산. */
public final class OneUiVersion {
    private OneUiVersion() {}

    /** Build.VERSION.SEM_PLATFORM_INT (예: 130100 → One UI 5.1, 160500 → 8.5). */
    public static String fromSemPlatformInt(int sem) {
        if (sem <= 0) return null;
        int major = sem / 10000 - 8;
        int minor = (sem % 10000) / 100;
        if (major <= 0) return null;
        return major + "." + minor;
    }

    /** ro.build.version.oneui (예: "60101" → 6.1.1). */
    public static String fromProp(String prop) {
        if (prop == null || prop.trim().isEmpty()) return null;
        try {
            int v = Integer.parseInt(prop.trim());
            int major = v / 10000, minor = (v % 10000) / 100, patch = v % 100;
            return major + "." + minor + (patch != 0 ? "." + patch : "");
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
