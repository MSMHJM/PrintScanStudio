package com.localprint.studio;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Browser destinations derived from the already connected printer. */
final class PrinterWebAddress {
    private PrinterWebAddress() { }

    static URI printerHome(String connectedHost, URI verifiedInfo) {
        String host = normalizedHost(connectedHost);
        if (host.isEmpty()) return null;
        boolean secureHome = verifiedInfo != null && "https".equalsIgnoreCase(verifiedInfo.getScheme())
                && (verifiedInfo.getPort() == -1 || verifiedInfo.getPort() == 443);
        try {
            String destination = secureHome ? normalizedHost(verifiedInfo.getHost()) : host;
            return new URI(secureHome ? "https" : "http", null, destination, -1, "/", null, null);
        } catch (URISyntaxException invalidHost) {
            return null;
        }
    }

    static URI secureHome(String host) {
        URI plain = printerHome(host, null);
        return plain == null ? null : URI.create("https:" + plain.getRawSchemeSpecificPart());
    }

    static URI sameDeviceWebUrl(String address, String connectedHost, String verifiedIppEndpoint) {
        if (address == null || address.isEmpty()) return null;
        try {
            URI uri = new URI(address);
            String scheme = uri.getScheme();
            String host = normalizedHost(uri.getHost());
            if (host.isEmpty() || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getPort() == 0 || uri.getPort() > 65535) {
                return null;
            }
            if (host.equals(normalizedHost(connectedHost))) return uri;
            if (verifiedIppEndpoint != null && host.equals(normalizedHost(new URI(verifiedIppEndpoint).getHost()))) {
                return uri;
            }
        } catch (URISyntaxException invalidUrl) {
            return null;
        }
        return null;
    }

    private static String normalizedHost(String host) {
        if (host == null) return "";
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if (normalized.endsWith(".")) return normalized.substring(0, normalized.length() - 1);
        return normalized;
    }
}
