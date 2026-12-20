package r03n.ztlink.zt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Loads the libzt native bundled in the mod jar.
 *
 * <p>Called from the (patched) static initializer of {@code com.zerotier.sockets.ZeroTierNative}.
 * The library is extracted to {@code <userDir>/natives/<hash>/} so different mod versions never
 * overwrite a file another running game has loaded (Windows locks loaded DLLs), and it is loaded
 * by absolute path so a stray system copy on {@code PATH}/{@code java.library.path} is never used.
 */
public final class NativeLoader {
    private static boolean loaded;

    private NativeLoader() {}

    public static synchronized void load() {
        if (loaded) return;
        String platform = Platform.id();
        String file = Platform.nativeFileName();
        if (platform == null) {
            throw new UnsupportedOperationException("ZTLink: unsupported platform "
                    + System.getProperty("os.name") + " / " + System.getProperty("os.arch"));
        }
        String resource = "/ztlink/natives/" + platform + "/" + file;
        byte[] bytes;
        try (InputStream in = NativeLoader.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new UnsupportedOperationException("ZTLink: no bundled native for " + platform
                        + " (missing " + resource + ")");
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("ZTLink: cannot read " + resource, e);
        }
        try {
            Path dir = Platform.userDir().resolve("natives").resolve(platform + "-" + sha256(bytes).substring(0, 16));
            Path target = dir.resolve(file);
            if (!Files.exists(target) || Files.size(target) != bytes.length) {
                Files.createDirectories(dir);
                Path tmp = Files.createTempFile(dir, file, ".tmp");
                Files.write(tmp, bytes);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            System.load(target.toAbsolutePath().toString());
            loaded = true;
        } catch (IOException e) {
            throw new IllegalStateException("ZTLink: cannot extract native library", e);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
