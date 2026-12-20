package r03n.ztlink.compat.voicechat;

import de.maxhenkel.voicechat.api.ForgeVoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.ClientVoicechatInitializationEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import r03n.ztlink.relay.ZtRouting;

import java.net.InetSocketAddress;

/**
 * Simple Voice Chat integration, loaded by that mod only when it is installed (it scans for the
 * annotation; nothing else in ZTLink touches this class).
 *
 * <p>Voice chat sends UDP to the address of the game connection, which for a ZeroTier server is
 * ZTLink's localhost relay. When that is the case, this hands voice chat a socket that sends the
 * datagrams over ZeroTier to the real server instead.
 */
@ForgeVoicechatPlugin
public final class ZtVoicechatPlugin implements VoicechatPlugin {
    @Override
    public String getPluginId() {
        return "ztlink";
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(ClientVoicechatInitializationEvent.class, this::onClientInit);
    }

    private void onClientInit(ClientVoicechatInitializationEvent event) {
        ClientPacketListener listener = Minecraft.getInstance().getConnection();
        if (listener == null) return;
        InetSocketAddress server = ZtRouting.realTarget(listener.getConnection().getRemoteAddress());
        if (server == null) return; // not a ZeroTier server: voice chat's own socket works
        event.setSocketImplementation(new ZtVoiceSocket(server.getAddress()));
    }
}
