package com.localprint.studio;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Direct Epson ESC/I-2 flatbed scanning over the network. */
public final class EpsonDirectScan {
    // Wire interoperability reference: SANE epsonds-net.c and epsonds-cmd.c.
    // https://sources.debian.org/src/sane-backends/1.2.1-2/backend/
    private static final int SCAN_PORT = 1865;
    private static final int CONNECT_TIMEOUT_MS = 2_500;
    private static final int PROBE_TIMEOUT_MS = 6_000;
    private static final int SCAN_TIMEOUT_MS = 180_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int CONTROL_REPLY_BYTES = 64;
    private static final int MAX_CAPABILITY_BYTES = 16 * 1024;
    private static final int MAX_CHUNK_BYTES = 1024 * 1024;
    private static final int MAX_JPEG_BYTES = 30 * 1024 * 1024;
    private static final long MAX_PIXELS = 40_000_000;
    private static final int MAX_DPI = 600;
    private static final int DATA = 0x2000;
    private static final int LOCK = 0x2100;
    private static final int UNLOCK = 0x2101;
    private static final int DATA_REPLY = 0xa000;
    private static final int LOCK_REPLY = 0xa100;
    private static final int WELCOME = 0x8000;
    private static final byte ACK = 0x06;
    private static final Pattern FLATBED_AREA = Pattern.compile("#FB AREA([di][0-9]+?)([di][0-9]+)(?=#|$)");
    private static final Pattern RESOLUTION_LIST = Pattern.compile("#(?:FB RSMS|RSM|RSS)(LIST[^#]*|RANG[^#]*)");
    private static final Pattern RESOLUTION = Pattern.compile("d[0-9]{3}|i[0-9]{7}");
    private static final Pattern PRODUCT_NUMBER = Pattern.compile("#PRDh[0-9a-fA-F]{3}([^#]{1,80})");

    @FunctionalInterface
    public interface SocketConnector {
        Socket connect(String host, int port, int timeoutMillis) throws IOException;
    }

    public static final class Capabilities {
        public final String name;
        public final List<Integer> resolutions;
        private final int bedWidth;
        private final int bedHeight;

        private Capabilities(String name, List<Integer> resolutions, int bedWidth, int bedHeight) {
            this.name = name;
            this.resolutions = Collections.unmodifiableList(new ArrayList<>(resolutions));
            this.bedWidth = bedWidth;
            this.bedHeight = bedHeight;
        }
    }

    private final String host;
    private final SocketConnector connector;
    private Capabilities capabilities;

    public EpsonDirectScan(String host, SocketConnector connector) {
        if (host == null || host.trim().isEmpty()) throw new IllegalArgumentException("缺少爱普生扫描设备地址。");
        this.host = host;
        this.connector = connector == null ? EpsonDirectScan::connectDirect : connector;
    }

    /** Reads the advertised source, format and resolution without starting the scan motor. */
    public synchronized Capabilities probe() throws IOException {
        try (Session session = open(PROBE_TIMEOUT_MS)) {
            capabilities = readCapabilities(session);
            return capabilities;
        }
    }

    /** Scans the full flatbed at an advertised resolution and returns a single JPEG. */
    public synchronized byte[] scanFlatbed(int dpi) throws IOException {
        try (Session session = open(SCAN_TIMEOUT_MS)) {
            Capabilities available = capabilities;
            if (available == null) available = readCapabilities(session);
            if (!available.resolutions.contains(dpi)) throw new IOException("该设备不支持所选扫描分辨率。");
            int width = pixels(available.bedWidth, dpi) & ~7;
            int height = pixels(available.bedHeight, dpi);
            if (width < 8 || height < 1 || (long) width * height > MAX_PIXELS) {
                throw new IOException("扫描区域与分辨率超出限制。");
            }
            // One page, RGB24, JPEG, and a 64 KiB transfer buffer as advertised by L3150.
            String parameters = String.format(Locale.ROOT,
                    "#FB #COLC024#FMTJPG #JPGd090#GMMUG18#RSMd%03d#RSSd%03d"
                            + "#BSZi0065536#ACQi0000000i0000000i%07di%07d", dpi, dpi, width, height);
            Reply parameterReply = session.commandWhenReady("PARA", parameters.getBytes(StandardCharsets.US_ASCII));
            if (!parameterReply.tags.contains("#parOK")) throw new IOException("爱普生扫描器未接受扫描参数。");
            session.commandWhenReady("TRDT", null);
            session.scanning = true;
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream(64 * 1024);
            for (int chunk = 0; chunk < 4_096; chunk++) {
                Reply image = session.command("IMG ", null, MAX_CHUNK_BYTES);
                if (image.data.length > MAX_JPEG_BYTES - jpeg.size()) throw new IOException("扫描图像超过大小限制。");
                jpeg.write(image.data);
                if (image.tags.contains("#pen") || image.tags.contains("#lftd000")) {
                    session.scanning = false;
                    return validateJpeg(jpeg.toByteArray());
                }
                if (image.data.length == 0) pauseForImage();
            }
            throw new IOException("扫描结束前收到了过多数据块。");
        }
    }

    private static byte[] validateJpeg(byte[] image) throws IOException {
        if (image.length >= 4 && (image[0] & 255) == 0xff && (image[1] & 255) == 0xd8) {
            // L3150 aligns its last image block to 16 bytes. The bytes after EOI need not be zero.
            int earliest = Math.max(3, image.length - 16);
            for (int last = image.length - 1; last >= earliest; last--) {
                if ((image[last - 1] & 255) == 0xff && (image[last] & 255) == 0xd9) {
                    return last == image.length - 1 ? image : java.util.Arrays.copyOf(image, last + 1);
                }
            }
        }
        throw new IOException("爱普生扫描器未返回完整的 JPEG 图像。");
    }

    private static void pauseForImage() throws IOException {
        try {
            Thread.sleep(125);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消扫描。");
        }
    }

    private static Capabilities readCapabilities(Session session) throws IOException {
        Reply infoReply = session.command("INFO", null, MAX_CAPABILITY_BYTES);
        String info = infoReply.text();
        Matcher area = FLATBED_AREA.matcher(info);
        if (!area.find()) throw new IOException("该设备未公布平板扫描区域。");
        int width = parseNumber(area.group(1));
        int height = parseNumber(area.group(2));
        if (width < 100 || height < 100 || width > 2_000 || height > 2_000) {
            throw new IOException("爱普生扫描器返回的扫描区域无效。");
        }
        String capability = session.command("CAPA", null, MAX_CAPABILITY_BYTES).text();
        if (!capability.contains("#COLLISTC024") && !hasListItem(capability, "COL", "C024")) {
            throw new IOException("该设备未公布 24 位彩色扫描能力。");
        }
        if (!hasListItem(capability, "FMT", "JPG ")) throw new IOException("该设备不提供 JPEG 扫描格式。");
        List<Integer> resolutions = scanResolutions(capability, width, height);
        if (resolutions.isEmpty()) throw new IOException("该设备未公布应用支持的平板扫描分辨率。");
        Matcher product = PRODUCT_NUMBER.matcher(info);
        String name = product.find() ? product.group(1).trim() : "";
        if ("PID 1143".equalsIgnoreCase(name)) name = "L3150 Series";
        if (!name.matches("[\\p{Alnum} ._-]{1,64}")) name = "ESC/I-2 扫描仪";
        return new Capabilities(name.startsWith("Epson ") ? name : "Epson " + name, resolutions, width, height);
    }

    private static boolean hasListItem(String capabilities, String tag, String value) {
        String prefix = "#" + tag + "LIST";
        int start = capabilities.indexOf(prefix);
        if (start < 0) return false;
        start += prefix.length();
        int end = capabilities.indexOf('#', start);
        if (end < 0) end = capabilities.length();
        for (int pos = start; pos + 4 <= end; pos += 4) {
            if (capabilities.regionMatches(pos, value, 0, value.length())) return true;
        }
        return false;
    }

    private static List<Integer> scanResolutions(String capability, int width, int height) throws IOException {
        TreeSet<Integer> flatbed = new TreeSet<>();
        TreeSet<Integer> horizontal = new TreeSet<>();
        TreeSet<Integer> vertical = new TreeSet<>();
        Matcher lists = RESOLUTION_LIST.matcher(capability);
        while (lists.find()) {
            String option = lists.group();
            TreeSet<Integer> values = option.startsWith("#FB") ? flatbed
                    : option.startsWith("#RSM") ? horizontal : vertical;
            String specification = lists.group(1);
            Matcher item = RESOLUTION.matcher(specification);
            if (specification.startsWith("RANG")) {
                if (!item.find()) continue;
                int min = parseNumber(item.group());
                if (!item.find()) continue;
                int max = parseNumber(item.group());
                for (int dpi : new int[]{75, 100, 150, 200, 300, 400, 600}) {
                    if (dpi >= min && dpi <= max) values.add(dpi);
                }
            } else {
                while (item.find()) values.add(parseNumber(item.group()));
            }
        }
        boolean hasFlatbedList = !flatbed.isEmpty();
        TreeSet<Integer> result = hasFlatbedList ? flatbed : horizontal;
        result.removeIf(dpi -> dpi < 50 || dpi > MAX_DPI || (long) pixels(width, dpi) * pixels(height, dpi) > MAX_PIXELS);
        if (hasFlatbedList && !horizontal.isEmpty()) result.retainAll(horizontal);
        if (!vertical.isEmpty()) result.retainAll(vertical);
        return new ArrayList<>(result);
    }

    private static int pixels(int hundredthInches, int dpi) {
        return hundredthInches * dpi / 100;
    }

    private static int parseNumber(String value) throws IOException {
        if (!value.matches("d[0-9]{3}|i[0-9]{7}")) throw new IOException("扫描器返回的数字格式无效。");
        return Integer.parseInt(value.substring(1));
    }

    private Session open(int timeoutMillis) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        Socket socket = connector.connect(host, SCAN_PORT, CONNECT_TIMEOUT_MS);
        Session session = null;
        try {
            session = new Session(socket, deadline);
            session.start();
            return session;
        } catch (IOException | RuntimeException error) {
            if (session != null) session.close();
            else {
                try { socket.close(); } catch (IOException cleanupFailure) { error.addSuppressed(cleanupFailure); }
            }
            throw error;
        }
    }

    private static Socket connectDirect(String host, int port, int timeoutMillis) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            return socket;
        } catch (IOException | RuntimeException error) {
            try { socket.close(); } catch (IOException cleanupFailure) { error.addSuppressed(cleanupFailure); }
            throw error;
        }
    }

    private static final class ScannerBusy extends IOException {
        ScannerBusy() { super("扫描器正忙，请稍后重试。"); }
    }

    private static final class Reply {
        final String tags;
        final byte[] data;

        Reply(String tags, byte[] data) {
            this.tags = tags;
            this.data = data;
        }

        String text() {
            return tags + new String(data, StandardCharsets.US_ASCII);
        }
    }

    private static final class Session implements AutoCloseable {
        private final Socket socket;
        private final DataInputStream input;
        private final DataOutputStream output;
        private long deadline;
        private boolean locked;
        private boolean inControl;
        private boolean scanning;

        Session(Socket socket, long deadline) throws IOException {
            this.socket = socket;
            this.deadline = deadline;
            socket.setTcpNoDelay(true);
            input = new DataInputStream(socket.getInputStream());
            output = new DataOutputStream(socket.getOutputStream());
        }

        void start() throws IOException {
            receive(WELCOME, 5);
            send(LOCK, new byte[]{1, (byte) 0xa0, 4, 0, 0, 1, 0x2c}, 0);
            if (receive(LOCK_REPLY, 1)[0] != ACK) throw new IOException("扫描器正忙，无法取得扫描会话。");
            locked = true;
            send(DATA, new byte[]{0x1c, 'X'}, 1);
            if (receive(DATA_REPLY, 1)[0] != ACK) throw new IOException("该设备无法进入 ESC/I-2 扫描模式。");
            inControl = true;
        }

        Reply commandWhenReady(String name, byte[] data) throws IOException {
            long waitUntil = Math.min(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(12));
            while (true) {
                try {
                    return command(name, data, MAX_CAPABILITY_BYTES);
                } catch (ScannerBusy busy) {
                    if (System.nanoTime() >= waitUntil) throw busy;
                    pauseForImage();
                }
            }
        }

        Reply command(String name, byte[] data, int maximum) throws IOException {
            String command = String.format(Locale.ROOT, "%sx%07x", name, data == null ? 0 : data.length);
            send(DATA, command.getBytes(StandardCharsets.US_ASCII), data == null ? CONTROL_REPLY_BYTES : 0);
            if (data != null) {
                receive(DATA_REPLY, 0);
                send(DATA, data, CONTROL_REPLY_BYTES);
            }
            String header = new String(receive(DATA_REPLY, CONTROL_REPLY_BYTES), StandardCharsets.US_ASCII);
            if (!header.startsWith(name + "x")) throw new IOException("扫描器拒绝了命令 " + name.trim() + "。");
            String tags = header.substring(12);
            if (tags.contains("#err") || tags.contains("#atnCAN ")) throw new IOException("扫描器报告错误或已取消扫描。");
            String hex = header.substring(5, 12);
            if (!hex.matches("[0-9a-fA-F]{7}")) throw new IOException("扫描器返回的长度字段无效。");
            int length = Integer.parseInt(hex, 16);
            if (length > maximum) throw new IOException("扫描器返回的数据块超过大小限制。");
            byte[] response = new byte[0];
            if (length != 0) {
                send(DATA, new byte[0], length);
                response = receive(DATA_REPLY, length);
            }
            if (tags.contains("#nrdBUSY") && !"IMG ".equals(name)) throw new ScannerBusy();
            return new Reply(tags, response);
        }

        private void send(int type, byte[] data, int expected) throws IOException {
            remaining();
            output.writeByte('I');
            output.writeByte('S');
            output.writeShort(type);
            output.writeShort(12);
            output.writeInt(data.length + (type == DATA ? 8 : 0));
            output.writeShort(0);
            if (type == DATA) {
                output.writeInt(data.length);
                output.writeInt(expected);
            }
            output.write(data);
            output.flush();
        }

        private byte[] receive(int type, int expected) throws IOException {
            byte[] header = new byte[12];
            readAll(header);
            int receivedType = ((header[2] & 255) << 8) | (header[3] & 255);
            int length = ((header[6] & 255) << 24) | ((header[7] & 255) << 16)
                    | ((header[8] & 255) << 8) | (header[9] & 255);
            if (header[0] != 'I' || header[1] != 'S' || (header[5] & 255) != 12
                    || receivedType != type || length != expected) {
                throw new IOException("扫描器返回的网络数据帧不符合预期。");
            }
            byte[] body = new byte[length];
            readAll(body);
            return body;
        }

        private void readAll(byte[] destination) throws IOException {
            int read = 0;
            while (read < destination.length) {
                socket.setSoTimeout(remaining());
                int n = input.read(destination, read, destination.length - read);
                if (n < 0) throw new EOFException("扫描器提前关闭了连接。");
                read += n;
            }
        }

        private int remaining() throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消扫描。");
            long millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (millis <= 0) throw new SocketTimeoutException("读取爱普生扫描器超时。");
            return (int) Math.min(millis, READ_TIMEOUT_MS);
        }

        @Override public void close() {
            boolean interrupted = Thread.interrupted();
            try {
                // Always release the device even if a scan timed out or the caller was interrupted.
                deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(800);
                if (inControl && scanning) {
                    try { command("CAN ", null, MAX_CAPABILITY_BYTES); } catch (IOException ignored) { }
                }
                if (inControl) {
                    try { command("FIN ", null, MAX_CAPABILITY_BYTES); } catch (IOException ignored) { }
                }
                if (locked) {
                    deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
                    try {
                        send(UNLOCK, new byte[0], 0);
                        receive(0xa101, 0);
                    } catch (IOException ignored) { }
                }
                try { socket.close(); } catch (IOException ignored) { }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
