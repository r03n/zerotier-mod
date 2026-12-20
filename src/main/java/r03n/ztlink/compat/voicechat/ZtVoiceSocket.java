package r03n.ztlink.compat.voicechat;

import com.mojang.logging.LogUtils;
import de.maxhenkel.voicechat.api.ClientVoicechatSocket;
import de.maxhenkel.voicechat.api.RawUdpPacket;
import org.slf4j.Logger;
import r03n.ztlink.relay.ZtIo;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Voice chat's client UDP socket, carried over ZeroTier.
 *
 * <p>Voice chat addresses the server as the game connection's host, here 127.0.0.1 (the relay),
 * so loopback destinations are sent to the real ZeroTier server on the same port. Any other
 * destination (an operator-set {@code voice_host} on the network) is used as is.
 */
final class ZtVoiceSocket implements ClientVoicechatSocket {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int MAX_RECEIVED = 256;

    private final InetAddress server;
    private final Map<InetSocketAddress, ZtIo.Datagram> peers = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<RawUdpPacket> received = new LinkedBlockingQueue<>(MAX_RECEIVED);
    private volatile boolean closed;

    ZtVoiceSocket(InetAddress server) {
        this.server = server;
    }

    @Override
    public void open() {
        LOG.info("ZTLink: voice chat goes over ZeroTier to {}", server.getHostAddress());
    }

    @Override
    public RawUdpPacket read() throws Exception {
        while (!closed) {
            RawUdpPacket p = received.poll(250, TimeUnit.MILLISECONDS);
            if (p != null) return p;
        }
        throw new IOException("socket closed");
    }

    @Override
    public void send(byte[] data, SocketAddress address) {
        if (closed || !(address instanceof InetSocketAddress a) || a.getAddress() == null) return;
        // Key by what voice chat asked for, so received packets report that same address back.
        ZtIo.Datagram peer = peers.computeIfAbsent(a, this::openPeer);
        peer.send(data);
        if (closed) peer.close(); // close() raced with this send and may have missed the new peer
    }

    private ZtIo.Datagram openPeer(InetSocketAddress requested) {
        InetAddress ip = requested.getAddress().isLoopbackAddress() ? server : requested.getAddress();
        return ZtIo.get().openDatagram(ip.getHostAddress(), requested.getPort(), data -> {
            // Called on the ZeroTier I/O thread: never block it. Drop the oldest if voice chat lags.
            Packet p = new Packet(data, System.currentTimeMillis(), requested);
            while (!received.offer(p)) received.poll();
        });
    }

    @Override
    public void close() {
        closed = true;
        peers.values().forEach(ZtIo.Datagram::close);
        peers.clear();
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    private record Packet(byte[] data, long timestamp, SocketAddress address) implements RawUdpPacket {
        @Override
        public byte[] getData() {
            return data;
        }

        @Override
        public long getTimestamp() {
            return timestamp;
        }

        @Override
        public SocketAddress getSocketAddress() {
            return address;
        }
    }
}
