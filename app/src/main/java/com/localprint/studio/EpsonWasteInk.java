package com.localprint.studio;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only maintenance counters for the L3150/L3153 family. */
final class EpsonWasteInk {
    private static final Pattern MODEL = Pattern.compile("(?:epson\\s+)?l315[03](?:\\s+series)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern RESPONSE = Pattern.compile("EE:([0-9a-fA-F]{4})([0-9a-fA-F]{2})(?![0-9a-fA-F])");
    private static final byte[] COMMUNITY = "public".getBytes(StandardCharsets.US_ASCII);

    // L3150 Series layout and 100% thresholds, verified with the L3153's firmware.
    // https://github.com/Ircama/epson_print_conf/blob/main/epson_print_conf.py
    private static final int UPPER_BYTE = 47;
    private static final int MAIN_LOW = 48;
    private static final int MAIN_HIGH = 49;
    private static final int BORDERLESS_LOW = 50;
    private static final int BORDERLESS_HIGH = 51;
    private static final int MAIN_LIMIT = 6_346;
    private static final int BORDERLESS_LIMIT = 3_416;

    private EpsonWasteInk() { }

    static boolean isSupportedModel(String model) {
        return model != null && MODEL.matcher(model.trim()).matches();
    }

    static Snapshot read(String model, InetAddress host, DatagramSocket socket) throws IOException {
        return read(model, host, SnmpOctetQuery.PORT, socket);
    }

    static Snapshot read(String model, InetAddress host, int port, DatagramSocket socket) throws IOException {
        if (!isSupportedModel(model)) throw new IOException("该机型不支持读取废墨计数。");
        int upper = readByte(host, port, socket, UPPER_BYTE);
        int main = counter(host, port, socket, upper, MAIN_LOW, MAIN_HIGH);
        int borderless = counter(host, port, socket, upper, BORDERLESS_LOW, BORDERLESS_HIGH);
        return new Snapshot(new Pad(main, MAIN_LIMIT), new Pad(borderless, BORDERLESS_LIMIT));
    }

    private static int counter(InetAddress host, int port, DatagramSocket socket, int upper,
                               int lowAddress, int highAddress) throws IOException {
        int low = readByte(host, port, socket, lowAddress);
        int high = readByte(host, port, socket, highAddress);
        return (upper << 16) | (high << 8) | low;
    }

    private static int readByte(InetAddress host, int port, DatagramSocket socket, int address) throws IOException {
        // Epson Remote Mode read operation carried in a single SNMP GET binding.
        byte[] oid = SnmpOctetQuery.encodeOid(1, 3, 6, 1, 4, 1, 1248, 1, 2, 2, 44, 1, 1, 2, 1,
                '|', '|', 7, 0, 151, 7, 'A', 190, 160, address, 0);
        byte[] value = SnmpOctetQuery.read(host, port, socket, oid, COMMUNITY);
        if (value != null) {
            Matcher reply = RESPONSE.matcher(new String(value, StandardCharsets.US_ASCII));
            if (reply.find() && Integer.parseInt(reply.group(1), 16) == address) {
                return Integer.parseInt(reply.group(2), 16);
            }
        }
        throw new IOException("打印机未返回有效的废墨计数。");
    }

    static final class Snapshot {
        final Pad main;
        final Pad borderless;

        Snapshot(Pad main, Pad borderless) {
            this.main = main;
            this.borderless = borderless;
        }
    }

    static final class Pad {
        final int count;
        private final int limit;

        Pad(int count, int limit) {
            this.count = count;
            this.limit = limit;
        }

        double usedPercent() { return count * 100.0 / limit; }
        double remainingPercent() { return Math.max(0.0, 100.0 - usedPercent()); }
    }
}
