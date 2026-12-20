package r03n.ztlink.zt;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/** An IPv4 subnet that is directly on a ZeroTier network. */
public record Subnet(int base, int prefix) {

    public boolean contains(InetAddress address) {
        if (!(address instanceof Inet4Address)) return false;
        int mask = prefix == 0 ? 0 : -1 << (32 - prefix);
        return (toInt(address) & mask) == (base & mask);
    }

    @Override
    public String toString() {
        return ((base >>> 24) & 0xFF) + "." + ((base >>> 16) & 0xFF) + "." + ((base >>> 8) & 0xFF) + "."
                + (base & 0xFF) + "/" + prefix;
    }

    /**
     * Parses libzt route lists ({@code "target/bits@via,..."}, from the patched
     * {@code zts_ztlink_routes}) or a plain {@code "a.b.c.d/bits,..."} list. Keeps only IPv4
     * routes that are on-link (via 0.0.0.0 or absent) — gateway routes are not ours to carry.
     */
    public static List<Subnet> parseList(String s) {
        List<Subnet> out = new ArrayList<>();
        if (s == null || s.isBlank()) return out;
        for (String entry : s.split(",")) {
            String e = entry.trim();
            String via = "0.0.0.0";
            int at = e.indexOf('@');
            if (at >= 0) {
                via = e.substring(at + 1);
                e = e.substring(0, at);
            }
            if (!via.equals("0.0.0.0") && !via.isEmpty()) continue;
            int slash = e.indexOf('/');
            if (slash < 0) continue;
            int[] ip = parseV4(e.substring(0, slash));
            if (ip == null) continue;
            int bits;
            try {
                bits = Integer.parseInt(e.substring(slash + 1));
            } catch (NumberFormatException ex) {
                continue;
            }
            if (bits < 1 || bits > 32) continue; // never treat a default route as "on ZeroTier"
            out.add(new Subnet((ip[0] << 24) | (ip[1] << 16) | (ip[2] << 8) | ip[3], bits));
        }
        return out;
    }

    public static String formatList(List<Subnet> subnets) {
        StringBuilder sb = new StringBuilder();
        for (Subnet s : subnets) {
            if (!sb.isEmpty()) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }

    private static int[] parseV4(String s) {
        String[] parts = s.split("\\.");
        if (parts.length != 4) return null;
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (out[i] < 0 || out[i] > 255) return null;
        }
        return out;
    }

    private static int toInt(InetAddress a) {
        byte[] b = a.getAddress();
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
    }
}
