package com.localprint.studio;

import android.graphics.Bitmap;
import android.graphics.RectF;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.DeflaterOutputStream;

/** Writes lossless raster tiles to PDF as they are produced, without retaining page bitmaps. */
final class PrintRasterPdf {
    private final OutputStream output;
    private final float width, height;
    private final List<Long> offsets = new ArrayList<>();
    private final List<Integer> pages = new ArrayList<>();
    private final StringBuilder resources = new StringBuilder();
    private final StringBuilder operations = new StringBuilder();
    private long position;
    private int imageNumber;

    PrintRasterPdf(OutputStream output, float width, float height) throws IOException {
        this.output = output;
        this.width = width;
        this.height = height;
        offsets.add(0L); // Object 0 is free.
        allocate(); // Catalog.
        allocate(); // Page tree.
        write("%PDF-1.4\n");
        byte[] binaryMarker = {'%', (byte) 0xe2, (byte) 0xe3, (byte) 0xcf, (byte) 0xd3, '\n'};
        output.write(binaryMarker);
        position += binaryMarker.length;
    }

    void beginPage() {
        resources.setLength(0);
        operations.setLength(0);
        imageNumber = 0;
    }

    void addTile(Bitmap bitmap, RectF placement, boolean color) throws IOException {
        int object = allocate();
        byte[] data = compress(bitmap, color);
        object(object);
        write("<< /Type /XObject /Subtype /Image /Width " + bitmap.getWidth()
                + " /Height " + bitmap.getHeight() + " /ColorSpace " + (color ? "/DeviceRGB" : "/DeviceGray")
                + " /BitsPerComponent 8 /Filter /FlateDecode /Length " + data.length + " >>\nstream\n");
        output.write(data);
        position += data.length;
        write("\nendstream\nendobj\n");

        String name = "/I" + (++imageNumber);
        resources.append(name).append(' ').append(object).append(" 0 R ");
        operations.append("q ").append(number(placement.width())).append(" 0 0 ")
                .append(number(placement.height())).append(' ').append(number(placement.left)).append(' ')
                .append(number(height - placement.bottom)).append(" cm ").append(name).append(" Do Q\n");
    }

    void endPage() throws IOException {
        int content = allocate();
        object(content);
        write("<< /Length " + operations.length() + " >>\nstream\n");
        write(operations.toString());
        write("endstream\nendobj\n");
        int page = allocate();
        pages.add(page);
        object(page);
        write("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + number(width) + " " + number(height)
                + "] /Contents " + content + " 0 R /Resources << /XObject << " + resources + ">> >> >>\nendobj\n");
    }

    void finish() throws IOException {
        object(1);
        write("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        object(2);
        write("<< /Type /Pages /Count " + pages.size() + " /Kids [");
        for (int page : pages) write(page + " 0 R ");
        write("] >>\nendobj\n");
        long xref = position;
        if (xref >= 10_000_000_000L) throw new IOException("打印文档过大，请减少页数或 DPI。");
        write("xref\n0 " + offsets.size() + "\n0000000000 65535 f \n");
        for (int i = 1; i < offsets.size(); i++) {
            String offset = Long.toString(offsets.get(i));
            write("0000000000".substring(offset.length()) + offset + " 00000 n \n");
        }
        write("trailer\n<< /Size " + offsets.size() + " /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n");
        output.flush();
    }

    private int allocate() {
        int id = offsets.size();
        offsets.add(0L);
        return id;
    }

    private void object(int id) throws IOException {
        offsets.set(id, position);
        write(id + " 0 obj\n");
    }

    private void write(String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        output.write(bytes);
        position += bytes.length;
    }

    private static String number(float value) {
        return String.format(Locale.ROOT, "%.5f", value);
    }

    private static byte[] compress(Bitmap bitmap, boolean color) throws IOException {
        int width = bitmap.getWidth();
        int[] pixels = new int[width];
        byte[] scanline = new byte[width * (color ? 3 : 1)];
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(buffer)) {
            for (int y = 0; y < bitmap.getHeight(); y++) {
                bitmap.getPixels(pixels, 0, width, 0, y, width, 1);
                int i = 0;
                for (int pixel : pixels) {
                    int red = pixel >>> 16 & 255;
                    int green = pixel >>> 8 & 255;
                    int blue = pixel & 255;
                    if (color) {
                        scanline[i++] = (byte) red;
                        scanline[i++] = (byte) green;
                        scanline[i++] = (byte) blue;
                    } else {
                        scanline[i++] = (byte) ((red * 54 + green * 183 + blue * 19 + 128) >> 8);
                    }
                }
                deflater.write(scanline);
            }
        }
        return buffer.toByteArray();
    }
}
