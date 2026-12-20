package r03n.ztlink;

import com.mojang.logging.LogUtils;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import org.slf4j.Logger;
import r03n.ztlink.relay.Relay;
import r03n.ztlink.zt.ZtNode;

/** Client-only entry point; on a dedicated server this class is never loaded. */
@Mod(value = ZtLink.MOD_ID, dist = Dist.CLIENT)
public final class ZtLink {
    public static final String MOD_ID = "ztlink";
    private static final Logger LOG = LogUtils.getLogger();

    public ZtLink(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.CLIENT, ZtConfig.SPEC, "ztlink.toml");
        modBus.addListener(this::onClientSetup);
    }

    private void onClientSetup(FMLClientSetupEvent event) {
        String networkId = ZtConfig.NETWORK_ID.get();
        String serverAddress = ZtConfig.SERVER_ADDRESS.get();
        int debugPort = ZtConfig.DEBUG_RELAY_PORT.get();

        Thread t = new Thread(() -> {
            ZtNode.get().start(networkId);
            if (debugPort > 0) startDebugRelay(debugPort, serverAddress);
        }, "ztlink-start");
        t.setDaemon(true);
        t.start();
    }

    private static void startDebugRelay(int port, String serverAddress) {
        int colon = serverAddress.lastIndexOf(':');
        String host = colon < 0 ? serverAddress : serverAddress.substring(0, colon);
        int targetPort = colon < 0 ? 25565 : Integer.parseInt(serverAddress.substring(colon + 1));
        if (host.isBlank()) {
            LOG.warn("ZTLink: debugRelayPort set but serverAddress is blank");
            return;
        }
        try {
            Relay.start(port, host, targetPort, false);
            LOG.info("ZTLink: debug relay 127.0.0.1:{} -> {}:{} (ZeroTier)", port, host, targetPort);
        } catch (Exception e) {
            LOG.error("ZTLink: debug relay failed to start", e);
        }
    }
}
