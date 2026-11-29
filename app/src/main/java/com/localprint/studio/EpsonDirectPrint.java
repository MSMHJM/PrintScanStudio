package com.localprint.studio;

import java.io.BufferedInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import android.os.CancellationSignal;

/** Bordered ESC/P-R output for L3150 using the Epson ESC/P-R 1.8.8 wire format. */
final class EpsonDirectPrint implements RasterPageWriter {
    static final int DPI = 360;
    private static final int MARGIN = 42; // L3150 PPD bordered imageable area (8.4 pt).
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "escpr-upload-timeout");
        thread.setDaemon(true);
        return thread;
    });
    private final DataOutputStream out;
    private final int width, height, printableWidth, printableHeight, totalPages;
    private final byte[] rgb, compressed;
    private int row, page;
    private boolean printed, pageOpen;

    static boolean supports(PrintMedia media) {
        return media == PrintMedia.A4 || media == PrintMedia.LETTER || media.photo;
    }

    EpsonDirectPrint(OutputStream destination, PrintMedia media, boolean color, int totalPages) throws IOException {
        if (!supports(media)) throw new IOException("L3150 直连打印不支持所选纸张。");
        this.totalPages = totalPages;
        out = new DataOutputStream(destination);
        width = media.pixelsWide(DPI);
        height = media.pixelsHigh(DPI);
        printableWidth = width - 2 * MARGIN;
        printableHeight = height - 2 * MARGIN;
        rgb = new byte[printableWidth * 3];
        compressed = new byte[rgb.length];

        out.write(new byte[]{0, 0, 0, 27, 1});
        ascii("@EJL 1284.4\n@EJL     \n");
        reset();
        enter("REMOTE1");
        remote("JS", new byte[4]);
        remote("PP", new byte[]{0, 1, 0}); // Rear feed.
        exitRemote();
        enter("ESCPR");
        // ESC/P-R 1.8.8 uses EPS_MTID_LCPP (0x34) for Photo Paper Glossy.
        command('q', "setq", new byte[]{(byte) (media.photo ? 0x34 : 0), 1, (byte) (color ? 0 : 1),
                0, 0, 0, 0, 0, 0});
        command('q', "seti", new byte[10]);
        ByteBuffer geometry = ByteBuffer.allocate(22);
        geometry.putInt(width).putInt(height).putShort((short) MARGIN).putShort((short) MARGIN)
                .putInt(printableWidth).putInt(printableHeight).put((byte) 0).put((byte) 0);
        command('j', "setj", geometry.array());
    }

    @Override public void beginPage() throws IOException {
        if (pageOpen || page >= totalPages) throw invalidPage();
        command('p', "sttp", new byte[0]);
        row = 0;
        pageOpen = true;
        printed = false;
    }

    @Override public void writeBand(int[] pixels, int rows) throws IOException {
        if (!pageOpen || rows < 1 || rows > height - row || pixels.length / width < rows) throw invalidPage();
        for (int n = 0; n < rows; n++, row++) {
            if (row < MARGIN || row >= height - MARGIN) continue;
            int start = n * width + MARGIN;
            boolean blank = true;
            for (int i = start; i < start + printableWidth; i++) {
                if ((pixels[i] & 0xffffff) != 0xffffff) {
                    blank = false;
                    break;
                }
            }
            if (blank) continue;
            RasterOutput.convert(pixels, start, printableWidth, RasterOutput.Pixels.RGB, rgb);
            writeRow(row - MARGIN);
            printed = true;
        }
    }

    @Override public void endPage() throws IOException {
        if (!pageOpen || row != height) throw invalidPage();
        if (!printed) {
            java.util.Arrays.fill(rgb, (byte) 0xff);
            writeRow(0);
        }
        page++;
        command('p', "endp", new byte[]{(byte) (page == totalPages ? 0 : 1)});
        pageOpen = false;
    }

    @Override public void finish() throws IOException {
        if (pageOpen || page != totalPages) throw invalidPage();
        command('j', "endj", new byte[0]);
        reset();
        enter("REMOTE1");
        remote("JE", new byte[]{0});
        exitRemote();
        out.flush();
    }

    private void writeRow(int y) throws IOException {
        int size = packRgb();
        boolean useRle = size < rgb.length;
        if (!useRle) size = rgb.length;
        header('d', "dsnd", 7 + size);
        out.writeShort(0); // Left offset relative to the imageable area.
        out.writeShort(y);
        out.writeByte(useRle ? 1 : 0);
        out.writeShort(size);
        out.write(useRle ? compressed : rgb, 0, size);
    }

    private int packRgb() {
        int output = 0;
        for (int i = 0; i < printableWidth; ) {
            int end = i + 1;
            if (end < printableWidth && same(i, end)) {
                while (end < printableWidth && end - i < 128 && same(i, end)) end++;
                if (output + 4 >= rgb.length) return rgb.length;
                compressed[output++] = (byte) (257 - (end - i));
                System.arraycopy(rgb, i * 3, compressed, output, 3);
                output += 3;
            } else {
                while (end < printableWidth && end - i < 128
                        && (end + 1 == printableWidth || !same(end, end + 1))) end++;
                int bytes = (end - i) * 3;
                if (output + 1 + bytes >= rgb.length) return rgb.length;
                compressed[output++] = (byte) (end - i - 1);
                System.arraycopy(rgb, i * 3, compressed, output, bytes);
                output += bytes;
            }
            i = end;
        }
        return output;
    }

    private boolean same(int i, int j) {
        i *= 3;
        j *= 3;
        return rgb[i] == rgb[j] && rgb[i + 1] == rgb[j + 1] && rgb[i + 2] == rgb[j + 2];
    }

    private void reset() throws IOException { out.write(new byte[]{27, '@'}); }

    private void enter(String mode) throws IOException {
        out.write(new byte[]{27, '(', 'R', (byte) (mode.length() + 1), 0, 0});
        ascii(mode);
    }

    private void exitRemote() throws IOException { out.write(new byte[]{27, 0, 0, 0}); }

    private void remote(String name, byte[] payload) throws IOException {
        ascii(name);
        out.writeByte(payload.length);
        out.writeByte(0);
        out.write(payload);
    }

    private void command(char group, String name, byte[] payload) throws IOException {
        header(group, name, payload.length);
        out.write(payload);
    }

    private void header(char group, String name, int length) throws IOException {
        out.writeByte(27);
        out.writeByte(group);
        out.writeInt(Integer.reverseBytes(length));
        ascii(name);
    }

    private void ascii(String value) throws IOException { out.write(value.getBytes(StandardCharsets.US_ASCII)); }

    private static IOException invalidPage() { return new IOException("ESC/P-R 打印页面数据不完整。"); }

    interface Connector { Socket connect() throws IOException; }

    static void send(File document, Connector connector, CancellationSignal cancelled) throws IOException {
        cancelled.throwIfCanceled();
        boolean started = false;
        try (InputStreamWithLength input = new InputStreamWithLength(document); Socket socket = connector.connect()) {
            if (input.remaining == 0) throw new IOException("找不到待打印的 ESC/P-R 文件。");
            ScheduledFuture<?> timeout = WATCHDOG.schedule(() -> close(socket), 120, TimeUnit.SECONDS);
            cancelled.setOnCancelListener(() -> close(socket));
            try {
                OutputStream output = socket.getOutputStream();
                byte[] buffer = new byte[32 * 1024];
                while (input.remaining > 0) {
                    cancelled.throwIfCanceled();
                    int read = input.read(buffer);
                    started = true;
                    output.write(buffer, 0, read);
                }
                output.flush();
                socket.shutdownOutput();
            } finally {
                cancelled.setOnCancelListener(null);
                timeout.cancel(false);
            }
        } catch (IOException error) {
            if (started) throw new IppDirectPrint.SubmissionUncertainException(error);
            throw error;
        } catch (android.os.OperationCanceledException error) {
            if (started) throw new IppDirectPrint.SubmissionUncertainException(new IOException(error));
            throw error;
        }
    }

    private static void close(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    private static final class InputStreamWithLength extends BufferedInputStream {
        long remaining;

        InputStreamWithLength(File file) throws IOException {
            super(new FileInputStream(file));
            remaining = file.length();
        }

        @Override public int read(byte[] buffer) throws IOException {
            int count = super.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) throw new IOException("待打印文件在发送期间被修改。");
            remaining -= count;
            return count;
        }
    }
}
