package com.localprint.studio;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import androidx.exifinterface.media.ExifInterface;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.util.SizeF;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.BitSet;

/** PDF and image decoding with a bounded bitmap per tile. */
final class PrintRaster {
    private static final int TILE = 1024;
    private static final int FALLBACK_EDGE = 4096;

    private PrintRaster() { }

    static Pages pdf(File file) throws IOException { return new PdfPages(file); }
    static Pages image(File file) throws IOException { return new ImagePage(file); }

    abstract static class Pages implements PrintEngine.Pages {
        abstract Painter painter(int index) throws IOException;

        @Override public final void draw(Canvas canvas, int index, boolean color) {
            throw new UnsupportedOperationException("Use the raster painter for PDF and images");
        }

        final void preview(int index, Canvas canvas, PrintEngine.Paper paper,
                           PrintEngine.PagePlacement placement, float scale) throws IOException {
            RectF target = placement.target;
            RectF targetPixels = new RectF(target.left * scale, target.top * scale,
                    target.right * scale, target.bottom * scale);
            int width = Math.max(1, Math.round(targetPixels.width()));
            int height = Math.max(1, Math.round(targetPixels.height()));
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            try (Painter painter = painter(index)) {
                bitmap.eraseColor(Color.WHITE);
                painter.draw(bitmap, placement.sourceTo(new RectF(0, 0, width, height)),
                        PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                canvas.drawBitmap(bitmap, null, targetPixels, bitmapPaint(paper.color));
            } finally {
                bitmap.recycle();
            }
        }

        final void write(OutputStream destination, PrintEngine.Paper paper, PrintEngine.Options options,
                         int[] chosen, BitSet requested, CancellationSignal signal) throws IOException {
            PrintRasterPdf document = new PrintRasterPdf(destination, paper.exactWidth, paper.exactHeight);
            for (int i = requested.nextSetBit(0); i >= 0; i = requested.nextSetBit(i + 1)) {
                signal.throwIfCanceled();
                int index = chosen[i];
                PrintEngine.PagePlacement page = new PrintEngine.PagePlacement(dimensions(index), paper, options);
                RectF target = page.target;
                int width = Math.max(1, Math.round(target.width() * options.dpi / 72f));
                int height = Math.max(1, Math.round(target.height() * options.dpi / 72f));
                if ((long) width * height > 550_000_000L) {
                    throw new IOException("纸张与 DPI 组合生成的图像过大，请降低 DPI。");
                }
                Matrix sourceToPixels = page.sourceTo(new RectF(0, 0, width, height));
                document.beginPage();
                try (Painter painter = painter(index)) {
                    for (int y = 0; y < height; y += TILE) {
                        for (int x = 0; x < width; x += TILE) {
                            signal.throwIfCanceled();
                            int tileWidth = Math.min(TILE, width - x);
                            int tileHeight = Math.min(TILE, height - y);
                            Bitmap tile = Bitmap.createBitmap(tileWidth, tileHeight, Bitmap.Config.ARGB_8888);
                            try {
                                tile.eraseColor(Color.WHITE);
                                Matrix sourceToTile = new Matrix(sourceToPixels);
                                sourceToTile.postTranslate(-x, -y);
                                painter.draw(tile, sourceToTile, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                                RectF tileBounds = new RectF(target.left + target.width() * x / width,
                                        target.top + target.height() * y / height,
                                        target.left + target.width() * (x + tileWidth) / width,
                                        target.top + target.height() * (y + tileHeight) / height);
                                document.addTile(tile, tileBounds, paper.color);
                            } finally {
                                tile.recycle();
                            }
                        }
                    }
                }
                document.endPage();
            }
            signal.throwIfCanceled();
            document.finish();
        }
    }

    static Paint bitmapPaint(boolean color) {
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        if (!color) {
            ColorMatrix matrix = new ColorMatrix();
            matrix.setSaturation(0);
            paint.setColorFilter(new ColorMatrixColorFilter(matrix));
        }
        return paint;
    }

    interface Painter extends AutoCloseable {
        void draw(Bitmap result, Matrix sourceToTile, int renderMode) throws IOException;
        @Override default void close() { }
    }

    private static final class PdfPages extends Pages {
        private final PdfRenderer renderer;

        PdfPages(File file) throws IOException {
            ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            try {
                renderer = new PdfRenderer(descriptor);
            } catch (IOException | RuntimeException e) {
                descriptor.close();
                if (e instanceof SecurityException) throw new IOException("无法打开受密码保护的 PDF。", e);
                throw e;
            }
        }

        @Override public int size() { return renderer.getPageCount(); }

        @Override public SizeF dimensions(int index) {
            try (PdfRenderer.Page page = renderer.openPage(index)) {
                return new SizeF(page.getWidth(), page.getHeight());
            }
        }

        @Override Painter painter(int index) {
            PdfRenderer.Page page = renderer.openPage(index);
            return new Painter() {
                @Override public void draw(Bitmap result, Matrix sourceToTile, int renderMode) {
                    page.render(result, null, sourceToTile, renderMode);
                }

                @Override public void close() { page.close(); }
            };
        }

        @Override public void close() { renderer.close(); }
    }

    private static final class ImagePage extends Pages {
        private final File file;
        private final int rawWidth, rawHeight;
        private final SizeF dimensions;
        private final Matrix rawToSource;

        ImagePage(File file) throws IOException {
            this.file = file;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            rawWidth = bounds.outWidth;
            rawHeight = bounds.outHeight;
            if (rawWidth < 1 || rawHeight < 1) throw new IOException("无法解码此图片。");
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try {
                orientation = new ExifInterface(file.getAbsolutePath()).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            } catch (IOException ignored) { }
            rawToSource = orientationMatrix(orientation);
            RectF oriented = new RectF(0, 0, rawWidth, rawHeight);
            rawToSource.mapRect(oriented);
            rawToSource.postTranslate(-oriented.left, -oriented.top);
            dimensions = new SizeF(oriented.width(), oriented.height());
        }

        @Override public int size() { return 1; }
        @Override public SizeF dimensions(int index) { return dimensions; }

        @Override Painter painter(int index) throws IOException {
            BitmapRegionDecoder region = null;
            try {
                region = BitmapRegionDecoder.newInstance(file.getAbsolutePath(), false);
            } catch (IOException | IllegalArgumentException ignored) { }
            if (region != null) return regionPainter(region);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize(Math.max(rawWidth, rawHeight) / (float) FALLBACK_EDGE);
            Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            if (bitmap == null) throw new IOException("无法解码此图片。");
            Paint paint = bitmapPaint(true);
            return new Painter() {
                @Override public void draw(Bitmap result, Matrix sourceToTile, int renderMode) {
                    Canvas canvas = new Canvas(result);
                    canvas.concat(sourceToTile);
                    canvas.concat(rawToSource);
                    canvas.drawBitmap(bitmap, null, new RectF(0, 0, rawWidth, rawHeight), paint);
                }

                @Override public void close() { bitmap.recycle(); }
            };
        }

        private Painter regionPainter(BitmapRegionDecoder decoder) {
            Paint paint = bitmapPaint(true);
            return new Painter() {
                @Override public void draw(Bitmap result, Matrix sourceToTile, int renderMode) throws IOException {
                    Matrix rawToTile = new Matrix();
                    rawToTile.setConcat(sourceToTile, rawToSource);
                    Matrix tileToRaw = new Matrix();
                    if (!rawToTile.invert(tileToRaw)) throw new IOException("无法计算图片裁剪区域。");
                    RectF area = new RectF(0, 0, result.getWidth(), result.getHeight());
                    tileToRaw.mapRect(area);
                    float[] pixelSteps = {1, 0, 0, 1};
                    tileToRaw.mapVectors(pixelSteps);
                    float ratio = (float) Math.min(Math.hypot(pixelSteps[0], pixelSteps[1]),
                            Math.hypot(pixelSteps[2], pixelSteps[3]));
                    int sample = sampleSize(ratio);
                    // Expand and align the region so bilinear filtering meets neighboring tiles cleanly.
                    int left = Math.max(0, (int) Math.floor(area.left / sample - 1) * sample);
                    int top = Math.max(0, (int) Math.floor(area.top / sample - 1) * sample);
                    int right = Math.min(rawWidth, (int) Math.ceil(area.right / sample + 1) * sample);
                    int bottom = Math.min(rawHeight, (int) Math.ceil(area.bottom / sample + 1) * sample);
                    if (left >= right || top >= bottom) return;
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = sample;
                    Bitmap decoded = decoder.decodeRegion(new Rect(left, top, right, bottom), options);
                    if (decoded == null) throw new IOException("无法解码图片裁剪区域。");
                    try {
                        Canvas canvas = new Canvas(result);
                        canvas.concat(rawToTile);
                        canvas.drawBitmap(decoded, null, new RectF(left, top, right, bottom), paint);
                    } finally {
                        decoded.recycle();
                    }
                }

                @Override public void close() { decoder.recycle(); }
            };
        }
    }

    private static int sampleSize(float scale) {
        int value = 1;
        while (value <= 16384 && 2 * value <= scale) value *= 2;
        return value;
    }

    private static Matrix orientationMatrix(int orientation) {
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.setScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: matrix.setRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.setScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: matrix.setValues(new float[] {0, 1, 0, 1, 0, 0, 0, 0, 1}); break;
            case ExifInterface.ORIENTATION_ROTATE_90: matrix.setRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: matrix.setValues(new float[] {0, -1, 0, -1, 0, 0, 0, 0, 1}); break;
            case ExifInterface.ORIENTATION_ROTATE_270: matrix.setRotate(270); break;
            default: break;
        }
        return matrix;
    }
}
