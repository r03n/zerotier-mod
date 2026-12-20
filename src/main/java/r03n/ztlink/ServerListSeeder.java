package r03n.ztlink;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.slf4j.Logger;

/**
 * Ensures the configured server is in the multiplayer list: added at the top if no entry has the
 * same address; existing entries (including renamed ones) are left alone.
 */
public final class ServerListSeeder {
    private static final Logger LOG = LogUtils.getLogger();

    private ServerListSeeder() {}

    /** Main thread only. */
    public static void ensureEntry(Minecraft mc) {
        String name = ZtConfig.SERVER_NAME.get().trim();
        String address = ZtConfig.SERVER_ADDRESS.get().trim();
        if (name.isEmpty() || address.isEmpty()) return;
        if (!ServerAddress.isValidAddress(address)) {
            LOG.warn("ZTLink: serverAddress '{}' is not a valid address; not adding a server entry", address);
            return;
        }
        ServerAddress wanted = ServerAddress.parseString(address);

        ServerList list = new ServerList(mc);
        list.load();
        for (int i = 0; i < list.size(); i++) {
            ServerData d = list.get(i);
            if (ServerAddress.isValidAddress(d.ip) && wanted.equals(ServerAddress.parseString(d.ip))) return;
        }
        list.add(new ServerData(name, address, ServerData.Type.OTHER), false);
        for (int i = list.size() - 1; i > 0; i--) list.swap(i, i - 1);
        list.save();
        LOG.info("ZTLink: added '{}' ({}) to the server list", name, address);
    }
}
