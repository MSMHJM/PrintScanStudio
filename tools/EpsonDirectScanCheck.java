package com.localprint.studio;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

/** Replays the flatbed exchange without using a physical scanner. */
public final class EpsonDirectScanCheck {
    private static final int DATA = 0x2000;
    private static final byte ACK = 6;

    public static void main(String[] args) throws Exception {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        require(ImageIO.write(new BufferedImage(632, 877, BufferedImage.TYPE_INT_RGB), "jpeg", encoded), "fixture image");
        byte[] jpeg = encoded.toByteArray();
        byte[] padded = Arrays.copyOf(jpeg, jpeg.length + 11);
        Arrays.fill(padded, jpeg.length, padded.length, (byte) 0xa5);
        verify(jpeg, padded, true);
        verify(jpeg, jpeg, false);
        verify(null, Arrays.copyOf(jpeg, jpeg.length - 2), false);
        verify(null, Arrays.copyOf(jpeg, jpeg.length + 16), false);
        System.out.println("Epson scan checks passed: nonzero tail padding, split JPEG, repeated busy replies, bounds and incomplete image rejection");
    }

    private static void verify(byte[] expected, byte[] fixture, boolean busy) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (ServerSocket listener = new ServerSocket(0, 1, loopback)) {
            listener.setSoTimeout(6_000);
            FutureTask<Void> service = new FutureTask<>(() -> {
                try (Socket scanner = listener.accept()) {
                    scanner.setSoTimeout(6_000);
                    serve(new DataInputStream(scanner.getInputStream()), new DataOutputStream(scanner.getOutputStream()), fixture, busy);
                }
                return null;
            });
            Thread worker = new Thread(service, "epson-scan-fixture");
            worker.setDaemon(true);
            worker.start();
            EpsonDirectScan client = new EpsonDirectScan("fixture", (host, port, timeout) -> new Socket(loopback, listener.getLocalPort()));
            try {
                byte[] scan = client.scanFlatbed(75);
                require(expected != null && Arrays.equals(scan, expected), "returned original JPEG bytes");
            } catch (IOException error) {
                if (expected != null || !error.getMessage().contains("完整的 JPEG")) throw error;
            } finally {
                service.get(6, TimeUnit.SECONDS);
            }
        }
    }

    private static void serve(DataInputStream in, DataOutputStream out, byte[] fixture, boolean busy) throws IOException {
        reply(out, 0x8000, new byte[5]);
        request(in, 0x2100, 0, 7);
        reply(out, 0xa100, new byte[]{ACK});
        require(Arrays.equals(request(in, DATA, 1, 2), new byte[]{0x1c, 'X'}), "enter control mode");
        reply(out, 0xa000, new byte[]{ACK});
        command(in, "INFO", 64);
        scanReply(in, out, "INFO", "", ascii("#FB AREAd850i0001170#PRDh010PID 1143        "));
        command(in, "CAPA", 64);
        scanReply(in, out, "CAPA", "", ascii("#FB RSMSLISTd075d150d300d600#COLLISTC024M008#FMTLISTRAW JPG "));
        if (busy) {
            parameters(in, out, "#nrdBUSY");
            parameters(in, out, "#nrdBUSY");
        }
        parameters(in, out, "#parOK  ");
        if (busy) {
            command(in, "TRDT", 64);
            scanReply(in, out, "TRDT", "#nrdBUSY", new byte[0]);
        }
        command(in, "TRDT", 64);
        scanReply(in, out, "TRDT", "", new byte[0]);
        command(in, "IMG ", 64);
        scanReply(in, out, "IMG ", "#nrdBUSY", new byte[0]);
        int split = fixture.length - 12; // The last marker or the padding may cross the transfer boundary.
        command(in, "IMG ", 64);
        scanReply(in, out, "IMG ", "#typIMGA", Arrays.copyOf(fixture, split));
        command(in, "IMG ", 64);
        scanReply(in, out, "IMG ", "#typIMGA", Arrays.copyOfRange(fixture, split, fixture.length));
        command(in, "IMG ", 64);
        scanReply(in, out, "IMG ", "#peni0000632i0000877#typIMGA", new byte[0]);
        command(in, "FIN ", 64);
        scanReply(in, out, "FIN ", "", new byte[0]);
        request(in, 0x2101, 0, 0);
        reply(out, 0xa101, new byte[0]);
    }

    private static void parameters(DataInputStream in, DataOutputStream out, String status) throws IOException {
        int length = command(in, "PARA", 0);
        require(length > 0, "parameter length");
        reply(out, 0xa000, new byte[0]);
        String settings = new String(request(in, DATA, 64, length), StandardCharsets.US_ASCII);
        require(settings.contains("#RSMd075#RSSd075") && settings.endsWith("i0000632i0000877"), "fractional pixel height fits scanner");
        scanReply(in, out, "PARA", status, new byte[0]);
    }

    private static int command(DataInputStream in, String label, int expected) throws IOException {
        String command = new String(request(in, DATA, expected, 12), StandardCharsets.US_ASCII);
        require(command.startsWith(label + "x"), "expected " + label + ", received " + command);
        return Integer.parseInt(command.substring(5), 16);
    }

    private static byte[] request(DataInputStream in, int type, int expected, int length) throws IOException {
        require(in.readUnsignedShort() == 0x4953 && in.readUnsignedShort() == type, "network frame type");
        require(in.readUnsignedShort() == 12 && in.readInt() == length + (type == DATA ? 8 : 0), "network frame size");
        require(in.readUnsignedShort() == 0, "reserved header field");
        if (type == DATA) require(in.readInt() == length && in.readInt() == expected, "data frame lengths");
        byte[] data = new byte[length];
        in.readFully(data);
        return data;
    }

    private static void scanReply(DataInputStream in, DataOutputStream out, String name, String status, byte[] data)
            throws IOException {
        byte[] header = new byte[64];
        byte[] text = ascii(String.format(Locale.ROOT, "%sx%07x%s", name, data.length, status));
        System.arraycopy(text, 0, header, 0, text.length);
        reply(out, 0xa000, header);
        if (data.length != 0) {
            request(in, DATA, data.length, 0);
            reply(out, 0xa000, data);
        }
    }

    private static void reply(DataOutputStream out, int type, byte[] data) throws IOException {
        out.writeShort(0x4953);
        out.writeShort(type);
        out.writeShort(12);
        out.writeInt(data.length);
        out.writeShort(0);
        out.write(data);
        out.flush();
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
