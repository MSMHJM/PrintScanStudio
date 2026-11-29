package com.localprint.studio;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

/** Blocking client for an eSCL scanner. Call from a worker thread. */
public final class EsclClient {
    private static final String SCAN = "http://schemas.hp.com/imaging/escl/2011/05/03";
    private static final String PWG = "http://www.pwg.org/schemas/2010/12/sm";
    private static final String JPEG = "image/jpeg";
    private static final String PNG = "image/png";
    private static final int MAX_CAPABILITIES_BYTES = 512 * 1024;
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_DPI = 9600;

    private static final int CAPABILITY_ATTEMPT_MS = 4_000;
    private final ConnectionFactory connections;
    private final URI initialRoot;
    private final URI secureFallback;
    private URI root;
    private Capabilities capabilities;

    @FunctionalInterface
    public interface ConnectionFactory {
        HttpURLConnection open(URL url) throws IOException;
    }

    /** Accepts a host, host:port, or HTTP(S) URL. A missing path defaults to /eSCL. */
    public EsclClient(String endpoint) {
        this(endpoint, null);
    }

    public EsclClient(String endpoint, ConnectionFactory connections) {
        initialRoot = scannerRoot(endpoint);
        root = initialRoot;
        this.connections = connections != null ? connections
                : url -> (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        secureFallback = endpoint.contains("://") ? null
                : URI.create("https://" + root.getRawAuthority() + root.getRawPath());
    }

    /** Returns the configured root, or the working root after a successful capabilities request. */
    public synchronized String endpoint() {
        return root.toASCIIString();
    }

    public static final class Capabilities {
        public final String name;
        public final boolean flatbed;
        public final boolean canScanImages;
        /** Available DPI choices. An empty list means no square DPI choices were advertised. */
        public final List<Integer> resolutions;

        private final int width;
        private final int height;
        private final List<Profile> profiles;

        private Capabilities(String name, boolean flatbed, int width, int height,
                             List<Profile> profiles) {
            this.name = name;
            this.flatbed = flatbed;
            this.width = width;
            this.height = height;
            this.profiles = profiles;
            BitSet choices = new BitSet();
            boolean imageProfile = false;
            for (Profile profile : profiles) {
                if (profile.format() != null) {
                    choices.or(profile.resolutions);
                    imageProfile |= !profile.hasResolutions || !profile.resolutions.isEmpty();
                }
            }
            canScanImages = flatbed && imageProfile;
            List<Integer> supported = new ArrayList<>(choices.cardinality());
            for (int dpi = choices.nextSetBit(0); dpi >= 0; dpi = choices.nextSetBit(dpi + 1)) {
                supported.add(dpi);
            }
            resolutions = Collections.unmodifiableList(supported);
        }
    }

    /** Fetches and caches capabilities for subsequent scans on this client. */
    public synchronized Capabilities getCapabilities() throws IOException {
        if (capabilities != null) {
            return capabilities;
        }
        checkInterrupted();
        if (secureFallback == null) {
            capabilities = readCapabilities(initialRoot, 10_000);
            return capabilities;
        }
        IOException primaryFailure;
        try {
            capabilities = readCapabilities(initialRoot, CAPABILITY_ATTEMPT_MS);
            return capabilities;
        } catch (IOException error) {
            primaryFailure = error;
        }
        checkInterrupted();
        try {
            capabilities = readCapabilities(secureFallback, CAPABILITY_ATTEMPT_MS);
            root = secureFallback;
            return capabilities;
        } catch (javax.net.ssl.SSLException secureFailure) {
            secureFailure.addSuppressed(primaryFailure);
            throw secureFailure;
        } catch (IOException secureFailure) {
            primaryFailure.addSuppressed(secureFailure);
            throw primaryFailure;
        }
    }

    private Capabilities readCapabilities(URI candidate, int timeout) throws IOException {
        long deadline = System.nanoTime() + timeout * 1_000_000L;
        HttpURLConnection request = open(candidate.resolve("ScannerCapabilities"), "GET", timeout);
        try {
            request.setRequestProperty("Accept", "text/xml, application/xml");
            int status = request.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw unexpected("ScannerCapabilities", status);
            }
            return parseCapabilities(readBody(request, MAX_CAPABILITIES_BYTES, deadline));
        } finally {
            request.disconnect();
        }
    }

    /** Requests one flatbed page and returns its JPEG or PNG bytes. */
    public synchronized byte[] scanFlatbed(int dpi) throws IOException {
        if (dpi < 1 || dpi > MAX_DPI) {
            throw new IllegalArgumentException("Scan DPI must be between 1 and " + MAX_DPI);
        }
        Capabilities caps = getCapabilities();
        if (!caps.flatbed) {
            throw new IOException("This scanner does not advertise a flatbed (platen).");
        }
        Profile selected = null;
        for (Profile profile : caps.profiles) {
            if (profile.format() != null && (!profile.hasResolutions || profile.resolutions.get(dpi))
                    && (selected == null || profile.preference() > selected.preference())) {
                selected = profile;
            }
        }
        if (selected == null) {
            throw new IOException("This flatbed does not advertise JPEG or PNG at " + dpi + " DPI.");
        }
        URI job = createJob(scanSettings(caps, selected, dpi));
        try {
            return nextDocument(job);
        } finally {
            discardJob(job);
        }
    }

    private URI createJob(byte[] settings) throws IOException {
        URI jobs = root.resolve("ScanJobs");
        HttpURLConnection request = open(jobs, "POST", 15000);
        try {
            request.setDoOutput(true);
            request.setRequestProperty("Content-Type", "text/xml; charset=UTF-8");
            request.setFixedLengthStreamingMode(settings.length);
            try (OutputStream body = request.getOutputStream()) {
                body.write(settings);
            }
            int status = request.getResponseCode();
            if (status != HttpURLConnection.HTTP_CREATED) {
                throw unexpected("ScanJobs", status);
            }
            String location = request.getHeaderField("Location");
            if (location == null || location.trim().isEmpty()) {
                throw new IOException("The scanner did not provide a scan job URL.");
            }
            try {
                URI reference = new URI(location.trim());
                if (reference.isOpaque() || reference.getFragment() != null
                        || (reference.isAbsolute() && !isHttp(reference.getScheme()))) {
                    throw new URISyntaxException(location, "Invalid job URL");
                }
                if (reference.getRawPath() == null || reference.getRawPath().isEmpty()) {
                    throw new URISyntaxException(location, "Missing job path");
                }
                // A bare job ID is relative to the jobs collection. Other relative paths
                // are resolved against the POST URL as usual.
                URI resolved = !reference.isAbsolute() && reference.getRawAuthority() == null
                        && reference.getRawPath().indexOf('/') < 0
                        ? URI.create(jobs + "/").resolve(reference) : jobs.resolve(reference);
                String path = trimTrailingSlashes(resolved.normalize().getRawPath());
                if (path == null || path.isEmpty() || path.equals(trimTrailingSlashes(jobs.getRawPath()))) {
                    throw new URISyntaxException(location, "Missing job path");
                }
                // Some devices advertise a different hostname in Location. Keep the
                // connected origin (including transport and port) for all job requests.
                return new URI(origin(root) + path + rawQuery(resolved));
            } catch (URISyntaxException | IllegalArgumentException e) {
                throw new IOException("The scanner returned an invalid scan job URL.", e);
            }
        } finally {
            request.disconnect();
        }
    }

    private byte[] nextDocument(URI job) throws IOException {
        URI document = URI.create(origin(job) + job.getRawPath() + "/NextDocument" + rawQuery(job));
        long deadline = System.nanoTime() + 90_000_000_000L;
        while (true) {
            checkInterrupted();
            int remaining = remainingMillis(deadline);
            if (remaining <= 0) {
                throw new IOException("Timed out waiting for the scanner to return a page.");
            }
            HttpURLConnection request = open(document, "GET", remaining);
            long delay;
            try {
                request.setRequestProperty("Accept", JPEG + ", " + PNG);
                int status = request.getResponseCode();
                if (status == HttpURLConnection.HTTP_OK) {
                    byte[] image = readBody(request, MAX_IMAGE_BYTES, deadline);
                    if (isImage(image)) {
                        return image;
                    }
                    throw new IOException("The scanner did not return a JPEG or PNG image.");
                }
                if (status != HttpURLConnection.HTTP_UNAVAILABLE) {
                    throw unexpected("NextDocument", status);
                }
                delay = retryDelay(request.getHeaderField("Retry-After"));
            } finally {
                request.disconnect();
            }
            try {
                Thread.sleep(Math.min(delay, Math.max(0, remainingMillis(deadline))));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Scan interrupted.");
            }
        }
    }

    private void discardJob(URI job) {
        try {
            HttpURLConnection request = open(job, "DELETE", 2000);
            try {
                request.getResponseCode();
            } finally {
                request.disconnect();
            }
        } catch (IOException ignored) {
            // Some scanners already discard completed jobs. Preserve the original result.
        }
    }

    private HttpURLConnection open(URI uri, String method, int timeout) throws IOException {
        HttpURLConnection request = connections.open(uri.toURL());
        request.setInstanceFollowRedirects(false);
        request.setUseCaches(false);
        request.setConnectTimeout(Math.min(5000, timeout));
        request.setReadTimeout(timeout);
        request.setRequestMethod(method);
        request.setRequestProperty("Accept-Encoding", "identity");
        return request;
    }

    private static byte[] readBody(HttpURLConnection request, int limit, long deadline) throws IOException {
        long length = request.getContentLengthLong();
        if (length > limit) {
            throw new IOException("The scanner response exceeded the size limit.");
        }
        try (InputStream input = request.getInputStream()) {
            if (length >= 0 && request.getContentEncoding() == null) {
                byte[] bytes = new byte[(int) length];
                int offset = 0;
                while (offset < bytes.length) {
                    checkReadDeadline(deadline);
                    int count = input.read(bytes, offset, bytes.length - offset);
                    if (count < 0) {
                        throw new IOException("The scanner response ended early.");
                    }
                    offset += count;
                }
                checkReadDeadline(deadline);
                return bytes;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            while (true) {
                checkReadDeadline(deadline);
                int count = input.read(chunk);
                if (count < 0) {
                    checkReadDeadline(deadline);
                    return bytes.toByteArray();
                }
                if (count > limit - bytes.size()) {
                    throw new IOException("The scanner response exceeded the size limit.");
                }
                bytes.write(chunk, 0, count);
            }
        }
    }

    private static byte[] scanSettings(Capabilities caps, Profile profile, int dpi) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<scan:ScanSettings xmlns:scan=\"").append(SCAN)
                .append("\" xmlns:pwg=\"").append(PWG).append("\">")
                .append("<pwg:Version>2.0</pwg:Version>");
        if (caps.width > 0 && caps.height > 0) {
            xml.append("<pwg:ScanRegions><pwg:ScanRegion>")
                    .append("<pwg:ContentRegionUnits>escl:ThreeHundredthsOfInches</pwg:ContentRegionUnits>")
                    .append("<pwg:XOffset>0</pwg:XOffset><pwg:YOffset>0</pwg:YOffset>")
                    .append("<pwg:Width>").append(caps.width).append("</pwg:Width>")
                    .append("<pwg:Height>").append(caps.height).append("</pwg:Height>")
                    .append("</pwg:ScanRegion></pwg:ScanRegions>");
        }
        xml.append("<pwg:InputSource>Platen</pwg:InputSource>");
        if (profile.color != null) {
            xml.append("<scan:ColorMode>").append(profile.color).append("</scan:ColorMode>");
        }
        String format = profile.format();
        xml.append("<pwg:DocumentFormat>").append(format).append("</pwg:DocumentFormat>");
        if (profile.extendedFormats.contains(format)) {
            xml.append("<scan:DocumentFormatExt>").append(format).append("</scan:DocumentFormatExt>");
        }
        xml.append("<scan:XResolution>").append(dpi).append("</scan:XResolution>")
                .append("<scan:YResolution>").append(dpi).append("</scan:YResolution>")
                .append("</scan:ScanSettings>");
        return xml.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Capabilities parseCapabilities(byte[] xml) throws IOException {
        Element document = parseXml(xml);
        if (document == null || !"ScannerCapabilities".equals(document.name)) {
            throw new IOException("The endpoint did not return eSCL scanner capabilities.");
        }
        String name = text(document, "MakeAndModel");
        if (name.isEmpty()) {
            name = text(document, "ScannerName");
        }
        if (name.isEmpty()) {
            name = root.getHost();
        }
        Element platen = document.child("Platen");
        Element source = platen != null ? platen.child("PlatenInputCaps") : document.child("PlatenInputCaps");
        if (source == null) {
            source = platen;
        }
        if (source == null) {
            return new Capabilities(name, false, 0, 0, Collections.emptyList());
        }
        List<Profile> profiles = new ArrayList<>();
        Element settings = source.child("SettingProfiles");
        if (settings != null) {
            for (Element setting : settings.children) {
                if (!"SettingProfile".equals(setting.name)) {
                    continue;
                }
                Element profile = setting.ref == null ? setting : findProfile(document, setting.ref);
                if (profile != null) {
                    profiles.add(new Profile(profile));
                }
            }
        }
        if (profiles.isEmpty()) {
            profiles.add(new Profile(source));
        }
        return new Capabilities(name, true, positiveInt(text(source, "MaxWidth")),
                positiveInt(text(source, "MaxHeight")), profiles);
    }

    private static final class Profile {
        final BitSet resolutions = new BitSet();
        final List<String> extendedFormats = new ArrayList<>();
        final List<String> formats = new ArrayList<>();
        boolean hasResolutions;
        String color;

        Profile(Element element) {
            List<Element> modes = new ArrayList<>();
            element.collect("ColorMode", modes);
            for (String preferred : new String[]{"RGB24", "Grayscale8", "BlackAndWhite1"}) {
                for (Element mode : modes) {
                    if (preferred.equalsIgnoreCase(mode.value())) {
                        color = preferred;
                        break;
                    }
                }
                if (color != null) {
                    break;
                }
            }
            readFormats(element, "DocumentFormat", formats);
            readFormats(element, "DocumentFormatExt", extendedFormats);
            List<Element> discrete = new ArrayList<>();
            element.collect("DiscreteResolution", discrete);
            List<Element> ranges = new ArrayList<>();
            element.collect("ResolutionRange", ranges);
            hasResolutions = !discrete.isEmpty() || !ranges.isEmpty();
            for (Element pair : discrete) {
                int x = positiveInt(text(pair, "XResolution"));
                int y = positiveInt(text(pair, "YResolution"));
                if (x == y && x > 0 && x <= MAX_DPI) {
                    resolutions.set(x);
                }
            }
            if (resolutions.isEmpty()) {
                for (Element pair : ranges) {
                    Element x = pair.child("XResolution");
                    Element y = pair.child("YResolution");
                    if (x == null || y == null) {
                        x = pair.child("XResolutionRange");
                        y = pair.child("YResolutionRange");
                    }
                    addSquareResolutions(x, y);
                }
            }
        }

        private void addSquareResolutions(Element x, Element y) {
            int xMin = positiveInt(text(x, "Min"));
            int yMin = positiveInt(text(y, "Min"));
            int xStep = Math.max(1, positiveInt(text(x, "Step")));
            int yStep = Math.max(1, positiveInt(text(y, "Step")));
            int max = Math.min(MAX_DPI, Math.min(positiveInt(text(x, "Max")), positiveInt(text(y, "Max"))));
            if (xMin > 0 && yMin > 0) {
                for (int dpi = Math.max(xMin, yMin); dpi <= max; dpi++) {
                    if ((dpi - xMin) % xStep == 0 && (dpi - yMin) % yStep == 0) {
                        resolutions.set(dpi);
                    }
                }
            }
        }

        String format() {
            if (formats.contains(JPEG) || extendedFormats.contains(JPEG)) {
                return JPEG;
            }
            if (formats.contains(PNG) || extendedFormats.contains(PNG)) {
                return PNG;
            }
            return formats.isEmpty() && extendedFormats.isEmpty() ? JPEG : null;
        }

        int preference() {
            return ("RGB24".equals(color) ? 2 : 0) + (JPEG.equals(format()) ? 1 : 0);
        }
    }

    private static void readFormats(Element scope, String tag, List<String> formats) {
        List<Element> elements = new ArrayList<>();
        scope.collect(tag, elements);
        for (Element element : elements) {
            String mime = element.value().toLowerCase(Locale.ROOT);
            if (!mime.isEmpty()) {
                formats.add(mime);
            }
        }
    }

    private static Element findProfile(Element element, String name) {
        if ("SettingProfile".equals(element.name) && name.equals(element.id)) {
            return element;
        }
        for (Element child : element.children) {
            Element found = findProfile(child, name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Element parseXml(byte[] xml) throws IOException {
        class Handler extends DefaultHandler2 {
            final Deque<Element> stack = new ArrayDeque<>();
            Element document;
            int elements;

            @Override
            public void startDTD(String name, String publicId, String systemId) throws SAXException {
                throw new SAXException("Scanner capability XML must not contain a DTD.");
            }

            @Override
            public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
                throw new SAXException("External XML entities are not supported.");
            }

            @Override
            public void startElement(String uri, String local, String qualified, Attributes attributes)
                    throws SAXException {
                if (stack.size() >= 48 || ++elements > 16_384) {
                    throw new SAXException("Scanner capability XML structure exceeds the limit.");
                }
                String name = uri.isEmpty() || SCAN.equals(uri) || PWG.equals(uri) ? local : "";
                Element element = new Element(name, attributes.getValue("name"), attributes.getValue("ref"));
                if (stack.isEmpty()) {
                    document = element;
                } else {
                    stack.peek().children.add(element);
                }
                stack.push(element);
            }

            @Override
            public void characters(char[] chars, int start, int length) {
                if (!stack.isEmpty()) {
                    stack.peek().text.append(chars, start, length);
                }
            }

            @Override
            public void endElement(String uri, String local, String qualified) {
                stack.pop();
            }
        }
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader parser = factory.newSAXParser().getXMLReader();
            Handler handler = new Handler();
            parser.setProperty("http://xml.org/sax/properties/lexical-handler", handler);
            parser.setContentHandler(handler);
            parser.setEntityResolver(handler);
            parser.setErrorHandler(handler);
            parser.parse(new InputSource(new ByteArrayInputStream(xml)));
            return handler.document;
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Invalid scanner capabilities XML.", e);
        }
    }

    private static final class Element {
        final String name;
        final String id;
        final String ref;
        final List<Element> children = new ArrayList<>();
        final StringBuilder text = new StringBuilder();

        Element(String name, String id, String ref) {
            this.name = name;
            this.id = id;
            this.ref = ref;
        }

        Element child(String childName) {
            for (Element child : children) {
                if (childName.equals(child.name)) {
                    return child;
                }
            }
            return null;
        }

        void collect(String childName, List<Element> output) {
            for (Element child : children) {
                if (childName.equals(child.name)) {
                    output.add(child);
                } else {
                    child.collect(childName, output);
                }
            }
        }

        String value() {
            return text.toString().trim();
        }
    }

    private static String text(Element parent, String childName) {
        Element element = parent == null ? null : parent.child(childName);
        return element == null ? "" : element.value();
    }

    private static int positiveInt(String text) {
        try {
            return Math.max(0, Integer.parseInt(text));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static URI scannerRoot(String endpoint) {
        if (endpoint == null || endpoint.trim().isEmpty()) {
            throw new IllegalArgumentException("Enter the scanner's IP address or eSCL URL.");
        }
        String value = endpoint.trim();
        if (!value.contains("://")) {
            int slash = value.indexOf('/');
            String authority = slash < 0 ? value : value.substring(0, slash);
            if (!authority.startsWith("[") && authority.indexOf(':') != authority.lastIndexOf(':')) {
                value = "[" + authority + "]" + (slash < 0 ? "" : value.substring(slash));
            }
            value = "http://" + value;
        }
        try {
            URI uri = new URI(value).parseServerAuthority().normalize();
            if (!isHttp(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getRawAuthority().endsWith(":") || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new URISyntaxException(value, "Invalid scanner endpoint");
            }
            String path = trimTrailingSlashes(uri.getRawPath());
            if (path == null || path.isEmpty()) {
                path = "/eSCL";
            } else if (path.endsWith("/ScannerCapabilities") || path.endsWith("/ScannerStatus")) {
                path = path.substring(0, path.lastIndexOf('/'));
            }
            return new URI(origin(uri) + path + "/");
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Enter a valid HTTP(S) scanner address or eSCL URL.", e);
        }
    }

    private static boolean isHttp(String scheme) {
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static String origin(URI uri) {
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority();
    }

    private static String rawQuery(URI uri) {
        return uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
    }

    private static String trimTrailingSlashes(String path) {
        if (path == null) {
            return null;
        }
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }

    private static IOException unexpected(String operation, int status) {
        return new IOException(operation + " returned HTTP " + status
                + (status == HttpURLConnection.HTTP_UNAVAILABLE ? " (scanner busy or unavailable)." : "."));
    }

    private static long retryDelay(String header) {
        try {
            return Math.max(1, Math.min(5, Long.parseLong(header))) * 1000;
        } catch (NumberFormatException e) {
            return 750;
        }
    }

    private static int remainingMillis(long deadline) {
        return (int) ((deadline - System.nanoTime()) / 1_000_000L);
    }

    private static void checkReadDeadline(long deadline) throws IOException {
        checkInterrupted();
        if (remainingMillis(deadline) <= 0) {
            throw new SocketTimeoutException("Timed out reading the scanner response.");
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Scan interrupted.");
        }
    }

    private static boolean isImage(byte[] bytes) {
        boolean jpeg = bytes.length >= 4 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8
                && bytes[2] == (byte) 0xff;
        boolean png = bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P'
                && bytes[2] == 'N' && bytes[3] == 'G' && bytes[4] == 13 && bytes[5] == 10
                && bytes[6] == 26 && bytes[7] == 10;
        return jpeg || png;
    }
}
