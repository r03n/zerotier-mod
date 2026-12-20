package r03n.ztlink.relay;

import com.mojang.logging.LogUtils;
import com.zerotier.sockets.ZeroTierNative;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;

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
    // lwIP reports errors with its own (Linux) numbers, except on Windows: libzt's lwipopts.h leaves
    // LWIP_PROVIDE_ERRNO off under MSVC, so lwIP uses the MSVC <errno.h> numbers there instead.
    private static final boolean MSVC = r03n.ztlink.zt.Platform.id().startsWith("windows");
    private static final int EAGAIN = 11;                           // same on both
    private static final int EWOULDBLOCK = MSVC ? 140 : 11;         // lwIP's non-blocking read/write
    private static final int EISCONN = MSVC ? 113 : 106;
    private static final int EALREADY = MSVC ? 103 : 114;
    private static final int EINPROGRESS = MSVC ? 112 : 115;
    private static final int BUF = 32 * 1024;
    private static final long CONNECT_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(15);
    private static final long MIN_IDLE_NS = TimeUnit.MICROSECONDS.toNanos(50);
    private static final long MAX_IDLE_NS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final AtomicInteger IDS = new AtomicInteger();

    private static volatile ZtIo instance;

    private static boolean wouldBlock(int rc) {
        return rc == -EAGAIN || rc == -EWOULDBLOCK;
    }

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
                for (Iterator<Pipe> it = pipes.iterator(); it.hasNext(); ) {
                    Pipe pipe = it.next();
                    try {
                        progress |= pipe.step();
                    } catch (IOException e) {
                        // Usually the game closing its end mid-stream (broken pipe / reset):
                        // a normal disconnect, not worth a warning.
                        LOG.debug("ZTLink relay #{}: closed: {}", pipe.id, e.toString());
                        pipe.closed = true;
                    } catch (Exception e) {
                        LOG.warn("ZTLink relay #{}: {}", pipe.id, e.toString());
                        pipe.closed = true;
                    }
                    if (pipe.closed) {
                        pipe.release();
                        it.remove();
                    }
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
                LOG.warn("ZTLink udp #{}: socket() failed: {}", id, fd);
                closed = true;
                return false;
            }
            ZeroTierNative.zts_set_blocking(fd, 0);
            // UDP connect only records the peer (no handshake), so it completes immediately.
            int rc = ZeroTierNative.zts_ztlink_connect_nb(fd, host, port);
            if (rc < 0) {
                LOG.warn("ZTLink udp #{}: connect to {}:{} failed, errno {}", id, host, port, -rc);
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
                if (w < 0) LOG.debug("ZTLink udp #{}: send dropped, errno {}", id, -w);
                progress = true;
            }
            while (true) {
                int n = ZeroTierNative.zts_bsd_read_offset(fd, recvBuf, 0, recvBuf.length);
                if (n < 0) {
                    if (!wouldBlock(n)) LOG.debug("ZTLink udp #{}: receive errno {}", id, -n);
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
                LOG.warn("ZTLink relay #{}: socket() failed: {}", id, fd);
                closeLocal();
                return false;
            }
            ZeroTierNative.zts_set_blocking(fd, 0);
            ZeroTierNative.zts_set_no_delay(fd, 1);
            connectDeadline = System.nanoTime() + CONNECT_TIMEOUT_NS;
            return true;
        }

        /** @return whether any bytes moved or the state changed. */
        boolean step() throws IOException {
            if (!connected) return stepConnect();
            boolean progress = false;

            // ZeroTier -> local
            if (!down.hasRemaining() && !ztEof) {
                int n = ZeroTierNative.zts_bsd_read_offset(fd, downArr, 0, BUF);
                if (n > 0) {
                    down.clear().limit(n);
                    progress = true;
                } else if (n == 0) {
                    ztEof = true;
                    progress = true;
                } else if (!wouldBlock(n)) {
                    throw new IOException("zerotier read errno " + -n);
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
                    progress = true;
                }
            }
            if (up.hasRemaining()) {
                int w = ZeroTierNative.zts_bsd_write_offset(fd, upArr, up.position(), up.remaining());
                if (w > 0) {
                    up.position(up.position() + w);
                    progress = true;
                } else if (!wouldBlock(w) && w != 0) {
                    throw new IOException("zerotier write errno " + -w);
                }
            }
            if (localEof && !up.hasRemaining() && !ztOutShut) {
                ztOutShut = true;
                ZeroTierNative.zts_bsd_shutdown(fd, ZeroTierNative.ZTS_SHUT_WR);
                progress = true;
            }

            if (ztEof && localEof && !down.hasRemaining() && !up.hasRemaining()) {
                closed = true;
                progress = true;
            }
            return progress;
        }

        private boolean stepConnect() {
            int rc = ZeroTierNative.zts_ztlink_connect_nb(fd, host, port);
            if (rc == 0 || rc == -EISCONN) {
                connected = true;
                LOG.debug("ZTLink relay #{}: connected to {}:{}", id, host, port);
                return true;
            }
            if (rc == -EINPROGRESS || rc == -EALREADY || wouldBlock(rc)) {
                if (System.nanoTime() > connectDeadline) {
                    LOG.warn("ZTLink relay #{}: connect to {}:{} timed out", id, host, port);
                    closed = true;
                    return true;
                }
                return false;
            }
            LOG.warn("ZTLink relay #{}: connect to {}:{} failed, errno {}", id, host, port, -rc);
            closed = true;
            return true;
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
