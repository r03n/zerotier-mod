package r03n.ztlink.relay;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Localhost TCP listener (which Minecraft's Netty can connect to) whose connections are bridged
 * to {@code targetHost:targetPort} over ZeroTier by {@link ZtIo}.
 */
public final class Relay implements AutoCloseable {
    private static final Logger LOG = LogUtils.getLogger();
    /** A one-shot listener nobody connects to (e.g. Netty gave up) is closed after this. */
    private static final long ONE_SHOT_TIMEOUT_S = 30;
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ztlink-relay-timer");
        t.setDaemon(true);
        return t;
    });

    private final ServerSocketChannel server;
    private final String targetHost;
    private final int targetPort;
    private final boolean oneShot;

    private Relay(ServerSocketChannel server, String targetHost, int targetPort, boolean oneShot) {
        this.server = server;
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.oneShot = oneShot;
    }

    /**
     * Listen on {@code 127.0.0.1:localPort} (0 = ephemeral). With {@code oneShot}, the listener
     * closes after the first accepted connection.
     */
    public static Relay start(int localPort, String targetHost, int targetPort, boolean oneShot) throws IOException {
        ServerSocketChannel ss = ServerSocketChannel.open();
        ss.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), localPort), 50);
        Relay relay = new Relay(ss, targetHost, targetPort, oneShot);
        Thread t = new Thread(relay::acceptLoop, "ztlink-relay-accept-" + relay.localPort());
        t.setDaemon(true);
        t.start();
        if (oneShot) TIMER.schedule(relay::close, ONE_SHOT_TIMEOUT_S, TimeUnit.SECONDS);
        return relay;
    }

    public int localPort() {
        return server.socket().getLocalPort();
    }

    private void acceptLoop() {
        try {
            do {
                SocketChannel local = server.accept();
                ZtIo.get().bridge(local, targetHost, targetPort);
            } while (!oneShot);
        } catch (IOException e) {
            if (server.isOpen()) LOG.warn("ZTLink relay: accept failed", e);
        } finally {
            if (oneShot) close();
        }
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }
}
