package com.localprint.studio;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Loads embedded Word images on demand from the cached document. */
final class PrintDocxPictures {
    private static final long MAX_IMAGE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_IMAGE_PIXELS = 9_000_000;
    private static final int MAX_IMAGE_EDGE = 4096;
    private final File document;
    private final Map<String, Picture> pictures = new HashMap<>();
    // Reuse a decoded image across adjacent raster bands. PDF canvases may hold their own
    // native references until writeTo(), so evicted bitmaps must not be recycled here.
    private final LruCache<String, Bitmap> decoded = new LruCache<>(36 * 1024 * 1024) {
        @Override protected int sizeOf(String part, Bitmap bitmap) { return bitmap.getByteCount(); }
    };

    PrintDocxPictures(File document) { this.document = document; }

    Picture find(ZipFile archive, String part) throws IOException {
        if (part == null) return null;
        if (pictures.containsKey(part)) return pictures.get(part);
        ZipEntry entry = archive.getEntry(part);
        Picture picture = null;
        if (entry != null && !entry.isDirectory()) {
            if (entry.getSize() > MAX_IMAGE_BYTES) throw new IOException("DOCX 内嵌图片超过 32 MB。");
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream data = archive.getInputStream(entry)) {
                BitmapFactory.decodeStream(data, null, bounds);
            }
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                picture = new Picture(part, bounds.outWidth, bounds.outHeight);
            }
        }
        pictures.put(part, picture);
        return picture;
    }

    final class Picture implements PrintText.Picture {
        final int width, height;
        private final String part;
        private final int sample;

        Picture(String part, int width, int height) {
            this.part = part;
            this.width = width;
            this.height = height;
            int factor = 1;
            while ((long) divided(width, factor) * divided(height, factor) > MAX_IMAGE_PIXELS
                    || divided(width, factor) > MAX_IMAGE_EDGE || divided(height, factor) > MAX_IMAGE_EDGE) {
                factor *= 2;
            }
            sample = factor;
        }

        @Override public void draw(Canvas canvas, RectF frame, boolean color) throws IOException {
            Rect clip = new Rect();
            if (!canvas.getClipBounds(clip) || !frame.intersects(clip.left, clip.top, clip.right, clip.bottom)) return;
            canvas.drawBitmap(bitmap(), null, frame, PrintRaster.bitmapPaint(color));
        }

        private Bitmap bitmap() throws IOException {
            Bitmap cached = decoded.get(part);
            if (cached != null) return cached;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (ZipFile archive = new ZipFile(document)) {
                ZipEntry entry = archive.getEntry(part);
                if (entry != null) {
                    try (InputStream data = archive.getInputStream(entry)) {
                        Bitmap bitmap = BitmapFactory.decodeStream(data, null, options);
                        if (bitmap != null) {
                            decoded.put(part, bitmap);
                            return bitmap;
                        }
                    }
                }
            }
            throw new IOException("无法解码 DOCX 中的内嵌图片。请检查文档中的原图。");
        }
    }

    private static int divided(int length, int divisor) {
        return 1 + (length - 1) / divisor;
    }
}
