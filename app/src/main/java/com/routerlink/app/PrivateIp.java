package com.routerlink.app;

/**
 * Strict IPv4 parsing and private-range checks.
 *
 * <p>RouterLink must only ever talk to a router on the local network, so
 * every host is checked against the RFC 1918 private ranges before any
 * connection is opened:
 * <ul>
 *   <li>10.0.0.0/8</li>
 *   <li>172.16.0.0/12 (172.16.x.x – 172.31.x.x)</li>
 *   <li>192.168.0.0/16</li>
 * </ul>
 * Hostnames are never accepted: only a literal dotted-quad IPv4 address.
 */
public final class PrivateIp {

    private PrivateIp() {
    }

    /**
     * Parses a dotted-quad IPv4 address into its four octets.
     *
     * @return the four octets (each 0–255), or {@code null} if the text is
     *         not a strictly formatted IPv4 address. Leading zeroes are
     *         rejected so "010.0.0.1" cannot be misread as octal.
     */
    public static int[] parseIpv4(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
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

    /** Returns true only for RFC 1918 private IPv4 addresses. */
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
