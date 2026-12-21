package com.routerlink.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import java.net.Inet4Address;
import java.net.InetAddress;

/**
 * Finds the Wi-Fi network and its default gateway.
 *
 * <p>The customer's router may have no internet at all. In that case
 * Android usually prefers mobile data as the <em>default</em> network, so
 * the default network cannot be trusted here. Instead this helper scans
 * every network, picks the one with {@code TRANSPORT_WIFI}, and callers
 * open connections through that {@link Network} object explicitly
 * ({@code network.openConnection(url)}), which binds the request to Wi-Fi.
 */
public final class NetworkHelper {

    /** Snapshot of the current Wi-Fi state. Any field may be null/false. */
    public static final class WifiState {
        /** The Wi-Fi network, or null when Wi-Fi is not connected. */
        public final Network network;
        /** Default gateway IPv4 address on Wi-Fi, or null if unknown. */
        public final String gatewayIp;
        /** The phone's own IPv4 address on Wi-Fi, or null if unknown. */
        public final String phoneIp;
        /** True when the Wi-Fi network advertises internet capability. */
        public final boolean hasInternetCapability;
        /** True when Android has validated internet on this Wi-Fi. */
        public final boolean internetValidated;
        /** Wi-Fi signal strength in dBm, or 0 if unknown. */
        public final int rssiDbm;
        /** Wi-Fi frequency in MHz, or 0 if unknown. */
        public final int frequencyMhz;
        /** Wi-Fi link speed in Mbps, or 0 if unknown. */
        public final int linkSpeedMbps;

        WifiState(Network network, String gatewayIp, String phoneIp,
                  boolean hasInternetCapability, boolean internetValidated) {
            this(network, gatewayIp, phoneIp, hasInternetCapability,
                    internetValidated, 0, 0, 0);
        }

        WifiState(Network network, String gatewayIp, String phoneIp,
                  boolean hasInternetCapability, boolean internetValidated,
                  int rssiDbm, int frequencyMhz, int linkSpeedMbps) {
            this.network = network;
            this.gatewayIp = gatewayIp;
            this.phoneIp = phoneIp;
            this.hasInternetCapability = hasInternetCapability;
            this.internetValidated = internetValidated;
            this.rssiDbm = rssiDbm;
            this.frequencyMhz = frequencyMhz;
            this.linkSpeedMbps = linkSpeedMbps;
        }

        public boolean isConnected() {
            return network != null;
        }
    }

    private NetworkHelper() {
    }

    /**
     * The mobile-data (cellular) network, or null when unavailable.
     * The relay connection must use this explicitly: when the router
     * Wi-Fi has no internet and the user taps "stay connected",
     * Android may route the default network over that Wi-Fi and the
     * relay would be unreachable.
     */
    public static Network getCellularNetwork(Context context) {
        ConnectivityManager cm = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return null;
        }
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null
                    && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    && caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return network;
            }
        }
        return null;
    }

    /** Returns the current Wi-Fi state; never returns null. */
    @SuppressWarnings("deprecation") // getAllNetworks: simplest way to list Wi-Fi explicitly.
    public static WifiState getWifiState(Context context) {
        ConnectivityManager cm = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return new WifiState(null, null, null, false, false);
        }

        Network wifi = null;
        NetworkCapabilities wifiCaps = null;
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifi = network;
                wifiCaps = caps;
                break;
            }
        }
        if (wifi == null) {
            return new WifiState(null, null, null, false, false);
        }

        String gatewayIp = null;
        String phoneIp = null;
        LinkProperties props = cm.getLinkProperties(wifi);
        if (props != null) {
            gatewayIp = findGateway(props);
            phoneIp = findPhoneIp(props);
        }

        boolean hasInternet = wifiCaps.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET);
        boolean validated = wifiCaps.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        int rssi = 0;
        int frequency = 0;
        int linkSpeed = 0;
        WifiManager wifiManager = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wifiManager != null) {
            WifiInfo info = wifiManager.getConnectionInfo();
            if (info != null) {
                rssi = info.getRssi();
                frequency = info.getFrequency();
                linkSpeed = info.getLinkSpeed();
            }
        }
        return new WifiState(wifi, gatewayIp, phoneIp, hasInternet, validated,
                rssi, frequency, linkSpeed);
    }

    /**
     * The gateway is the next hop of the default route in the Wi-Fi
     * network's {@link LinkProperties}. Only an IPv4 gateway is returned.
     */
    private static String findGateway(LinkProperties props) {
        String fallback = null;
        for (RouteInfo route : props.getRoutes()) {
            InetAddress gateway = route.getGateway();
            if (gateway == null || !(gateway instanceof Inet4Address)) {
                continue;
            }
            String ip = gateway.getHostAddress();
            if (route.isDefaultRoute()) {
                return ip;
            }
            // A route to 0.0.0.0/0 is the default route even if
            // isDefaultRoute() is not set on some OEM builds.
            if (route.getDestination() != null
                    && route.getDestination().getPrefixLength() == 0
                    && fallback == null) {
                fallback = ip;
            }
        }
        return fallback;
    }

    private static String findPhoneIp(LinkProperties props) {
        for (LinkAddress address : props.getLinkAddresses()) {
            InetAddress inet = address.getAddress();
            if (inet instanceof Inet4Address) {
                return inet.getHostAddress();
            }
        }
        return null;
    }
}
