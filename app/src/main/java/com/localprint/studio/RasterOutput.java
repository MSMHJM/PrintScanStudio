package com.localprint.studio;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Encodes PWG 5102.4 and Apple Raster headers and their shared row compression. */
final class RasterOutput implements RasterPageWriter {
    enum Pixels {
        RGB(24, 3, 19), GRAY(8, 1, 18), BLACK8(8, 1, 3), BLACK1(1, 1, 3);

        final int bits;
        final int components;
        final int pwgColorSpace;

        Pixels(int bits, int components, int pwgColorSpace) {
            this.bits = bits;
            this.components = components;
            this.pwgColorSpace = pwgColorSpace;
        }
    }

    private final DataOutputStream out;
    private final PrintMedia media;
    private final Pixels pixels;
    private final boolean apple;
    private final int dpi, width, height, pageCount;
    private byte[] pending;
    private byte[] row;
    private int repetitions, rows, pages;

    RasterOutput(OutputStream output, PrintMedia media, int dpi, Pixels pixels, boolean apple, int pageCount)
            throws IOException {
        if (dpi < 1 || dpi > 1200 || pageCount < 1 || apple && pixels != Pixels.GRAY && pixels != Pixels.RGB) {
            throw new IOException("打印机栅格参数无效。");
        }
        this.out = new DataOutputStream(output);
        this.media = media;
        this.pixels = pixels;
        this.apple = apple;
        this.dpi = dpi;
        width = media.pixelsWide(dpi);
        height = media.pixelsHigh(dpi);
        this.pageCount = pageCount;
        row = new byte[(width * pixels.bits + 7) / 8];
        pending = new byte[row.length];
        if (apple) {
            out.write(new byte[]{'U', 'N', 'I', 'R', 'A', 'S', 'T', 0});
            out.writeInt(pageCount);
        } else {
            out.writeInt(0x52615332); // RaS2 in network byte order.
        }
    }

    @Override public void beginPage() throws IOException {
        if (rows != 0 || repetitions != 0 || pages >= pageCount) throw invalidPage();
        if (apple) {
            ByteBuffer header = ByteBuffer.allocate(32);
            header.put(0, (byte) pixels.bits);
            header.put(1, (byte) (pixels == Pixels.RGB ? 1 : 0));
            header.put(2, (byte) 1); // Simplex.
            header.putInt(12, width);
            header.putInt(16, height);
            header.putInt(20, dpi);
            out.write(header.array());
        } else {
            ByteBuffer header = ByteBuffer.allocate(1796);
            putString(header, 0, "PwgRaster");
            header.putInt(276, dpi).putInt(280, dpi);
            header.putInt(352, (int) Math.floor(media.pointsWide()));
            header.putInt(356, (int) Math.floor(media.pointsHigh()));
            header.putInt(372, width).putInt(376, height);
            header.putInt(384, pixels.bits / pixels.components).putInt(388, pixels.bits);
            header.putInt(392, row.length).putInt(400, pixels.pwgColorSpace).putInt(420, pixels.components);
            header.putInt(452, pageCount); // TotalPageCount (output document pages).
            header.putInt(456, 1).putInt(460, 1); // Front side feed transforms.
            header.putInt(472, width).putInt(476, height); // Full image box, in pixels.
            header.putInt(480, 0xffffff); // AlternatePrimary white.
            putString(header, 1732, media.keyword);
            out.write(header.array());
        }
    }

    @Override public void writeBand(int[] argb, int count) throws IOException {
        if (count < 1 || count > height - rows || argb.length / width < count) throw invalidPage();
        for (int y = 0; y < count; y++) {
            convert(argb, y * width, width, pixels, row);
            if (repetitions > 0 && (repetitions == 256 || !Arrays.equals(pending, row))) flushRow();
            if (repetitions == 0) {
                byte[] swap = pending;
                pending = row;
                row = swap;
            }
            repetitions++;
        }
        rows += count;
    }

    @Override public void endPage() throws IOException {
        if (rows != height) throw invalidPage();
        flushRow();
        rows = 0;
        pages++;
    }

    @Override public void finish() throws IOException {
        if (pages != pageCount || rows != 0) throw invalidPage();
        out.flush();
    }

    private void flushRow() throws IOException {
        out.writeByte(repetitions - 1);
        writeRuns(out, pending, pixels == Pixels.RGB ? 3 : 1);
        repetitions = 0;
    }

    private static void putString(ByteBuffer header, int offset, String value) {
        header.position(offset);
        header.put(value.getBytes(StandardCharsets.US_ASCII));
    }

    static void convert(int[] argb, int offset, int width, Pixels mode, byte[] output) {
        if (mode == Pixels.BLACK1) Arrays.fill(output, (byte) 0);
        int target = 0;
        for (int x = 0; x < width; x++) {
            int color = argb[offset + x];
            if (mode == Pixels.RGB) {
                output[target++] = (byte) (color >>> 16);
                output[target++] = (byte) (color >>> 8);
                output[target++] = (byte) color;
                continue;
            }
            int gray = luma(color);
            if (mode == Pixels.BLACK1) {
                if (gray < 128) output[x / 8] |= (byte) (0x80 >>> (x % 8));
            } else {
                output[target++] = (byte) (mode == Pixels.BLACK8 ? 255 - gray : gray);
            }
        }
    }

    static int luma(int argb) {
        int red = argb >>> 16 & 255;
        int green = argb >>> 8 & 255;
        int blue = argb & 255;
        return (red * 54 + green * 183 + blue * 19 + 128) >> 8;
    }

    private static void writeRuns(OutputStream out, byte[] bytes, int step) throws IOException {
        for (int first = 0; first < bytes.length; ) {
            int next = first + step;
            if (next == bytes.length || samePixel(bytes, first, next, step)) {
                while (next < bytes.length && (next - first) / step < 128 && samePixel(bytes, first, next, step)) {
                    next += step;
                }
                out.write((next - first) / step - 1);
                out.write(bytes, first, step);
            } else {
                while (next < bytes.length && (next - first) / step < 128
                        && (next + step == bytes.length || !samePixel(bytes, next, next + step, step))) {
                    next += step;
                }
                int count = (next - first) / step;
                out.write(count == 1 ? 0 : 257 - count);
                out.write(bytes, first, next - first);
            }
            first = next;
        }
    }

    private static boolean samePixel(byte[] bytes, int a, int b, int size) {
        for (int i = 0; i < size; i++) {
            if (bytes[a + i] != bytes[b + i]) return false;
        }
        return true;
    }

    private static IOException invalidPage() { return new IOException("打印页面的栅格数据不完整。"); }
}
