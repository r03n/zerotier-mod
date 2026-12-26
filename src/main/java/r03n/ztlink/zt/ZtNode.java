package r03n.ztlink.zt;

import com.mojang.logging.LogUtils;
import com.zerotier.sockets.ZeroTierNative;
import com.zerotier.sockets.ZeroTierNode;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * The one embedded ZeroTier node of this JVM (libzt is a process-wide singleton).
 *
 * <p>Started once, on a background thread, at client startup. Exposes a status snapshot for UI
 * and for the connection hook. All libzt event callbacks arrive on a native thread: handlers here
 * only record state and never throw.
 */
public final class ZtNode {
    private static final Logger LOG = LogUtils.getLogger();
    private static final ZtNode INSTANCE = new ZtNode();

    public enum State {
        /** Not started (yet), or no network configured. */
        OFF,
        /** Another game instance holds the shared identity. */
        IDENTITY_IN_USE,
        /** Native library missing/unsupported platform, or libzt failed to start. */
        ERROR,
        /** Node starting / not yet reachable by ZeroTier roots. */
        STARTING,
        /** Node online, joining the network / waiting for an address. */
        JOINING,
        /** Network transport ready and an IPv4 address is assigned. */
        READY,
        /** Network answered "access denied" (private network, not authorized yet). */
        ACCESS_DENIED,
        /** Network id does not exist. */
        NOT_FOUND
    }

    private final ZeroTierNode node = new ZeroTierNode();
    private volatile State state = State.OFF;
    private static final AtomicReferenceFieldUpdater<ZtNode, State> STATE =
            AtomicReferenceFieldUpdater.newUpdater(ZtNode.class, State.class, "state");
    private volatile String detail = "";
    private volatile long nodeId;
    private volatile long networkId;
    private volatile InetAddress address;
    /** On-link IPv4 subnets of the joined network (last known, also cached on disk). */
    private volatile List<Subnet> subnets = List.of();
    private volatile boolean routesDirty = true;
    private volatile boolean started;
    /**
     * ZeroTier says "offline" 30 s after it last heard from a root server, but only contacts the
     * roots about every 224 s, so a healthy node is "offline" for over 3 minutes at a time. Only a
     * longer gap means contact was really lost.
     */
    private static final long ROOT_CONTACT_LOST_NS = TimeUnit.MINUTES.toNanos(5);
    /** When the node last went "offline" (0 = online). Only touched by libzt's event thread. */
    private long offlineSince;

    private ZtNode() {}

    public static ZtNode get() {
        return INSTANCE;
    }

    public State state() { return state; }
    public String detail() { return detail; }
    public InetAddress address() { return address; }
    public long networkId() { return networkId; }

    /** Whether {@code ip} is on the configured ZeroTier network (by its last known routes). */
    public boolean isOnNetwork(InetAddress ip) {
        if (networkId == 0) return false;
        if (state == State.READY && routesDirty) refreshRoutes();
        for (Subnet s : subnets) {
            if (s.contains(ip)) return true;
        }
        return false;
    }

    /**
     * Wait up to {@code timeoutMs} while the node is still starting or joining.
     * @return true if the network is ready.
     */
    public boolean awaitReady(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            State s = state;
            if (s == State.READY) return true;
            if (s != State.STARTING && s != State.JOINING && !(s == State.OFF && !started)) return false;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return state == State.READY;
    }

    /** Human-readable reason the network can't be used right now. */
    public String unavailableReason() {
        String id = nodeIdHex();
        return switch (state) {
            case READY -> "ZeroTier is ready";
            case OFF -> networkId == 0 ? "ZeroTier: no network configured" : "ZeroTier: not started";
            case STARTING -> "ZeroTier: still starting (can't reach ZeroTier's servers yet)";
            case JOINING -> "ZeroTier: still joining network " + networkHex() + " (node " + id + ")";
            case ACCESS_DENIED -> "ZeroTier: node " + id + " is not authorized on network " + networkHex();
            case NOT_FOUND -> "ZeroTier: network " + networkHex() + " does not exist";
            case IDENTITY_IN_USE -> "ZeroTier: another Minecraft instance is already using ZeroTier";
            case ERROR -> "ZeroTier failed to start: " + detail;
        };
    }

    public String networkHex() {
        return String.format("%016x", networkId);
    }

    /** 10-hex-digit node id, or empty before the node has started. */
    public String nodeIdHex() {
        long id = nodeId;
        return id == 0 ? "" : String.format("%010x", id);
    }

    /**
     * Start the node (first call only) and join {@code networkIdHex}. Blocks until the node is up
     * or fails; joining continues asynchronously. Run off the render thread.
     */
    public synchronized void start(String networkIdHex) {
        if (started) return;
        started = true;
        long nwid;
        try {
            nwid = parseNetworkId(networkIdHex);
        } catch (IllegalArgumentException e) {
            fail(State.ERROR, e.getMessage());
            return;
        }
        if (nwid != 0) {
            networkId = nwid;
            loadCachedRoutes();
        }
        Path identityDir = Platform.userDir().resolve("identity");
        try {
            if (!IdentityLock.tryAcquire(identityDir)) {
                fail(State.IDENTITY_IN_USE, "another game instance is using the ZeroTier identity in " + identityDir);
                return;
            }
        } catch (Exception e) {
            fail(State.ERROR, "cannot lock " + identityDir + ": " + e);
            return;
        }

        forgetOtherNetworks(identityDir.resolve("networks.d"), nwid);

        state = State.STARTING;
        try {
            node.initFromStorage(identityDir.toString());
            node.initSetEventHandler(this::onEvent);
            int rc = node.start();
            if (rc != ZeroTierNative.ZTS_ERR_OK) {
                fail(State.ERROR, "libzt start() returned " + rc);
                return;
            }
        } catch (Throwable t) { // UnsatisfiedLinkError / UnsupportedOperationException from NativeLoader
            LOG.error("ZTLink: could not start ZeroTier", t);
            fail(State.ERROR, String.valueOf(t.getMessage()));
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "ztlink-shutdown"));

        while (!node.isOnline()) {
            ZeroTierNative.zts_util_delay(50);
        }
        nodeId = node.getId();
        LOG.info("ZTLink: node {} online", nodeIdHex());

        if (nwid == 0) {
            state = State.OFF;
            detail = "no network configured";
            return;
        }
        // libzt rejoins a cached network by itself, so the event thread may already have set READY (or
        // an error). Don't overwrite that: libzt sends those events once, not again.
        STATE.compareAndSet(this, State.STARTING, State.JOINING);
        LOG.info("ZTLink: joining network {}", String.format("%016x", nwid));
        node.join(nwid);
    }

    /**
     * Deletes the cached configs of every network except {@code keep}. At startup libzt rejoins each
     * network it has a config for, even one deleted since. If that network's subnet overlaps the
     * configured one's, traffic for the server can go into it, and connecting times out.
     */
    private static void forgetOtherNetworks(Path networksDir, long keep) {
        if (!Files.isDirectory(networksDir)) return;
        String keepFile = String.format("%016x.conf", keep);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(networksDir)) {
            for (Path f : files) {
                String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!name.matches("[0-9a-f]{16}\\.conf") || name.equals(keepFile)) continue;
                try {
                    Files.delete(f);
                    LOG.info("ZTLink: left old network {}", name.substring(0, 16));
                } catch (IOException e) {
                    LOG.warn("ZTLink: could not delete {}; connecting may time out", f, e);
                }
            }
        } catch (IOException | DirectoryIteratorException e) {
            LOG.warn("ZTLink: could not list {}", networksDir, e);
        }
    }

    private void onEvent(long id, int code) {
        try {
            if (code == ZeroTierNative.ZTS_EVENT_NODE_ONLINE) {
                nodeId = node.getId();
                if (offlineSince != 0) {
                    long gap = System.nanoTime() - offlineSince;
                    offlineSince = 0;
                    if (gap > ROOT_CONTACT_LOST_NS) {
                        LOG.warn("ZTLink: back in contact with ZeroTier's root servers after {} s without",
                                TimeUnit.NANOSECONDS.toSeconds(gap));
                    }
                }
            } else if (code == ZeroTierNative.ZTS_EVENT_NODE_OFFLINE) {
                if (offlineSince == 0) offlineSince = System.nanoTime();
            } else if (code >= ZeroTierNative.ZTS_EVENT_PEER_DIRECT && code <= ZeroTierNative.ZTS_EVENT_PEER_PATH_DEAD) {
                logPeerEvent(id, code);
            } else if (code == ZeroTierNative.ZTS_EVENT_ADDR_REMOVED_IP4) {
                // Address events carry no network id (libzt passes 0).
                LOG.warn("ZTLink: an IPv4 address was removed from this node");
            } else if (id == networkId && networkId != 0) {
                if (code == ZeroTierNative.ZTS_EVENT_NETWORK_ACCESS_DENIED) {
                    state = State.ACCESS_DENIED;
                    detail = "not authorized on this network";
                } else if (code == ZeroTierNative.ZTS_EVENT_NETWORK_NOT_FOUND) {
                    state = State.NOT_FOUND;
                    detail = "network not found";
                } else if (code == ZeroTierNative.ZTS_EVENT_NETWORK_READY_IP4
                        || code == ZeroTierNative.ZTS_EVENT_NETWORK_READY_IP4_IP6
                        || code == ZeroTierNative.ZTS_EVENT_ADDR_ADDED_IP4
                        || code == ZeroTierNative.ZTS_EVENT_NETWORK_OK) {
                    refreshAddress();
                } else if (code == ZeroTierNative.ZTS_EVENT_NETWORK_UPDATE) {
                    routesDirty = true;
                    refreshAddress();
                } else if (code == ZeroTierNative.ZTS_EVENT_NETWORK_DOWN) {
                    LOG.warn("ZTLink: network {} went down", networkHex());
                    state = State.JOINING;
                    address = null;
                }
            }
        } catch (Throwable t) {
            LOG.warn("ZTLink: event handler error (event {})", code, t);
        }
    }

    /**
     * Peer path changes, which libzt reports only on change (the root servers show up too).
     * "relayed" means no direct UDP path: traffic to that node goes through ZeroTier's roots,
     * which is slower and lossier, and the usual cause of game connections stalling.
     */
    private void logPeerEvent(long peerId, int code) {
        String peer = String.format("%010x", peerId);
        if (code == ZeroTierNative.ZTS_EVENT_PEER_DIRECT) {
            LOG.info("ZTLink: peer {}: direct path", peer);
        } else if (code == ZeroTierNative.ZTS_EVENT_PEER_RELAY) {
            LOG.warn("ZTLink: peer {}: no direct path, traffic is relayed through ZeroTier's root servers", peer);
        } else if (code == ZeroTierNative.ZTS_EVENT_PEER_UNREACHABLE) {
            LOG.warn("ZTLink: peer {}: unreachable", peer);
        } else if (code == ZeroTierNative.ZTS_EVENT_PEER_PATH_DISCOVERED) {
            LOG.info("ZTLink: peer {}: new path found", peer);
        } else if (code == ZeroTierNative.ZTS_EVENT_PEER_PATH_DEAD) {
            LOG.info("ZTLink: peer {}: a path died", peer);
        }
    }

    private void refreshAddress() {
        long nwid = networkId;
        if (nwid == 0 || !node.isNetworkTransportReady(nwid)) return;
        InetAddress ip = node.getIPv4Address(nwid);
        if (ip == null) return;
        if (!ip.equals(address)) LOG.info("ZTLink: network ready, address {}", ip.getHostAddress());
        address = ip;
        routesDirty = true;
        state = State.READY;
        detail = "";
    }

    private synchronized void refreshRoutes() {
        if (!routesDirty || networkId == 0) return;
        String raw;
        try {
            raw = ZeroTierNative.zts_ztlink_routes(networkId);
        } catch (Throwable t) {
            LOG.warn("ZTLink: route query failed", t);
            return;
        }
        if (raw == null) return;
        List<Subnet> fresh = List.copyOf(Subnet.parseList(raw));
        routesDirty = false;
        if (fresh.isEmpty() || fresh.equals(subnets)) return;
        subnets = fresh;
        LOG.info("ZTLink: network routes {}", Subnet.formatList(fresh));
        try {
            Files.writeString(routesCacheFile(), Subnet.formatList(fresh), StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.debug("ZTLink: could not cache routes", e);
        }
    }

    private void loadCachedRoutes() {
        try {
            Path f = routesCacheFile();
            if (Files.exists(f)) subnets = List.copyOf(Subnet.parseList(Files.readString(f, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            LOG.debug("ZTLink: could not read cached routes", e);
        }
    }

    private Path routesCacheFile() {
        return Platform.userDir().resolve("routes-" + networkHex() + ".txt");
    }

    private void fail(State s, String why) {
        state = s;
        detail = why;
        LOG.warn("ZTLink: {} ({})", s, why);
    }

    private void shutdown() {
        try {
            node.stop();
            ZeroTierNative.zts_node_free();
        } catch (Throwable ignored) {
            // JVM is exiting
        }
    }

    /** Parses a 16-hex-digit network id; blank means "no network" (0). */
    public static long parseNetworkId(String hex) {
        String s = hex == null ? "" : hex.trim();
        if (s.isEmpty()) return 0;
        if (!s.matches("[0-9a-fA-F]{16}")) {
            throw new IllegalArgumentException("network id must be 16 hex digits, got '" + s + "'");
        }
        return Long.parseUnsignedLong(s, 16);
    }
}
