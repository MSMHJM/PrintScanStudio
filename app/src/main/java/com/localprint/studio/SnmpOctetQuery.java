package com.localprint.studio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Reads one OCTET STRING through SNMPv1 GET at a known printer address. */
final class SnmpOctetQuery {
    static final int PORT = 161;
    private static final int WAIT_MS = 750;
    private static final int MAX_REPLIES_PER_REQUEST = 16;
    private static final int MAX_PACKET_BYTES = 1536;
    private static final int MAX_VALUE_BYTES = 1024;
    private static final int SEQUENCE = 0x30;
    private static final int INTEGER = 0x02;
    private static final int OCTETS = 0x04;
    private static final int NULL = 0x05;
    private static final int OID = 0x06;
    private static final int GET_REQUEST = 0xa0;
    private static final int GET_RESPONSE = 0xa2;

    private SnmpOctetQuery() { }

    static byte[] read(InetAddress address, int port, DatagramSocket socket, byte[] encodedOid,
                       byte[]... communities) throws IOException {
        Objects.requireNonNull(address, "address");
        Objects.requireNonNull(socket, "socket");
        byte[] target = address.getAddress();
        if (address.isAnyLocalAddress() || address.isMulticastAddress()
                || target.length == 4 && (target[0] & 0xff) >= 224) {
            throw new IllegalArgumentException("SNMP requires a unicast printer address");
        }
        if (socket.isConnected() && (!address.equals(socket.getInetAddress()) || port != socket.getPort())) {
            throw new IllegalArgumentException("Socket is connected to a different destination");
        }

        int originalTimeout = socket.getSoTimeout();
        DatagramPacket reply = new DatagramPacket(new byte[MAX_PACKET_BYTES + 1], MAX_PACKET_BYTES + 1);
        try {
            for (byte[] community : communities) {
                checkInterrupted();
                int requestId = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
                byte[] request = request(requestId, community, encodedOid);
                socket.send(new DatagramPacket(request, request.length, address, port));
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
                for (int packetCount = 0; packetCount < MAX_REPLIES_PER_REQUEST; packetCount++) {
                    checkInterrupted();
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) break;
                    socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                    reply.setLength(reply.getData().length);
                    try {
                        socket.receive(reply);
                    } catch (SocketTimeoutException timedOut) {
                        break;
                    }
                    if (!address.equals(reply.getAddress()) || reply.getPort() != port
                            || reply.getLength() > MAX_PACKET_BYTES) continue;
                    try {
                        byte[] value = responseValue(reply, requestId, community, encodedOid);
                        if (value != null) return value;
                        break;
                    } catch (InvalidResponse ignored) {
                        // Keep the deadline while waiting for the matching response.
                    }
                }
            }
            return null;
        } finally {
            if (!socket.isClosed()) socket.setSoTimeout(originalTimeout);
        }
    }

    static byte[] encodeOid(int first, int second, int... components) {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream(components.length + 1);
        writeOidComponent(encoded, 40 * first + second);
        for (int component : components) writeOidComponent(encoded, component);
        return encoded.toByteArray();
    }

    private static void writeOidComponent(ByteArrayOutputStream out, int component) {
        for (int shift = 28; shift > 0; shift -= 7) {
            int shifted = component >>> shift;
            if (shifted != 0) out.write(0x80 | (shifted & 0x7f));
        }
        out.write(component & 0x7f);
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("SNMP probe interrupted");
    }

    private static byte[] request(int requestId, byte[] community, byte[] encodedOid) {
        byte[] zero = element(INTEGER, new byte[]{0});
        byte[] binding = element(SEQUENCE, element(OID, encodedOid), element(NULL));
        byte[] id = ByteBuffer.allocate(4).putInt(requestId).array();
        int start = 0;
        while (start < id.length - 1 && id[start] == 0 && id[start + 1] >= 0) start++;
        byte[] pdu = element(GET_REQUEST, element(INTEGER, Arrays.copyOfRange(id, start, id.length)),
                zero, zero, element(SEQUENCE, binding));
        return element(SEQUENCE, zero, element(OCTETS, community), pdu);
    }

    private static byte[] element(int tag, byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        if (length >= 128) throw new IllegalArgumentException("SNMP request component too long");
        ByteArrayOutputStream out = new ByteArrayOutputStream(length + 2);
        out.write(tag);
        out.write(length);
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    private static byte[] responseValue(DatagramPacket packet, int requestId, byte[] community,
                                        byte[] encodedOid) throws InvalidResponse {
        Ber root = new Ber(packet.getData(), packet.getOffset(), packet.getLength());
        Ber message = root.read(SEQUENCE);
        root.requireEnd();
        if (message.readInteger() != 0 || !message.read(OCTETS).matches(community)) throw new InvalidResponse();
        Ber pdu = message.read(GET_RESPONSE);
        message.requireEnd();
        if (pdu.readInteger() != requestId) throw new InvalidResponse();
        int status = pdu.readInteger();
        int index = pdu.readInteger();
        Ber bindings = pdu.read(SEQUENCE);
        pdu.requireEnd();
        if (status != 0) return null;
        if (index != 0) throw new InvalidResponse();
        Ber binding = bindings.read(SEQUENCE);
        bindings.requireEnd();
        if (!binding.read(OID).matches(encodedOid)) throw new InvalidResponse();
        Ber value = binding.read(OCTETS);
        binding.requireEnd();
        int length = value.end - value.position;
        if (length > MAX_VALUE_BYTES) throw new InvalidResponse();
        return length == 0 ? null : Arrays.copyOfRange(value.bytes, value.position, value.end);
    }

    private static final class Ber {
        final byte[] bytes;
        final int end;
        int position;

        Ber(byte[] bytes, int start, int length) {
            this.bytes = bytes;
            position = start;
            end = start + length;
        }

        Ber read(int expectedTag) throws InvalidResponse {
            if (readByte() != expectedTag) throw new InvalidResponse();
            int length = readByte();
            if (length >= 128) {
                int count = length & 0x7f;
                if (count == 0 || count > 2) throw new InvalidResponse();
                length = 0;
                for (int i = 0; i < count; i++) length = (length << 8) | readByte();
            }
            if (length > end - position) throw new InvalidResponse();
            Ber part = new Ber(bytes, position, length);
            position += length;
            return part;
        }

        boolean matches(byte[] expected) {
            if (end - position != expected.length) return false;
            for (int i = 0; i < expected.length; i++) {
                if (bytes[position + i] != expected[i]) return false;
            }
            return true;
        }

        int readInteger() throws InvalidResponse {
            Ber part = read(INTEGER);
            int length = part.end - part.position;
            if (length < 1 || length > 4) throw new InvalidResponse();
            int value = (byte) part.readByte();
            while (part.position < part.end) value = (value << 8) | part.readByte();
            return value;
        }

        int readByte() throws InvalidResponse {
            if (position == end) throw new InvalidResponse();
            return bytes[position++] & 0xff;
        }

        void requireEnd() throws InvalidResponse {
            if (position != end) throw new InvalidResponse();
        }
    }

    private static final class InvalidResponse extends Exception { }
}
