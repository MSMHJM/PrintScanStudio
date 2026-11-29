package com.localprint.studio;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Queries an HP IEEE 1284 device ID at a single known address. */
public final class HpDeviceProbe {
    // Protocol references: HP Development Company, LP, HPLIP 3.22.10, io/hpmud.
    // jd.c device_id selects the OID and legacy fallback. pml.c GetSnmp uses SNMPv1.
    // hpmudi.h lists the default communities. hpmud.c is_hp lists the manufacturer aliases.
    // https://sources.debian.org/src/hplip/3.22.10%2Bdfsg0-2/io/hpmud/
    private static final byte[][] COMMUNITIES = {
            "public".getBytes(StandardCharsets.US_ASCII),
            "public.1".getBytes(StandardCharsets.US_ASCII)
    };
    private static final byte[] DEVICE_ID_OID = SnmpOctetQuery.encodeOid(1, 3, 6, 1, 4, 1, 11, 2, 3, 9, 1, 1, 7, 0);

    private HpDeviceProbe() { }

    public static final class Result {
        public final String manufacturer;
        /** The nonblank model reported by the printer. */
        public final String model;
        /** The complete device ID, which may include a serial number. */
        public final String deviceId;

        private Result(String manufacturer, String model, String deviceId) {
            this.manufacturer = manufacturer;
            this.model = model;
            this.deviceId = deviceId;
        }
    }

    /** Returns the device's reported HP identity, or null when none is available. */
    public static Result probe(InetAddress address, DatagramSocket socket) throws IOException {
        return probe(address, SnmpOctetQuery.PORT, socket);
    }

    // Accepts a loopback fixture's ephemeral port. Production always uses UDP 161.
    static Result probe(InetAddress address, int port, DatagramSocket socket) throws IOException {
        byte[] value = SnmpOctetQuery.read(address, port, socket, DEVICE_ID_OID, COMMUNITIES);
        return value == null ? null : parseDeviceId(value);
    }

    private static Result parseDeviceId(byte[] value) {
        int start = 0;
        int end = value.length;
        if (end >= 2) {
            int declared = ((value[0] & 0xff) << 8) | (value[1] & 0xff);
            if (declared == end || declared == end - 2) start = 2;
        }
        while (end > start && value[end - 1] == 0) end--;
        final String deviceId;
        try {
            deviceId = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value, start, end - start)).toString();
        } catch (CharacterCodingException invalid) {
            return null;
        }
        String manufacturer = "";
        String model = "";
        for (String field : deviceId.split(";")) {
            int separator = field.indexOf(':');
            if (separator < 0) continue;
            String key = field.substring(0, separator).trim().toUpperCase(Locale.ROOT);
            String text = field.substring(separator + 1).trim();
            if (key.equals("MFG") || key.equals("MANUFACTURER")) {
                if (!isHpManufacturer(text)) return null;
                if (manufacturer.isEmpty()) manufacturer = text;
            } else if ((key.equals("MDL") || key.equals("MODEL")) && model.isEmpty() && safeLabel(text)) {
                model = text;
            }
        }
        return manufacturer.isEmpty() || model.isEmpty() ? null : new Result(manufacturer, model, deviceId);
    }

    private static boolean isHpManufacturer(String manufacturer) {
        switch (manufacturer.toUpperCase(Locale.ROOT)) {
            case "HP":
            case "HP INC":
            case "HP INC.":
            case "HP DEVELOPMENT COMPANY":
            case "HP DEVELOPMENT COMPANY, LP":
            case "HEWLETT-PACKARD":
            case "HEWLETT-PACKARD COMPANY":
            case "HEWLETT PACKARD":
            case "HEWLETT PACKARD COMPANY":
            case "APOLLO":
                return true;
            default:
                return false;
        }
    }

    private static boolean safeLabel(String label) {
        if (label.length() > 160) return false;
        for (int i = 0; i < label.length(); i++) {
            char character = label.charAt(i);
            if (Character.isISOControl(character) || Character.getType(character) == Character.FORMAT) return false;
        }
        return true;
    }
}
