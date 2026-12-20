package r03n.ztlink;

import net.neoforged.neoforge.common.ModConfigSpec;

/** {@code config/ztlink.toml}. A modpack ships this file preconfigured. */
public final class ZtConfig {
    private static final ModConfigSpec.Builder B = new ModConfigSpec.Builder();

    public static final ModConfigSpec.ConfigValue<String> NETWORK_ID = B
            .comment("ZeroTier network id to join (16 hex digits). Blank = don't join any network.")
            .define("networkId", "");

    public static final ModConfigSpec.ConfigValue<String> SERVER_NAME = B
            .comment("Name of the server entry added to the multiplayer list. Blank = add no entry.")
            .define("serverName", "");

    public static final ModConfigSpec.ConfigValue<String> SERVER_ADDRESS = B
            .comment("ZeroTier address of the server, e.g. 10.147.20.5:25565.")
            .define("serverAddress", "");

    public static final ModConfigSpec.IntValue DEBUG_RELAY_PORT = B
            .comment("Spike/debug: if > 0, listen on 127.0.0.1:<port> and relay every connection to serverAddress over ZeroTier.")
            .defineInRange("debugRelayPort", 0, 0, 65535);

    public static final ModConfigSpec SPEC = B.build();

    private ZtConfig() {}

    /** Host part of {@link #SERVER_ADDRESS}, or "" if unset/unloaded. */
    public static String serverHost() {
        String a = serverAddressOrEmpty();
        int colon = a.lastIndexOf(':');
        return colon < 0 ? a : a.substring(0, colon);
    }

    /** Port part of {@link #SERVER_ADDRESS}; 25565 if absent or invalid. */
    public static int serverPort() {
        String a = serverAddressOrEmpty();
        int colon = a.lastIndexOf(':');
        if (colon < 0) return 25565;
        try {
            int p = Integer.parseInt(a.substring(colon + 1));
            return p > 0 && p < 65536 ? p : 25565;
        } catch (NumberFormatException e) {
            return 25565;
        }
    }

    private static String serverAddressOrEmpty() {
        try {
            return SERVER_ADDRESS.get().trim();
        } catch (IllegalStateException notLoaded) {
            return "";
        }
    }
}
