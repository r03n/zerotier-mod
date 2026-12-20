package r03n.ztlink.mixin;

import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import r03n.ztlink.relay.ZtRouting;

import java.net.InetSocketAddress;

/**
 * Every client TCP connection (joining a server and server-list pings) goes through
 * {@code Connection.connect}. Addresses on the ZeroTier network are swapped for a localhost relay.
 * Callers keep their own copy of the address, so the login handshake still carries the real host.
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin {
    @ModifyVariable(
            method = "connect(Ljava/net/InetSocketAddress;ZLnet/minecraft/network/Connection;)Lio/netty/channel/ChannelFuture;",
            at = @At("HEAD"),
            argsOnly = true)
    private static InetSocketAddress ztlink$routeOverZeroTier(InetSocketAddress address) {
        return ZtRouting.route(address);
    }
}
