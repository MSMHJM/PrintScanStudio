package com.localprint.studio;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.SparseBooleanArray;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.ListView;

import java.io.IOException;
import java.util.concurrent.ExecutorService;

/** A continuous list of paper previews with bounded bitmap storage. */
final class PagePreview extends ListView {
    interface CropListener { void onCrop(RectF crop); }

    private static final int RENDER_WIDTH = 1100;
    private static final int RENDER_HEIGHT = 1550;
    private static final int PREFETCH_ALL_PAGES = 4; // All four fit in the bitmap cache at the maximum size.
    private final LruCache<Integer, Bitmap> bitmaps = new LruCache<>(32 * 1024 * 1024) {
        @Override protected int sizeOf(Integer page, Bitmap bitmap) { return bitmap.getByteCount(); }
    };
    private final SparseBooleanArray failed = new SparseBooleanArray();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker;
    private final StudioPalette palette;
    private final CropListener listener;
    private final RectF crop = new RectF(0, 0, 1, 1);
    private final float density;
    private final PageAdapter rows = new PageAdapter();
    private PrintEngine.PreviewSession document;
    private boolean rendering, selecting;

    PagePreview(Context context, StudioPalette palette, ExecutorService worker, CropListener listener) {
        super(context);
        this.worker = worker;
        this.palette = palette;
        this.listener = listener;
        density = getResources().getDisplayMetrics().density;
        setNestedScrollingEnabled(true);
        setDivider(null);
        setDividerHeight(0);
        setPadding(dp(8), dp(4), dp(8), dp(4));
        setClipToPadding(false);
        setOnScrollListener(new OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) { }
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                requestPage();
            }
        });
        setAdapter(rows);
    }

    void setDocument(PrintEngine.PreviewSession next, int initialPage) {
        PrintEngine.PreviewSession previous = document;
        document = next;
        bitmaps.evictAll();
        failed.clear();
        rows.notifyDataSetChanged();
        if (previous != null) worker.execute(() -> close(previous));
        if (next != null) setSelection(Math.max(0, Math.min(initialPage, next.pageCount - 1)));
        post(this::requestPage);
    }

    int currentPage() { return getFirstVisiblePosition(); }
    boolean hasDocument() { return document != null; }

    void setCrop(RectF value) {
        crop.set(value);
        refreshRows();
    }

    void setSelecting(boolean value) {
        selecting = value;
        refreshRows();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE && rows != null) post(this::requestPage);
    }

    private void requestPage() {
        PrintEngine.PreviewSession active = document;
        if (active == null || rendering || !isShown() || getChildCount() < 1 || worker.isShutdown()) return;
        int first = getFirstVisiblePosition();
        int last = Math.min(active.pageCount - 1, getLastVisiblePosition());
        int index = nextPage(first, last, active.pageCount);
        if (index < 0) return;
        rendering = true;
        worker.execute(() -> {
            Bitmap rendered;
            try { rendered = active.render(index, RENDER_WIDTH, RENDER_HEIGHT); }
            catch (IOException | RuntimeException | OutOfMemoryError error) { rendered = null; }
            Bitmap bitmap = rendered;
            main.post(() -> {
                rendering = false;
                if (active != document) {
                    if (bitmap != null) bitmap.recycle();
                } else {
                    if (bitmap == null) failed.put(index, true);
                    else bitmaps.put(index, bitmap);
                    int visible = index - getFirstVisiblePosition();
                    View row = getChildAt(visible);
                    if (row instanceof Sheet && ((Sheet) row).pageIndex == index) bind((Sheet) row, index);
                }
                requestPage();
            });
        });
    }

    private int nextPage(int first, int last, int count) {
        for (int page = first; page <= last; page++) {
            View child = getChildAt(page - first);
            if (child instanceof Sheet) {
                Sheet sheet = (Sheet) child;
                if (sheet.pageIndex == page && sheet.bitmap != null) continue;
            }
            if (needsPage(page)) return page;
        }
        if (count <= PREFETCH_ALL_PAGES) {
            for (int page = 0; page < count; page++) if (needsPage(page)) return page;
        } else if (last - first + 3 <= PREFETCH_ALL_PAGES) {
            if (last + 1 < count && needsPage(last + 1)) return last + 1;
            if (first > 0 && needsPage(first - 1)) return first - 1;
        }
        return -1;
    }

    private boolean needsPage(int page) { return !failed.get(page) && bitmaps.get(page) == null; }

    private void refreshRows() {
        for (int i = 0; i < getChildCount(); i++) {
            Sheet sheet = (Sheet) getChildAt(i);
            if (!selecting) sheet.cancelDrag();
            sheet.updateDescription();
            sheet.invalidate();
        }
    }

    private void bind(Sheet sheet, int page) {
        if (sheet.pageIndex != page) sheet.cancelDrag();
        sheet.pageIndex = page;
        sheet.bitmap = bitmaps.get(page);
        sheet.broken = failed.get(page);
        sheet.updateDescription();
        sheet.invalidate();
    }

    static void close(PrintEngine.PreviewSession session) {
        if (session != null) {
            try { session.close(); } catch (IOException ignored) { }
        }
    }

    private int dp(float value) { return Math.round(value * density); }

    private final class PageAdapter extends BaseAdapter {
        @Override public int getCount() { return document == null ? 0 : document.pageCount; }
        @Override public Object getItem(int position) { return position; }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return false; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Sheet sheet = convertView instanceof Sheet ? (Sheet) convertView : new Sheet(getContext());
            if (sheet.ratio != document.paperRatio) {
                sheet.ratio = document.paperRatio;
                sheet.requestLayout();
            }
            bind(sheet, position);
            return sheet;
        }
    }

    private final class Sheet extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF paper = new RectF();
        private final RectF draggingCrop = new RectF();
        int pageIndex = -1;
        float ratio = 1;
        Bitmap bitmap;
        boolean broken;
        private boolean dragging;
        private float startX, startY;

        Sheet(Context context) {
            super(context);
            setLayoutParams(new AbsListView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec);
            int paperWidth = Math.max(1, Math.min(width - dp(6), dp(640)));
            setMeasuredDimension(width, dp(32) + Math.round(paperWidth * ratio));
        }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            int paperWidth = Math.max(1, Math.min(width - dp(6), dp(640)));
            float left = (width - paperWidth) / 2f;
            paper.set(left, dp(21), left + paperWidth, height - dp(11));
        }

        void updateDescription() {
            setContentDescription("第 " + (pageIndex + 1) + " 页" + (broken ? "，无法预览"
                    : bitmap == null ? "，正在渲染" : selecting ? "，拖动以框选打印区域" : ""));
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            paint.setColor(palette.muted);
            paint.setTextSize(12 * density);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("第 " + (pageIndex + 1) + " 页", getWidth() / 2f, dp(15), paint);
            paint.setColor(palette.previewPaper);
            canvas.drawRect(paper, paint);
            if (bitmap == null) {
                paint.setColor(0xff53627c);
                canvas.drawText(broken ? "此页无法预览" : "正在渲染…", paper.centerX(), paper.centerY(), paint);
                return;
            }
            canvas.drawBitmap(bitmap, null, paper, paint);
            RectF area = dragging ? draggingCrop : crop;
            if (!dragging && PrintEngine.whole(area)) {
                if (selecting) outline(canvas, paper.left, paper.top, paper.right, paper.bottom);
                return;
            }
            float left = paper.left + area.left * paper.width();
            float right = paper.left + area.right * paper.width();
            float top = paper.top + area.top * paper.height();
            float bottom = paper.top + area.bottom * paper.height();
            paint.setColor(palette.cropShade);
            canvas.drawRect(paper.left, paper.top, paper.right, top, paint);
            canvas.drawRect(paper.left, bottom, paper.right, paper.bottom, paint);
            canvas.drawRect(paper.left, top, left, bottom, paint);
            canvas.drawRect(right, top, paper.right, bottom, paint);
            outline(canvas, left, top, right, bottom);
        }

        private void outline(Canvas canvas, float left, float top, float right, float bottom) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2 * density);
            paint.setColor(palette.cropOutline);
            canvas.drawRect(left, top, right, bottom, paint);
            paint.setStyle(Paint.Style.FILL);
        }

        void cancelDrag() {
            if (!dragging) return;
            dragging = false;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!selecting || bitmap == null || paper.isEmpty()) return super.onTouchEvent(event);
            float x = unit((event.getX() - paper.left) / paper.width());
            float y = unit((event.getY() - paper.top) / paper.height());
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (!paper.contains(event.getX(), event.getY())) return false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    startX = x;
                    startY = y;
                    draggingCrop.set(x, y, x, y);
                    dragging = true;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    if (!dragging) return false;
                    draggingCrop.set(Math.min(x, startX), Math.min(y, startY),
                            Math.max(x, startX), Math.max(y, startY));
                    if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                        cancelDrag();
                        if (draggingCrop.width() > .015f && draggingCrop.height() > .015f) {
                            listener.onCrop(new RectF(draggingCrop));
                        }
                        performClick();
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    cancelDrag();
                    invalidate();
                    return true;
                default: return dragging;
            }
        }

        @Override public boolean performClick() {
            super.performClick();
            return true;
        }
    }

    private static float unit(float value) { return Math.max(0f, Math.min(1f, value)); }
}
