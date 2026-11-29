package com.localprint.studio;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.ext.DefaultHandler2;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Runs only maintenance operations that an HP device advertises through its LEDM service. */
final class LedmMaintenance {
    private static final String SCHEMA = "http://www.hp.com/schemas/imaging/con/";
    private static final String CAP_SCHEMA = SCHEMA + "ledm/internalprintcap/2008/03/21";
    private static final String JOB_SCHEMA = SCHEMA + "ledm/internalprintdyn/2008/03/21";
    private static final String ALIGN_SCHEMA = SCHEMA + "cnx/markingagentcalibration/2009/04/08";
    private static final String PRINT_CAP = "/DevMgmt/InternalPrintCap.xml";
    private static final String PRINT_JOB = "/DevMgmt/InternalPrintDyn.xml";
    private static final String CONSUMABLE_CONFIG = "/DevMgmt/ConsumableConfigDyn.xml";
    private static final String CALIBRATION_STATE = "/Calibration/State";
    private static final String CALIBRATION_SESSION = "/Calibration/Session";
    private static final int MAX_XML = 192 * 1024;

    enum Action { CLEAN, DIAGNOSTIC, ALIGN }

    private final URI origin;
    private final LedmDeviceProbe.ConnectionFactory connections;
    private final List<String> jobs;
    final boolean manualScanAfterAlignment;
    private final boolean alignment;

    private LedmMaintenance(URI origin, LedmDeviceProbe.ConnectionFactory connections,
                            List<String> jobs, String alignmentMode) {
        this.origin = origin;
        this.connections = connections;
        this.jobs = jobs;
        manualScanAfterAlignment = "semiAutomatic".equals(alignmentMode);
        alignment = "automatic".equals(alignmentMode) || manualScanAfterAlignment;
    }

    static LedmMaintenance probe(URI origin, LedmDeviceProbe.ConnectionFactory connections) {
        List<String> jobs = readOptions(origin, connections, PRINT_CAP, "InternalPrintCap",
                SCHEMA + "ledm/internalprintcap", "JobType", SCHEMA + "ledm/internalprintdyn");
        List<String> modes = readOptions(origin, connections, CONSUMABLE_CONFIG, "ConsumableConfigDyn",
                SCHEMA + "ledm/consumableconfigdyn", "AlignmentMode", SCHEMA + "dictionaries");
        String alignmentMode = modes.size() == 1 ? modes.get(0) : null;
        LedmMaintenance driver = new LedmMaintenance(origin, connections, jobs, alignmentMode);
        return driver.supports(Action.CLEAN) || driver.supports(Action.DIAGNOSTIC) || driver.supports(Action.ALIGN)
                ? driver : null;
    }

    boolean supports(Action action) {
        return action == Action.ALIGN ? alignment : job(action) != null;
    }

    void run(Action action) throws IOException {
        if (!supports(action)) throw new IOException("设备未公布这项维护操作。");
        if (action == Action.ALIGN) {
            List<String> states = readOptions(origin, connections, CALIBRATION_STATE, "CalibrationState",
                    ALIGN_SCHEMA, "CalibrationState", ALIGN_SCHEMA);
            if (states.size() != 1 || !isReady(states.get(0))) {
                throw new IOException("设备未报告可以开始校准。请检查设备状态或在设备网页操作。");
            }
            post(CALIBRATION_SESSION, "<cal:CalibrationState xmlns:cal=\"" + ALIGN_SCHEMA
                    + "\">Printing</cal:CalibrationState>");
        } else {
            post(PRINT_JOB, "<ipcap:InternalPrintCap xmlns:ipcap=\"" + CAP_SCHEMA
                    + "\" xmlns:ipdyn=\"" + JOB_SCHEMA + "\"><ipdyn:JobType>" + job(action)
                    + "</ipdyn:JobType></ipcap:InternalPrintCap>");
        }
    }

    private String job(Action action) {
        if (action == Action.CLEAN) return jobs.contains("cleaningPage") ? "cleaningPage" : null;
        for (String name : new String[]{"printQualityDiagnosticPage", "printQualityPage", "cleaningVerificationPage"}) {
            if (jobs.contains(name)) return name;
        }
        return null;
    }

    private static boolean isReady(String state) {
        return "CalibrationValid".equals(state) || "CalibrationInvalid".equals(state)
                || "Idle".equals(state) || "NotCalibrated".equals(state);
    }

    private void post(String path, String xml) throws IOException {
        HttpURLConnection request = connections.open(origin.resolve(path).toURL());
        boolean sent = false;
        try {
            configure(request, "POST", 12_000);
            byte[] data = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + xml).getBytes(StandardCharsets.UTF_8);
            request.setDoOutput(true);
            request.setFixedLengthStreamingMode(data.length);
            request.setRequestProperty("Content-Type", "text/xml; charset=UTF-8");
            try (OutputStream output = request.getOutputStream()) {
                sent = true;
                output.write(data);
            }
            int code = request.getResponseCode();
            String type = request.getContentType();
            if (code >= 200 && code <= 204 && (type == null || !type.toLowerCase(Locale.ROOT).startsWith("text/html"))) return;
            if (code == 401 || code == 403 || (code >= 300 && code < 400)) {
                throw new Rejected("打印机要求通过设备网页授权此操作。");
            }
            if (code >= 400 && code < 500) throw new Rejected("打印机拒绝维护请求（HTTP " + code + "）。");
            throw new IOException("设备返回 HTTP " + code + "。");
        } catch (Rejected rejected) {
            throw rejected;
        } catch (IOException error) {
            if (sent) throw new IOException("无法确认维护任务是否已启动。请先检查打印机，避免重复执行。", error);
            throw error;
        } finally {
            request.disconnect();
        }
    }

    private static List<String> readOptions(URI origin, LedmDeviceProbe.ConnectionFactory connections, String path,
                                            String root, String rootSchema, String element, String valueSchema) {
        try {
            HttpURLConnection request = connections.open(origin.resolve(path).toURL());
            try {
                configure(request, "GET", 2_500);
                if (request.getResponseCode() != HttpURLConnection.HTTP_OK
                        || request.getContentLengthLong() > MAX_XML) return java.util.Collections.emptyList();
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500);
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                try (InputStream input = request.getInputStream()) {
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (System.nanoTime() > deadline || Thread.currentThread().isInterrupted()) {
                            throw new SocketTimeoutException("读取维护能力超时。");
                        }
                        if (count > MAX_XML - data.size()) throw new IOException("维护能力响应过大。");
                        data.write(buffer, 0, count);
                    }
                }
                OptionsHandler parser = new OptionsHandler(root, rootSchema, element, valueSchema);
                LedmDeviceProbe.parse(data.toByteArray(), parser);
                return parser.values;
            } finally {
                request.disconnect();
            }
        } catch (IOException unavailable) {
            return java.util.Collections.emptyList();
        }
    }

    private static void configure(HttpURLConnection request, String method, int timeout) throws IOException {
        request.setInstanceFollowRedirects(false);
        request.setUseCaches(false);
        request.setConnectTimeout(2_500);
        request.setReadTimeout(timeout);
        request.setRequestMethod(method);
        request.setRequestProperty("Accept", "application/xml, text/xml");
    }

    private static final class Rejected extends IOException {
        Rejected(String message) { super(message); }
    }

    private static final class OptionsHandler extends DefaultHandler2 {
        final List<String> values = new ArrayList<>();
        private final String root, rootSchema, element, valueSchema;
        private final StringBuilder text = new StringBuilder();
        private int depth, capture;

        OptionsHandler(String root, String rootSchema, String element, String valueSchema) {
            this.root = root;
            this.rootSchema = rootSchema;
            this.element = element;
            this.valueSchema = valueSchema;
        }

        @Override public void startElement(String uri, String local, String name, Attributes attributes) throws SAXException {
            depth++;
            if (depth > 32 || depth == 1 && (!root.equals(local) || !matches(uri, rootSchema))) {
                throw new SAXException("Unexpected LEDM maintenance XML");
            }
            if (capture == 0 && element.equals(local) && (matches(uri, valueSchema) || matches(uri, rootSchema))) {
                capture = depth;
                text.setLength(0);
            }
        }

        @Override public void characters(char[] data, int start, int length) throws SAXException {
            if (depth != capture) return;
            if (text.length() + length > 128) throw new SAXException("LEDM maintenance attribute too large");
            text.append(data, start, length);
        }

        @Override public void endElement(String uri, String local, String name) {
            if (capture == depth) {
                String value = text.toString().trim();
                if (!value.isEmpty() && !values.contains(value)) values.add(value);
                capture = 0;
            }
            depth--;
        }

        @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
            throw new SAXException("DTD is not allowed in LEDM XML");
        }

        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("External entities are not allowed in LEDM XML");
        }

        @Override public InputSource resolveEntity(String name, String publicId, String baseUri, String systemId)
                throws SAXException {
            throw new SAXException("External entities are not allowed in LEDM XML");
        }

        private static boolean matches(String namespace, String schema) {
            return namespace.equals(schema) || namespace.startsWith(schema + "/");
        }
    }
}
