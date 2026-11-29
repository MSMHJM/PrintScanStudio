package com.localprint.studio;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** The print and scan endpoints of one selected device. */
final class DeviceTarget {
    final String name;
    final String host;
    final String ippEndpoint;
    final String scanEndpoint;

    DeviceTarget(String name, String host, String ippEndpoint, String scanEndpoint) {
        this.name = name;
        this.host = stripBrackets(host);
        this.ippEndpoint = ippEndpoint;
        this.scanEndpoint = scanEndpoint;
    }

    static DeviceTarget manual(String value) {
        String input = value.trim();
        if (input.isEmpty()) throw new IllegalArgumentException("请输入打印机的 IP 地址，或选择搜索结果。");
        boolean hasScheme = input.contains("://");
        if (!hasScheme && input.indexOf(':') != input.lastIndexOf(':') && !input.startsWith("[")) {
            input = "[" + input + "]";
        }
        try {
            URI address = new URI(hasScheme ? input : "http://" + input);
            String scheme = address.getScheme().toLowerCase(Locale.ROOT);
            String host = address.getHost();
            int port = address.getPort();
            if (host == null || address.getRawUserInfo() != null || address.getRawFragment() != null
                    || address.getRawQuery() != null || port == 0 || port > 65535) throw invalidAddress();
            String formattedHost = bracketHost(stripBrackets(host));
            String path = address.getPath();
            boolean customPath = path != null && !path.isEmpty() && !"/".equals(path);
            boolean printPath = customPath && (path.equalsIgnoreCase("/ipp")
                    || path.toLowerCase(Locale.ROOT).startsWith("/ipp/"));
            if ("ipp".equals(scheme) || "ipps".equals(scheme) || printPath) {
                if (!"ipp".equals(scheme) && !"ipps".equals(scheme) && !"http".equals(scheme)
                        && !"https".equals(scheme)) throw invalidAddress();
                return new DeviceTarget(stripBrackets(host), host, address.toASCIIString(), formattedHost);
            }
            if (!"http".equals(scheme) && !"https".equals(scheme)) throw invalidAddress();
            String printAddress = !hasScheme && port != -1 && !customPath
                    ? formattedHost + ":" + port : formattedHost;
            String scanAddress = hasScheme || customPath || port != -1
                    ? address.toASCIIString() : formattedHost;
            return new DeviceTarget(stripBrackets(host), host, printAddress, scanAddress);
        } catch (URISyntaxException error) {
            throw invalidAddress();
        }
    }

    static String hostOf(String endpoint) {
        try {
            return stripBrackets(new URI(endpoint).getHost());
        } catch (URISyntaxException error) {
            return null;
        }
    }

    String printAddress() {
        return ippEndpoint != null ? ippEndpoint : bracketHost(host);
    }

    String scanAddress() {
        return scanEndpoint != null ? scanEndpoint : bracketHost(host);
    }

    private static String stripBrackets(String host) {
        if (host != null && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String bracketHost(String host) {
        return host.indexOf(':') == -1 ? host : "[" + host + "]";
    }

    private static IllegalArgumentException invalidAddress() {
        return new IllegalArgumentException("地址格式有误，请输入 IP、主机名或完整的打印／扫描地址。");
    }
}
