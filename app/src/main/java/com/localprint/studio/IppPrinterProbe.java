package com.localprint.studio;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.NoRouteToHostException;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/** Queries the attributes of a single IPP printer using RFC 8010 and RFC 8011. */
public final class IppPrinterProbe {
    private static final int GET_PRINTER_ATTRIBUTES = 0x000b;
    private static final int GROUP_OPERATION = 0x01;
    private static final int GROUP_END = 0x03;
    private static final int GROUP_PRINTER = 0x04;
    private static final int TAG_INTEGER = 0x21;
    private static final int TAG_ENUM = 0x23;
    private static final int TAG_BOOLEAN = 0x22;
    private static final int TAG_TEXT_WITH_LANGUAGE = 0x35;
    private static final int TAG_NAME_WITH_LANGUAGE = 0x36;
    private static final int TAG_TEXT = 0x41;
    private static final int TAG_NAME = 0x42;
    private static final int TAG_KEYWORD = 0x44;
    private static final int TAG_URI = 0x45;
    private static final int TAG_CHARSET = 0x47;
    private static final int TAG_LANGUAGE = 0x48;
    private static final int IPP_PORT = 631;
    private static final int CONNECT_TIMEOUT_MS = 3500;
    private static final int READ_TIMEOUT_MS = 4000;
    private static final int OVERALL_TIMEOUT_MS = 12_000;
    private static final int FALLBACK_ATTEMPT_MS = 3500;
    private static final int MAX_RESPONSE_BYTES = 128 * 1024;
    private static final String DEFAULT_RESOURCE = "/ipp/print";
    private static final String CONTENT_TYPE = "application/ipp";
    private static final Pattern STATE_REASON = Pattern.compile("[A-Za-z0-9_.-]{1,255}");
    private static final AtomicInteger REQUEST_ID = new AtomicInteger(1);
    private static final ThreadPoolExecutor IO_WORKERS = new ThreadPoolExecutor(
            8, 8, 15L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), task -> {
                Thread thread = new Thread(task, "ipp-probe");
                thread.setDaemon(true);
                return thread;
            });

    static {
        IO_WORKERS.allowCoreThreadTimeOut(true);
    }

    /** Opens a connection over a caller-selected transport, such as Android's Network. */
    @FunctionalInterface
    public interface ConnectionFactory {
        URLConnection openConnection(URL url) throws IOException;
    }

    private final URI target;
    private final List<URI> candidates;
    private final boolean namedQueue;
    private final boolean allowExplicitQueueFallback;
    private final ConnectionFactory connectionFactory;

    public IppPrinterProbe(String endpoint) {
        this(endpoint, null);
    }

    public IppPrinterProbe(String endpoint, ConnectionFactory connectionFactory) {
        this(endpoint, connectionFactory, false);
    }

    /** Enables same-origin path recovery for a known queue, such as a discovery result. */
    public IppPrinterProbe(String endpoint, ConnectionFactory connectionFactory, boolean allowExplicitQueueFallback) {
        URI input = parseInput(endpoint);
        target = normalizeEndpoint(input);
        this.allowExplicitQueueFallback = allowExplicitQueueFallback;
        namedQueue = !input.getRawPath().isEmpty() || input.getRawQuery() != null;
        boolean bareHost = !endpoint.trim().contains("://") && !namedQueue && input.getPort() == -1;
        this.connectionFactory = connectionFactory == null
                ? url -> url.openConnection(Proxy.NO_PROXY) : connectionFactory;
        candidates = new ArrayList<>();
        candidates.add(target);
        if (!namedQueue || (allowExplicitQueueFallback && target.getRawQuery() == null)) {
            addCommonPaths(target.getScheme(), target.getPort());
        }
        if (bareHost) {
            // HP Jetdirect supports IPP over HTTP on port 80. The HTTPS transport
            // uses IPPS port 631 by default and is also deployed on explicit port 443.
            addCommonPaths("ipp", 80);
            addCommonPaths("ipps", IPP_PORT);
            addCommonPaths("ipps", 443);
        }
    }

    private void addCommonPaths(String scheme, int port) {
        for (String path : new String[]{DEFAULT_RESOURCE, "/ipp", "/ipp/printer", "/"}) {
            URI candidate = URI.create(scheme + "://" + target.getHost() + ":" + port + path);
            if (!candidates.contains(candidate)) candidates.add(candidate);
        }
    }

    public static final class Result {
        public final String name;
        public final String makeAndModel;
        public final String endpoint;
        public final boolean acceptingJobs;
        /** IPP printer-state: 3 idle, 4 processing, 5 stopped, or 0 if unknown. */
        public final int state;
        public final List<String> stateReasons;
        /** Printer-advertised web pages, or null when a valid URL was not advertised. */
        public final String moreInfoUrl;
        public final String suppliesInfoUrl;
        /** Supplies advertised by printers implementing the optional marker attributes. */
        public final List<Supply> supplies;

        private Result(String name, String makeAndModel, String endpoint, boolean acceptingJobs,
                int state, List<String> stateReasons, String moreInfoUrl, String suppliesInfoUrl,
                List<Supply> supplies) {
            this.name = name;
            this.makeAndModel = makeAndModel;
            this.endpoint = endpoint;
            this.acceptingJobs = acceptingJobs;
            this.state = state;
            this.stateReasons = Collections.unmodifiableList(new ArrayList<>(stateReasons));
            this.moreInfoUrl = moreInfoUrl;
            this.suppliesInfoUrl = suppliesInfoUrl;
            this.supplies = Collections.unmodifiableList(new ArrayList<>(supplies));
        }
    }

    public static final class Supply {
        public final String name;
        /** A reported percentage from 0 to 100, or -1 if unknown. */
        public final int percent;

        private Supply(String name, int percent) {
            this.name = name;
            this.percent = percent;
        }
    }

    /** Performs a blocking read-only query. Call this on a background thread. */
    public Result probe() throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OVERALL_TIMEOUT_MS);
        // Socket timeout does not bound DNS or a server trickling HTTP headers.
        Future<Result> task;
        try {
            task = IO_WORKERS.submit(() -> probeCandidates(deadline));
        } catch (RejectedExecutionException busy) {
            throw new IOException("打印机连接请求过多，请稍后重试。", busy);
        }
        try {
            return task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeout) {
            throw timeout();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("打印机连接已取消。");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IOException(cause);
        } finally {
            if (!task.isDone()) {
                task.cancel(true);
                if (task instanceof Runnable) IO_WORKERS.remove((Runnable) task);
            }
        }
    }

    private Result probeCandidates(long deadline) throws IOException {
        IOException bestFailure = null;
        Set<String> unavailableOrigins = new HashSet<>();
        boolean requireTls = false;
        for (URI candidate : candidates) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("打印机连接已取消。");
            if (System.nanoTime() >= deadline) break;
            String origin = candidate.getScheme() + "://" + candidate.getRawAuthority();
            if (unavailableOrigins.contains(origin) || (requireTls && "ipp".equals(candidate.getScheme()))) {
                continue;
            }
            long attemptDeadline = candidates.size() == 1 || namedQueue && candidate.equals(target)
                    ? deadline : Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FALLBACK_ATTEMPT_MS));
            try {
                return probeEndpoint(candidate, attemptDeadline);
            } catch (UnknownHostException failure) {
                throw failure;
            } catch (IOException failure) {
                if (namedQueue && failure instanceof UpgradeRequired && allowExplicitQueueFallback
                        && "ipp".equals(candidate.getScheme())) {
                    return probeSecureUpgrade(candidate, deadline);
                }
                if (namedQueue && !(failure instanceof EndpointMismatch)) throw failure;
                if (bestFailure == null || errorPriority(failure) > errorPriority(bestFailure)) {
                    bestFailure = failure;
                }
                if (failure instanceof UpgradeRequired) requireTls = true;
                if (failure instanceof UpgradeRequired || failure instanceof SSLException
                        || failure instanceof ConnectException || failure instanceof NoRouteToHostException
                        || failure instanceof SocketTimeoutException) {
                    unavailableOrigins.add(origin);
                }
            }
        }
        if (bestFailure instanceof SSLException && candidates.size() > 1) {
            throw new IOException("无法建立受信任的 IPPS 连接。请检查打印机证书与主机名。", bestFailure);
        }
        if (bestFailure != null) throw bestFailure;
        throw timeout();
    }

    private Result probeSecureUpgrade(URI endpoint, long deadline) throws IOException {
        int port = endpoint.getPort();
        int[] ports = port == 80 || port == IPP_PORT ? new int[]{port, 443} : new int[]{port};
        IOException bestFailure = null;
        for (int securePort : ports) {
            if (System.nanoTime() >= deadline) break;
            URI secure = URI.create("ipps://" + endpoint.getHost() + ":" + securePort
                    + endpoint.getRawPath() + querySuffix(endpoint));
            long attemptDeadline = Math.min(deadline,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FALLBACK_ATTEMPT_MS));
            try {
                return probeEndpoint(secure, attemptDeadline);
            } catch (IOException failure) {
                if (bestFailure == null || errorPriority(failure) > errorPriority(bestFailure)) {
                    bestFailure = failure;
                }
            }
        }
        if (bestFailure != null) throw bestFailure;
        throw timeout();
    }

    private static int errorPriority(IOException failure) {
        if (failure instanceof SSLException) return 4;
        if (failure instanceof EndpointMismatch) return 2;
        if (failure instanceof ConnectException || failure instanceof NoRouteToHostException) return 0;
        if (failure instanceof SocketTimeoutException) return 1;
        return 3;
    }

    private Result probeEndpoint(URI endpoint, long deadline) throws IOException {
        try {
            return probeEndpoint(endpoint, deadline, 1, 1);
        } catch (VersionNotSupported mismatch) {
            // The printer can tell us which version it accepts. Retry on this same endpoint.
            if (mismatch.major == 1 && mismatch.minor == 1) {
                return probeEndpoint(endpoint, deadline, 2, 0);
            }
            return probeEndpoint(endpoint, deadline, mismatch.major, mismatch.minor);
        }
    }

    private Result probeEndpoint(URI endpoint, long deadline, int major, int minor) throws IOException {
        int requestId = REQUEST_ID.getAndUpdate(value -> value == Integer.MAX_VALUE ? 1 : value + 1);
        byte[] request = createRequest(endpoint, requestId, major, minor);
        String scheme = "ipps".equals(endpoint.getScheme()) ? "https" : "http";
        URL address = URI.create(scheme + "://" + endpoint.getRawAuthority() + endpoint.getRawPath()
                + querySuffix(endpoint)).toURL();
        URLConnection opened = connectionFactory.openConnection(address);
        if (!(opened instanceof HttpURLConnection)) throw new IOException("IPP 需要 HTTP 或 HTTPS 连接。");
        HttpURLConnection connection = (HttpURLConnection) opened;
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeLeft(deadline, CONNECT_TIMEOUT_MS));
            connection.setReadTimeout(timeLeft(deadline, READ_TIMEOUT_MS));
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(request.length);
            connection.setRequestProperty("Content-Type", CONTENT_TYPE);
            connection.setRequestProperty("Accept", CONTENT_TYPE);
            connection.setRequestProperty("Accept-Encoding", "identity");
            try (OutputStream output = connection.getOutputStream()) {
                output.write(request);
            }
            connection.setReadTimeout(timeLeft(deadline, READ_TIMEOUT_MS));
            int status = connection.getResponseCode();
            String httpError = "打印服务查询失败（HTTP " + status + "）。请核对 IPP 地址。";
            if (status == 426) throw new UpgradeRequired(httpError);
            if (status == 404 || status == 405 || status == 410 || status == 415 || status == 501) {
                throw new EndpointMismatch(httpError);
            }
            if (status != HttpURLConnection.HTTP_OK) throw new IOException(httpError);
            String contentType = connection.getContentType();
            if (contentType == null || !CONTENT_TYPE.equalsIgnoreCase(contentType.split(";", 2)[0].trim())) {
                throw new EndpointMismatch("此地址未返回 IPP 打印服务数据。");
            }
            if (connection.getContentLengthLong() > MAX_RESPONSE_BYTES) {
                throw new IOException("打印机返回的 IPP 响应过大。");
            }
            try (InputStream input = connection.getInputStream()) {
                return parseResponse(endpoint, readResponse(input, deadline), requestId);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static int timeLeft(long deadline, int cap) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("打印机连接已取消。");
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw timeout();
        return (int) Math.min(cap, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
    }

    private static SocketTimeoutException timeout() {
        return new SocketTimeoutException("连接打印机超时，请检查网络路由、防火墙和 IPP 地址。");
    }

    private static final class EndpointMismatch extends IOException {
        EndpointMismatch(String message) { super(message); }
    }

    private static final class UpgradeRequired extends IOException {
        UpgradeRequired(String message) { super(message); }
    }

    private static final class VersionNotSupported extends IOException {
        final int major;
        final int minor;

        VersionNotSupported(String message, int major, int minor) {
            super(message);
            this.major = major;
            this.minor = minor;
        }
    }

    private static byte[] createRequest(URI endpoint, int requestId, int major, int minor) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(512);
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(major);
        out.writeByte(minor);
        out.writeShort(GET_PRINTER_ATTRIBUTES);
        out.writeInt(requestId);
        out.writeByte(GROUP_OPERATION);
        attribute(out, TAG_CHARSET, "attributes-charset", "utf-8");
        attribute(out, TAG_LANGUAGE, "attributes-natural-language", "en");
        attribute(out, TAG_URI, "printer-uri", endpoint.toASCIIString());
        attribute(out, TAG_KEYWORD, "requested-attributes", "printer-name");
        attribute(out, TAG_KEYWORD, "", "printer-make-and-model");
        attribute(out, TAG_KEYWORD, "", "printer-is-accepting-jobs");
        attribute(out, TAG_KEYWORD, "", "printer-state");
        attribute(out, TAG_KEYWORD, "", "printer-state-reasons");
        attribute(out, TAG_KEYWORD, "", "printer-more-info");
        attribute(out, TAG_KEYWORD, "", "printer-supply-info-uri");
        attribute(out, TAG_KEYWORD, "", "marker-names");
        attribute(out, TAG_KEYWORD, "", "marker-levels");
        attribute(out, TAG_KEYWORD, "", "printer-uri-supported");
        out.writeByte(GROUP_END);
        return bytes.toByteArray();
    }

    private static void attribute(DataOutputStream out, int tag, String name, String value) throws IOException {
        out.writeByte(tag);
        ippString(out, name);
        ippString(out, value);
    }

    private static void ippString(DataOutputStream out, String text) throws IOException {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        out.writeShort(utf8.length);
        out.write(utf8);
    }

    private static byte[] readResponse(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1024);
        byte[] buffer = new byte[4096];
        while (true) {
            if (System.nanoTime() >= deadline) throw new SocketTimeoutException("IPP response timed out");
            int read = in.read(buffer);
            if (read < 0) break;
            if (read > MAX_RESPONSE_BYTES - bytes.size()) {
                throw new IOException("打印机返回的 IPP 响应过大。");
            }
            bytes.write(buffer, 0, read);
        }
        return bytes.toByteArray();
    }

    private static Result parseResponse(URI endpoint, byte[] bytes, int requestId) throws IOException {
        if (bytes.length < 10) throw malformed();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int major = in.readUnsignedByte();
        int minor = in.readUnsignedByte();
        int status = in.readUnsignedShort();
        if (!((major == 1 && minor <= 1) || (major == 2 && minor <= 2)) || in.readInt() != requestId
                || in.readUnsignedByte() != GROUP_OPERATION) {
            throw malformed();
        }
        if (status > 0x00ff) {
            String message = String.format(Locale.ROOT, "打印机拒绝了查询（IPP 0x%04x）。", status);
            if (status == 0x0406 || status == 0x0407) throw new EndpointMismatch(message);
            if (status == 0x0503) throw new VersionNotSupported(message, major, minor);
            throw new IOException(message);
        }

        String name = "";
        String model = "";
        boolean acceptingJobs = true;
        int state = 0;
        List<String> stateReasons = new ArrayList<>();
        String moreInfoUrl = null;
        String suppliesInfoUrl = null;
        List<String> markerNames = new ArrayList<>();
        List<Integer> markerLevels = new ArrayList<>();
        boolean identified = false;
        boolean completed = false;
        int group = GROUP_OPERATION;
        String lastName = "";
        int collectionDepth = 0;
        while (in.available() > 0) {
            int tag = in.readUnsignedByte();
            if (tag == GROUP_END) {
                completed = collectionDepth == 0;
                break;
            }
            if (tag < 0x10) {
                if (collectionDepth != 0 || tag == 0) throw malformed();
                group = tag;
                lastName = "";
                continue;
            }
            // RFC 8010 reserves a four-byte extension following the 0x7f value tag.
            if (tag == 0x7f) in.readInt();
            int nameLength = in.readUnsignedShort();
            String attributeName = nameLength == 0 ? lastName
                    : new String(readField(in, nameLength), StandardCharsets.US_ASCII);
            byte[] value = readField(in, in.readUnsignedShort());
            if (tag == 0x37) { // endCollection
                if (collectionDepth == 0) throw malformed();
                collectionDepth--;
                continue;
            }
            if (tag == 0x34) { // begCollection
                collectionDepth++;
                continue;
            }
            if (collectionDepth != 0) continue;
            if (attributeName.isEmpty()) throw malformed();
            lastName = attributeName;
            if (group != GROUP_PRINTER) continue;
            switch (attributeName) {
                case "printer-name":
                    name = readText(value, tag, TAG_NAME, TAG_NAME_WITH_LANGUAGE, name);
                    identified |= !name.isEmpty();
                    break;
                case "printer-make-and-model":
                    model = readText(value, tag, TAG_TEXT, TAG_TEXT_WITH_LANGUAGE, model);
                    break;
                case "printer-is-accepting-jobs":
                    if (tag == TAG_BOOLEAN && value.length == 1 && (value[0] == 0 || value[0] == 1)) {
                        acceptingJobs = value[0] == 1;
                    }
                    break;
                case "printer-state":
                    int reportedState = readInteger(value, tag, TAG_ENUM, 0);
                    if (reportedState >= 3 && reportedState <= 5) {
                        if (state == 0) state = reportedState;
                        identified = true;
                    }
                    break;
                case "printer-state-reasons":
                    if (tag == TAG_KEYWORD) {
                        String reason = new String(value, StandardCharsets.US_ASCII);
                        if (STATE_REASON.matcher(reason).matches()) stateReasons.add(reason);
                    }
                    break;
                case "printer-more-info":
                    if (tag == TAG_URI && moreInfoUrl == null) moreInfoUrl = readWebUrl(value);
                    break;
                case "printer-supply-info-uri":
                    if (tag == TAG_URI && suppliesInfoUrl == null) suppliesInfoUrl = readWebUrl(value);
                    break;
                case "marker-names":
                    markerNames.add(readMarkerName(value, tag));
                    break;
                case "marker-levels":
                    int reportedLevel = readInteger(value, tag, TAG_INTEGER, -1);
                    markerLevels.add(reportedLevel >= 0 && reportedLevel <= 100 ? reportedLevel : -1);
                    break;
                case "printer-uri-supported":
                    identified |= tag == TAG_URI && hasPrinterUri(value);
                    break;
                default:
                    break;
            }
        }
        if (!completed) throw malformed();
        if (!identified) throw new IOException("IPP 响应未包含可验证的打印机属性。");
        if (name.isEmpty()) name = model.isEmpty() ? stripBrackets(endpoint.getHost()) : model;
        List<Supply> supplies = new ArrayList<>();
        for (int i = 0; i < markerNames.size(); i++) {
            String markerName = markerNames.get(i);
            if (!markerName.isEmpty()) {
                int percent = i < markerLevels.size() ? markerLevels.get(i) : -1;
                supplies.add(new Supply(markerName, percent));
            }
        }
        return new Result(name, model, endpoint.toASCIIString(), acceptingJobs,
                state, stateReasons, moreInfoUrl, suppliesInfoUrl, supplies);
    }

    private static int readInteger(byte[] value, int tag, int expectedTag, int fallback) {
        if (tag != expectedTag || value.length != 4) return fallback;
        return (value[0] & 0xff) << 24 | (value[1] & 0xff) << 16
                | (value[2] & 0xff) << 8 | (value[3] & 0xff);
    }

    private static String readMarkerName(byte[] value, int tag) {
        try {
            if (tag == TAG_TEXT || tag == TAG_TEXT_WITH_LANGUAGE) {
                return readText(value, tag, TAG_TEXT, TAG_TEXT_WITH_LANGUAGE, "");
            }
            return readText(value, tag, TAG_NAME, TAG_NAME_WITH_LANGUAGE, "");
        } catch (IOException ignored) {
            // Keep the slot so subsequent names still pair with the correct levels.
            return "";
        }
    }

    private static String readWebUrl(byte[] value) {
        if (value.length > 1023) return null;
        for (byte character : value) {
            if (character <= 0x20 || character >= 0x7f) return null;
        }
        String raw = new String(value, StandardCharsets.US_ASCII);
        try {
            URI uri = new URI(raw).parseServerAuthority();
            String scheme = uri.getScheme();
            int port = uri.getPort();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || uri.getRawAuthority().endsWith(":") || port == 0 || port > 65535) return null;
            return raw;
        } catch (URISyntaxException ignored) {
            return null;
        }
    }

    private static byte[] readField(DataInputStream in, int length) throws IOException {
        if (length > in.available()) throw malformed();
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    private static String readText(byte[] bytes, int tag, int basic, int translated, String previous)
            throws IOException {
        if (!previous.isEmpty()) return previous;
        String value;
        if (tag == basic) {
            value = new String(bytes, StandardCharsets.UTF_8);
        } else if (tag == translated) {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            int languageSize = in.readUnsignedShort();
            readField(in, languageSize);
            value = new String(readField(in, in.readUnsignedShort()), StandardCharsets.UTF_8);
            if (in.available() != 0) throw malformed();
        } else {
            return previous;
        }
        return value.replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
    }

    private static boolean hasPrinterUri(byte[] value) {
        try {
            URI uri = new URI(new String(value, StandardCharsets.US_ASCII));
            return uri.getHost() != null && ("ipp".equalsIgnoreCase(uri.getScheme())
                    || "ipps".equalsIgnoreCase(uri.getScheme()));
        } catch (URISyntaxException ignored) {
            return false;
        }
    }

    static URI normalizeEndpoint(String endpoint) {
        return normalizeEndpoint(parseInput(endpoint));
    }

    private static URI parseInput(String endpoint) {
        try {
            String value = endpoint == null ? "" : endpoint.trim();
            if (value.isEmpty() || value.length() > 1023) throw invalidEndpoint();
            if (!value.contains("://")) {
                if (value.indexOf('/') < 0 && value.charAt(0) != '[' && value.indexOf(':') != value.lastIndexOf(':')) {
                    value = "[" + value + "]";
                }
                value = "ipp://" + value;
            }
            return new URI(value).parseServerAuthority();
        } catch (URISyntaxException e) {
            throw invalidEndpoint();
        }
    }

    private static URI normalizeEndpoint(URI raw) {
        try {
            String scheme = raw.getScheme().toLowerCase(Locale.ROOT);
            boolean secure;
            int defaultPort;
            switch (scheme) {
                case "ipp": secure = false; defaultPort = IPP_PORT; break;
                case "ipps": secure = true; defaultPort = IPP_PORT; break;
                case "http": secure = false; defaultPort = 80; break;
                case "https": secure = true; defaultPort = 443; break;
                default: throw invalidEndpoint();
            }
            String host = raw.getHost();
            if (host == null || raw.getRawUserInfo() != null || raw.getRawFragment() != null) {
                throw invalidEndpoint();
            }
            int port = raw.getPort() == -1 ? defaultPort : raw.getPort();
            if (port < 1 || port > 65535) throw invalidEndpoint();
            String path = raw.getRawPath();
            if (path == null || path.isEmpty()) path = DEFAULT_RESOURCE;
            URI normalized = new URI((secure ? "ipps" : "ipp") + "://" + host + ":" + port + path
                    + querySuffix(raw)).normalize();
            if (normalized.toASCIIString().length() > 1023) throw invalidEndpoint();
            return normalized;
        } catch (URISyntaxException e) {
            throw invalidEndpoint();
        }
    }

    private static String querySuffix(URI uri) {
        return uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    private static IOException malformed() {
        return new IOException("打印机返回了无效的 IPP 响应。");
    }

    private static IllegalArgumentException invalidEndpoint() {
        return new IllegalArgumentException("请输入有效的打印机 IP、主机名或 IPP 地址。");
    }
}
