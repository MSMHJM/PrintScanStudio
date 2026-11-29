package com.localprint.studio;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Network;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509TrustManager;

/** Holds the individual printer certificates that the user confirmed. */
public final class PrinterTls {
    private static final String PREFERENCES = "confirmed_printer_certificates";
    private static final Object APPROVAL_LOCK = new Object();
    private static final int CAPTURE_TIMEOUT_MS = 4_000;
    private static final int TCP_TIMEOUT_MS = 1_600;
    private static final long CANDIDATE_LIFETIME_NS = TimeUnit.MINUTES.toNanos(5);
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final ThreadPoolExecutor CAPTURE_WORKERS = new ThreadPoolExecutor(
            2, 2, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4), task -> {
                Thread thread = new Thread(task, "printer-certificate");
                thread.setDaemon(true);
                return thread;
            });

    static {
        CAPTURE_WORKERS.allowCoreThreadTimeOut(true);
    }

    private final SharedPreferences preferences;

    public PrinterTls(Context context) {
        this(context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE));
    }

    PrinterTls(SharedPreferences preferences) {
        this.preferences = Objects.requireNonNull(preferences);
    }

    public static final class CertificateCandidate {
        public final String authority;
        /** Uppercase SHA-256 fingerprint of the full leaf certificate, separated by colons. */
        public final String sha256;
        public final String subject;
        public final String issuer;
        public final long notBeforeMillis;
        public final long notAfterMillis;
        public final boolean replacing;

        private final PrinterTls owner;
        private final X509Certificate certificate;
        private final String previousPin;
        private final long capturedNanos;

        private CertificateCandidate(PrinterTls owner, Authority authority, X509Certificate certificate,
                                     String fingerprint, String previousPin) {
            this.owner = owner;
            this.authority = authority.key;
            this.certificate = certificate;
            this.previousPin = previousPin;
            capturedNanos = System.nanoTime();
            sha256 = fingerprint;
            subject = certificate.getSubjectX500Principal().getName();
            issuer = certificate.getIssuerX500Principal().getName();
            notBeforeMillis = certificate.getNotBefore().getTime();
            notAfterMillis = certificate.getNotAfter().getTime();
            replacing = previousPin != null && !previousPin.equals(fingerprint);
        }
    }

    public static final class PinnedCertificateException extends CertificateException {
        public final String authority;

        private PinnedCertificateException(String authority) {
            super("打印机证书已变更，请核对新指纹后重新确认。" + authority);
            this.authority = authority;
        }
    }

    /** Uses the system TLS policy or the user-confirmed leaf for the exact HTTPS authority. */
    public HttpURLConnection open(URL address, Network network) throws IOException {
        String protocol = address.getProtocol();
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            throw new IOException("打印机地址必须使用 HTTP 或 HTTPS。");
        }
        Authority authority = Authority.from(address);
        URLConnection connection = network == null ? address.openConnection(Proxy.NO_PROXY)
                : network.openConnection(address, Proxy.NO_PROXY);
        if (!(connection instanceof HttpURLConnection)) throw new IOException("无法创建打印机连接。");
        HttpURLConnection http = (HttpURLConnection) connection;
        http.setInstanceFollowRedirects(false);
        if (!"https".equals(protocol)) return http;
        if (!(http instanceof HttpsURLConnection)) throw new IOException("无法为打印机启用 HTTPS 校验。");
        String expected = preferences.getString(authority.key, null);
        if (expected != null) {
            HttpsURLConnection https = (HttpsURLConnection) http;
            https.setSSLSocketFactory(tlsContext(new LeafTrustManager() {
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException {
                    verifyPin(leaf(chain), authority, expected);
                }
            }).getSocketFactory());
            // Both the TLS trust check and this hostname exception require the confirmed leaf.
            https.setHostnameVerifier((host, session) -> {
                if (!authority.host.equals(normalizeHost(host))) return false;
                try {
                    java.security.cert.Certificate[] peer = session.getPeerCertificates();
                    if (peer.length == 0 || !(peer[0] instanceof X509Certificate)) return false;
                    verifyPin((X509Certificate) peer[0], authority, expected);
                    return true;
                } catch (CertificateException | SSLPeerUnverifiedException error) {
                    return false;
                }
            });
        }
        return http;
    }

    boolean hasConfirmedCertificate(URL address) throws IOException {
        return "https".equals(address.getProtocol())
                && preferences.contains(Authority.from(address).key);
    }

    boolean isConfirmedCertificate(URL address, X509Certificate certificate) {
        if (certificate == null || !"https".equals(address.getProtocol())) return false;
        try {
            Authority authority = Authority.from(address);
            String expected = preferences.getString(authority.key, null);
            if (expected == null) return false;
            verifyPin(certificate, authority, expected);
            return true;
        } catch (IOException | CertificateException invalid) {
            return false;
        }
    }

    /** Reads the selected printer's leaf certificate during a handshake that is always rejected. */
    public CertificateCandidate capture(URL address, Network network) throws IOException {
        Authority authority = Authority.from(address);
        if (!"https".equals(address.getProtocol())) throw new IOException("请使用打印机的 HTTPS 地址获取证书。");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CAPTURE_TIMEOUT_MS);
        AtomicReference<Socket> connectedSocket = new AtomicReference<>();
        Future<X509Certificate> work;
        try {
            work = CAPTURE_WORKERS.submit(() -> captureLeaf(authority, network, deadline, connectedSocket));
        } catch (RejectedExecutionException busy) {
            throw new IOException("打印机证书查询过多，请稍后再试。", busy);
        }
        try {
            X509Certificate leaf = work.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            leaf.checkValidity();
            String fingerprint = sha256(leaf);
            return new CertificateCandidate(this, authority, leaf, fingerprint,
                    preferences.getString(authority.key, null));
        } catch (TimeoutException error) {
            throw timeout();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消获取打印机证书。");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("无法读取打印机证书。", cause);
        } catch (CertificateException error) {
            throw new IOException("打印机证书已过期、尚未生效或无法解析。", error);
        } finally {
            if (!work.isDone()) {
                work.cancel(true);
                if (work instanceof Runnable) CAPTURE_WORKERS.remove((Runnable) work);
            }
            Socket socket = connectedSocket.getAndSet(null);
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // The capture result does not depend on socket cleanup.
                }
            }
        }
    }

    /** Saves only the specific certificate shown to the user for confirmation. */
    public void approve(CertificateCandidate candidate) throws IOException {
        if (candidate == null || candidate.owner != this
                || System.nanoTime() - candidate.capturedNanos > CANDIDATE_LIFETIME_NS) {
            throw new IOException("证书确认已失效，请重新获取打印机证书。");
        }
        try {
            candidate.certificate.checkValidity();
        } catch (CertificateException error) {
            throw new IOException("打印机证书已过期或尚未生效。", error);
        }
        synchronized (APPROVAL_LOCK) {
            String current = preferences.getString(candidate.authority, null);
            if (!Objects.equals(current, candidate.previousPin) && !candidate.sha256.equals(current)) {
                throw new IOException("该打印机的证书记录已更改，请重新获取并核对证书。");
            }
            preferences.edit().putString(candidate.authority, candidate.sha256).apply();
        }
    }

    public void forget(URL address) {
        if (address == null || !"https".equals(address.getProtocol())) return;
        try {
            Authority authority = Authority.from(address);
            synchronized (APPROVAL_LOCK) {
                preferences.edit().remove(authority.key).apply();
            }
        } catch (IOException ignored) {
            // An invalid URL cannot have a confirmation record.
        }
    }

    private static X509Certificate captureLeaf(Authority authority, Network network, long deadline,
                                               AtomicReference<Socket> connectedSocket) throws IOException {
        AtomicReference<X509Certificate> candidate = new AtomicReference<>();
        SSLContext context = tlsContext(new LeafTrustManager() {
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                candidate.set(leaf(chain));
                throw new CertificateException("Certificate capture stops the TLS handshake");
            }
        });
        InetAddress[] addresses = network == null ? InetAddress.getAllByName(authority.host)
                : network.getAllByName(authority.host);
        IOException lastError = null;
        for (InetAddress ip : addresses) {
            if (ip.isMulticastAddress() || ip.isAnyLocalAddress()) continue;
            candidate.set(null);
            int connectTimeout = Math.min(TCP_TIMEOUT_MS, timeLeft(deadline));
            try (Socket socket = network == null ? new Socket() : network.getSocketFactory().createSocket()) {
                connectedSocket.set(socket);
                timeLeft(deadline);
                socket.connect(new InetSocketAddress(ip, authority.port), connectTimeout);
                try (SSLSocket tls = (SSLSocket) context.getSocketFactory()
                        .createSocket(socket, authority.host, authority.port, true)) {
                    tls.setSoTimeout(timeLeft(deadline));
                    try {
                        tls.startHandshake();
                        throw new IOException("TLS 握手未返回可供核对的打印机证书。");
                    } catch (SSLException rejected) {
                        X509Certificate leaf = candidate.get();
                        if (leaf != null) return leaf;
                        throw rejected;
                    }
                }
            } catch (IOException error) {
                lastError = error;
            } finally {
                connectedSocket.set(null);
            }
        }
        if (lastError != null) throw lastError;
        throw new IOException("无法连接到指定的打印机地址。");
    }

    private static void verifyPin(X509Certificate leaf, Authority authority, String expected)
            throws CertificateException {
        if (!sha256(leaf).equals(expected)) throw new PinnedCertificateException(authority.key);
        leaf.checkValidity();
    }

    private static X509Certificate leaf(X509Certificate[] chain) throws CertificateException {
        if (chain == null || chain.length == 0 || chain[0] == null) {
            throw new CertificateException("打印机没有提供证书。");
        }
        return chain[0];
    }

    private static SSLContext tlsContext(X509TrustManager trustManager) throws IOException {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new X509TrustManager[]{trustManager}, null);
            return context;
        } catch (GeneralSecurityException error) {
            throw new IOException("无法创建打印机 TLS 连接。", error);
        }
    }

    private static String sha256(X509Certificate certificate) throws CertificateException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            StringBuilder result = new StringBuilder(digest.length * 3 - 1);
            for (byte value : digest) {
                if (result.length() != 0) result.append(':');
                result.append(HEX[(value & 0xff) >>> 4]).append(HEX[value & 0xf]);
            }
            return result.toString();
        } catch (GeneralSecurityException error) {
            throw new CertificateException("无法计算打印机证书指纹。", error);
        }
    }

    private static int timeLeft(long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消获取打印机证书。");
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw timeout();
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static SocketTimeoutException timeout() {
        return new SocketTimeoutException("读取打印机证书超时。");
    }

    private static abstract class LeafTrustManager implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            throw new CertificateException("Client certificates are unsupported");
        }

        @Override public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    private static String normalizeHost(String host) {
        if (host == null) return "";
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        return host.toLowerCase(Locale.ROOT);
    }

    private static final class Authority {
        final String host;
        final int port;
        final String key;

        private Authority(String host, int port) {
            this.host = host;
            this.port = port;
            key = (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }

        static Authority from(URL url) throws IOException {
            try {
                URI address = url.toURI().parseServerAuthority();
                String host = normalizeHost(address.getHost());
                int port = address.getPort() == -1 ? url.getDefaultPort() : address.getPort();
                if (!host.isEmpty() && port >= 1 && port <= 65535 && address.getRawUserInfo() == null) {
                    return new Authority(host, port);
                }
            } catch (URISyntaxException error) {
                throw new IOException("无效的打印机地址。", error);
            }
            throw new IOException("无效的打印机地址。");
        }
    }
}
