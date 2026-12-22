package r03n.ztlink.zt;

import java.nio.file.Path;
import java.util.Locale;

/** Host platform detection and per-user storage locations. */
public final class Platform {
    private Platform() {}

    /** Platform id used for bundled natives, e.g. {@code macos-arm64}; null if unsupported. */
    public static String id() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String a = switch (arch) {
            case "amd64", "x86_64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            default -> null;
        };
        if (a == null) return null;
        if (os.contains("win")) return a.equals("x64") ? "windows-x64" : null;
        if (os.contains("mac")) return "macos-" + a;
        if (os.contains("linux")) return a.equals("x64") ? "linux-x64" : null;
        return null;
    }

    public static String nativeFileName() {
        String id = id();
        if (id == null) return null;
        if (id.startsWith("windows")) return "zt.dll";
        if (id.startsWith("macos")) return "libzt.dylib";
        return "libzt.so";
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** Per-user ZTLink directory, shared by all game instances. */
    public static Path userDir() {
        if (isWindows()) {
            String appData = System.getenv("APPDATA");
            if (appData != null && !appData.isBlank()) return Path.of(appData, "ztlink");
        }
        return Path.of(System.getProperty("user.home"), ".ztlink");
    }
}
