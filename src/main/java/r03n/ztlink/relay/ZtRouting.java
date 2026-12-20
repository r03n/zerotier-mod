package r03n.ztlink.relay;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;
import r03n.ztlink.ZtConfig;
import r03n.ztlink.zt.ZtNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * Decides whether an outgoing Minecraft connection goes over ZeroTier and, if so, swaps the
 * target for a one-shot localhost relay. Called from {@code Connection.connect} on the connecting
 * thread (never the render thread), so it may block briefly.
 */
public final class ZtRouting {
    private static final Logger LOG = LogUtils.getLogger();
    /** How long a connect waits for a node that is still starting/joining. */
    private static final long WAIT_FOR_READY_MS = 15_000;

    private ZtRouting() {}

    public static InetSocketAddress route(InetSocketAddress target) {
        InetAddress ip = target.getAddress();
        if (ip == null || ip.isLoopbackAddress()) return target;
        ZtNode node = ZtNode.get();
        if (node.networkId() == 0) return target;

        boolean ours = node.isOnNetwork(ip) || isConfiguredServer(ip);
        if (!ours) return target;

        if (node.state() != ZtNode.State.READY && !node.awaitReady(WAIT_FOR_READY_MS)) {
            throw new ZeroTierUnavailableException(node.unavailableReason());
        }
        // Routes may only now be known (first launch): re-check after the wait.
        if (!node.isOnNetwork(ip) && !isConfiguredServer(ip)) return target;

        try {
            Relay relay = Relay.start(0, ip.getHostAddress(), target.getPort(), true);
            LOG.debug("ZTLink: {} -> 127.0.0.1:{} over ZeroTier", target, relay.localPort());
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.localPort());
        } catch (IOException e) {
            throw new UncheckedIOException("ZeroTier relay failed to start", e);
        }
    }

    private static boolean isConfiguredServer(InetAddress ip) {
        String host = ZtConfig.serverHost();
        return !host.isEmpty() && host.equals(ip.getHostAddress());
    }

    /** Thrown into Minecraft's connect path; its message is shown on the disconnect screen. */
    public static final class ZeroTierUnavailableException extends RuntimeException {
        public ZeroTierUnavailableException(String message) {
            super(message);
        }
    }
}
