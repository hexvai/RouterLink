package com.routerlink.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;

import java.net.Inet4Address;
import java.net.InetAddress;

/**
 * Finds the WiFi {@link Network} and its gateway without depending on the system default
 * network. This matters when the router has no internet: Android then prefers mobile data,
 * so traffic must be bound to the WiFi Network object explicitly.
 */
public final class NetworkHelper {

    /** Snapshot of the WiFi connection. */
    public static final class WifiState {
        /** The WiFi network, or {@code null} when not connected to WiFi. */
        public final Network network;
        /** IPv4 gateway address, or {@code null} when it could not be detected. */
        public final String gateway;
        /** True when Android has validated internet access on this WiFi. */
        public final boolean hasInternet;

        WifiState(Network network, String gateway, boolean hasInternet) {
            this.network = network;
            this.gateway = gateway;
            this.hasInternet = hasInternet;
        }
    }

    private final ConnectivityManager cm;

    public NetworkHelper(Context context) {
        this.cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
    }

    public WifiState getWifiState() {
        Network wifi = findWifiNetwork();
        if (wifi == null) {
            return new WifiState(null, null, false);
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(wifi);
        boolean internet = caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        String gateway = findGateway(cm.getLinkProperties(wifi));
        return new WifiState(wifi, gateway, internet);
    }

    @SuppressWarnings("deprecation") // getAllNetworks is fine for a one-shot lookup
    private Network findWifiNetwork() {
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return network;
            }
        }
        return null;
    }

    /** Prefers the default route's gateway, then any route that has an IPv4 gateway. */
    static String findGateway(LinkProperties lp) {
        if (lp == null) {
            return null;
        }
        String fallback = null;
        for (RouteInfo route : lp.getRoutes()) {
            InetAddress gw = route.getGateway();
            if (!(gw instanceof Inet4Address) || gw.isAnyLocalAddress()) {
                continue;
            }
            if (route.isDefaultRoute()) {
                return gw.getHostAddress();
            }
            if (fallback == null) {
                fallback = gw.getHostAddress();
            }
        }
        return fallback;
    }

    /**
     * Calls {@code onChange} (on a background thread) whenever the WiFi connection changes.
     * Pass the returned callback to {@link #stopWatching}.
     */
    public ConnectivityManager.NetworkCallback startWatching(final Runnable onChange) {
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                onChange.run();
            }

            @Override
            public void onLost(Network network) {
                onChange.run();
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                onChange.run();
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                onChange.run();
            }
        };
        cm.registerNetworkCallback(request, callback);
        return callback;
    }

    public void stopWatching(ConnectivityManager.NetworkCallback callback) {
        if (callback == null) {
            return;
        }
        try {
            cm.unregisterNetworkCallback(callback);
        } catch (IllegalArgumentException ignored) {
            // Already unregistered.
        }
    }
}
