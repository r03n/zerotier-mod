package r03n.ztlink.relay;

/**
 * The errno values libzt socket calls report (negated) through JNI.
 *
 * <p>lwIP reports errors with its own (Linux) numbers, except on Windows: libzt's lwipopts.h leaves
 * {@code LWIP_PROVIDE_ERRNO} off under MSVC, so lwIP uses the MSVC {@code <errno.h>} numbers there
 * instead. The same number can mean different things (110 is ETIMEDOUT on Linux, EHOSTUNREACH under
 * MSVC), so logs print names.
 */
final class Errno {
    private static final boolean MSVC = r03n.ztlink.zt.Platform.id().startsWith("windows");

    static final int EIO = 5;                                // same on both
    static final int EAGAIN = 11;                            // same on both
    static final int ENOMEM = 12;                            // same on both
    static final int EINVAL = 22;                            // same on both
    static final int EWOULDBLOCK = MSVC ? 140 : 11;          // lwIP's non-blocking read/write
    static final int EADDRINUSE = MSVC ? 100 : 98;
    static final int EALREADY = MSVC ? 103 : 114;
    static final int ECONNABORTED = MSVC ? 106 : 103;
    static final int ECONNREFUSED = MSVC ? 107 : 111;
    static final int ECONNRESET = MSVC ? 108 : 104;
    static final int EHOSTUNREACH = MSVC ? 110 : 113;
    static final int EINPROGRESS = MSVC ? 112 : 115;
    static final int EISCONN = MSVC ? 113 : 106;
    static final int ENOBUFS = MSVC ? 119 : 105;
    static final int ENOTCONN = MSVC ? 126 : 107;
    static final int ETIMEDOUT = MSVC ? 138 : 110;

    private Errno() {}

    static boolean wouldBlock(int rc) {
        return rc == -EAGAIN || rc == -EWOULDBLOCK;
    }

    /** {@code errno} as "number NAME", e.g. "108 ECONNRESET". */
    static String describe(int errno) {
        String name = name(errno);
        return name == null ? Integer.toString(errno) : errno + " " + name;
    }

    private static String name(int e) {
        // Not a switch: the values are platform-dependent, so not compile-time constants.
        if (e == EIO) return "EIO";
        if (e == EAGAIN) return "EAGAIN";
        if (e == ENOMEM) return "ENOMEM";
        if (e == EINVAL) return "EINVAL";
        if (e == EWOULDBLOCK) return "EWOULDBLOCK";
        if (e == EADDRINUSE) return "EADDRINUSE";
        if (e == EALREADY) return "EALREADY";
        if (e == ECONNABORTED) return "ECONNABORTED";
        if (e == ECONNREFUSED) return "ECONNREFUSED";
        if (e == ECONNRESET) return "ECONNRESET";
        if (e == EHOSTUNREACH) return "EHOSTUNREACH";
        if (e == EINPROGRESS) return "EINPROGRESS";
        if (e == EISCONN) return "EISCONN";
        if (e == ENOBUFS) return "ENOBUFS";
        if (e == ENOTCONN) return "ENOTCONN";
        if (e == ETIMEDOUT) return "ETIMEDOUT";
        return null;
    }
}
