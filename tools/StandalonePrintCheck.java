package com.localprint.studio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.InflaterInputStream;

/** Host-side fixtures for queues that do not accept PDF and for device-native maintenance. */
public final class StandalonePrintCheck {
    private static final PrintMedia MEDIA = PrintMedia.PHOTO_4X6;
    private static final int DPI = 150;
    private static final String HP = "http://www.hp.com/schemas/imaging/con/";
    private static final byte[] PDF = ascii("%PDF-1.4\n%%EOF\n");
    private static final AtomicInteger JOBS = new AtomicInteger();
    private static final AtomicInteger MAINTENANCE = new AtomicInteger();
    private static final AtomicInteger REDIRECTS = new AtomicInteger();
    private static volatile boolean busy;
    private static volatile Throwable fixtureFailure;

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ipp/", StandalonePrintCheck::ipp);
        server.createContext("/DevMgmt/", StandalonePrintCheck::maintenance);
        server.createContext("/Calibration/", StandalonePrintCheck::maintenance);
        server.createContext("/unexpected", exchange -> {
            REDIRECTS.incrementAndGet();
            exchange.close();
        });
        server.start();
        try {
            String host = "127.0.0.1:" + server.getAddress().getPort();
            String queue = "ipp://" + host + "/ipp/";
            verifyJob(queue + "pdf", IppDirectPrint.Format.PDF, 2, 1, true);
            verifyJob(queue + "pwg", IppDirectPrint.Format.PWG, 2, 2, false);
            verifyJob(queue + "urf", IppDirectPrint.Format.URF, 1, 1, true);
            verifyJob(queue + "pclm", IppDirectPrint.Format.PCLM, 1, 1, true);
            check(!new IppDirectPrint(queue + "unsupported", null).getCapabilities().canPrint(), "unknown format");
            check(!new IppDirectPrint(queue + "unsupported-pwg", null).getCapabilities().canPrint(), "unsupported raster pixel type");
            IppDirectPrint driver = new IppDirectPrint(queue + "pwg", null);
            IppDirectPrint.Capabilities caps = driver.getCapabilities();
            expectFailure(() -> caps.plan(PrintMedia.A5, 150, true, 1), "纸张");
            Path temporary = Files.createTempFile("print-fixture", ".job");
            try {
                Files.write(temporary, PDF);
                expectFailure(() -> driver.submit(temporary.toFile(), "header mismatch",
                        caps.plan(MEDIA, 150, false, 1), () -> false), "格式不符");
                IppDirectPrint uncertain = new IppDirectPrint(queue + "uncertain", null);
                IppDirectPrint.Plan chosen = uncertain.getCapabilities().plan(MEDIA, 150, true, 1);
                try {
                    uncertain.submit(temporary.toFile(), "connection lost", chosen, () -> false);
                    throw new AssertionError("Missing uncertain submission failure");
                } catch (IppDirectPrint.SubmissionUncertainException expected) {
                    check(expected.getMessage().contains("队列"), "uncertain result message");
                }
                IppDirectPrint denied = new IppDirectPrint(queue + "denied", null);
                IppDirectPrint.Plan verified = denied.getCapabilities().plan(MEDIA, 150, true, 1);
                expectFailure(() -> denied.submit(temporary.toFile(), "rejected", verified, () -> false), "0x040A");
            } finally {
                Files.delete(temporary);
            }
            check(JOBS.get() == 6, "one Print-Job per submission, none on mismatch");
            verifyMaintenance(URI.create("http://" + host + "/"));
        } finally {
            server.stop(0);
        }
        if (fixtureFailure != null) throw new AssertionError("Fixture failed", fixtureFailure);
        System.out.println("Standalone printer fixtures passed: PDF/PWG/URF/PCLm, local copies, rejection, uncertain jobs and LEDM maintenance");
    }

    private static void verifyJob(String address, IppDirectPrint.Format format, int copies, int repeats, boolean color)
            throws Exception {
        IppDirectPrint driver = new IppDirectPrint(address, null);
        IppDirectPrint.Capabilities available = driver.getCapabilities();
        check(available.canPrint(), "compatible queue: " + format);
        IppDirectPrint.Plan plan = available.plan(MEDIA, 150, true, copies);
        check(plan.format == format && plan.dpi == DPI && plan.repetitions == repeats && plan.color == color,
                "selection from queue capabilities: " + format);
        byte[] document = generate(plan);
        if (format == IppDirectPrint.Format.PWG || format == IppDirectPrint.Format.URF) verifyRaster(document, plan);
        if (format == IppDirectPrint.Format.PCLM) verifyPclm(document, plan.stripRows);
        Path file = Files.createTempFile("direct-print-test", ".job");
        try {
            Files.write(file, document);
            IppDirectPrint.Job job = driver.submit(file.toFile(), "测试打印", plan, () -> false);
            check(job.id == 42 && job.status == 0, "parsed accepted job");
        } finally {
            Files.delete(file);
        }
    }

    private static byte[] generate(IppDirectPrint.Plan plan) throws IOException {
        if (plan.format == IppDirectPrint.Format.PDF) return PDF;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int width = MEDIA.pixelsWide(DPI), height = MEDIA.pixelsHigh(DPI);
        int band = plan.format == IppDirectPrint.Format.PCLM ? plan.stripRows : 64;
        RasterPageWriter writer = plan.format == IppDirectPrint.Format.PCLM
                ? new PclmOutput(out, MEDIA, DPI, band, plan.color, plan.repetitions)
                : new RasterOutput(out, MEDIA, DPI, plan.pixels, plan.format == IppDirectPrint.Format.URF, plan.repetitions);
        int[] pixels = new int[width * band];
        for (int page = 0; page < plan.repetitions; page++) {
            writer.beginPage();
            for (int row = 0; row < height; row += band) {
                int rows = Math.min(band, height - row);
                Arrays.fill(pixels, 0xffffffff);
                if (row == 0) {
                    // A literal run, black repeated pixels, and a long white run.
                    pixels[0] = 0xffff0000;
                    pixels[1] = 0xff0000ff;
                    pixels[2] = pixels[3] = 0xff000000;
                }
                writer.writeBand(pixels, rows);
            }
            writer.endPage();
        }
        writer.finish();
        return out.toByteArray();
    }

    private static void verifyRaster(byte[] document, IppDirectPrint.Plan plan) throws IOException {
        boolean apple = plan.format == IppDirectPrint.Format.URF;
        int width = MEDIA.pixelsWide(DPI), height = MEDIA.pixelsHigh(DPI), bpp = apple ? 3 : 1;
        DataInputStream stream = new DataInputStream(new ByteArrayInputStream(document));
        if (apple) {
            check(Arrays.equals(stream.readNBytes(8), ascii("UNIRAST\0")), "URF signature");
            check(stream.readInt() == 1, "URF page count");
        } else {
            check(stream.readInt() == 0x52615332, "PWG signature");
        }
        for (int page = 0; page < plan.repetitions; page++) {
            ByteBuffer header = ByteBuffer.wrap(stream.readNBytes(apple ? 32 : 1796));
            check(header.getInt(apple ? 12 : 372) == width && header.getInt(apple ? 16 : 376) == height,
                    "raster sheet geometry");
            check(header.getInt(apple ? 20 : 276) == DPI, "raster resolution");
            if (!apple) check(header.getInt(452) == plan.repetitions && header.getInt(400) == 18, "PWG count/colorspace");
            int y = 0;
            while (y < height) {
                int repeated = stream.readUnsignedByte() + 1;
                byte[] rgb = decodeRow(stream, width * bpp, bpp);
                if (y == 0) {
                    check(repeated == 1, "first raster line only once");
                    if (apple) check(Arrays.equals(Arrays.copyOf(rgb, 6), new byte[]{-1, 0, 0, 0, 0, -1}), "URF RGB order");
                    else check((rgb[0] & 255) == 54 && (rgb[1] & 255) == 19 && rgb[2] == 0, "PWG gray samples");
                } else {
                    for (byte value : rgb) check(value == -1, "white line");
                }
                y += repeated;
            }
            check(y == height, "exact row count");
        }
        check(stream.read() == -1, "exact page count and no trailing data");
    }

    private static byte[] decodeRow(DataInputStream stream, int bytes, int bpp) throws IOException {
        byte[] output = new byte[bytes];
        int offset = 0;
        while (offset < bytes) {
            int code = stream.readUnsignedByte();
            check(code != 128, "writer uses only literal and replicate commands");
            int count = (code < 128 ? code + 1 : 257 - code) * bpp;
            check(count <= bytes - offset, "run stays inside the row");
            if (code < 128) {
                byte[] pixel = stream.readNBytes(bpp);
                for (int i = 0; i < count; i += bpp) System.arraycopy(pixel, 0, output, offset + i, bpp);
            } else stream.readFully(output, offset, count);
            offset += count;
        }
        return output;
    }

    private static void verifyPclm(byte[] document, int stripRows) throws IOException {
        String content = new String(document, StandardCharsets.ISO_8859_1);
        check(stripRows == 32 && content.startsWith("%PDF-1.7\n%PCLm 1.0\n"), "PCLm header and negotiated strips");
        check(content.contains("/MediaBox [0 0 288 432]") && content.contains("/Count 1"), "PCLm page tree");
        int image = content.indexOf("/Subtype /Image");
        check(image > 0 && content.substring(image, content.indexOf("stream\n", image)).contains("/Height " + stripRows),
                "PCLm first strip dimensions");
        int start = content.indexOf("stream\n", image) + "stream\n".length();
        try (InflaterInputStream zip = new InflaterInputStream(new ByteArrayInputStream(document, start, document.length - start))) {
            byte[] pixels = zip.readAllBytes();
            check(pixels.length == MEDIA.pixelsWide(DPI) * stripRows * 3, "PCLm flate length");
            check(Arrays.equals(Arrays.copyOf(pixels, 6), new byte[]{-1, 0, 0, 0, 0, -1}), "PCLm first pixels");
        }
        int marker = content.lastIndexOf("startxref\n") + "startxref\n".length();
        int xref = Integer.parseInt(content.substring(marker, content.indexOf('\n', marker)));
        check(content.startsWith("xref\n0 ", xref), "PCLm seekable xref");
        String[] lines = content.substring(xref).split("\n");
        int objects = Integer.parseInt(lines[1].substring(2));
        for (int i = 1; i < objects; i++) {
            int offset = Integer.parseInt(lines[i + 2].substring(0, 10));
            check(content.startsWith(i + " 0 obj\n", offset), "PCLm xref offsets");
        }
    }

    private static void ipp(HttpExchange exchange) throws IOException {
        try (exchange; DataInputStream in = new DataInputStream(exchange.getRequestBody())) {
            String scenario = exchange.getRequestURI().getPath().substring("/ipp/".length());
            int version = in.readUnsignedShort(), operation = in.readUnsignedShort(), id = in.readInt();
            check(version == 0x0101 && exchange.getRequestMethod().equals("POST"), "IPP transport");
            check("application/ipp".equals(exchange.getRequestHeaders().getFirst("Content-Type")), "IPP HTTP content type");
            Map<String, byte[]> attributes = new LinkedHashMap<>();
            String name = "";
            int tag;
            while ((tag = in.readUnsignedByte()) != 3) {
                if (tag < 0x10) continue;
                int length = in.readUnsignedShort();
                if (length > 0) name = new String(in.readNBytes(length), StandardCharsets.US_ASCII);
                attributes.put(name, in.readNBytes(in.readUnsignedShort()));
            }
            String mime;
            switch (scenario) {
                case "pwg": case "unsupported-pwg": mime = "image/pwg-raster"; break;
                case "urf": mime = "image/urf"; break;
                case "pclm": mime = "application/PCLm"; break;
                case "unsupported": mime = "application/octet-stream"; break;
                default: mime = "application/pdf"; break;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeShort(version);
            out.writeShort(operation == 2 && scenario.equals("denied") ? 0x040a : 0);
            out.writeInt(id);
            out.writeByte(1);
            attr(out, 0x47, "attributes-charset", ascii("utf-8"));
            if (operation == 0x000b) {
                out.writeByte(4);
                attr(out, 0x49, "document-format-supported", ascii(mime));
                attr(out, 0x23, "operations-supported", intBytes(2));
                attr(out, 0x44, "media-supported", ascii(MEDIA.keyword));
                attr(out, 0x44, "sides-supported", ascii("one-sided"));
                if (scenario.equals("pdf")) attr(out, 0x33, "copies-supported", ByteBuffer.allocate(8).putInt(1).putInt(10).array());
                if (scenario.endsWith("pwg")) {
                    attr(out, 0x44, "pwg-raster-document-type-supported", ascii(scenario.equals("pwg") ? "sgray_8" : "srgb_16"));
                    resolution(out, "pwg-raster-document-resolution-supported");
                    attr(out, 0x44, "print-color-mode-supported", ascii("monochrome"));
                } else if (scenario.equals("urf")) {
                    attr(out, 0x44, "urf-supported", ascii("SRGB24,W8,RS150-300"));
                } else if (scenario.equals("pclm")) {
                    attr(out, 0x21, "pclm-strip-height-preferred", intBytes(32));
                    resolution(out, "pclm-source-resolution-supported");
                }
            } else {
                check(operation == 2, "expected Print-Job");
                JOBS.incrementAndGet();
                check(Arrays.equals(attributes.get("document-format"), ascii(mime)), "sent MIME matches queue format");
                check(Arrays.equals(attributes.get("media"), ascii(MEDIA.keyword)), "sent physical sheet selection");
                check(Arrays.equals(attributes.get("sides"), ascii("one-sided")), "simplex selection");
                if (scenario.equals("pwg")) {
                    check(!attributes.containsKey("copies") && Arrays.equals(attributes.get("print-color-mode"), ascii("monochrome")),
                            "bitmap copies and gray job attribute");
                }
                if (scenario.equals("pdf")) check(Arrays.equals(attributes.get("copies"), intBytes(2)), "native copies");
                byte[] body = in.readAllBytes();
                check(body.length > 4, "document travels in the same IPP request");
                if (scenario.equals("uncertain")) return; // Close after consuming the entire Print-Job.
                out.writeByte(2);
                attr(out, 0x21, "job-id", intBytes(42));
            }
            out.writeByte(3);
            respond(exchange, "application/ipp", bytes.toByteArray());
        } catch (Throwable failure) {
            fixtureFailure = failure;
            throw failure;
        }
    }

    private static void verifyMaintenance(URI origin) throws IOException {
        LedmMaintenance driver = LedmMaintenance.probe(origin,
                url -> (java.net.HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY));
        check(driver != null && driver.supports(LedmMaintenance.Action.CLEAN)
                && driver.supports(LedmMaintenance.Action.DIAGNOSTIC) && driver.supports(LedmMaintenance.Action.ALIGN),
                "native maintenance follows advertised capability");
        check(driver.manualScanAfterAlignment, "semi-automatic alignment informs the user");
        check(MAINTENANCE.get() == 0, "discovery is read-only");
        driver.run(LedmMaintenance.Action.CLEAN);
        driver.run(LedmMaintenance.Action.DIAGNOSTIC);
        driver.run(LedmMaintenance.Action.ALIGN);
        busy = true;
        expectFailure(() -> driver.run(LedmMaintenance.Action.ALIGN), "设备未报告可以开始校准");
        check(MAINTENANCE.get() == 3 && REDIRECTS.get() == 0, "one action per confirmation, busy alignment not sent");
    }

    private static void maintenance(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (exchange.getRequestMethod().equals("POST")) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (path.equals("/DevMgmt/InternalPrintDyn.xml")) {
                    check(body.contains("<ipdyn:JobType>"), "LEDM job request namespace");
                    check(body.contains("cleaningPage<") || body.contains("cleaningVerificationPage<"), "advertised job type only");
                } else {
                    check(!busy && path.equals("/Calibration/Session") && body.contains(">Printing<"), "alignment command");
                }
                MAINTENANCE.incrementAndGet();
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            String xml;
            switch (path) {
                case "/DevMgmt/InternalPrintCap.xml":
                    xml = "<InternalPrintCap xmlns=\"" + HP + "ledm/internalprintcap/2008/03/21\" xmlns:j=\""
                            + HP + "ledm/internalprintdyn/2008/03/21\"><j:JobType>cleaningPage</j:JobType>"
                            + "<j:JobType>cleaningVerificationPage</j:JobType></InternalPrintCap>";
                    break;
                case "/DevMgmt/ConsumableConfigDyn.xml":
                    xml = "<ConsumableConfigDyn xmlns=\"" + HP + "ledm/consumableconfigdyn/2008/07/17\" xmlns:dd=\""
                            + HP + "dictionaries/1.0/\"><dd:AlignmentMode>semiAutomatic</dd:AlignmentMode></ConsumableConfigDyn>";
                    break;
                case "/Calibration/State":
                    xml = "<CalibrationState xmlns=\"" + HP + "cnx/markingagentcalibration/2009/04/08\">"
                            + (busy ? "Printing" : "CalibrationValid") + "</CalibrationState>";
                    break;
                default: throw new AssertionError(path);
            }
            respond(exchange, "text/xml", ascii(xml));
        } catch (Throwable failure) {
            fixtureFailure = failure;
            throw failure;
        }
    }

    private static void respond(HttpExchange exchange, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private static void resolution(DataOutputStream out, String name) throws IOException {
        attr(out, 0x32, name, ByteBuffer.allocate(9).putInt(DPI).putInt(DPI).put((byte) 3).array());
    }

    private static void attr(DataOutputStream out, int tag, String name, byte[] value) throws IOException {
        out.writeByte(tag);
        out.writeShort(name.length());
        out.write(ascii(name));
        out.writeShort(value.length);
        out.write(value);
    }

    private static byte[] intBytes(int value) { return ByteBuffer.allocate(4).putInt(value).array(); }
    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }

    private interface Operation { void run() throws IOException; }

    private static void expectFailure(Operation operation, String text) throws IOException {
        try {
            operation.run();
            throw new AssertionError("Expected failure containing " + text);
        } catch (IOException expected) {
            check(expected.getMessage().contains(text), "expected " + text + ", received " + expected.getMessage());
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
