package com.localprint.studio;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.CancellationSignal;
import android.print.PrintAttributes;
import android.util.SizeF;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.BitSet;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Converts and lays out local files for preview and direct printing. */
public final class PrintEngine {
    private static final long MAX_SOURCE_BYTES = 256L * 1024 * 1024;
    private static final int MAX_PREVIEW_EDGE = 2400;
    private static final Pattern PAGE_TOKEN = Pattern.compile("([0-9]+)(?:\\s*[-–－]\\s*([0-9]+))?");
    private final Context context;

    public PrintEngine(Context context) {
        this.context = Objects.requireNonNull(context, "context");
    }

    public static final class Options {
        public PrintAttributes.MediaSize mediaSize = PrintAttributes.MediaSize.ISO_A4;
        public int dpi = 300;
        public RectF crop = new RectF(0, 0, 1, 1);
        public boolean color = true;
        public String pageSelection = "";
        /** Clockwise quarter-turns to apply after each page's automatic orientation. */
        public int quarterTurns;

        private Options snapshot() {
            Options copy = new Options();
            copy.mediaSize = usableMedia(mediaSize);
            copy.dpi = Math.max(1, Math.min(2400, dpi));
            copy.crop = normalizedCrop(crop);
            copy.color = color;
            copy.pageSelection = pageSelection == null ? "" : pageSelection;
            copy.quarterTurns = Math.floorMod(quarterTurns, 4);
            return copy;
        }
    }

    public static final class Preview {
        public final Bitmap bitmap;
        public final int pageCount;

        private Preview(Bitmap bitmap, int pageCount) {
            this.bitmap = bitmap;
            this.pageCount = pageCount;
        }
    }

    public static final class Source implements Closeable {
        public final String displayName;
        private final File file;
        private final Format format;
        private final Object contentLock = new Object();
        private PrintText.Content content;
        private int references = 1;
        private boolean closed;

        private Source(String displayName, File file, Format format) {
            this.displayName = displayName;
            this.file = file;
            this.format = format;
        }

        private synchronized void retain() throws IOException {
            if (closed) throw new IOException("此文件已关闭，请重新选择。 ");
            references++;
        }

        private synchronized void release() {
            if (--references == 0) file.delete();
        }

        @Override public synchronized void close() {
            if (!closed) {
                closed = true;
                release();
            }
        }

        private PrintText.Content textContent() throws IOException {
            synchronized (contentLock) {
                if (content == null) content = PrintText.read(file, format);
                return content;
            }
        }
    }

    enum Format { PDF, IMAGE, TEXT, CSV, HTML, DOCX, XLSX, PPTX }

    /** Copies the content URI into a seekable cache file. Call on a worker thread. */
    public Source open(Uri uri, String displayName) throws IOException {
        Objects.requireNonNull(uri, "uri");
        String name = displayName == null || displayName.trim().isEmpty() ? "文档" : displayName;
        ContentResolver resolver = context.getContentResolver();
        File cached = File.createTempFile("localprint-source-", ".tmp", context.getCacheDir());
        boolean success = false;
        try {
            try (InputStream in = resolver.openInputStream(uri);
                 OutputStream out = new FileOutputStream(cached)) {
                if (in == null) throw new IOException("无法打开所选文件。");
                copy(in, out, null, MAX_SOURCE_BYTES);
            }
            Format format = recognize(name, resolver.getType(uri), cached);
            Source source = new Source(name, cached, format);
            success = true;
            return source;
        } finally {
            if (!success) cached.delete();
        }
    }

    public int pageCount(Source source, Options options) throws IOException {
        return count(source, options, false);
    }

    public int selectedPageCount(Source source, Options options) throws IOException {
        return count(source, options, true);
    }

    private int count(Source source, Options options, boolean selected) throws IOException {
        Options config = options.snapshot();
        source.retain();
        try (Pages pages = pages(source, new Paper(config))) {
            return selected ? selection(config.pageSelection, pages.size()).length : pages.size();
        } finally {
            source.release();
        }
    }

    /** Renders one zero-based source page on the selected paper. Call on a worker thread. */
    public Preview preview(Source source, Options options, int pageIndex, int maxWidth, int maxHeight)
            throws IOException {
        try (PreviewSession session = openPreview(source, options)) {
            return new Preview(session.render(pageIndex, maxWidth, maxHeight), session.pageCount);
        }
    }

    PreviewSession openPreview(Source source, Options options) throws IOException {
        Options config = options.snapshot();
        Paper paper = new Paper(config);
        source.retain();
        Pages pages = null;
        boolean opened = false;
        try {
            pages = pages(source, paper);
            int count = pages.size();
            if (count < 1) throw new IOException("此文档没有可预览的页面。");
            PreviewSession session = new PreviewSession(source, config, paper, pages, count);
            opened = true;
            return session;
        } finally {
            if (!opened) {
                try { if (pages != null) pages.close(); }
                finally { source.release(); }
            }
        }
    }

    /** Rendering and closing are serialized on the print worker. */
    static final class PreviewSession implements Closeable {
        final int pageCount;
        final float paperRatio;
        private final Source source;
        private final Options config;
        private final Paper paper;
        private final Pages pages;
        private boolean closed;

        PreviewSession(Source source, Options config, Paper paper, Pages pages, int count) {
            this.source = source;
            this.config = config;
            this.paper = paper;
            this.pages = pages;
            pageCount = count;
            paperRatio = (float) paper.height / paper.width;
        }

        Bitmap render(int pageIndex, int maxWidth, int maxHeight) throws IOException {
            if (closed || pageIndex < 0 || pageIndex >= pageCount) throw new IOException("此页面无法预览。");
            float scale = Math.min(Math.min(MAX_PREVIEW_EDGE, Math.max(1, maxWidth)) / (float) paper.width,
                    Math.min(MAX_PREVIEW_EDGE, Math.max(1, maxHeight)) / (float) paper.height);
            Bitmap bitmap = Bitmap.createBitmap(Math.max(1, Math.round(paper.width * scale)),
                    Math.max(1, Math.round(paper.height * scale)), Bitmap.Config.ARGB_8888);
            boolean rendered = false;
            try {
                Canvas canvas = new Canvas(bitmap);
                canvas.drawColor(Color.WHITE);
                PagePlacement placement = new PagePlacement(pages.dimensions(pageIndex), paper, config);
                if (pages instanceof PrintRaster.Pages) {
                    ((PrintRaster.Pages) pages).preview(pageIndex, canvas, paper, placement, scale);
                } else {
                    canvas.scale(scale, scale);
                    drawVector(canvas, pages, pageIndex, paper, placement);
                }
                rendered = true;
                return bitmap;
            } finally {
                if (!rendered) bitmap.recycle();
            }
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            try { pages.close(); }
            finally { source.release(); }
        }
    }

    /** Writes a print-ready PDF from the selected pages without involving a print service. */
    int writePreparedPdf(Source source, Options options, OutputStream destination,
                         int repetitions, CancellationSignal signal) throws IOException {
        Options config = options.snapshot();
        Paper paper = new Paper(config);
        signal.throwIfCanceled();
        source.retain();
        try (Pages pages = pages(source, paper)) {
            int[] chosen = selection(config.pageSelection, pages.size());
            Layout layout = new Layout(paper, pages.size(), repeat(chosen, repetitions));
            BitSet requested = new BitSet(layout.chosen.length);
            requested.set(0, layout.chosen.length);
            if (repetitions == 1 && canPassThrough(source, pages, config, layout, requested, signal)) {
                try (InputStream input = new FileInputStream(source.file)) {
                    copy(input, destination, signal, MAX_SOURCE_BYTES);
                }
            } else {
                writeOutput(destination, pages, layout, config, requested, signal);
            }
            signal.throwIfCanceled();
            return chosen.length;
        } finally {
            source.release();
        }
    }

    interface RasterTarget {
        RasterPageWriter create(int pageCount) throws IOException;
    }

    /** Renders directly to bounded strips on the portrait physical sheet. */
    int writeRaster(Source source, Options options, PrintMedia media, int stripRows, int repetitions,
                    CancellationSignal signal, RasterTarget output) throws IOException {
        Options config = options.snapshot();
        Paper paper = new Paper(config);
        int width = media.pixelsWide(config.dpi);
        int height = media.pixelsHigh(config.dpi);
        if (stripRows < 1 || stripRows > 256 || (long) width * stripRows > 3_000_000L) {
            throw new IOException("栅格条带过大，请降低打印分辨率。");
        }
        signal.throwIfCanceled();
        source.retain();
        try (Pages pages = pages(source, paper)) {
            int[] chosen = selection(config.pageSelection, pages.size());
            int[] submitted = repeat(chosen, repetitions);
            RasterPageWriter writer = output.create(submitted.length);
            Bitmap strip = Bitmap.createBitmap(width, Math.min(height, stripRows), Bitmap.Config.ARGB_8888);
            try {
                int[] pixels = new int[width * strip.getHeight()];
                for (int page : submitted) {
                    signal.throwIfCanceled();
                    writer.beginPage();
                    PrintRaster.Pages raster = pages instanceof PrintRaster.Pages ? (PrintRaster.Pages) pages : null;
                    PagePlacement placement = new PagePlacement(pages.dimensions(page), paper, config);
                    Matrix paperToPixels = new Matrix();
                    paperToPixels.setScale(width / (float) paper.width, height / (float) paper.height);
                    Matrix sourceToPixels = placement.sourceTo(placement.target);
                    sourceToPixels.postConcat(paperToPixels);
                    RectF targetPixels = new RectF(placement.target);
                    paperToPixels.mapRect(targetPixels);
                    try (PrintRaster.Painter painter = raster == null ? null : raster.painter(page)) {
                        for (int top = 0; top < height; top += stripRows) {
                            signal.throwIfCanceled();
                            int rows = Math.min(stripRows, height - top);
                            strip.eraseColor(Color.WHITE);
                            RectF visible = new RectF(targetPixels);
                            visible.offset(0, -top);
                            if (visible.intersects(0, 0, width, rows)) {
                                Matrix sourceToStrip = new Matrix(sourceToPixels);
                                sourceToStrip.postTranslate(0, -top);
                                Canvas canvas = new Canvas(strip);
                                if (painter != null) {
                                    painter.draw(strip, sourceToStrip, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                                    canvas.clipOutRect(visible);
                                    canvas.drawColor(Color.WHITE);
                                } else {
                                    canvas.clipRect(visible);
                                    canvas.concat(sourceToStrip);
                                    pages.draw(canvas, page, paper.color);
                                }
                            }
                            strip.getPixels(pixels, 0, width, 0, 0, width, rows);
                            if (!config.color) {
                                for (int i = 0; i < width * rows; i++) {
                                    pixels[i] = 0xff000000 | RasterOutput.luma(pixels[i]) * 0x010101;
                                }
                            }
                            writer.writeBand(pixels, rows);
                        }
                    }
                    writer.endPage();
                }
                signal.throwIfCanceled();
                writer.finish();
                return chosen.length;
            } finally {
                strip.recycle();
            }
        } finally {
            source.release();
        }
    }

    private static int[] repeat(int[] chosen, int repetitions) throws IOException {
        if (repetitions == 1) return chosen;
        if (repetitions < 1 || (long) chosen.length * repetitions > 1500) {
            throw new IOException("文档太长，无法在应用内生成所选份数，请减少打印页数或份数。");
        }
        int[] output = new int[chosen.length * repetitions];
        for (int i = 0; i < output.length; i += chosen.length) {
            System.arraycopy(chosen, 0, output, i, chosen.length);
        }
        return output;
    }

    private static final class Layout {
        final Paper paper;
        final int sourceCount;
        final int[] chosen;

        Layout(Paper paper, int sourceCount, int[] chosen) {
            this.paper = paper;
            this.sourceCount = sourceCount;
            this.chosen = chosen;
        }
    }

    static final class Paper {
        final int width, height;
        final float exactWidth, exactHeight;
        final RectF printable;
        final boolean color;

        Paper(Options options) {
            this(options.mediaSize.getWidthMils() * .072f, options.mediaSize.getHeightMils() * .072f,
                    options.color);
        }

        private Paper(float exactWidth, float exactHeight, boolean color) {
            this.exactWidth = exactWidth;
            this.exactHeight = exactHeight;
            width = Math.max(1, Math.round(exactWidth));
            height = Math.max(1, Math.round(exactHeight));
            printable = new RectF(0, 0, width, height);
            this.color = color;
        }

        /** Internal source layout for reflowable landscape documents. */
        Paper landscapeLayout() {
            return width >= height ? this : new Paper(exactHeight, exactWidth, color);
        }

        RectF textBounds() {
            float x = Math.min(30, printable.width() / 10);
            float y = Math.min(30, printable.height() / 10);
            RectF bounds = new RectF(printable);
            bounds.inset(x, y);
            return bounds;
        }
    }

    interface Pages extends Closeable {
        int size();
        SizeF dimensions(int index) throws IOException;
        void draw(Canvas canvas, int index, boolean color) throws IOException;
        @Override default void close() throws IOException { }
    }

    private static Pages pages(Source source, Paper paper) throws IOException {
        switch (source.format) {
            case PDF: return PrintRaster.pdf(source.file);
            case IMAGE: return PrintRaster.image(source.file);
            default: return source.textContent().layout(paper);
        }
    }

    private static boolean canPassThrough(Source source, Pages pages, Options options, Layout layout,
                                          BitSet requested, CancellationSignal signal) throws IOException {
        Paper paper = layout.paper;
        if (source.format != Format.PDF || !paper.color || options.quarterTurns != 0 || !whole(options.crop)
                || layout.chosen.length != layout.sourceCount || requested.cardinality() != layout.sourceCount) {
            return false;
        }
        for (int index = 0; index < pages.size(); index++) {
            signal.throwIfCanceled();
            SizeF size = pages.dimensions(index);
            // PdfRenderer reports integer points, so allow for its rounding at the media boundary.
            if (Math.abs(size.getWidth() - paper.exactWidth) > 1f
                    || Math.abs(size.getHeight() - paper.exactHeight) > 1f) return false;
        }
        return true;
    }

    private static void writeOutput(OutputStream out, Pages pages, Layout layout, Options options,
                                    BitSet requested, CancellationSignal signal) throws IOException {
        if (pages instanceof PrintRaster.Pages) {
            ((PrintRaster.Pages) pages).write(out, layout.paper, options, layout.chosen, requested, signal);
        } else {
            writeVector(out, pages, layout, options, requested, signal);
        }
    }

    private static void writeVector(OutputStream out, Pages pages, Layout layout, Options config,
                                    BitSet requested, CancellationSignal signal) throws IOException {
        Paper paper = layout.paper;
        PdfDocument pdf = new PdfDocument();
        try {
            for (int i = requested.nextSetBit(0), outputIndex = 0; i >= 0; i = requested.nextSetBit(i + 1)) {
                signal.throwIfCanceled();
                PdfDocument.Page page = pdf.startPage(new PdfDocument.PageInfo.Builder(
                        paper.width, paper.height, ++outputIndex).create());
                try {
                    page.getCanvas().drawColor(Color.WHITE);
                    int index = layout.chosen[i];
                    drawVector(page.getCanvas(), pages, index, paper,
                            new PagePlacement(pages.dimensions(index), paper, config));
                } finally {
                    pdf.finishPage(page);
                }
            }
            signal.throwIfCanceled();
            pdf.writeTo(out);
        } finally {
            pdf.close();
        }
    }

    private static void drawVector(Canvas canvas, Pages pages, int page, Paper paper, PagePlacement placement)
            throws IOException {
        int save = canvas.save();
        try {
            canvas.clipRect(placement.target);
            canvas.concat(placement.sourceTo(placement.target));
            pages.draw(canvas, page, paper.color);
        } finally {
            canvas.restoreToCount(save);
        }
    }

    /** Fits the oriented page on the sheet. A crop is relative to the full, already rotated preview. */
    static final class PagePlacement {
        final RectF target;
        private final Matrix rotation = new Matrix();
        private final RectF region;

        PagePlacement(SizeF size, Paper paper, Options options) {
            float width = size.getWidth();
            float height = size.getHeight();
            int autoTurns = width > height ? 1 : 0;
            rotation.setRotate(90 * Math.floorMod(autoTurns + options.quarterTurns, 4));
            RectF oriented = new RectF(0, 0, width, height);
            rotation.mapRect(oriented);
            RectF fullTarget = fit(oriented.width(), oriented.height(), paper.printable);
            if (whole(options.crop)) {
                region = oriented;
                target = fullTarget;
            } else {
                region = new RectF(options.crop.left * paper.width, options.crop.top * paper.height,
                        options.crop.right * paper.width, options.crop.bottom * paper.height);
                Matrix previewToOriented = new Matrix();
                previewToOriented.setRectToRect(fullTarget, oriented, Matrix.ScaleToFit.FILL);
                previewToOriented.mapRect(region);
                target = fit(region.width(), region.height(), paper.printable);
            }
        }

        Matrix sourceTo(RectF destination) {
            Matrix matrix = new Matrix();
            matrix.setRectToRect(region, destination, Matrix.ScaleToFit.FILL);
            matrix.preConcat(rotation);
            return matrix;
        }
    }

    static RectF fit(float width, float height, RectF bounds) {
        float scale = Math.min(bounds.width() / width, bounds.height() / height);
        float halfWidth = width * scale / 2f;
        float halfHeight = height * scale / 2f;
        return new RectF(bounds.centerX() - halfWidth, bounds.centerY() - halfHeight,
                bounds.centerX() + halfWidth, bounds.centerY() + halfHeight);
    }

    private static PrintAttributes.MediaSize usableMedia(PrintAttributes.MediaSize media) {
        if (media == null || PrintAttributes.MediaSize.UNKNOWN_PORTRAIT.equals(media)
                || PrintAttributes.MediaSize.UNKNOWN_LANDSCAPE.equals(media)) {
            return PrintAttributes.MediaSize.ISO_A4;
        }
        return media.asPortrait();
    }

    private static RectF normalizedCrop(RectF crop) {
        if (crop == null || !Float.isFinite(crop.left) || !Float.isFinite(crop.top)
                || !Float.isFinite(crop.right) || !Float.isFinite(crop.bottom)) return new RectF(0, 0, 1, 1);
        RectF result = new RectF(clamp(crop.left), clamp(crop.top), clamp(crop.right), clamp(crop.bottom));
        return result.width() < .001f || result.height() < .001f ? new RectF(0, 0, 1, 1) : result;
    }

    private static float clamp(float value) { return Math.max(0f, Math.min(1f, value)); }

    static boolean whole(RectF crop) {
        return crop.left == 0 && crop.top == 0 && crop.right == 1 && crop.bottom == 1;
    }

    static int[] selection(String expression, int pageCount) throws IOException {
        if (pageCount <= 0) throw new IOException("文档没有可打印的页面。");
        BitSet pages = new BitSet(pageCount);
        if (expression.trim().isEmpty()) {
            pages.set(0, pageCount);
        } else {
            for (String entry : expression.split("[,，、]", -1)) {
                Matcher token = PAGE_TOKEN.matcher(entry.trim());
                if (!token.matches()) throw new IOException("页码格式无效，请使用如 1,3-5 的格式。");
                int start;
                int end;
                try {
                    start = Integer.parseInt(token.group(1));
                    String endToken = token.group(2);
                    end = endToken == null ? start : Integer.parseInt(endToken);
                } catch (NumberFormatException e) {
                    throw new IOException("页码超出范围（1–" + pageCount + "）。");
                }
                if (start < 1 || start > end || end > pageCount) {
                    throw new IOException("页码超出范围（1–" + pageCount + "），或起始页大于结束页。");
                }
                pages.set(start - 1, end);
            }
        }
        return pages.stream().toArray();
    }

    private static Format recognize(String name, String mime, File file) throws IOException {
        String lower = name.toLowerCase(Locale.ROOT);
        String type = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        String extension = lower.substring(lower.lastIndexOf('.') + 1);
        switch (extension) {
            case "pdf": return Format.PDF;
            case "jpg": case "jpeg": case "jfif": case "png": case "gif": case "bmp": case "webp":
            case "heic": case "heif": case "avif": case "dng": return Format.IMAGE;
            case "txt": case "md": case "log": return Format.TEXT;
            case "csv": case "tsv": return Format.CSV;
            case "html": case "htm": case "xhtml": return Format.HTML;
            case "docx": return Format.DOCX;
            case "xlsx": return Format.XLSX;
            case "pptx": return Format.PPTX;
            case "doc": case "xls": case "ppt":
                throw new IOException("旧版 Office 文件请先转换为 DOCX、XLSX、PPTX 或 PDF。");
            default: break;
        }
        if (type.equals("application/pdf")) return Format.PDF;
        if (type.startsWith("image/")) return Format.IMAGE;
        if (type.equals("text/csv") || type.equals("text/tab-separated-values")) return Format.CSV;
        if (type.equals("text/html") || type.equals("application/xhtml+xml")) return Format.HTML;
        if (type.contains("wordprocessingml")) return Format.DOCX;
        if (type.contains("spreadsheetml")) return Format.XLSX;
        if (type.contains("presentationml")) return Format.PPTX;
        if (type.startsWith("text/")) return Format.TEXT;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] prefix = new byte[8];
            int n = in.read(prefix);
            if (n >= 5 && prefix[0] == '%' && prefix[1] == 'P' && prefix[2] == 'D'
                    && prefix[3] == 'F' && prefix[4] == '-') return Format.PDF;
        }
        throw new IOException("不支持此文件格式。请选择 PDF、图片、文本、CSV、HTML 或现代 Office 文档。");
    }

    private static void copy(InputStream in, OutputStream out, CancellationSignal signal, long limit)
            throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long bytes = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (signal != null) signal.throwIfCanceled();
            bytes += n;
            if (bytes > limit) throw new IOException("文件超过 256 MB 的大小限制。");
            out.write(buffer, 0, n);
        }
    }
}
