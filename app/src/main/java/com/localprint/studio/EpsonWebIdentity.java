package com.localprint.studio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Identifies an Epson printer through the public, read-only Web Config page. */
final class EpsonWebIdentity {
    private static final int MAX_HTML = 64 * 1024;
    private static final int TIMEOUT_MS = 1_500;
    private static final String WEB_CONFIG = "/PRESENTATION/HTML/TOP/INDEX.HTML";
    private static final Pattern AUTHOR = Pattern.compile(
            "<meta\\s+name\\s*=\\s*['\"]author['\"]\\s+content\\s*=\\s*['\"]seiko epson(?: corp\\.?)?['\"]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MODEL = Pattern.compile("<title>\\s*([A-Za-z0-9][A-Za-z0-9 ._()-]{1,76})\\s*</title>",
            Pattern.CASE_INSENSITIVE);

    private EpsonWebIdentity() { }

    static String probe(String host, LedmDeviceProbe.ConnectionFactory connections) throws IOException {
        URI origin;
        try {
            origin = new URI("http", null, host, -1, "/", null, null);
        } catch (URISyntaxException invalid) {
            throw new IOException("无效的打印机地址。", invalid);
        }
        String homepage = read(origin.toURL(), connections);
        String direct = modelIn(homepage);
        if (direct != null) return direct;
        if (!AUTHOR.matcher(homepage).find() || !homepage.contains(WEB_CONFIG)) return null;
        return modelIn(read(origin.resolve(WEB_CONFIG).toURL(), connections));
    }

    private static String modelIn(String html) {
        if (!AUTHOR.matcher(html).find()) return null;
        Matcher model = MODEL.matcher(html);
        if (!model.find()) return null;
        String name = model.group(1).trim();
        if (!name.matches("(?i)(?:epson\\s+)?[a-z][a-z0-9-]*[0-9][a-z0-9-]*(?: [a-z0-9 ._()-]+)?")) return null;
        return name.regionMatches(true, 0, "Epson ", 0, 6) ? name : "Epson " + name;
    }

    private static String read(URL address, LedmDeviceProbe.ConnectionFactory connections) throws IOException {
        HttpURLConnection connection = connections.open(address);
        try {
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "text/html");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return "";
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[2_048];
                while (!Thread.currentThread().isInterrupted() && out.size() < MAX_HTML) {
                    int count = in.read(buffer, 0, Math.min(buffer.length, MAX_HTML - out.size()));
                    if (count < 0) break;
                    out.write(buffer, 0, count);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }
}
