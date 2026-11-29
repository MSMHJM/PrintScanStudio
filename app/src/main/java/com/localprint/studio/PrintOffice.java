package com.localprint.studio;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Basic offline conversion for Office Open XML packages. */
final class PrintOffice {
    private static final int MAX_XML_BYTES = 24 * 1024 * 1024;
    private static final int MAX_EXPANDED_XML = 96 * 1024 * 1024;
    private static final int MAX_XML_NODES = 350_000;
    private static final int MAX_COLUMNS = 256;
    private static final int MAX_CELLS = 250_000;
    private static final int MAX_SHEETS = 100;
    private static final int MAX_SLIDES = 500;

    private PrintOffice() { }

    static PrintText.Content docx(File file) throws IOException {
        try (Package archive = new Package(file)) {
            String part = "word/document.xml";
            Node document = archive.read(part, true);
            Node body = document.child("body");
            if (body == null) throw new IOException("DOCX 文档缺少正文。");
            WordDocument word = new WordDocument(file, part, archive);
            word.blocks(body);
            if (!word.hasContent) {
                throw new IOException("DOCX 没有可预览或打印的内容。若文档含不支持的对象，请先导出 PDF。");
            }
            Node section = body.child("sectPr");
            Node page = section == null ? null : section.child("pgSz");
            String orientation = page == null ? "" : page.attribute("orient");
            boolean landscape = orientation.equals("landscape") || (orientation.isEmpty() && page != null
                    && integer(page.attribute("w"), 0) > integer(page.attribute("h"), 0));
            PrintText.Flow flow = word.flow;
            return paper -> flow.layout(landscape ? paper.landscapeLayout() : paper);
        }
    }

    private static final class WordDocument {
        final PrintText.Flow flow = new PrintText.Flow();
        private final String part;
        private final Package archive;
        private final PrintDocxPictures pictures;
        private Map<String, String> imageParts;
        boolean hasContent;

        WordDocument(File file, String part, Package archive) {
            this.part = part;
            this.archive = archive;
            pictures = new PrintDocxPictures(file);
        }

        void blocks(Node container) throws IOException {
            if (container == null) return;
            for (Node node : container.children) {
                switch (node.name) {
                    case "p":
                        wordParagraph(node, this);
                        break;
                    case "tbl":
                        table(node);
                        break;
                    case "sdt": case "sdtContent": case "customXml": case "ins":
                        blocks(node);
                        break;
                    case "AlternateContent":
                        blocks(wordAlternative(node));
                        break;
                    default:
                        break;
                }
            }
        }

        private void table(Node table) throws IOException {
            List<Node> rowNodes = table.children("tr");
            if (wordPictureNode(table) != null) {
                // Preserve content when the table is used to arrange pictures. Image cells
                // reflow in reading order, since the text-only grid cannot size those cells.
                for (Node row : rowNodes) {
                    for (Node cell : row.children("tc")) blocks(cell);
                }
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (Node row : rowNodes) {
                List<String> cells = new ArrayList<>();
                for (Node cell : row.children("tc")) {
                    StringBuilder text = new StringBuilder();
                    for (Node paragraph : cell.children("p")) {
                        if (text.length() > 0) text.append('\n');
                        appendWordText(paragraph, text);
                    }
                    cells.add(text.toString());
                }
                if (!cells.isEmpty()) rows.add(cells);
            }
            if (rows.isEmpty()) return;
            Node first = rowNodes.get(0).child("trPr");
            flow.table(rows, first != null && enabled(first.child("tblHeader")));
            hasContent = true;
        }

        boolean picture(Node drawing, boolean centered) throws IOException {
            Node reference = wordPictureNode(drawing);
            if (reference == null) return false;
            String id = reference.name.equals("blip") ? reference.attribute("embed") : reference.relationshipId();
            if (id.isEmpty()) return false;
            if (imageParts == null) imageParts = archive.relationships(part, false, "/image");
            PrintDocxPictures.Picture image = pictures.find(archive.zip, imageParts.get(id));
            if (image == null) return false;
            Node extent = drawing.descendant("extent");
            float width = extent == null ? 0 : positive(extent.attribute("cx"), 0) / 12_700f;
            float height = extent == null ? 0 : positive(extent.attribute("cy"), 0) / 12_700f;
            if (width < 1 || height < 1) {
                width = image.width * .75f;
                height = image.height * .75f;
            }
            flow.picture(width, height, centered, image);
            hasContent = true;
            return true;
        }
    }

    private static Node wordAlternative(Node alternate) {
        // A compatibility branch may contain the same drawing or text box as its fallback.
        // Visit exactly one branch, favoring the standard DrawingML or WordprocessingML content.
        for (Node choice : alternate.children("Choice")) {
            if (wordPictureNode(choice) != null || choice.descendant("p") != null) return choice;
        }
        Node fallback = alternate.child("Fallback");
        return fallback != null ? fallback : alternate.child("Choice");
    }

    private static Node wordPictureNode(Node node) {
        if (node.name.equals("del")) return null;
        if (node.name.equals("blip") && !node.attribute("embed").isEmpty() || node.name.equals("imagedata")) {
            return node;
        }
        for (Node child : node.children) {
            Node picture = wordPictureNode(child);
            if (picture != null) return picture;
        }
        return null;
    }

    private static void wordParagraph(Node paragraph, WordDocument word) throws IOException {
        Node props = paragraph.child("pPr");
        String style = props == null || props.child("pStyle") == null ? ""
                : props.child("pStyle").attribute("val");
        boolean title = style.equalsIgnoreCase("Title") || style.startsWith("Heading") || style.startsWith("标题");
        boolean list = props != null && props.child("numPr") != null;
        Node alignment = props == null ? null : props.child("jc");
        boolean centered = alignment != null && alignment.attribute("val").equals("center");
        if (props != null && enabled(props.child("pageBreakBefore"))) word.flow.pageBreak();
        WordParagraph result = new WordParagraph(word, title ? 17 : 11, title, list, centered);
        result.visit(paragraph, null);
        result.finish();
    }

    private static final class WordParagraph {
        private final WordDocument word;
        private final float size;
        private final boolean bold;
        private final boolean centered;
        private SpannableStringBuilder text = new SpannableStringBuilder();
        private boolean emitted;

        WordParagraph(WordDocument word, float size, boolean bold, boolean list, boolean centered) {
            this.word = word;
            this.size = size;
            this.bold = bold;
            this.centered = centered;
            if (list) text.append("•  ");
        }

        void visit(Node node, Node props) throws IOException {
            switch (node.name) {
                case "pPr": case "rPr": case "del": return;
                case "r": props = node.child("rPr"); break;
                case "t":
                    String value = node.text();
                    if (!word.hasContent && value.codePoints().anyMatch(code -> !Character.isWhitespace(code)
                            && !Character.isSpaceChar(code) && !Character.isISOControl(code)
                            && Character.getType(code) != Character.FORMAT)) word.hasContent = true;
                    append(value, props);
                    return;
                case "tab": append("    ", props); return;
                case "noBreakHyphen": word.hasContent = true; append("‑", props); return;
                case "br":
                    if (node.attribute("type").equals("page")) {
                        flush();
                        word.flow.pageBreak();
                        emitted = true;
                    } else append("\n", props);
                    return;
                case "cr": append("\n", props); return;
                case "drawing": case "pict":
                    if (wordPictureNode(node) != null) {
                        flush();
                        if (word.picture(node, centered)) {
                            emitted = true;
                            return;
                        }
                    }
                    break;
                case "AlternateContent":
                    Node branch = wordAlternative(node);
                    if (branch != null) visit(branch, props);
                    return;
                default: break;
            }
            for (Node child : node.children) visit(child, props);
        }

        void append(String value, Node props) {
            int start = text.length();
            text.append(value);
            int end = text.length();
            if (start == end || props == null) return;
            boolean strong = enabled(props.child("b"));
            boolean italic = enabled(props.child("i"));
            if (strong || italic) span(new StyleSpan((strong ? Typeface.BOLD : 0) | (italic ? Typeface.ITALIC : 0)), start, end);
            if (enabled(props.child("u"))) span(new UnderlineSpan(), start, end);
            Node color = props.child("color");
            if (color != null && color.attribute("val").matches("[0-9a-fA-F]{6}")) {
                span(new ForegroundColorSpan(Color.parseColor("#" + color.attribute("val"))), start, end);
            }
            Node fontSize = props.child("sz");
            if (fontSize != null) {
                float points = Math.max(6, Math.min(40, positive(fontSize.attribute("val"), size * 2) / 2));
                span(new RelativeSizeSpan(points / size), start, end);
            }
        }

        private void span(Object span, int start, int end) {
            text.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        private void flush() {
            if (text.length() == 0) return;
            word.flow.paragraph(text, size, bold);
            text = new SpannableStringBuilder();
            emitted = true;
        }

        void finish() {
            if (text.length() > 0 || !emitted) word.flow.paragraph(text, size, bold);
        }
    }

    private static boolean enabled(Node node) {
        if (node == null) return false;
        String value = node.attribute("val");
        return !value.equals("0") && !value.equals("false") && !value.equals("none") && !value.equals("off");
    }

    private static void appendWordText(Node node, StringBuilder result) {
        if (node.name.equals("t")) result.append(node.text());
        else if (node.name.equals("tab")) result.append("    ");
        else if (node.name.equals("br") || node.name.equals("cr")) result.append('\n');
        else if (node.name.equals("AlternateContent")) {
            Node branch = wordAlternative(node);
            if (branch != null) appendWordText(branch, result);
        } else if (!node.name.equals("del")) {
            for (Node child : node.children) appendWordText(child, result);
        }
    }

    static PrintText.Content xlsx(File file) throws IOException {
        try (Package archive = new Package(file)) {
            String path = "xl/workbook.xml";
            Node workbook = archive.read(path, true);
            Node sheets = workbook.child("sheets");
            if (sheets == null) throw new IOException("XLSX 文件缺少工作表。");
            Map<String, String> relationships = archive.relationships(path);
            List<String> shared = new ArrayList<>();
            Node strings = archive.read("xl/sharedStrings.xml", false);
            if (strings != null) {
                for (Node item : strings.children("si")) shared.add(spreadsheetText(item));
            }
            List<Integer> formats = new ArrayList<>();
            Node styles = archive.read("xl/styles.xml", false);
            Node cells = styles == null ? null : styles.child("cellXfs");
            if (cells != null) {
                for (Node xf : cells.children("xf")) formats.add(integer(xf.attribute("numFmtId"), 0));
            }
            Node properties = workbook.child("workbookPr");
            boolean epoch1904 = properties != null && (properties.attribute("date1904").equals("1")
                    || properties.attribute("date1904").equalsIgnoreCase("true"));
            List<Node> declarations = sheets.children("sheet");
            if (declarations.size() > MAX_SHEETS) throw new IOException("XLSX 工作表超过 100 张。");
            List<WorksheetFlow> worksheets = new ArrayList<>();
            int totalCells = 0;
            for (Node sheet : declarations) {
                if (sheet.attribute("state").equals("hidden") || sheet.attribute("state").equals("veryHidden")) continue;
                String target = relationships.get(sheet.relationshipId());
                if (target == null) continue;
                Node worksheet = archive.read(target, true);
                Node data = worksheet.child("sheetData");
                List<List<String>> rows = new ArrayList<>();
                if (data != null) {
                    for (Node row : data.children("row")) {
                        List<String> values = new ArrayList<>();
                        for (Node cell : row.children("c")) {
                            String value = cellValue(cell, shared, formats, epoch1904);
                            int column = columnIndex(cell.attribute("r"), values.size());
                            if (column >= MAX_COLUMNS) {
                                if (value.isEmpty()) continue;
                                throw new IOException("XLSX 包含超出 256 列的内容。");
                            }
                            while (values.size() <= column) values.add("");
                            values.set(column, value);
                        }
                        if (!values.isEmpty()) {
                            totalCells += values.size();
                            if (totalCells > MAX_CELLS) throw new IOException("XLSX 包含太多单元格。");
                            rows.add(values);
                        }
                    }
                }
                PrintText.Flow flow = new PrintText.Flow();
                flow.paragraph(sheet.attribute("name"), 16, true);
                flow.table(rows, false);
                Node setup = worksheet.child("pageSetup");
                worksheets.add(new WorksheetFlow(flow, setup == null ? "" : setup.attribute("orientation")));
            }
            if (worksheets.isEmpty()) throw new IOException("XLSX 没有可打印的工作表。");
            return paper -> {
                PrintText.Rendered result = new PrintText.Rendered();
                for (WorksheetFlow worksheet : worksheets) {
                    result.append(worksheet.flow.layoutTable(paper, worksheet.orientation));
                }
                return result;
            };
        }
    }

    private record WorksheetFlow(PrintText.Flow flow, String orientation) { }

    private static int columnIndex(String coordinate, int fallback) {
        int column = 0;
        for (int i = 0; i < coordinate.length(); i++) {
            char c = coordinate.charAt(i);
            if (c < 'A' || c > 'Z') break;
            column = Math.min(MAX_COLUMNS + 1, column * 26 + c - 'A' + 1);
        }
        return column == 0 ? fallback : column - 1;
    }

    private static String spreadsheetText(Node node) {
        StringBuilder result = new StringBuilder();
        for (Node child : node.children) {
            if (child.name.equals("t")) result.append(child.text());
            else if (child.name.equals("r")) result.append(spreadsheetText(child));
        }
        return result.toString();
    }

    private static String cellValue(Node cell, List<String> shared, List<Integer> formats, boolean epoch1904) {
        String type = cell.attribute("t");
        if (type.equals("inlineStr")) {
            Node inline = cell.child("is");
            return inline == null ? "" : spreadsheetText(inline);
        }
        Node value = cell.child("v");
        if (value == null || value.text().isEmpty()) {
            Node formula = cell.child("f");
            return formula == null || formula.text().isEmpty() ? "" : "=" + formula.text();
        }
        String raw = value.text();
        if (type.equals("s")) {
            int index = integer(raw, -1);
            return index >= 0 && index < shared.size() ? shared.get(index) : "";
        }
        if (type.equals("b")) return raw.equals("1") ? "TRUE" : "FALSE";
        if (!type.isEmpty() && !type.equals("n")) return raw;
        int style = integer(cell.attribute("s"), 0);
        int format = style >= 0 && style < formats.size() ? formats.get(style) : 0;
        if (format >= 14 && format <= 22) {
            try {
                double serial = Double.parseDouble(raw);
                long wholeDays = (long) Math.floor(serial);
                LocalDate epoch = epoch1904 ? LocalDate.of(1904, 1, 1)
                        : LocalDate.of(1899, 12, wholeDays < 60 ? 31 : 30);
                String date = !epoch1904 && wholeDays == 60 ? "1900-02-29" : epoch.plusDays(wholeDays).toString();
                if (format <= 17) return date;
                long seconds = Math.min(86_399, Math.max(0, Math.round((serial - wholeDays) * 86_400)));
                String time = LocalTime.ofSecondOfDay(seconds).toString();
                return format == 22 ? date + " " + time : time;
            } catch (RuntimeException ignored) { }
        }
        return raw;
    }

    static PrintText.Content pptx(File file) throws IOException {
        try (Package archive = new Package(file)) {
            String path = "ppt/presentation.xml";
            Node presentation = archive.read(path, true);
            Node size = presentation.child("sldSz");
            float slideWidth = size == null ? 9_144_000 : positive(size.attribute("cx"), 9_144_000);
            float slideHeight = size == null ? 6_858_000 : positive(size.attribute("cy"), 6_858_000);
            Node order = presentation.child("sldIdLst");
            if (order == null) throw new IOException("PPTX 文件没有幻灯片。");
            Map<String, String> relationships = archive.relationships(path);
            List<Node> declarations = order.children("sldId");
            if (declarations.size() > MAX_SLIDES) throw new IOException("PPTX 幻灯片超过 500 张。");
            List<List<Shape>> slides = new ArrayList<>();
            for (Node entry : declarations) {
                String target = relationships.get(entry.relationshipId());
                if (target == null) continue;
                Node slide = archive.read(target, true);
                if (slide.attribute("show").equals("0") || slide.attribute("show").equals("false")) continue;
                List<Shape> shapes = new ArrayList<>();
                slideShapes(slide, shapes);
                slides.add(shapes);
            }
            if (slides.isEmpty()) throw new IOException("PPTX 没有可打印的幻灯片。");
            return paper -> {
                PrintEngine.Paper slidePaper = slideWidth > slideHeight ? paper.landscapeLayout() : paper;
                List<PrintText.Draw> pageDraws = new ArrayList<>();
                RectF slide = PrintEngine.fit(slideWidth, slideHeight, slidePaper.textBounds());
                for (List<Shape> shapes : slides) {
                    pageDraws.add(layoutSlide(shapes, slide, slideWidth, slideHeight, slidePaper.color));
                }
                return new PrintText.Rendered(slidePaper, PrintText.singleDrawPages(pageDraws));
            };
        }
    }

    private static final class Shape {
        RectF geometry;
        final List<SlideLine> lines = new ArrayList<>();
        int fill = Color.TRANSPARENT;
    }

    private static final class SlideLine {
        final String text;
        final float size;
        final boolean bold;

        SlideLine(String text, float size, boolean bold) {
            this.text = text;
            this.size = size;
            this.bold = bold;
        }
    }

    private static void slideShapes(Node parent, List<Shape> shapes) {
        for (Node node : parent.children) {
            if (node.name.equals("sp") || node.name.equals("graphicFrame")) {
                Shape shape = new Shape();
                Node properties = node.child("spPr");
                Node transform = properties == null ? node.child("xfrm") : properties.child("xfrm");
                if (transform != null) {
                    Node offset = transform.child("off");
                    Node extent = transform.child("ext");
                    if (offset != null && extent != null) {
                        float x = integer(offset.attribute("x"), 0);
                        float y = integer(offset.attribute("y"), 0);
                        float w = integer(extent.attribute("cx"), 0);
                        float h = integer(extent.attribute("cy"), 0);
                        if (w > 0 && h > 0) shape.geometry = new RectF(x, y, x + w, y + h);
                    }
                }
                boolean title = false;
                Node nv = node.child("nvSpPr");
                Node nvPr = nv == null ? null : nv.child("nvPr");
                Node placeholder = nvPr == null ? null : nvPr.child("ph");
                if (placeholder != null) title = placeholder.attribute("type").toLowerCase(java.util.Locale.ROOT).contains("title");
                Node fill = properties == null ? null : properties.child("solidFill");
                Node rgb = fill == null ? null : fill.child("srgbClr");
                if (rgb != null && rgb.attribute("val").matches("[0-9a-fA-F]{6}")) {
                    shape.fill = Color.parseColor("#" + rgb.attribute("val"));
                }
                slideLines(node, shape, title);
                if (!shape.lines.isEmpty() || shape.fill != Color.TRANSPARENT) shapes.add(shape);
            } else {
                slideShapes(node, shapes);
            }
        }
    }

    private static void slideLines(Node node, Shape shape, boolean title) {
        if (node.name.equals("p")) {
            StringBuilder text = new StringBuilder();
            float size = 0;
            boolean bold = title;
            for (Node part : node.children) {
                if (part.name.equals("br")) {
                    text.append('\n');
                    continue;
                }
                if (!part.name.equals("r") && !part.name.equals("fld")) continue;
                Node value = part.child("t");
                if (value != null) text.append(value.text());
                Node properties = part.child("rPr");
                if (properties != null) {
                    size = Math.max(size, positive(properties.attribute("sz"), 0) / 100f);
                    bold |= properties.attribute("b").equals("1");
                }
            }
            if (text.length() > 0) shape.lines.add(new SlideLine(text.toString(),
                    size > 0 ? Math.min(120, size) : title ? 32 : 20, bold));
            return;
        }
        for (Node child : node.children) slideLines(child, shape, title);
    }

    private static PrintText.Draw layoutSlide(List<Shape> shapes, RectF slide, float width, float height,
                                              boolean color) {
        List<PrintText.Draw> draw = new ArrayList<>();
        float scale = slide.width() / width;
        float fontScale = scale * 12_700;
        float fallbackTop = slide.top + slide.height() * .08f;
        for (Shape shape : shapes) {
            RectF box;
            if (shape.geometry == null) {
                box = new RectF(slide.left + slide.width() * .07f, fallbackTop,
                        slide.right - slide.width() * .07f, slide.bottom);
            } else {
                RectF g = shape.geometry;
                box = new RectF(slide.left + g.left * scale, slide.top + g.top * scale,
                        slide.left + g.right * scale, slide.top + g.bottom * scale);
            }
            if (box.isEmpty()) continue;
            if (shape.fill != Color.TRANSPARENT && shape.geometry != null) {
                draw.add(canvas -> {
                    Paint paint = new Paint();
                    paint.setColor(color ? shape.fill : 0xffdddddd);
                    canvas.drawRect(box, paint);
                });
            }
            float y = box.top + 3;
            for (SlideLine line : shape.lines) {
                StaticLayout text = PrintText.textLayout(line.text, Math.max(4, line.size * fontScale), line.bold,
                        box.width() - 6, color);
                float top = y;
                draw.add(canvas -> {
                    int save = canvas.save();
                    try {
                        canvas.clipRect(box);
                        canvas.translate(box.left + 3, top);
                        text.draw(canvas);
                    } finally {
                        canvas.restoreToCount(save);
                    }
                });
                y += text.getHeight() + 3;
                if (y >= box.bottom) break;
            }
            if (shape.geometry == null) fallbackTop = y + 4;
        }
        return canvas -> {
            int save = canvas.save();
            try {
                canvas.clipRect(slide);
                for (PrintText.Draw operation : draw) operation.draw(canvas);
            } finally {
                canvas.restoreToCount(save);
            }
        };
    }

    private static int integer(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (NumberFormatException ignored) { return fallback; }
    }

    private static float positive(String value, float fallback) {
        try {
            float parsed = Float.parseFloat(value);
            return Float.isFinite(parsed) && parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) { return fallback; }
    }

    private static final class Package implements AutoCloseable {
        private final ZipFile zip;
        private int expanded;

        Package(File file) throws IOException { this.zip = new ZipFile(file); }

        Map<String, String> relationships(String base) throws IOException {
            return relationships(base, true, null);
        }

        Map<String, String> relationships(String base, boolean required, String typeSuffix) throws IOException {
            int slash = base.lastIndexOf('/');
            String parent = slash < 0 ? "" : base.substring(0, slash + 1);
            Node list = read(parent + "_rels/" + base.substring(slash + 1) + ".rels", required);
            if (list == null) return Collections.emptyMap();
            Map<String, String> relationships = new HashMap<>();
            for (Node relation : list.children("Relationship")) {
                if (relation.attribute("TargetMode").equalsIgnoreCase("External")) continue;
                if (typeSuffix != null && !relation.attribute("Type").endsWith(typeSuffix)) continue;
                String target = resolve(parent, relation.attribute("Target"));
                if (target != null) relationships.put(relation.attribute("Id"), target);
            }
            return relationships;
        }

        private String resolve(String parent, String target) {
            if (target.isEmpty() || target.contains(":") || target.contains("\\")) return null;
            String path = target.startsWith("/") ? target.substring(1) : parent + target;
            List<String> components = new ArrayList<>();
            for (String component : path.split("/")) {
                if (component.equals("..")) {
                    if (components.isEmpty()) return null;
                    components.remove(components.size() - 1);
                } else if (!component.isEmpty() && !component.equals(".")) components.add(component);
            }
            return String.join("/", components);
        }

        Node read(String path, boolean required) throws IOException {
            ZipEntry entry = zip.getEntry(path);
            if (entry == null) {
                if (required) throw new IOException("Office 文档缺少组件：" + path);
                return null;
            }
            if (entry.getSize() > MAX_XML_BYTES) throw new IOException("Office 文档组件超过大小限制。");
            try (InputStream input = new Limits(zip.getInputStream(entry))) {
                XmlPullParser parser = Xml.newPullParser();
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
                parser.setInput(input, null);
                List<Node> stack = new ArrayList<>();
                Node root = null;
                int count = 0;
                for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT; event = parser.nextToken()) {
                    if (event == XmlPullParser.DOCDECL) throw new IOException("Office 文档中的 XML 声明不受支持。");
                    if (event == XmlPullParser.START_TAG) {
                        if (stack.size() >= 128 || ++count > MAX_XML_NODES) throw new IOException("Office XML 结构过大。");
                        Node node = new Node(parser);
                        if (stack.isEmpty()) root = node;
                        else stack.get(stack.size() - 1).add(node);
                        stack.add(node);
                    } else if (event == XmlPullParser.END_TAG) {
                        stack.remove(stack.size() - 1);
                    } else if (event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT
                            || event == XmlPullParser.ENTITY_REF) {
                        if (!stack.isEmpty() && parser.getText() != null) stack.get(stack.size() - 1).append(parser.getText());
                    }
                }
                if (root == null) throw new IOException("Office 文档组件内容为空：" + path);
                return root;
            } catch (XmlPullParserException e) {
                throw new IOException("无法解析 Office 文档组件：" + path, e);
            }
        }

        @Override public void close() throws IOException { zip.close(); }

        private final class Limits extends FilterInputStream {
            private int partBytes;

            Limits(InputStream input) { super(input); }

            private void count(int bytes) throws IOException {
                if (bytes <= 0) return;
                partBytes += bytes;
                expanded += bytes;
                if (partBytes > MAX_XML_BYTES || expanded > MAX_EXPANDED_XML) {
                    throw new IOException("Office 文档解压后超过大小限制。");
                }
            }

            @Override public int read() throws IOException {
                int result = in.read();
                if (result != -1) count(1);
                return result;
            }

            @Override public int read(byte[] data, int offset, int length) throws IOException {
                int result = in.read(data, offset, length);
                count(result);
                return result;
            }
        }
    }

    private static final class Node {
        final String name;
        private final Map<String, String> attributes;
        private String relationship = "";
        List<Node> children = Collections.emptyList();
        private StringBuilder text;

        Node(XmlPullParser parser) {
            name = parser.getName();
            int size = parser.getAttributeCount();
            attributes = size == 0 ? Collections.emptyMap() : new HashMap<>();
            for (int i = 0; i < size; i++) {
                String key = parser.getAttributeName(i);
                String value = parser.getAttributeValue(i);
                String namespace = parser.getAttributeNamespace(i);
                if (key.equals("id") && namespace != null && namespace.endsWith("/relationships")) relationship = value;
                else attributes.put(key, value);
            }
        }

        void add(Node node) {
            if (children.isEmpty()) children = new ArrayList<>();
            children.add(node);
        }

        void append(String value) {
            if (!name.equals("t") && !name.equals("v") && !name.equals("f")) return;
            if (text == null) text = new StringBuilder();
            text.append(value);
        }

        Node child(String tag) {
            for (Node node : children) if (node.name.equals(tag)) return node;
            return null;
        }

        Node descendant(String tag) {
            for (Node node : children) {
                if (node.name.equals(tag)) return node;
                Node match = node.descendant(tag);
                if (match != null) return match;
            }
            return null;
        }

        List<Node> children(String tag) {
            List<Node> matches = new ArrayList<>();
            for (Node node : children) if (node.name.equals(tag)) matches.add(node);
            return matches;
        }

        String relationshipId() { return relationship; }
        String text() { return text == null ? "" : text.toString(); }
        String attribute(String key) { return attributes.getOrDefault(key, ""); }
    }
}
