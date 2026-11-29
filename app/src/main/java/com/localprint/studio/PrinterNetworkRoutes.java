package com.localprint.studio;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;

/** Finds the Android Wi-Fi or Ethernet route to a user-selected printer. */
final class PrinterNetworkRoutes {
    final Network network;
    final String interfaceLabel;
    final boolean routed;
    final String localIpv4;
    final String gatewayIpv4;

    private PrinterNetworkRoutes(Network network, String interfaceLabel, boolean routed,
            String localIpv4, String gatewayIpv4) {
        this.network = network;
        this.interfaceLabel = interfaceLabel;
        this.routed = routed;
        this.localIpv4 = localIpv4;
        this.gatewayIpv4 = gatewayIpv4;
    }

    static PrinterNetworkRoutes forHost(Context context, String host) {
        return forHost(context, host, null);
    }

    @SuppressWarnings("deprecation")
    static PrinterNetworkRoutes forHost(Context context, String host, Network discoveredOn) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return systemDefault();
        InetAddress literal = literalAddress(host);
        Network active = manager.getActiveNetwork();
        PrinterNetworkRoutes chosen = systemDefault();
        int bestScore = -1;
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            LinkProperties link = manager.getLinkProperties(network);
            if (capabilities == null || link == null) continue;
            boolean wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            boolean ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
            if ((!wifi && !ethernet) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;

            RouteInfo route = mostSpecificRoute(link, literal);
            if (literal != null && route == null) continue;
            String localIpv4 = null;
            for (LinkAddress address : link.getLinkAddresses()) {
                if (address.getAddress().getAddress().length == 4) {
                    localIpv4 = address.getAddress().getHostAddress() + "/" + address.getPrefixLength();
                    break;
                }
            }
            InetAddress gateway = route == null ? null : route.getGateway();
            boolean routed = gateway != null && !gateway.isAnyLocalAddress();
            String gatewayIpv4 = routed && gateway.getAddress().length == 4 ? gateway.getHostAddress() : null;
            // Prefer a specific route over a default route and prefer the active LAN for ties.
            int prefix = route == null ? 0 : route.getDestination().getPrefixLength();
            int advertisedNetworkScore = network.equals(discoveredOn) ? 1024 : 0;
            int score = advertisedNetworkScore + prefix * 4 + (network.equals(active) ? 2 : 0) + (wifi ? 1 : 0);
            if (score <= bestScore) continue;
            bestScore = score;
            chosen = new PrinterNetworkRoutes(network, wifi ? "Wi-Fi" : "以太网",
                    routed, localIpv4, gatewayIpv4);
        }
        return chosen;
    }

    static Socket connectSocket(Network network, String host, int port, int timeout) throws IOException {
        Socket socket = network == null ? new Socket() : network.getSocketFactory().createSocket();
        try {
            InetAddress address = network == null ? InetAddress.getByName(host) : network.getByName(host);
            socket.connect(new InetSocketAddress(address, port), timeout);
            return socket;
        } catch (IOException | RuntimeException error) {
            try { socket.close(); } catch (IOException ignored) { }
            throw error;
        }
    }

    String title() {
        if (network == null) return "使用 Android 默认网络";
        return "通过" + interfaceLabel + (routed ? "网关连接" : "连接");
    }

    String details() {
        if (network == null) return "未找到通往该地址的 Wi-Fi 或以太网路由。";
        String detail = title();
        if (localIpv4 != null) detail += "，本机 " + localIpv4;
        if (gatewayIpv4 != null) detail += "，网关 " + gatewayIpv4;
        return detail + "。";
    }

    private static RouteInfo mostSpecificRoute(LinkProperties link, InetAddress host) {
        if (host == null) return null;
        RouteInfo best = null;
        for (RouteInfo route : link.getRoutes()) {
            if (route.matches(host) && (best == null || route.getDestination().getPrefixLength()
                    > best.getDestination().getPrefixLength())) best = route;
        }
        return best;
    }

    private static PrinterNetworkRoutes systemDefault() {
        return new PrinterNetworkRoutes(null, null, false, null, null);
    }

    private static InetAddress literalAddress(String host) {
        try {
            if (host.indexOf(':') >= 0) return InetAddress.getByName(host);
            String[] parts = host.split("\\.", -1);
            if (parts.length != 4) return null;
            byte[] bytes = new byte[4];
            for (int i = 0; i < bytes.length; i++) {
                if (parts[i].isEmpty() || parts[i].length() > 3) return null;
                for (int j = 0; j < parts[i].length(); j++) {
                    if (parts[i].charAt(j) < '0' || parts[i].charAt(j) > '9') return null;
                }
                int value = Integer.parseInt(parts[i]);
                if (value > 255) return null;
                bytes[i] = (byte) value;
            }
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException | NumberFormatException error) {
            return null;
        }
    }
}
