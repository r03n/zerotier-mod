package r03n.ztlink.zt;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Process-level lock on the shared identity directory, so two game instances never run the same
 * ZeroTier identity at once. Held for the life of the JVM; the OS releases it on exit or crash.
 */
public final class IdentityLock {
    private static FileChannel channel;
    private static FileLock lock;

    private IdentityLock() {}

    /** @return true if this process now holds the lock. */
    public static synchronized boolean tryAcquire(Path identityDir) throws IOException {
        if (lock != null) return true;
        Files.createDirectories(identityDir);
        FileChannel ch = FileChannel.open(identityDir.resolve("ztlink.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock l = ch.tryLock();
            if (l == null) {
                ch.close();
                return false;
            }
            channel = ch;
            lock = l;
            return true;
        } catch (OverlappingFileLockException e) {
            ch.close();
            return false;
        }
    }
}
