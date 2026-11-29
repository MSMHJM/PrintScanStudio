package com.localprint.studio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.DeflaterOutputStream;

/** Writes simplex PCLm 1.0 with lossless full-width strips and an ordinary PDF cross-reference table. */
final class PclmOutput implements RasterPageWriter {
    private final OutputStream out;
    private final int width, height, dpi, stripRows, pageCount;
    private final RasterOutput.Pixels mode;
    private final byte[] row;
    private final List<Long> offsets = new ArrayList<>();
    private final List<Integer> pages = new ArrayList<>();
    private long position;
    private int top;
    private boolean started;

    PclmOutput(OutputStream out, PrintMedia media, int dpi, int stripRows, boolean color, int pageCount)
            throws IOException {
        if (dpi < 1 || dpi > 1200 || stripRows < 1 || stripRows > 256 || pageCount < 1) throw invalidPage();
        this.out = out;
        this.dpi = dpi;
        this.stripRows = stripRows;
        this.pageCount = pageCount;
        mode = color ? RasterOutput.Pixels.RGB : RasterOutput.Pixels.GRAY;
        width = media.pixelsWide(dpi);
        height = media.pixelsHigh(dpi);
        row = new byte[width * mode.components];
        offsets.add(0L); // Free object.
        offsets.add(0L); // Catalog.
        offsets.add(0L); // Pages tree.
        text("%PDF-1.7\n%PCLm 1.0\n");
    }

    @Override public void beginPage() throws IOException {
        if (started || pages.size() >= pageCount) throw invalidPage();
        int page = offsets.size();
        pages.add(page);
        int strips = (height + stripRows - 1) / stripRows;
        StringBuilder resources = new StringBuilder("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ");
        resources.append(width * 72 / dpi).append(' ').append(height * 72 / dpi)
                .append("] /Contents [").append(page + 1).append(" 0 R] /Resources << /XObject <<\n");
        String scale = String.format(Locale.ROOT, "%.10f", 72.0 / dpi);
        StringBuilder commands = new StringBuilder("q\n").append(scale).append(" 0 0 ")
                .append(scale).append(" 0 0 cm\n");
        for (int i = 0; i < strips; i++) {
            int rows = Math.min(stripRows, height - i * stripRows);
            int bottom = height - i * stripRows - rows;
            resources.append("/Image").append(i).append(' ').append(page + 2 + i * 2).append(" 0 R\n");
            commands.append("/P <</MCID 0>> BDC q\n").append(width).append(" 0 0 ").append(rows)
                    .append(" 0 ").append(bottom).append(" cm\n/Image").append(i).append(" Do Q EMC\n");
        }
        commands.append("Q\n");
        object(page);
        text(resources.append(">> >> >>\nendobj\n").toString());
        stream("", commands.toString().getBytes(StandardCharsets.US_ASCII));
        top = 0;
        started = true;
    }

    @Override public void writeBand(int[] pixels, int rows) throws IOException {
        if (!started || rows < 1 || rows != Math.min(stripRows, height - top) || pixels.length / width < rows) {
            throw invalidPage();
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DeflaterOutputStream compressed = new DeflaterOutputStream(buffer)) {
            for (int y = 0; y < rows; y++) {
                RasterOutput.convert(pixels, y * width, width, mode, row);
                compressed.write(row);
            }
        }
        stream("/Type /XObject /Subtype /Image /Name /ColorStrip /Width " + width
                + " /Height " + rows + " /ColorSpace " + (mode == RasterOutput.Pixels.RGB ? "/DeviceRGB" : "/DeviceGray")
                + " /BitsPerComponent 8 /Filter /FlateDecode ", buffer.toByteArray());
        // PCLm places a strip transformation stream after each image stream.
        stream("", "q /Image Do Q\n".getBytes(StandardCharsets.US_ASCII));
        top += rows;
    }

    @Override public void endPage() throws IOException {
        if (!started || top != height) throw invalidPage();
        started = false;
    }

    @Override public void finish() throws IOException {
        if (started || pages.size() != pageCount) throw invalidPage();
        object(1);
        text("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        object(2);
        text("<< /Type /Pages /Count " + pages.size() + " /Kids [");
        for (int page : pages) text(page + " 0 R ");
        text("] >>\nendobj\n");
        long xref = position;
        text("xref\n0 " + offsets.size() + "\n0000000000 65535 f \n");
        for (int i = 1; i < offsets.size(); i++) {
            String offset = Long.toString(offsets.get(i));
            if (offset.length() > 10) throw new IOException("PCLm 文档过大。");
            text("0000000000".substring(offset.length()) + offset + " 00000 n \n");
        }
        text("trailer\n<< /Size " + offsets.size() + " /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n");
        out.flush();
    }

    private void stream(String dictionary, byte[] data) throws IOException {
        object(offsets.size());
        text("<< " + dictionary + "/Length " + data.length + " >>\nstream\n");
        out.write(data);
        position += data.length;
        text("\nendstream\nendobj\n");
    }

    private void object(int id) throws IOException {
        if (id == offsets.size()) offsets.add(position);
        else offsets.set(id, position);
        text(id + " 0 obj\n");
    }

    private void text(String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        out.write(bytes);
        position += bytes.length;
    }

    private static IOException invalidPage() { return new IOException("PCLm 页面数据不完整。"); }
}
