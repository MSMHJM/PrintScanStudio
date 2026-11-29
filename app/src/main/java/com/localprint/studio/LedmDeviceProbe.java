package com.localprint.studio;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

/** Reads the identity of a selected printer through HP's LEDM management service. */
public final class LedmDeviceProbe {
    // Interoperability reference: HP Print Service Plugin 23.2.5.3172.
    // DiscoveryTreeFetcher discovers Supported* ResourceType/ResourceURI pairs.
    // ProductConfig reads MakeAndModel and MakeAndModelBase from ProductInformation.
    private static final String DISCOVERY_PATH = "/DevMgmt/DiscoveryTree.xml";
    private static final String PRODUCT_TYPE = "ledm:hpLedmProductConfigDyn";
    private static final String HP_SCHEMA = "http://www.hp.com/schemas/imaging/con/";
    private static final String DISCOVERY_SCHEMA = HP_SCHEMA + "ledm/discoverytree";
    private static final String PRODUCT_SCHEMA = HP_SCHEMA + "ledm/productconfigdyn";
    private static final String DICTIONARY_SCHEMA = HP_SCHEMA + "dictionaries";
    private static final Pattern RESOURCE_PATH = Pattern.compile("/DevMgmt/(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*\\.xml");
    private static final Pattern HP_MODEL = Pattern.compile("(?i)^(?:HP|Hewlett[- ]Packard)\\s+.+$");
    private static final int MAX_XML_BYTES = 192 * 1024;
    private static final int REQUEST_TIMEOUT_MS = 1_100;
    private static final int PROBE_TIMEOUT_MS = 3_600;
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(3, 3, 20L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12), task -> {
                Thread thread = new Thread(task, "ledm-probe");
                thread.setDaemon(true);
                return thread;
            });

    static {
        WORKERS.allowCoreThreadTimeOut(true);
    }

    @FunctionalInterface
    public interface ConnectionFactory {
        HttpURLConnection open(URL address) throws IOException;
    }

    public static final class Result {
        public final String name;

        private Result(String name) {
            this.name = name;
        }
    }

    private final String host;
    private final ConnectionFactory connections;

    public LedmDeviceProbe(String host, ConnectionFactory factory) {
        this.host = checkHost(host);
        connections = factory == null ? url -> (HttpURLConnection) url.openConnection(Proxy.NO_PROXY) : factory;
    }

    /** Performs at most one discovery and one identified-resource request per origin. */
    public Result probe() throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROBE_TIMEOUT_MS);
        Future<Result> work;
        try {
            work = WORKERS.submit(() -> probeOrigins(deadline));
        } catch (RejectedExecutionException busy) {
            throw new IOException("打印机识别请求过多，请稍后重试。", busy);
        }
        try {
            return work.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            throw timeout();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("LEDM 识别已取消。");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IOException(cause);
        } finally {
            if (!work.isDone()) {
                work.cancel(true);
                if (work instanceof Runnable) WORKERS.remove((Runnable) work);
            }
        }
    }

    private Result probeOrigins(long deadline) throws IOException {
        IOException httpFailure;
        try {
            return probeOrigin("http", deadline);
        } catch (IOException error) {
            httpFailure = error;
        }
        timeLeft(deadline);
        try {
            return probeOrigin("https", deadline);
        } catch (IOException error) {
            httpFailure.addSuppressed(error);
            throw httpFailure;
        }
    }

    private Result probeOrigin(String scheme, long deadline) throws IOException {
        String path = read(scheme, DISCOVERY_PATH, true, deadline);
        String name = read(scheme, path, false, deadline);
        return new Result(name);
    }

    private String read(String scheme, String path, boolean discovery, long deadline) throws IOException {
        int timeoutMs = timeLeft(deadline);
        URL url;
        try {
            url = new URI(scheme, null, host, -1, path, null, null).toURL();
        } catch (URISyntaxException error) {
            throw new IOException("无效的 LEDM 地址。", error);
        }
        HttpURLConnection connection = connections.open(url);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setUseCaches(false);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/xml, text/xml");
            connection.setRequestProperty("Accept-Encoding", "identity");
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) throw new IOException("LEDM 查询失败（HTTP " + code + "）。");
            String encoding = connection.getContentEncoding();
            if (encoding != null && !"identity".equalsIgnoreCase(encoding.trim())) {
                throw new IOException("打印机返回了无法处理的 LEDM 数据编码。");
            }
            if (connection.getContentLengthLong() > MAX_XML_BYTES) throw tooLarge();
            byte[] data;
            try (InputStream input = connection.getInputStream()) {
                data = readXml(input, deadline);
            }
            DocumentHandler handler = new DocumentHandler(discovery);
            parse(data, handler);
            return handler.result();
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readXml(InputStream input, long deadline) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        while (true) {
            timeLeft(deadline);
            int count = input.read(buffer);
            if (count < 0) return output.toByteArray();
            if (count > MAX_XML_BYTES - output.size()) throw tooLarge();
            output.write(buffer, 0, count);
        }
    }

    static void parse(byte[] data, DefaultHandler2 handler) throws IOException {
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader parser = factory.newSAXParser().getXMLReader();
            parser.setProperty("http://xml.org/sax/properties/lexical-handler", handler);
            parser.setEntityResolver(handler);
            parser.setContentHandler(handler);
            parser.setErrorHandler(handler);
            parser.parse(new InputSource(new ByteArrayInputStream(data)));
        } catch (SAXException | ParserConfigurationException error) {
            throw new IOException("打印机未返回有效的惠普 LEDM XML。", error);
        }
    }

    private static String checkHost(String value) {
        String input = value == null ? "" : value.trim();
        if (input.length() > 255) throw new IllegalArgumentException("无效的打印机主机名或 IP 地址。");
        if (input.indexOf(':') != -1 && !input.startsWith("[")) input = "[" + input + "]";
        try {
            URI uri = new URI("http://" + input).parseServerAuthority();
            if (uri.getHost() != null && input.equals(uri.getRawAuthority()) && uri.getPort() == -1
                    && uri.getRawUserInfo() == null) return uri.getHost();
        } catch (URISyntaxException ignored) {
            // Reject URLs, user info, explicit ports, and malformed addresses.
        }
        throw new IllegalArgumentException("无效的打印机主机名或 IP 地址。");
    }

    private static int timeLeft(long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("LEDM 识别已取消。");
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remainingMs <= 0) throw timeout();
        return (int) Math.min(remainingMs, REQUEST_TIMEOUT_MS);
    }

    private static SocketTimeoutException timeout() {
        return new SocketTimeoutException("读取惠普 LEDM 设备身份超时。");
    }

    private static IOException tooLarge() {
        return new IOException("打印机的 LEDM 响应超过大小限制。");
    }

    private static boolean schema(String uri, String family) {
        return uri.equals(family) || uri.startsWith(family + "/");
    }

    private static final class DocumentHandler extends DefaultHandler2 {
        private final boolean discovery;
        private final Deque<Element> stack = new ArrayDeque<>();
        private int elements;
        private String resource;
        private String model;
        private String baseModel;

        DocumentHandler(boolean discovery) {
            this.discovery = discovery;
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

        @Override public void startElement(String uri, String name, String qualified, Attributes attributes)
                throws SAXException {
            if (stack.size() >= 32 || ++elements > 8_192) throw new SAXException("LEDM XML structure too large");
            if (stack.isEmpty()) {
                String root = discovery ? "DiscoveryTree" : "ProductConfigDyn";
                if (!root.equals(name) || !schema(uri, discovery ? DISCOVERY_SCHEMA : PRODUCT_SCHEMA)) {
                    throw new SAXException("Unexpected LEDM XML root");
                }
            }
            Element parent = stack.peek();
            boolean capture = parent != null && (discovery && parent.discoveryEntry && schema(uri, DISCOVERY_SCHEMA)
                    && (name.equals("ResourceType") || name.equals("ResourceURI"))
                    || !discovery && parent.productInformation
                    && (schema(uri, PRODUCT_SCHEMA) || schema(uri, DICTIONARY_SCHEMA))
                    && (name.equals("MakeAndModel") || name.equals("MakeAndModelBase")));
            boolean entry = discovery && schema(uri, DISCOVERY_SCHEMA) && (name.equals("SupportedFeature")
                    || name.equals("SupportedIfc") || name.equals("SupportedTree"));
            boolean productInformation = !discovery && schema(uri, PRODUCT_SCHEMA) && name.equals("ProductInformation");
            if (parent != null && parent.text != null) parent.hasChildren = true;
            stack.push(new Element(capture, entry, productInformation));
        }

        @Override public void characters(char[] chars, int start, int length) throws SAXException {
            Element element = stack.peek();
            if (element == null || element.text == null) return;
            if (element.text.length() + length > 512) throw new SAXException("LEDM field too large");
            element.text.append(chars, start, length);
        }

        @Override public void endElement(String uri, String name, String qualified) {
            Element element = stack.pop();
            if (element.discoveryEntry && PRODUCT_TYPE.equals(element.type) && resource == null) {
                String path = element.path;
                if (path != null && RESOURCE_PATH.matcher(path).matches() && !DISCOVERY_PATH.equals(path)) {
                    resource = path;
                }
            }
            if (element.text == null || element.hasChildren) return;
            String value = element.text.toString().trim();
            if (discovery) {
                Element parent = stack.peek();
                if (name.equals("ResourceType")) parent.type = value;
                if (name.equals("ResourceURI")) parent.path = value;
            } else if (validModel(value)) {
                if (name.equals("MakeAndModel") && model == null) model = value;
                if (name.equals("MakeAndModelBase") && baseModel == null) baseModel = value;
            }
        }

        String result() throws IOException {
            if (discovery && resource != null) return resource;
            if (!discovery && model != null) return model;
            if (!discovery && baseModel != null) return baseModel;
            throw new IOException(discovery ? "打印机未公布可读取的 LEDM 产品信息。" : "LEDM 未返回惠普设备型号。");
        }

        private static boolean validModel(String value) {
            if (value.length() > 160 || !HP_MODEL.matcher(value).matches()) return false;
            for (int i = 0; i < value.length(); i++) {
                char character = value.charAt(i);
                if (Character.isISOControl(character) || Character.getType(character) == Character.FORMAT) return false;
            }
            return true;
        }
    }

    private static final class Element {
        final StringBuilder text;
        final boolean discoveryEntry;
        final boolean productInformation;
        boolean hasChildren;
        String type;
        String path;

        Element(boolean capture, boolean discoveryEntry, boolean productInformation) {
            this.text = capture ? new StringBuilder() : null;
            this.discoveryEntry = discoveryEntry;
            this.productInformation = productInformation;
        }
    }
}
