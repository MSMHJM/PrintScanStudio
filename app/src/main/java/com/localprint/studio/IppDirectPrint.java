package com.localprint.studio;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Negotiates a document format and sends the locally encoded job to the selected IPP queue. */
final class IppDirectPrint {
    private static final String IPP = "application/ipp";
    private static final int GET_PRINTER_ATTRIBUTES = 0x000b;
    private static final int PRINT_JOB = 0x0002;
    private static final int VERSION_1_1 = 0x0101;
    private static final int VERSION_2_0 = 0x0200;
    private static final int VERSION_NOT_SUPPORTED = 0x0503;
    private static final int OPERATION_ATTRIBUTES = 0x01;
    private static final int JOB_ATTRIBUTES = 0x02;
    private static final int END_ATTRIBUTES = 0x03;
    private static final int PRINTER_ATTRIBUTES = 0x04;
    private static final int INTEGER = 0x21;
    private static final int BOOLEAN = 0x22;
    private static final int ENUM = 0x23;
    private static final int RESOLUTION = 0x32;
    private static final int RANGE = 0x33;
    private static final int BEGIN_COLLECTION = 0x34;
    private static final int END_COLLECTION = 0x37;
    private static final int MEMBER_NAME = 0x4a;
    private static final byte[] EMPTY = new byte[0];
    private static final int NAME = 0x42;
    private static final int KEYWORD = 0x44;
    private static final int URI_TAG = 0x45;
    private static final int CHARSET = 0x47;
    private static final int LANGUAGE = 0x48;
    private static final int MIME = 0x49;
    private static final int MAX_RESPONSE_BYTES = 128 * 1024;
    static final long MAX_DOCUMENT_BYTES = 256L * 1024 * 1024;
    private static final int PREFLIGHT_MS = 10_000;
    private static final int SUBMIT_MS = 120_000;
    private static final AtomicInteger REQUEST_ID = new AtomicInteger(1);
    private static final BooleanSupplier NEVER_CANCELLED = () -> false;
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(
            4, 4, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), runnable -> {
                Thread thread = new Thread(runnable, "direct-print");
                thread.setDaemon(true);
                return thread;
            });

    static { IO.allowCoreThreadTimeOut(true); }

    private final URI queue;
    private final URL address;
    private final IppPrinterProbe.ConnectionFactory connections;

    IppDirectPrint(String endpoint, IppPrinterProbe.ConnectionFactory factory) {
        queue = IppPrinterProbe.normalizeEndpoint(endpoint);
        String protocol = "ipps".equals(queue.getScheme()) ? "https" : "http";
        String query = queue.getRawQuery() == null ? "" : "?" + queue.getRawQuery();
        try {
            address = URI.create(protocol + "://" + queue.getRawAuthority() + queue.getRawPath() + query).toURL();
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无效的 IPP 地址。", invalid);
        }
        connections = factory == null ? url -> url.openConnection(Proxy.NO_PROXY) : factory;
    }

    enum Format {
        PDF("application/pdf", "PDF", "%PDF-"),
        PWG("image/pwg-raster", "PWG Raster", "RaS2"),
        URF("image/urf", "Apple Raster", "UNIRAST\0"),
        PCLM("application/PCLm", "PCLm", "%PDF-1.7\n%PCLm 1.0\n");

        final String mime;
        final String label;
        final byte[] signature;

        Format(String mime, String label, String signature) {
            this.mime = mime;
            this.label = label;
            this.signature = signature.getBytes(StandardCharsets.US_ASCII);
        }
    }

    static final class Plan {
        final Format format;
        final RasterOutput.Pixels pixels;
        final int dpi, stripRows, repetitions;
        final boolean color;
        private final String media, photoType, colorMode, sides;
        private final PrintMedia sheet;
        private final boolean useSizeName;
        private final int version, copiesAttribute;

        private Plan(Format format, RasterOutput.Pixels pixels, int dpi, int stripRows, int repetitions,
                     boolean color, String media, PrintMedia sheet, String photoType, boolean useSizeName,
                     String colorMode, String sides, int version, int copiesAttribute) {
            this.format = format;
            this.pixels = pixels;
            this.dpi = dpi;
            this.stripRows = stripRows;
            this.repetitions = repetitions;
            this.color = color;
            this.media = media;
            this.sheet = sheet;
            this.photoType = photoType;
            this.useSizeName = useSizeName;
            this.colorMode = colorMode;
            this.sides = sides;
            this.version = version;
            this.copiesAttribute = copiesAttribute;
        }

        boolean sameOutput(Plan other) {
            return format == other.format && pixels == other.pixels && dpi == other.dpi
                    && stripRows == other.stripRows && color == other.color
                    && repetitions == other.repetitions && copiesAttribute == other.copiesAttribute
                    && Objects.equals(media, other.media) && Objects.equals(photoType, other.photoType)
                    && useSizeName == other.useSizeName;
        }
    }

    static final class Capabilities {
        final boolean acceptingJobs;
        private final Response response;
        private final int version;

        private Capabilities(Response response, int version) {
            this.version = version;
            this.response = response;
            acceptingJobs = response.acceptingJobs;
        }

        boolean canPrint() {
            return response.supportsPrintJob && (canEncode(Format.PDF) || canEncode(Format.PWG)
                    || canEncode(Format.URF) || canEncode(Format.PCLM));
        }

        String formatLabels() {
            List<String> labels = new ArrayList<>();
            for (Format format : Format.values()) {
                if (canEncode(format)) labels.add(format.label);
            }
            return String.join(" / ", labels);
        }

        private boolean canEncode(Format format) {
            if (!response.formats.contains(format)) return false;
            if (format == Format.PWG || format == Format.URF) return pixels(format, false) != null;
            return true;
        }

        private boolean supportsCopies(int count) {
            return count == 1 && response.defaultCopies == 1 || copiesAttribute(count) > 0;
        }

        private int copiesAttribute(int count) {
            for (int[] range : response.copies) {
                if (count >= range[0] && count <= range[1]) return count;
            }
            return 0;
        }

        Plan plan(PrintMedia page, int requestedDpi, boolean wantsColor, int copies) throws IOException {
            if (!canPrint()) throw new IOException("打印机未公布本应用支持的 IPP 打印格式。");
            if (!acceptingJobs) throw new IOException("打印机当前不接收新任务。");
            if (requestedDpi < 1 || requestedDpi > 1200 || copies < 1) throw new IOException("打印设置无效。");
            String media = null;
            String photoType = null;
            boolean useSizeName = false;
            if (page != null) {
                if (!response.media.isEmpty()) media = mediaKeyword(page);
                if (page.photo) {
                    photoType = photoType();
                    if (photoType == null && page != PrintMedia.PHOTO_4X6) {
                        throw new IOException("此打印队列未公布光面相纸类型。请选择支持相纸的打印队列。");
                    }
                    if (photoType != null) {
                        if (media == null) media = page.keyword;
                        useSizeName = !response.mediaCol.contains("media-size");
                    }
                }
            }
            int jobCopies = copiesAttribute(copies);
            int repetitions = 1;
            if (!supportsCopies(copies)) {
                if (!supportsCopies(1)) throw new IOException("打印机不支持所选打印份数。");
                jobCopies = copiesAttribute(1);
                repetitions = copies;
            }
            boolean color = wantsColor && response.colorSupported
                    && (response.colorModes.isEmpty() || response.colorModes.contains("color")
                    || response.colorModes.contains("auto"));
            Format format = chooseFormat(color);
            RasterOutput.Pixels pixelFormat = pixels(format, color);
            if (format != Format.PDF) color &= pixelFormat == RasterOutput.Pixels.RGB;
            int dpi = requestedDpi;
            switch (format) {
                case PWG: dpi = nearest(response.pwgDpi, response.printerDpi, requestedDpi); break;
                case URF: dpi = nearest(response.appleDpi, response.printerDpi, requestedDpi); break;
                case PCLM: dpi = nearest(response.pclmDpi, response.printerDpi, requestedDpi); break;
                default: break;
            }
            String colorMode = color ? "color" : "monochrome";
            return new Plan(format, pixelFormat, dpi, response.pclmStripRows, repetitions, color, media,
                    page, photoType, useSizeName, response.colorModes.contains(colorMode) ? colorMode : null,
                    response.sides.contains("one-sided") ? "one-sided" : null, version, jobCopies);
        }

        private String mediaKeyword(PrintMedia page) throws IOException {
            if (response.media.contains(page.keyword)) return page.keyword;
            if (page == PrintMedia.PHOTO_5X7) {
                for (String alias : new String[]{"na_index-5x7_5x7in", "oe_photo-5x7_5x7in"}) {
                    if (response.media.contains(alias)) return alias;
                }
            }
            throw new IOException("打印机未公布所选纸张，请选择设备支持的尺寸。");
        }

        private String photoType() {
            if (!response.mediaCol.contains("media-type") || !(response.mediaCol.contains("media-size")
                    || response.mediaCol.contains("media-size-name"))) return null;
            for (String candidate : new String[]{"photographic-glossy", "photographic-high-gloss",
                    "photographic", "photo-glossy", "glossy"}) {
                if (response.mediaTypes.contains(candidate)) return candidate;
            }
            return null;
        }

        private Format chooseFormat(boolean color) {
            // Prefer PDF when available. Otherwise avoid discarding color if any usable format carries RGB.
            for (Format format : Format.values()) {
                if (canEncode(format) && (!color || format == Format.PDF || pixels(format, true) == RasterOutput.Pixels.RGB)) {
                    return format;
                }
            }
            for (Format format : Format.values()) {
                if (canEncode(format)) return format;
            }
            throw new IllegalStateException("No compatible format");
        }

        private RasterOutput.Pixels pixels(Format format, boolean color) {
            if (format == Format.PDF || format == Format.PCLM) {
                return color ? RasterOutput.Pixels.RGB : RasterOutput.Pixels.GRAY;
            }
            Set<String> types = format == Format.PWG ? response.pwgPixels : response.applePixels;
            String rgb = format == Format.PWG ? "srgb_8" : "srgb24";
            String gray = format == Format.PWG ? "sgray_8" : "w8";
            if (types.isEmpty()) return color ? RasterOutput.Pixels.RGB : RasterOutput.Pixels.GRAY;
            if (color && types.contains(rgb)) return RasterOutput.Pixels.RGB;
            if (types.contains(gray)) return RasterOutput.Pixels.GRAY;
            if (types.contains(rgb)) return RasterOutput.Pixels.RGB;
            if (format == Format.PWG && types.contains("black_8")) return RasterOutput.Pixels.BLACK8;
            if (format == Format.PWG && types.contains("black_1")) return RasterOutput.Pixels.BLACK1;
            return null;
        }

        private static int nearest(Set<Integer> preferred, Set<Integer> generic, int requested) {
            Set<Integer> candidates = preferred.isEmpty() ? generic : preferred;
            int result = 300; // Driverless devices normally publish format-specific resolutions.
            int difference = Integer.MAX_VALUE;
            for (int value : candidates) {
                int delta = Math.abs(value - requested);
                if (delta < difference) {
                    result = value;
                    difference = delta;
                }
            }
            return result;
        }
    }

    static final class Job {
        /** The queue's IPP job ID, or -1 when the device omitted it. */
        public final int id;
        /** An IPP successful status code. Values 0x0001 and 0x0002 describe changes to attributes. */
        public final int status;
        /** A printer-reported IPP URI, or null. It is never contacted by this client. */
        public final String uri;

        private Job(Response response) {
            id = response.jobId;
            status = response.status;
            uri = response.jobUri;
        }
    }

    /** The transport failed after job submission began. The printer may already have accepted the job. */
    static final class SubmissionUncertainException extends IOException {
        SubmissionUncertainException(IOException cause) {
            super("无法确认打印任务是否已接收。请先查看打印机队列，再决定是否重试。", cause);
        }
    }

    Capabilities getCapabilities() throws IOException {
        return getCapabilities(NEVER_CANCELLED);
    }

    Capabilities getCapabilities(BooleanSupplier cancelled) throws IOException {
        return bounded(PREFLIGHT_MS, cancelled, deadline -> query(deadline, cancelled));
    }

    Job submit(File file, String jobName, Plan plan, BooleanSupplier cancelled) throws IOException {
        if (file == null || !file.isFile()) throw new IOException("找不到待打印的文件。");
        long length = file.length();
        if (length <= plan.format.signature.length || length > MAX_DOCUMENT_BYTES) {
            throw new IOException("待打印文件大小无效或超过 256 MB。");
        }
        Transfer transfer = new Transfer();
        try {
            return bounded(SUBMIT_MS, cancelled, deadline -> {
                try (BufferedInputStream document = new BufferedInputStream(new FileInputStream(file))) {
                    int signatureSize = plan.format.signature.length;
                    document.mark(signatureSize);
                    if (!Arrays.equals(readBytes(document, signatureSize), plan.format.signature)) {
                        throw new IOException("待打印文件与所选打印格式不符。");
                    }
                    document.reset();
                    Response response = exchange(PRINT_JOB, plan.version, jobName, plan,
                            document, length, deadline, cancelled, transfer);
                    return new Job(response);
                }
            });
        } catch (RemoteRejection rejected) {
            throw rejected;
        } catch (IOException failure) {
            if (transfer.stop()) throw new SubmissionUncertainException(failure);
            throw failure;
        }
    }

    private Capabilities query(long deadline, BooleanSupplier cancelled) throws IOException {
        int version = VERSION_1_1;
        Response response = exchange(GET_PRINTER_ATTRIBUTES, version, null, null, null, 0,
                deadline, cancelled, null);
        if (response.status == VERSION_NOT_SUPPORTED) {
            version = response.version == VERSION_1_1 ? VERSION_2_0 : response.version;
            response = exchange(GET_PRINTER_ATTRIBUTES, version, null, null, null, 0,
                    deadline, cancelled, null);
        }
        if (!isSuccess(response.status)) throw rejection(response.status);
        if (!response.hasPrinterGroup) throw malformed();
        return new Capabilities(response, version);
    }

    private Response exchange(int operation, int version, String jobName, Plan plan, InputStream document,
                              long documentLength, long deadline, BooleanSupplier cancelled, Transfer transfer)
            throws IOException {
        int requestId = REQUEST_ID.getAndUpdate(id -> id == Integer.MAX_VALUE ? 1 : id + 1);
        byte[] attributes = request(operation, version, requestId, jobName, plan);
        URLConnection opened = connections.openConnection(address);
        if (!(opened instanceof HttpURLConnection)) throw new IOException("IPP 需要 HTTP 或 HTTPS 连接。");
        HttpURLConnection connection = (HttpURLConnection) opened;
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(remaining(deadline, 4_000));
            connection.setReadTimeout(remaining(deadline, document == null ? 5_000 : 25_000));
            connection.setFixedLengthStreamingMode(attributes.length + documentLength);
            connection.setRequestProperty("Content-Type", IPP);
            connection.setRequestProperty("Accept", IPP);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (document != null) connection.setRequestProperty("Connection", "close");
            checkCancelled(cancelled);
            try (OutputStream output = connection.getOutputStream()) {
                checkCancelled(cancelled);
                if (transfer != null && !transfer.start()) throw new InterruptedIOException("打印操作已取消。");
                output.write(attributes);
                if (document != null) writeDocument(document, documentLength, output, deadline, cancelled);
            }
            checkCancelled(cancelled);
            connection.setReadTimeout(remaining(deadline, document == null ? 5_000 : 25_000));
            int httpStatus = connection.getResponseCode();
            if (httpStatus != HttpURLConnection.HTTP_OK) {
                String text = "打印机返回 HTTP " + httpStatus + "。";
                if (httpStatus == 401 || httpStatus == 403 || httpStatus == 404 || httpStatus == 426) {
                    throw new RemoteRejection(text);
                }
                throw new IOException(text);
            }
            String type = connection.getContentType();
            if (type == null || !IPP.equalsIgnoreCase(type.split(";", 2)[0].trim())) throw malformed();
            if (connection.getContentLengthLong() > MAX_RESPONSE_BYTES) throw malformed();
            try (InputStream input = connection.getInputStream()) {
                Response response = parse(readResponse(input, deadline, cancelled), requestId);
                if (document != null && !isSuccess(response.status)) throw rejection(response.status);
                return response;
            }
        } finally {
            connection.disconnect();
        }
    }

    private byte[] request(int operation, int version, int id, String jobName, Plan plan) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(512);
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeShort(version);
        output.writeShort(operation);
        output.writeInt(id);
        output.writeByte(OPERATION_ATTRIBUTES);
        attribute(output, CHARSET, "attributes-charset", "utf-8");
        attribute(output, LANGUAGE, "attributes-natural-language", "en");
        attribute(output, URI_TAG, "printer-uri", queue.toASCIIString());
        if (operation == GET_PRINTER_ATTRIBUTES) {
            String name = "requested-attributes";
            for (String value : new String[]{"document-format-supported", "operations-supported",
                    "copies-supported", "copies-default", "printer-is-accepting-jobs", "media-supported",
                    "media-col-supported", "media-type-supported",
                    "print-color-mode-supported", "color-supported", "sides-supported", "printer-resolution-supported",
                    "pwg-raster-document-resolution-supported", "pwg-raster-document-type-supported", "urf-supported",
                    "pclm-strip-height-preferred", "pclm-source-resolution-supported"}) {
                attribute(output, KEYWORD, name, value);
                name = "";
            }
        } else {
            attribute(output, NAME, "job-name", safeJobName(jobName));
            attribute(output, BOOLEAN, "ipp-attribute-fidelity", new byte[]{1});
            attribute(output, MIME, "document-format", plan.format.mime);
            if (plan.copiesAttribute > 0 || plan.media != null || plan.colorMode != null || plan.sides != null) {
                output.writeByte(JOB_ATTRIBUTES);
                if (plan.copiesAttribute > 0) {
                    int count = plan.copiesAttribute;
                    attribute(output, INTEGER, "copies", integerBytes(count));
                }
                if (plan.photoType != null) photoMedia(output, plan);
                else if (plan.media != null) attribute(output, KEYWORD, "media", plan.media);
                if (plan.colorMode != null) attribute(output, KEYWORD, "print-color-mode", plan.colorMode);
                if (plan.sides != null) attribute(output, KEYWORD, "sides", plan.sides);
            }
        }
        output.writeByte(END_ATTRIBUTES);
        return bytes.toByteArray();
    }

    private static void photoMedia(DataOutputStream output, Plan plan) throws IOException {
        attribute(output, BEGIN_COLLECTION, "media-col", EMPTY);
        if (plan.useSizeName) {
            attribute(output, MEMBER_NAME, "", "media-size-name");
            attribute(output, KEYWORD, "", plan.media);
        } else {
            attribute(output, MEMBER_NAME, "", "media-size");
            attribute(output, BEGIN_COLLECTION, "", EMPTY);
            attribute(output, MEMBER_NAME, "", "x-dimension");
            attribute(output, INTEGER, "", integerBytes(plan.sheet.width));
            attribute(output, MEMBER_NAME, "", "y-dimension");
            attribute(output, INTEGER, "", integerBytes(plan.sheet.height));
            attribute(output, END_COLLECTION, "", EMPTY);
        }
        attribute(output, MEMBER_NAME, "", "media-type");
        attribute(output, KEYWORD, "", plan.photoType);
        attribute(output, END_COLLECTION, "", EMPTY);
    }

    private static byte[] integerBytes(int value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value};
    }

    private static String safeJobName(String name) {
        String normalized = name == null ? "" : name.replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
        if (normalized.isEmpty()) return "PrintScan Studio";
        // Limit the name to at most 255 UTF-8 octets without splitting surrogate pairs.
        int length = Math.min(normalized.codePointCount(0, normalized.length()), 63);
        return normalized.substring(0, normalized.offsetByCodePoints(0, length));
    }

    private static void attribute(DataOutputStream output, int tag, String name, String value) throws IOException {
        attribute(output, tag, name, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void attribute(DataOutputStream output, int tag, String name, byte[] value) throws IOException {
        byte[] key = name.getBytes(StandardCharsets.US_ASCII);
        output.writeByte(tag);
        output.writeShort(key.length);
        output.write(key);
        output.writeShort(value.length);
        output.write(value);
    }

    private static Response parse(byte[] bytes, int id) throws IOException {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int version = input.readUnsignedShort();
            int status = input.readUnsignedShort();
            if (!(version >= 0x0100 && version <= 0x0101 || version >= 0x0200 && version <= 0x0202)
                    || input.readInt() != id || input.readUnsignedByte() != OPERATION_ATTRIBUTES) {
                throw malformed();
            }
            Response response = new Response(version, status);
            int group = OPERATION_ATTRIBUTES;
            int collectionDepth = 0;
            String name = null;
            while (input.available() > 0) {
                int tag = input.readUnsignedByte();
                if (tag == END_ATTRIBUTES && collectionDepth == 0) return response;
                if (tag < 0x10) {
                    if (collectionDepth != 0 || tag == 0) throw malformed();
                    group = tag;
                    name = null;
                    if (group == PRINTER_ATTRIBUTES) response.hasPrinterGroup = true;
                    continue;
                }
                if (tag == 0x7f) tag = input.readInt();
                int nameLength = input.readUnsignedShort();
                if (nameLength > 0) name = new String(readBytes(input, nameLength), StandardCharsets.US_ASCII);
                byte[] value = readBytes(input, input.readUnsignedShort());
                if (tag == 0x34) { // begCollection
                    collectionDepth++;
                    continue;
                }
                if (tag == 0x37) { // endCollection
                    if (--collectionDepth < 0) throw malformed();
                    continue;
                }
                if (collectionDepth != 0) continue;
                if (name == null) throw malformed();
                response.read(group, name, tag, value);
            }
            throw malformed();
        } catch (EOFException truncated) {
            throw malformed();
        }
    }

    private static int intValue(byte[] bytes, int offset) {
        return (bytes[offset] & 255) << 24 | (bytes[offset + 1] & 255) << 16
                | (bytes[offset + 2] & 255) << 8 | bytes[offset + 3] & 255;
    }

    private static byte[] readBytes(InputStream input, int size) throws IOException {
        byte[] value = new byte[size];
        new DataInputStream(input).readFully(value);
        return value;
    }

    private static byte[] readResponse(InputStream input, long deadline, BooleanSupplier cancelled) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream(2048);
        byte[] buffer = new byte[4096];
        while (true) {
            checkCancelled(cancelled);
            remaining(deadline, Integer.MAX_VALUE);
            int size = input.read(buffer);
            if (size < 0) return result.toByteArray();
            if (size > MAX_RESPONSE_BYTES - result.size()) throw malformed();
            result.write(buffer, 0, size);
        }
    }

    private static void writeDocument(InputStream source, long size, OutputStream output,
                                      long deadline, BooleanSupplier cancelled) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        while (size > 0) {
            checkCancelled(cancelled);
            remaining(deadline, Integer.MAX_VALUE);
            int count = source.read(buffer, 0, (int) Math.min(size, buffer.length));
            if (count < 0) throw new IOException("待打印文件在发送期间被修改。");
            output.write(buffer, 0, count);
            size -= count;
        }
    }

    private static <T> T bounded(int budgetMs, BooleanSupplier cancelled, Operation<T> operation) throws IOException {
        checkCancelled(cancelled);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        FutureTask<T> work = new FutureTask<>(() -> operation.run(deadline));
        try {
            IO.execute(work);
        } catch (RejectedExecutionException busy) {
            throw new IOException("打印请求过多，请稍后重试。", busy);
        }
        try {
            for (;;) {
                checkCancelled(cancelled);
                int wait = remaining(deadline, cancelled == NEVER_CANCELLED ? budgetMs : 150);
                try {
                    return work.get(wait, TimeUnit.MILLISECONDS);
                } catch (TimeoutException expired) {
                    if (System.nanoTime() >= deadline) throw timeout();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("打印操作已取消。");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof Error) throw (Error) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IOException(cause);
        } finally {
            if (!work.isDone()) {
                work.cancel(true);
                IO.remove(work);
            }
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new InterruptedIOException("打印操作已取消。");
        }
    }

    private static int remaining(long deadline, int maximum) throws SocketTimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw timeout();
        return (int) Math.max(1, Math.min(maximum, TimeUnit.NANOSECONDS.toMillis(nanos)));
    }

    private static SocketTimeoutException timeout() {
        return new SocketTimeoutException("等待打印机响应超时。");
    }

    private static boolean isSuccess(int status) {
        return status >= 0 && status <= 0x00ff;
    }

    private static IOException malformed() {
        return new IOException("打印机返回了无效或不完整的 IPP 响应。");
    }

    private static IOException rejection(int status) {
        String reason;
        switch (status) {
            case 0x0401: case 0x0402: case 0x0403: reason = "打印机要求授权"; break;
            case 0x0404: case 0x0506: reason = "打印机暂不接收任务"; break;
            case 0x040a: reason = "打印机不支持该文档格式"; break;
            case 0x040b: reason = "打印机不支持所选任务属性"; break;
            case 0x0501: reason = "打印机不支持该 IPP 操作"; break;
            default: reason = "打印机拒绝了 IPP 请求"; break;
        }
        return new RemoteRejection(String.format(Locale.ROOT, "%s（IPP 0x%04X）。", reason, status));
    }

    private interface Operation<T> { T run(long deadline) throws IOException; }

    private static final class Transfer {
        private boolean started;
        private boolean stopped;

        synchronized boolean start() {
            if (stopped) return false;
            started = true;
            return true;
        }

        synchronized boolean stop() {
            stopped = true;
            return started;
        }
    }

    private static final class RemoteRejection extends IOException {
        RemoteRejection(String message) { super(message); }
    }

    private static final class Response {
        final int version;
        final int status;
        final List<int[]> copies = new ArrayList<>();
        final Set<Format> formats = EnumSet.noneOf(Format.class);
        final Set<String> media = new TreeSet<>();
        final Set<String> mediaCol = new TreeSet<>();
        final Set<String> mediaTypes = new TreeSet<>();
        final Set<String> sides = new TreeSet<>();
        final Set<String> colorModes = new TreeSet<>();
        final Set<String> pwgPixels = new TreeSet<>();
        final Set<String> applePixels = new TreeSet<>();
        final Set<Integer> printerDpi = new TreeSet<>();
        final Set<Integer> pwgDpi = new TreeSet<>();
        final Set<Integer> appleDpi = new TreeSet<>();
        final Set<Integer> pclmDpi = new TreeSet<>();
        int pclmStripRows = 16;
        boolean colorSupported = true;
        boolean supportsPrintJob;
        boolean acceptingJobs = true;
        int defaultCopies = 1;
        boolean hasPrinterGroup;
        int jobId = -1;
        String jobUri;

        Response(int version, int status) {
            this.version = version;
            this.status = status;
        }

        void read(int group, String name, int tag, byte[] value) {
            if (group == PRINTER_ATTRIBUTES) {
                if ("document-format-supported".equals(name) && tag == MIME) {
                    String mime = keyword(value);
                    for (Format format : Format.values()) {
                        if (format.mime.equalsIgnoreCase(mime)) formats.add(format);
                    }
                } else if ("operations-supported".equals(name) && tag == ENUM && value.length == 4) {
                    supportsPrintJob |= intValue(value, 0) == PRINT_JOB;
                } else if ("printer-is-accepting-jobs".equals(name) && tag == BOOLEAN && value.length == 1) {
                    acceptingJobs &= value[0] == 1;
                } else if ("copies-default".equals(name) && tag == INTEGER && value.length == 4) {
                    int count = intValue(value, 0);
                    if (count > 0) defaultCopies = count;
                } else if ("copies-supported".equals(name) && tag == RANGE && value.length == 8) {
                    int min = intValue(value, 0);
                    int max = intValue(value, 4);
                    if (min > 0 && max >= min) copies.add(new int[]{min, max});
                } else if ("color-supported".equals(name) && tag == BOOLEAN && value.length == 1) {
                    colorSupported &= value[0] == 1;
                } else if ("pclm-strip-height-preferred".equals(name) && tag == INTEGER && value.length == 4) {
                    int rows = intValue(value, 0);
                    if (rows > 0 && rows <= 256) pclmStripRows = rows;
                } else if (tag == KEYWORD) {
                    String text = keyword(value);
                    if (text.isEmpty()) return;
                    switch (name) {
                        case "media-supported": media.add(text); break;
                        case "media-col-supported": mediaCol.add(text); break;
                        case "media-type-supported": mediaTypes.add(text); break;
                        case "sides-supported": sides.add(text); break;
                        case "print-color-mode-supported": colorModes.add(text); break;
                        case "pwg-raster-document-type-supported": pwgPixels.add(text); break;
                        case "urf-supported": readUrf(text); break;
                        default: break;
                    }
                } else if (tag == RESOLUTION && value.length == 9) {
                    int dpi = intValue(value, 0);
                    if (dpi != intValue(value, 4) || dpi < 1 || dpi > 1200) return;
                    if (value[8] == 4) dpi = Math.round(dpi * 2.54f); // dots per centimetre
                    else if (value[8] != 3) return;
                    if (dpi > 1200) return;
                    switch (name) {
                        case "printer-resolution-supported": printerDpi.add(dpi); break;
                        case "pwg-raster-document-resolution-supported": pwgDpi.add(dpi); break;
                        case "pclm-source-resolution-supported": pclmDpi.add(dpi); break;
                        default: break;
                    }
                }
            } else if (group == JOB_ATTRIBUTES) {
                if (jobId < 0 && "job-id".equals(name) && tag == INTEGER && value.length == 4) {
                    int id = intValue(value, 0);
                    if (id > 0) jobId = id;
                } else if (jobUri == null && "job-uri".equals(name) && tag == URI_TAG) {
                    jobUri = parseJobUri(value);
                }
            }
        }

        private void readUrf(String text) {
            for (String token : text.split(",")) {
                if (token.startsWith("rs") && token.substring(2).matches("[0-9]{1,4}(-[0-9]{1,4})*")) {
                    for (String value : token.substring(2).split("-")) {
                        int dpi = Integer.parseInt(value);
                        if (dpi > 0 && dpi <= 1200) appleDpi.add(dpi);
                    }
                } else if (token.matches("[a-z]+[0-9]+") && (token.startsWith("w") || token.startsWith("srgb"))) {
                    applePixels.add(token);
                }
            }
        }

        private static String keyword(byte[] bytes) {
            if (bytes.length > 255) return "";
            return new String(bytes, StandardCharsets.US_ASCII).trim().toLowerCase(Locale.ROOT);
        }

        private static String parseJobUri(byte[] bytes) {
            if (bytes.length == 0 || bytes.length > 1023) return null;
            try {
                URI uri = new URI(new String(bytes, StandardCharsets.US_ASCII)).parseServerAuthority();
                if (uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                        && ("ipp".equalsIgnoreCase(uri.getScheme()) || "ipps".equalsIgnoreCase(uri.getScheme()))) {
                    return uri.toASCIIString();
                }
            } catch (URISyntaxException ignored) {
                // The printer's job ID can still identify the accepted job.
            }
            return null;
        }
    }
}
