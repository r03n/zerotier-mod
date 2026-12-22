package r03n.ztlink.relay;

import com.mojang.logging.LogUtils;
import com.zerotier.sockets.ZeroTierNative;
import org.slf4j.Logger;
import org.slf4j.event.Level;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;

import static r03n.ztlink.relay.Errno.wouldBlock;

/**
 * The single thread that performs every libzt socket call.
 *
 * <p>libzt builds lwIP with {@code LWIP_NETCONN_FULLDUPLEX 0}: a socket must never be used by two
 * threads at once (concurrent read + write/shutdown/close crashes inside lwIP), and libzt's
 * {@code zts_errno} is one global variable. So all ZeroTier sockets are non-blocking and owned by
 * this thread, which polls them. Non-blocking calls also keep the JNI critical-array sections
 * (which pause GC while held) to microseconds.
 */
public final class ZtIo {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int BUF = 32 * 1024;
    private static final long CONNECT_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(15);
    private static final long MIN_IDLE_NS = TimeUnit.MICROSECONDS.toNanos(50);
    private static final long MAX_IDLE_NS = TimeUnit.MILLISECONDS.toNanos(1);
    /**
     * A game connection gets data from the server at least every second (time updates) once in
     * play, and keep-alives every 15 s before that: a longer silence means the path is losing
     * packets or the server is stalled. Logged so outages line up with ZeroTier's path events.
     */
    private static final long STALL_WARN_NS = TimeUnit.SECONDS.toNanos(10);
    /** After one side ends, how long the other may stay open before the relay closes both. */
    private static final long HALF_CLOSE_LIMIT_NS = TimeUnit.SECONDS.toNanos(30);
    /** Connections at least this long are logged at INFO when they end (status pings are shorter). */
    private static final long LOG_SESSION_NS = TimeUnit.SECONDS.toNanos(10);
    /** One round of the loop taking this long means a libzt call blocked (or the JVM paused). */
    private static final long SLOW_ROUND_NS = TimeUnit.SECONDS.toNanos(1);
    private static final AtomicInteger IDS = new AtomicInteger();

    private static volatile ZtIo instance;

    private final ConcurrentLinkedQueue<Pipe> incoming = new ConcurrentLinkedQueue<>();
    private final List<Pipe> pipes = new ArrayList<>();
    private final ConcurrentLinkedQueue<Datagram> incomingDatagrams = new ConcurrentLinkedQueue<>();
    private final List<Datagram> datagrams = new ArrayList<>();
    private final Thread thread;

    private ZtIo() {
        thread = new Thread(this::loop, "ztlink-io");
        thread.setDaemon(true);
    }

    public static ZtIo get() {
        ZtIo io = instance;
        if (io == null) {
            synchronized (ZtIo.class) {
                io = instance;
                if (io == null) {
                    io = new ZtIo();
                    io.thread.start();
                    instance = io;
                }
            }
        }
        return io;
    }

    /**
     * Relay {@code local} (any thread may call this) to {@code host:port} over ZeroTier.
     * The channel is owned by the I/O thread from now on.
     */
    public void bridge(SocketChannel local, String host, int port) {
        incoming.add(new Pipe(IDS.incrementAndGet(), local, host, port));
        LockSupport.unpark(thread);
    }

    /**
     * Open a UDP socket over ZeroTier "connected" to {@code host:port} (any thread may call this).
     * Received datagrams are passed to {@code onReceive} on the I/O thread; it must not block.
     */
    public Datagram openDatagram(String host, int port, Consumer<byte[]> onReceive) {
        Datagram d = new Datagram(IDS.incrementAndGet(), host, port, onReceive);
        incomingDatagrams.add(d);
        LockSupport.unpark(thread);
        return d;
    }

    private void loop() {
        long idle = MIN_IDLE_NS;
        while (true) {
            try {
                long roundStart = System.nanoTime();
                Pipe p;
                while ((p = incoming.poll()) != null) {
                    if (p.open()) pipes.add(p);
                }
                boolean progress = false;
                Datagram d;
                while ((d = incomingDatagrams.poll()) != null) {
                    if (d.open()) datagrams.add(d);
                }
                for (Iterator<Datagram> it = datagrams.iterator(); it.hasNext(); ) {
                    Datagram dg = it.next();
                    try {
                        progress |= dg.step();
                    } catch (Exception e) {
                        LOG.warn("ZTLink udp #{}: {}", dg.id, e.toString());
                        dg.closed = true;
                    }
                    if (dg.closed) {
                        dg.release();
                        it.remove();
                    }
                }
                long now = System.nanoTime();
                for (Iterator<Pipe> it = pipes.iterator(); it.hasNext(); ) {
                    Pipe pipe = it.next();
                    try {
                        progress |= pipe.step(now);
                    } catch (ZeroTierIOException e) {
                        pipe.end(Level.WARN, e.getMessage());
                    } catch (IOException e) {
                        // The game closing its end mid-stream (broken pipe / reset).
                        pipe.end(Level.INFO, "game connection error: " + e);
                    } catch (Exception e) {
                        pipe.end(Level.WARN, "relay error: " + e);
                    }
                    if (pipe.closed) {
                        pipe.release();
                        it.remove();
                    }
                }
                long round = System.nanoTime() - roundStart;
                if (round > SLOW_ROUND_NS) {
                    LOG.warn("ZTLink: I/O thread was blocked for {} ms (a libzt call blocked, or the JVM paused)",
                            TimeUnit.NANOSECONDS.toMillis(round));
                }
                if (progress) {
                    idle = MIN_IDLE_NS;
                } else {
                    LockSupport.parkNanos(pipes.isEmpty() && datagrams.isEmpty() ? TimeUnit.SECONDS.toNanos(1) : idle);
                    idle = Math.min(idle * 2, MAX_IDLE_NS);
                }
            } catch (Throwable t) {
                LOG.error("ZTLink I/O loop error", t);
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
        }
    }

    private static String seconds(long nanos) {
        return String.format(Locale.ROOT, "%.1f s", nanos / 1e9);
    }

    private static String bytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", n / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", n / (1024.0 * 1024));
    }

    /** A failure of the ZeroTier side of a pipe (as opposed to the local game socket). */
    private static final class ZeroTierIOException extends IOException {
        ZeroTierIOException(String op, int rc) {
            super("ZeroTier " + op + " failed: errno " + Errno.describe(-rc));
        }
    }

    /**
     * One UDP socket over ZeroTier with a fixed peer. {@link #send} and {@link #close} may be called
     * from any thread; every libzt call happens on the I/O thread.
     */
    public final class Datagram {
        private static final int MAX_QUEUED = 256;
        final int id;
        final String host;
        final int port;
        private final Consumer<byte[]> onReceive;
        private final ConcurrentLinkedQueue<byte[]> out = new ConcurrentLinkedQueue<>();
        private final AtomicInteger queued = new AtomicInteger();
        private final byte[] recvBuf = new byte[65536];
        private int fd = -1;
        volatile boolean closed;

        Datagram(int id, String host, int port, Consumer<byte[]> onReceive) {
            this.id = id;
            this.host = host;
            this.port = port;
            this.onReceive = onReceive;
        }

        /** Queue one datagram. Drops it if the queue is full: voice data is useless once late. */
        public void send(byte[] data) {
            if (closed) return;
            if (queued.incrementAndGet() > MAX_QUEUED) {
                queued.decrementAndGet();
                return;
            }
            out.add(data);
            LockSupport.unpark(thread);
        }

        public void close() {
            closed = true;
            LockSupport.unpark(thread);
        }

        public boolean isClosed() {
            return closed;
        }

        boolean open() {
            if (closed) return false;
            fd = ZeroTierNative.zts_bsd_socket(ZeroTierNative.ZTS_AF_INET, ZeroTierNative.ZTS_SOCK_DGRAM, 0);
            if (fd < 0) {
                LOG.warn("ZTLink udp #{}: socket() failed: errno {}", id, Errno.describe(-fd));
                closed = true;
                return false;
            }
            ZeroTierNative.zts_set_blocking(fd, 0);
            // UDP connect only records the peer (no handshake), so it completes immediately.
            int rc = ZeroTierNative.zts_ztlink_connect_nb(fd, host, port);
            if (rc < 0) {
                LOG.warn("ZTLink udp #{}: connect to {}:{} failed, errno {}", id, host, port, Errno.describe(-rc));
                release();
                closed = true;
                return false;
            }
            LOG.debug("ZTLink udp #{}: open to {}:{}", id, host, port);
            return true;
        }

        boolean step() {
            boolean progress = false;
            byte[] pkt;
            while ((pkt = out.peek()) != null) {
                int w = ZeroTierNative.zts_bsd_write_offset(fd, pkt, 0, pkt.length);
                if (w < 0 && wouldBlock(w)) break; // lwIP is out of buffers: retry next round
                out.poll();
                queued.decrementAndGet();
                if (w < 0) LOG.debug("ZTLink udp #{}: send dropped, errno {}", id, Errno.describe(-w));
                progress = true;
            }
            while (true) {
                int n = ZeroTierNative.zts_bsd_read_offset(fd, recvBuf, 0, recvBuf.length);
                if (n < 0) {
                    if (!wouldBlock(n)) LOG.debug("ZTLink udp #{}: receive errno {}", id, Errno.describe(-n));
                    break;
                }
                onReceive.accept(Arrays.copyOf(recvBuf, n));
                progress = true;
            }
            return progress;
        }

        void release() {
            if (fd >= 0) {
                ZeroTierNative.zts_bsd_close(fd);
                fd = -1;
            }
        }
    }

    /** One local TCP connection bridged to one ZeroTier TCP connection. I/O thread only. */
    private static final class Pipe {
        final int id;
        final SocketChannel local;
        final String host;
        final int port;
        int fd = -1;
        boolean connected;
        long connectDeadline;
        boolean closed;

        // For the log line when the pipe ends.
        long openedAt;
        long bytesDown;
        long bytesUp;
        /** Last time data arrived from ZeroTier (the server). */
        long lastDownAt;
        boolean stalled;
        /** When the first side ended (0 = both open), and which one. */
        long halfClosedAt;
        String firstEnd;

        // ZeroTier -> local
        final byte[] downArr = new byte[BUF];
        final ByteBuffer down = ByteBuffer.wrap(downArr).limit(0);
        boolean ztEof;
        boolean localOutShut;

        // local -> ZeroTier
        final byte[] upArr = new byte[BUF];
        final ByteBuffer up = ByteBuffer.wrap(upArr).limit(0);
        boolean localEof;
        boolean ztOutShut;

        Pipe(int id, SocketChannel local, String host, int port) {
            this.id = id;
            this.local = local;
            this.host = host;
            this.port = port;
        }

        boolean open() {
            try {
                local.configureBlocking(false);
                local.socket().setTcpNoDelay(true);
            } catch (IOException e) {
                closeLocal();
                return false;
            }
            fd = ZeroTierNative.zts_bsd_socket(ZeroTierNative.ZTS_AF_INET, ZeroTierNative.ZTS_SOCK_STREAM, 0);
            if (fd < 0) {
                LOG.warn("ZTLink relay #{}: socket() failed: errno {}", id, Errno.describe(-fd));
                closeLocal();
                return false;
            }
            ZeroTierNative.zts_set_blocking(fd, 0);
            ZeroTierNative.zts_set_no_delay(fd, 1);
            openedAt = System.nanoTime();
            lastDownAt = openedAt;
            connectDeadline = openedAt + CONNECT_TIMEOUT_NS;
            return true;
        }

        /** @return whether any bytes moved or the state changed. */
        boolean step(long now) throws IOException {
            if (!connected) return stepConnect();
            boolean progress = false;

            // ZeroTier -> local
            if (!down.hasRemaining() && !ztEof) {
                int n = ZeroTierNative.zts_bsd_read_offset(fd, downArr, 0, BUF);
                if (n > 0) {
                    down.clear().limit(n);
                    bytesDown += n;
                    if (stalled) {
                        stalled = false;
                        LOG.info("ZTLink relay #{}: data from the server resumed after {}", id, seconds(now - lastDownAt));
                    }
                    lastDownAt = now;
                    progress = true;
                } else if (n == 0) {
                    ztEof = true;
                    sideEnded(now, "the server closed the connection");
                    progress = true;
                } else if (!wouldBlock(n)) {
                    throw new ZeroTierIOException("read", n);
                }
            }
            if (down.hasRemaining()) {
                if (local.write(down) > 0) progress = true;
            }
            if (ztEof && !down.hasRemaining() && !localOutShut) {
                localOutShut = true;
                try {
                    local.shutdownOutput();
                } catch (IOException ignored) {
                }
                progress = true;
            }

            // local -> ZeroTier
            if (!up.hasRemaining() && !localEof) {
                up.clear();
                int n = local.read(up);
                up.flip();
                if (n > 0) {
                    progress = true;
                } else if (n < 0) {
                    localEof = true;
                    sideEnded(now, "the game closed the connection");
                    progress = true;
                }
            }
            if (up.hasRemaining()) {
                int w = ZeroTierNative.zts_bsd_write_offset(fd, upArr, up.position(), up.remaining());
                if (w > 0) {
                    up.position(up.position() + w);
                    bytesUp += w;
                    progress = true;
                } else if (!wouldBlock(w) && w != 0) {
                    throw new ZeroTierIOException("write", w);
                }
            }
            if (localEof && !up.hasRemaining() && !ztOutShut) {
                ztOutShut = true;
                ZeroTierNative.zts_bsd_shutdown(fd, ZeroTierNative.ZTS_SHUT_WR);
                progress = true;
            }

            if (ztEof && localEof && !down.hasRemaining() && !up.hasRemaining()) {
                end(Level.INFO, firstEnd);
                return true;
            }
            if (halfClosedAt != 0 && now - halfClosedAt > HALF_CLOSE_LIMIT_NS) {
                // The other side never finished: with a dead path the server never sees our FIN.
                end(Level.WARN, firstEnd + ", and the other side was still open " + seconds(now - halfClosedAt) + " later");
                return true;
            }
            if (!stalled && !ztEof && now - lastDownAt > STALL_WARN_NS) {
                stalled = true;
                LOG.warn("ZTLink relay #{}: no data from the server for {} ({} down so far)",
                        id, seconds(now - lastDownAt), bytes(bytesDown));
            }
            return progress;
        }

        private void sideEnded(long now, String what) {
            if (halfClosedAt == 0) {
                halfClosedAt = now;
                firstEnd = what;
            }
        }

        private boolean stepConnect() {
            int rc = ZeroTierNative.zts_ztlink_connect_nb(fd, host, port);
            if (rc == 0 || rc == -Errno.EISCONN) {
                connected = true;
                lastDownAt = System.nanoTime();
                LOG.debug("ZTLink relay #{}: connected to {}:{} in {}", id, host, port, seconds(lastDownAt - openedAt));
                return true;
            }
            if (rc == -Errno.EINPROGRESS || rc == -Errno.EALREADY || wouldBlock(rc)) {
                if (System.nanoTime() > connectDeadline) {
                    LOG.warn("ZTLink relay #{}: connect to {}:{} timed out", id, host, port);
                    closed = true;
                    return true;
                }
                return false;
            }
            LOG.warn("ZTLink relay #{}: connect to {}:{} failed, errno {}", id, host, port, Errno.describe(-rc));
            closed = true;
            return true;
        }

        /**
         * Mark the pipe closed and log one line on how it ended. Errors are logged at {@code level};
         * a clean end of a short connection (a server-list ping) only at DEBUG.
         */
        void end(Level level, String why) {
            closed = true;
            long now = System.nanoTime();
            long life = now - openedAt;
            if (level == Level.INFO && life < LOG_SESSION_NS) level = Level.DEBUG;
            LOG.atLevel(level).log("ZTLink relay #{} to {}:{} closed after {}: {}; {} down, {} up, last data from the server {} ago",
                    id, host, port, seconds(life), why, bytes(bytesDown), bytes(bytesUp), seconds(now - lastDownAt));
        }

        void release() {
            closeLocal();
            if (fd >= 0) {
                ZeroTierNative.zts_bsd_close(fd);
                fd = -1;
            }
        }

        private void closeLocal() {
            try {
                local.close();
            } catch (IOException ignored) {
            }
        }
    }
}
