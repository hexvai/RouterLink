package com.routerlink.app;

/**
 * Small, dependency-free helpers for IPv4 validation.
 *
 * <p>Parsing is done by hand on purpose: {@code InetAddress.getByName()} can trigger DNS
 * lookups and accepts odd forms (octal, hex, shortened) that must never reach the probe.
 */
public final class IpUtils {

    private IpUtils() {
    }

    /**
     * Parses a plain dotted-decimal IPv4 address.
     *
     * @return the four octets, or {@code null} if the text is not a strict IPv4 address
     */
    public static int[] parseIpv4(String text) {
        if (text == null) {
            return null;
        }
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            // Reject leading zeros ("010") because some parsers read them as octal.
            if (part.length() > 1 && part.charAt(0) == '0') {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return null;
            }
            octets[i] = value;
        }
        return octets;
    }

    /** True only for 10.0.0.0/8, 172.16.0.0/12 and 192.168.0.0/16 literals. */
    public static boolean isPrivateIpv4(String text) {
        int[] o = parseIpv4(text);
        if (o == null) {
            return false;
        }
        if (o[0] == 10) {
            return true;
        }
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) {
            return true;
        }
        return o[0] == 192 && o[1] == 168;
    }
}
