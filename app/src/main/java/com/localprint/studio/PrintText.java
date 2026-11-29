package com.localprint.studio;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Html;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.util.SizeF;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reflows text and tables into Canvas pages, preserving vector glyphs for PDF printing. */
final class PrintText {
    private static final int MAX_TEXT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PAGES = 3000;
    private static final int MAX_COLUMNS = 256;
    private static final int MAX_TABLE_CELLS = 250_000;
    private static final Pattern HTML_METADATA = Pattern.compile(
            "(?is)<(head|script|style|template)\\b[^>]*>.*?</\\1\\s*>|<img\\b[^>]*>");
    private static final Pattern HTML_CHARSET = Pattern.compile(
            "(?i)charset\\s*=\\s*['\"]?([A-Za-z0-9._-]+)");
    private static final Pattern HTML_PREFORMATTED = Pattern.compile("(?is)<pre\\b[^>]*>(.*?)</pre\\s*>");

    private PrintText() { }

    interface Content {
        PrintEngine.Pages layout(PrintEngine.Paper paper) throws IOException;
    }

    static Content read(File file, PrintEngine.Format type) throws IOException {
        switch (type) {
            case DOCX: return PrintOffice.docx(file);
            case XLSX: return PrintOffice.xlsx(file);
            case PPTX: return PrintOffice.pptx(file);
            default: break;
        }
        String text = readText(file, type == PrintEngine.Format.HTML);
        Flow flow = new Flow();
        switch (type) {
            case HTML:
                // This is a static HTML-to-text layout, with no WebView, scripts or resource loads.
                String safe = HTML_METADATA.matcher(text).replaceAll("")
                        .replaceAll("(?i)</t[dh]\\s*>", "&nbsp; &nbsp; ")
                        .replaceAll("(?i)</tr\\s*>", "<br>");
                Matcher pre = HTML_PREFORMATTED.matcher(safe);
                StringBuffer expanded = new StringBuffer();
                while (pre.find()) {
                    String body = pre.group(1).replace("\r\n", "\n").replace('\r', '\n')
                            .replace(" ", "&nbsp;").replace("\t", "&nbsp;&nbsp;&nbsp;&nbsp;")
                            .replace("\n", "<br>");
                    pre.appendReplacement(expanded, Matcher.quoteReplacement("<p>" + body + "</p>"));
                }
                pre.appendTail(expanded);
                Spanned parsed = Html.fromHtml(expanded.toString(), Html.FROM_HTML_MODE_COMPACT);
                addLines(flow, parsed);
                break;
            case CSV:
                flow.table(csv(text), true);
                return paper -> flow.layoutTable(paper, "");
            default:
                addLines(flow, text.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    "));
        }
        return flow;
    }

    private static void addLines(Flow flow, CharSequence text) {
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == '\f') {
                flow.paragraph(text.subSequence(start, i));
                if (ch == '\f') flow.pageBreak();
                start = i + 1;
            }
        }
        if (start < text.length()) flow.paragraph(text.subSequence(start, text.length()));
    }

    private static String readText(File file, boolean html) throws IOException {
        if (file.length() > MAX_TEXT_BYTES) throw new IOException("文本文件超过 8 MB 的大小限制。");
        byte[] bytes = Files.readAllBytes(file.toPath());
        if (bytes.length >= 3 && (bytes[0] & 255) == 0xef && (bytes[1] & 255) == 0xbb
                && (bytes[2] & 255) == 0xbf) return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        if (bytes.length >= 2) {
            int bom = (bytes[0] & 255) << 8 | (bytes[1] & 255);
            if (bom == 0xfeff || bom == 0xfffe) return new String(bytes, StandardCharsets.UTF_16);
        }
        if (html) {
            Matcher charset = HTML_CHARSET.matcher(new String(bytes, 0, Math.min(bytes.length, 4096),
                    StandardCharsets.ISO_8859_1));
            if (charset.find()) {
                try { return new String(bytes, Charset.forName(charset.group(1))); }
                catch (IllegalArgumentException ignored) { }
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ignored) {
            return new String(bytes, Charset.forName("GB18030"));
        }
    }

    static List<List<String>> csv(String text) throws IOException {
        char delimiter = detectDelimiter(text);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        int cells = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else quoted = false;
                } else if (ch == '\r') {
                    field.append('\n');
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                } else field.append(ch);
            } else if (ch == '"' && field.length() == 0) {
                quoted = true;
            } else if (ch == delimiter || ch == '\r' || ch == '\n') {
                row.add(field.toString());
                field.setLength(0);
                if (++cells > MAX_TABLE_CELLS || row.size() > MAX_COLUMNS) throw tableTooLarge();
                if (ch != delimiter) {
                    rows.add(row);
                    row = new ArrayList<>();
                    if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                }
            } else {
                field.append(ch);
            }
        }
        if (quoted) throw new IOException("CSV 有未闭合的引号。");
        if (field.length() != 0 || !row.isEmpty() || (!text.isEmpty() && text.charAt(text.length() - 1) == '"')) {
            row.add(field.toString());
            if (++cells > MAX_TABLE_CELLS || row.size() > MAX_COLUMNS) throw tableTooLarge();
            rows.add(row);
        }
        return rows;
    }

    private static IOException tableTooLarge() { return new IOException("表格包含太多单元格或列。"); }

    private static char detectDelimiter(String text) {
        int commas = 0;
        int semicolons = 0;
        int tabs = 0;
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '"') quoted = !quoted;
            else if (!quoted) {
                if (ch == '\n' || ch == '\r') break;
                if (ch == ',') commas++;
                else if (ch == ';') semicolons++;
                else if (ch == '\t') tabs++;
            }
        }
        if (tabs > commas && tabs > semicolons) return '\t';
        return semicolons > commas ? ';' : ',';
    }

    static final class Flow implements Content {
        private final List<Block> blocks = new ArrayList<>();
        private int tableColumns;

        void paragraph(CharSequence text) { paragraph(text, 11, false); }

        void paragraph(CharSequence text, float size, boolean bold) {
            blocks.add(layout -> layout.paragraph(text, size, bold));
        }

        void pageBreak() { blocks.add(FlowLayout::newPage); }

        void picture(float width, float height, boolean centered, Picture picture) {
            blocks.add(layout -> layout.picture(width, height, centered, picture));
        }

        void table(List<List<String>> rows, boolean firstRowHeader) {
            if (rows.isEmpty()) return;
            int columns = 1;
            for (List<String> row : rows) columns = Math.max(columns, row.size());
            tableColumns = Math.max(tableColumns, columns);
            int count = columns;
            blocks.add(layout -> layout.table(rows, firstRowHeader, count));
        }

        Rendered layoutTable(PrintEngine.Paper paper, String orientation) throws IOException {
            if (orientation.equals("portrait")) return layout(paper);
            PrintEngine.Paper landscape = paper.landscapeLayout();
            int portraitColumns = columnsPerPage(paper.textBounds().width());
            boolean fitsMoreColumns = tableColumns > portraitColumns
                    && columnsPerPage(landscape.textBounds().width()) > portraitColumns;
            return layout(orientation.equals("landscape") || fitsMoreColumns ? landscape : paper);
        }

        @Override public Rendered layout(PrintEngine.Paper paper) throws IOException {
            FlowLayout result = new FlowLayout(paper);
            for (Block block : blocks) block.layout(result);
            if (result.pages.size() > 1 && result.page.isEmpty()) result.pages.remove(result.pages.size() - 1);
            return new Rendered(paper, result.pages);
        }
    }

    private interface Block { void layout(FlowLayout result) throws IOException; }
    interface Draw { void draw(Canvas canvas) throws IOException; }
    interface Picture { void draw(Canvas canvas, RectF frame, boolean color) throws IOException; }

    static final class Rendered implements PrintEngine.Pages {
        private final List<SizeF> sizes;
        private final List<List<Draw>> pages;

        Rendered() {
            sizes = new ArrayList<>();
            pages = new ArrayList<>();
        }

        Rendered(PrintEngine.Paper paper, List<List<Draw>> pages) {
            sizes = Collections.nCopies(pages.size(), new SizeF(paper.width, paper.height));
            this.pages = pages;
        }

        void append(Rendered section) throws IOException {
            if (size() + section.size() > MAX_PAGES) throw new IOException("转换的文档超过 3000 页。");
            sizes.addAll(section.sizes);
            pages.addAll(section.pages);
        }

        @Override public int size() { return pages.size(); }
        @Override public SizeF dimensions(int index) { return sizes.get(index); }

        @Override public void draw(Canvas canvas, int index, boolean color) throws IOException {
            for (Draw draw : pages.get(index)) draw.draw(canvas);
        }
    }

    private static int columnsPerPage(float width) {
        return Math.max(1, Math.min(8, (int) (width / 68)));
    }

    private static final class FlowLayout {
        private static final float CELL_PADDING = 4;
        final PrintEngine.Paper paper;
        final RectF bounds;
        final List<List<Draw>> pages = new ArrayList<>();
        List<Draw> page = new ArrayList<>();
        float y;

        FlowLayout(PrintEngine.Paper paper) {
            this.paper = paper;
            bounds = paper.textBounds();
            y = bounds.top;
            pages.add(page);
        }

        void newPage() throws IOException {
            if (page.isEmpty()) return;
            if (pages.size() >= MAX_PAGES) throw new IOException("转换的文档超过 3000 页。");
            page = new ArrayList<>();
            pages.add(page);
            y = bounds.top;
        }

        void paragraph(CharSequence text, float size, boolean bold) throws IOException {
            StaticLayout content = textLayout(text, size, bold, bounds.width(), paper.color);
            int first = 0;
            while (first < content.getLineCount()) {
                float remaining = bounds.bottom - y;
                int last = fitLines(content, first, remaining);
                if (last == first && !page.isEmpty()) {
                    newPage();
                    continue;
                }
                last = Math.max(first + 1, last);
                float height = Math.min(bounds.height(), lineHeight(content, first, last));
                page.add(textFragment(content, first, bounds.left, y, bounds.width(), height));
                y += height;
                first = last;
                if (first < content.getLineCount()) newPage();
            }
            y += 3;
        }

        void picture(float width, float height, boolean centered, Picture picture) throws IOException {
            float scale = Math.min(1f, Math.min(bounds.width() / width, bounds.height() / height));
            width *= scale;
            height *= scale;
            if (y + height > bounds.bottom) newPage();
            float left = centered ? bounds.centerX() - width / 2 : bounds.left;
            RectF frame = new RectF(left, y, left + width, y + height);
            page.add(canvas -> picture.draw(canvas, frame, paper.color));
            y += height + 3;
        }

        void table(List<List<String>> rows, boolean header, int columns) throws IOException {
            int perPage = columnsPerPage(bounds.width());
            for (int start = 0; start < columns; start += perPage) {
                if (start != 0) newPage();
                int count = Math.min(perPage, columns - start);
                float width = bounds.width() / count;
                if (columns > perPage) paragraph("列 " + (start + 1) + "–" + (start + count), 11, true);
                for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
                    List<String> row = rows.get(rowIndex);
                    boolean isHeader = header && rowIndex == 0;
                    List<StaticLayout> cells = new ArrayList<>(count);
                    for (int column = start; column < start + count; column++) {
                        cells.add(textLayout(column < row.size() ? row.get(column) : "", 9, isHeader,
                                width - 2 * CELL_PADDING, paper.color));
                    }
                    tableRow(cells, width, isHeader);
                }
                y += 8;
            }
        }

        private void tableRow(List<StaticLayout> cells, float width, boolean header) throws IOException {
            int max = 1;
            for (StaticLayout cell : cells) max = Math.max(max, cell.getLineCount());
            int first = 0;
            while (first < max) {
                float available = bounds.bottom - y - 2 * CELL_PADDING;
                if (available < 12 && !page.isEmpty()) {
                    newPage();
                    continue;
                }
                int last = max;
                for (StaticLayout cell : cells) {
                    if (first >= cell.getLineCount()) continue;
                    int fit = fitLines(cell, first, available);
                    if (fit < cell.getLineCount()) last = Math.min(last, fit);
                }
                if (last == first && !page.isEmpty()) {
                    newPage();
                    continue;
                }
                last = Math.max(first + 1, last);
                float innerHeight = 0;
                for (StaticLayout cell : cells) {
                    if (first < cell.getLineCount()) innerHeight = Math.max(innerHeight,
                            lineHeight(cell, first, Math.min(cell.getLineCount(), last)));
                }
                float height = Math.min(bounds.height(), innerHeight + 2 * CELL_PADDING);
                for (int column = 0; column < cells.size(); column++) {
                    float x = bounds.left + column * width;
                    float top = y;
                    boolean tinted = paper.color;
                    page.add(canvas -> {
                        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
                        if (header) {
                            border.setColor(tinted ? 0xffe7eef7 : 0xffeeeeee);
                            canvas.drawRect(x, top, x + width, top + height, border);
                        }
                        border.setStyle(Paint.Style.STROKE);
                        border.setStrokeWidth(.4f);
                        border.setColor(0xffa0a0a0);
                        canvas.drawRect(x, top, x + width, top + height, border);
                    });
                    StaticLayout cell = cells.get(column);
                    if (first < cell.getLineCount()) page.add(textFragment(cell, first, x + CELL_PADDING,
                            top + CELL_PADDING, width - 2 * CELL_PADDING, Math.max(0, height - 2 * CELL_PADDING)));
                }
                y += height;
                first = last;
                if (first < max) newPage();
            }
        }
    }

    static StaticLayout textLayout(CharSequence text, float size, boolean bold, float width, boolean color) {
        if (text instanceof Spanned && !color) {
            SpannableString neutral = new SpannableString(text);
            for (ForegroundColorSpan span : neutral.getSpans(0, neutral.length(), ForegroundColorSpan.class)) {
                neutral.removeSpan(span);
            }
            for (BackgroundColorSpan span : neutral.getSpans(0, neutral.length(), BackgroundColorSpan.class)) {
                neutral.removeSpan(span);
            }
            text = neutral;
        }
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setColor(Color.BLACK);
        paint.setTextSize(size);
        paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, Math.max(1, (int) width))
                .setIncludePad(false).setLineSpacing(1, 1).setAlignment(Layout.Alignment.ALIGN_NORMAL).build();
    }

    private static int fitLines(StaticLayout layout, int first, float available) {
        int low = first;
        int high = layout.getLineCount();
        while (low < high) {
            int middle = (low + high + 1) >>> 1;
            if (lineHeight(layout, first, middle) <= available) low = middle;
            else high = middle - 1;
        }
        return low;
    }

    private static int lineHeight(StaticLayout layout, int first, int end) {
        return layout.getLineTop(end) - layout.getLineTop(first);
    }

    private static Draw textFragment(StaticLayout layout, int first, float left, float top,
                                     float width, float height) {
        return canvas -> {
            int save = canvas.save();
            try {
                canvas.clipRect(left, top, left + width, top + height);
                canvas.translate(left, top - layout.getLineTop(first));
                layout.draw(canvas);
            } finally {
                canvas.restoreToCount(save);
            }
        };
    }

    static List<List<Draw>> singleDrawPages(List<Draw> draws) {
        List<List<Draw>> pages = new ArrayList<>(draws.size());
        for (Draw draw : draws) pages.add(Collections.singletonList(draw));
        return pages;
    }
}
