package com.localprint.studio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Covers the actual read-only UDP requests and firmware value conversion on loopback. */
public final class EpsonWasteInkCheck {
    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            try (DatagramSocket socket = new DatagramSocket()) {
                EpsonWasteInk.Snapshot data = EpsonWasteInk.read("Epson L3150 Series", InetAddress.getByName(args[0]), socket);
                print("Main pad", data.main);
                print("Borderless pad", data.borderless);
            }
            return;
        }
        EpsonWasteInk.Snapshot data = fixture(false);
        require(data.main.count == 4727 && data.borderless.count == 553, "wrong counter assembly");
        require(Math.abs(data.main.remainingPercent() - 25.51) < .01, "wrong main percentage");
        require(Math.abs(data.borderless.usedPercent() - 16.19) < .01, "wrong borderless percentage");
        require(new EpsonWasteInk.Pad(6446, 6346).remainingPercent() == 0, "remaining percentage fell below zero");
        require(EpsonWasteInk.isSupportedModel("EPSON L3150 Series") && EpsonWasteInk.isSupportedModel("Epson L3153")
                && !EpsonWasteInk.isSupportedModel("Epson L3158"), "model scope is incorrect");
        require(fixture(true) == null, "accepted the wrong firmware counter address");
        System.out.println("Epson waste ink loopback passed: read-only GET, two counters, thresholds and invalid response.");
    }

    private static EpsonWasteInk.Snapshot fixture(boolean wrongAddress) throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (DatagramSocket server = new DatagramSocket(new InetSocketAddress(loopback, 0));
                DatagramSocket client = new DatagramSocket(new InetSocketAddress(loopback, 0))) {
            server.setSoTimeout(2_500);
            FutureTask<Void> response = new FutureTask<>(() -> {
                int[] addresses = {47, 48, 49, 50, 51};
                int[] counterBytes = {0, 0x77, 0x12, 0x29, 2};
                for (int i = 0; i < (wrongAddress ? 1 : addresses.length); i++) {
                    respond(server, addresses[i], counterBytes[i], wrongAddress);
                }
                return null;
            });
            new Thread(response, "epson-counter-fixture").start();
            client.setSoTimeout(321);
            EpsonWasteInk.Snapshot snapshot;
            try {
                snapshot = EpsonWasteInk.read("Epson L3153", loopback, server.getLocalPort(), client);
            } catch (IOException error) {
                if (!wrongAddress) throw error;
                snapshot = null;
            }
            response.get(3, TimeUnit.SECONDS);
            require(client.getSoTimeout() == 321 && !client.isClosed(), "client socket state was changed");
            return snapshot;
        }
    }

    private static void respond(DatagramSocket server, int address, int counterByte, boolean wrongAddress) throws Exception {
        DatagramPacket packet = new DatagramPacket(new byte[200], 200);
        server.receive(packet);
        byte[] request = packet.getData();
        byte[] oid = {43, 6, 1, 4, 1, (byte) 0x89, 0x60, 1, 2, 2, 44, 1, 1, 2, 1,
                '|', '|', 7, 0, (byte) 0x81, 0x17, 7, 'A', (byte) 0x81, 0x3e, (byte) 0x81, 0x20,
                (byte) address, 0};
        int oidStart = packet.getLength() - 2 - oid.length;
        require(request[13] == (byte) 0xa0 && request[15] == 2, "request is not a SNMP GET");
        require(request[oidStart - 2] == 6 && Arrays.equals(oid,
                Arrays.copyOfRange(request, oidStart, oidStart + oid.length)), "wrong counter OID");
        byte[] id = Arrays.copyOfRange(request, 17, 17 + request[16]);
        String payload = String.format(Locale.ROOT, "@BDC PS\r\nEE:%04X%02X;", wrongAddress ? 99 : address, counterByte);
        byte[] zero = tlv(2, new byte[]{0});
        byte[] variable = tlv(0x30, tlv(6, oid), tlv(4, payload.getBytes(StandardCharsets.US_ASCII)));
        byte[] message = tlv(0x30, zero, tlv(4, "public".getBytes(StandardCharsets.US_ASCII)),
                tlv(0xa2, tlv(2, id), zero, zero, tlv(0x30, variable)));
        server.send(new DatagramPacket(message, message.length, packet.getSocketAddress()));
    }

    private static byte[] tlv(int tag, byte[]... parts) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (byte[] part : parts) data.write(part, 0, part.length);
        require(data.size() < 128, "unexpected fixture length");
        ByteArrayOutputStream element = new ByteArrayOutputStream();
        element.write(tag);
        element.write(data.size());
        element.writeBytes(data.toByteArray());
        return element.toByteArray();
    }

    private static void print(String title, EpsonWasteInk.Pad pad) {
        System.out.printf(Locale.ROOT, "%s: count=%d, used=%.2f%%, remaining=%.2f%%%n", title, pad.count,
                pad.usedPercent(), pad.remainingPercent());
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
