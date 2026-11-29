package com.localprint.studio;

import android.annotation.TargetApi;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;

/** Browses for eSCL scanners on the local network using DNS-SD. */
public final class ScannerDiscovery {
    public interface Listener {
        void onScannerFound(Scanner scanner);
        default void onError(String message) { }
    }

    public static final class Scanner {
        public final String name;
        public final String endpoint;
        public final String host;
        public final Network network;

        private Scanner(String name, String endpoint, String host, Network network) {
            this.name = name;
            this.endpoint = endpoint;
            this.host = host;
            this.network = network;
        }
    }

    private final LocalNsd discovery;

    public ScannerDiscovery(Context context) {
        discovery = new LocalNsd(context, "AirScan", "_uscan._tcp", "_uscans._tcp");
    }

    public void start(Listener listener) {
        start(null, listener);
    }

    /** Browses on the requested network when Android supports it. Callbacks run on the UI thread. */
    public void start(Network network, Listener listener) {
        Objects.requireNonNull(listener, "listener");
        discovery.start(network, service -> {
            String endpoint = service.endpoint("http", "https", "rs", "eSCL");
            if (endpoint != null) {
                listener.onScannerFound(new Scanner(service.name, endpoint, service.host, service.network));
            }
        }, listener::onError);
    }

    public void stop() {
        discovery.stop();
    }
}

/** Shares one resolve queue between printer and scanner mDNS browsers. */
final class LocalNsd {
    private static final int MAX_SERVICES = 80;
    private static final long RESOLVE_TIMEOUT_MS = 3_500;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Executor MAIN_EXECUTOR = command -> MAIN.post(command);
    private static final Resolver RESOLVER = new Resolver();

    interface Found {
        void accept(Service service);
    }

    interface Failure {
        void accept(String message);
    }

    private final NsdManager nsd;
    private final ConnectivityManager connectivity;
    private final WifiManager wifi;
    private final String label;
    private final String plainType;
    private final String secureType;
    private final String[] otherTypes;
    private Session session;

    LocalNsd(Context context, String label, String plainType, String secureType, String... otherTypes) {
        Context app = context.getApplicationContext();
        nsd = app.getSystemService(NsdManager.class);
        connectivity = app.getSystemService(ConnectivityManager.class);
        wifi = app.getSystemService(WifiManager.class);
        this.label = label;
        this.plainType = plainType;
        this.secureType = secureType;
        this.otherTypes = otherTypes.clone();
    }

    void start(Network network, Found found, Failure failure) {
        onMain(() -> {
            stopNow();
            if (nsd == null) {
                failure.accept("系统不提供局域网设备发现，请手动输入设备地址。");
                return;
            }
            Session owner = new Session(this, network, found, failure);
            session = owner;
            if (wifi != null) {
                try {
                    WifiManager.MulticastLock lock = wifi.createMulticastLock("LocalPrint:" + label);
                    lock.setReferenceCounted(false);
                    lock.acquire();
                    owner.multicast = lock;
                } catch (RuntimeException ignored) {
                    // The system NSD implementation can still handle multicast on its own.
                }
            }
            browse(owner, plainType, false);
            browse(owner, secureType, true);
            for (String type : otherTypes) browse(owner, type, false);
            if (owner.browsers.isEmpty()) unavailable(owner);
        });
    }

    void stop() {
        onMain(this::stopNow);
    }

    private void browse(Session owner, String type, boolean secure) {
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String serviceType) { }

            @Override public void onServiceFound(NsdServiceInfo info) {
                onMain(() -> found(owner, type, secure, info));
            }

            @Override public void onServiceLost(NsdServiceInfo info) {
                onMain(() -> lost(owner, type, info));
            }

            @Override public void onStartDiscoveryFailed(String serviceType, int error) {
                onMain(() -> browserEnded(owner, this, true));
            }

            @Override public void onStopDiscoveryFailed(String serviceType, int error) {
                onMain(() -> browserEnded(owner, this, false));
            }

            @Override public void onDiscoveryStopped(String serviceType) {
                onMain(() -> browserEnded(owner, this, false));
            }
        };
        owner.browsers.add(listener);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                Api33.browse(nsd, type, owner.network, listener);
            } else {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener);
            }
        } catch (RuntimeException rejected) {
            owner.browsers.remove(listener);
        }
    }

    private void found(Session owner, String type, boolean secure, NsdServiceInfo info) {
        if (session != owner || owner.services.size() >= MAX_SERVICES) return;
        Network network = serviceNetwork(info, owner.network);
        String name = info.getServiceName();
        if (name == null || name.trim().isEmpty()) return;
        String key = serviceKey(type, name, network);
        if (owner.services.containsKey(key)) return;
        // Preserve the service-info instance. Old Android versions may return a trailing dot
        // in the service type, and newer versions attach interface/network information here.
        Candidate candidate = new Candidate(owner, info, key, type, secure, network);
        owner.services.put(key, candidate);
        RESOLVER.enqueue(candidate);
    }

    private void lost(Session owner, String type, NsdServiceInfo info) {
        if (session != owner) return;
        String name = info.getServiceName();
        if (name == null) return;
        Candidate candidate = owner.services.remove(serviceKey(type, name, serviceNetwork(info, owner.network)));
        if (candidate != null) {
            if (candidate.emitted != null) owner.emitted.remove(candidate.emitted);
            RESOLVER.cancel(candidate);
        }
    }

    private static String serviceKey(String type, String name, Network network) {
        return type + '\n' + name.toLowerCase(Locale.ROOT) + '\n' + network;
    }

    private void browserEnded(Session owner, NsdManager.DiscoveryListener listener, boolean failedToStart) {
        if (session != owner || !owner.browsers.remove(listener)) return;
        if (failedToStart) stopBrowser(listener);
        if (owner.browsers.isEmpty()) unavailable(owner);
    }

    private void unavailable(Session owner) {
        if (session != owner) return;
        stopNow();
        owner.failure.accept("无法启动局域网搜索，请手动输入设备地址。");
    }

    private void stopNow() {
        Session owner = session;
        if (owner == null) return;
        session = null;
        for (NsdManager.DiscoveryListener listener : owner.browsers) stopBrowser(listener);
        owner.browsers.clear();
        owner.services.clear();
        owner.emitted.clear();
        RESOLVER.cancel(owner);
        if (owner.multicast != null && owner.multicast.isHeld()) {
            try {
                owner.multicast.release();
            } catch (RuntimeException ignored) {
                // The OS might have reclaimed the lock when the network disconnected.
            }
        }
    }

    private void stopBrowser(NsdManager.DiscoveryListener listener) {
        try {
            nsd.stopServiceDiscovery(listener);
        } catch (RuntimeException ignored) {
            // NSD already released the listener after a stop or a failed start.
        }
    }

    private String scopeName(Network network) {
        if (network == null || connectivity == null) return null;
        LinkProperties link = connectivity.getLinkProperties(network);
        return link == null ? null : link.getInterfaceName();
    }

    private static Network serviceNetwork(NsdServiceInfo info, Network fallback) {
        Network network = Build.VERSION.SDK_INT >= 33 ? Api33.network(info) : null;
        return network == null ? fallback : network;
    }

    private static void onMain(Runnable action) {
        if (Looper.myLooper() == MAIN.getLooper()) action.run();
        else MAIN.post(action);
    }

    static final class Service {
        final String name;
        final String type;
        final String host;
        final Network network;
        private final String secureHost;
        private final NsdServiceInfo info;
        private final boolean secure;

        Service(NsdServiceInfo info, String type, boolean secure, String host, Network network) {
            this.type = type;
            this.info = info;
            this.secure = secure;
            this.host = host;
            this.network = network;
            String reported = info.getServiceName();
            name = reported == null || reported.isEmpty() ? host : reported;
            String hostname = secure && Build.VERSION.SDK_INT >= 36 ? Api36.hostname(info) : null;
            secureHost = hostname == null ? host : hostname;
        }

        String endpoint(String plainScheme, String secureScheme, String resourceKey, String defaultPath) {
            String resource = defaultPath;
            for (Map.Entry<String, byte[]> txt : info.getAttributes().entrySet()) {
                if (!resourceKey.equalsIgnoreCase(txt.getKey()) || txt.getValue() == null) continue;
                String value = new String(txt.getValue(), StandardCharsets.UTF_8).trim();
                if (!value.isEmpty()) resource = value;
                break;
            }
            String path = "/" + resource.replaceFirst("^/+", "");
            String server = secure ? secureHost : host;
            String authority = server.indexOf(':') < 0 ? server : "[" + server + "]";
            String prefix = (secure ? secureScheme : plainScheme) + "://" + authority + ":" + info.getPort();
            try {
                URI raw = new URI(prefix + path);
                if (raw.getRawQuery() == null && raw.getRawFragment() == null) return raw.normalize().toASCIIString();
            } catch (URISyntaxException ignored) {
                // Escape TXT resource paths that are not already URI-encoded.
            }
            try {
                return new URI(prefix + new URI(null, null, path, null).getRawPath()).normalize().toASCIIString();
            } catch (URISyntaxException invalid) {
                return null;
            }
        }
    }

    private static Service service(Candidate candidate, NsdServiceInfo resolved) {
        int port = resolved.getPort();
        if (port < 1 || port > 65535) return null;
        Network network = serviceNetwork(resolved, candidate.network);
        String host = chooseAddress(resolved, candidate.owner.discovery, network);
        return host == null ? null : new Service(resolved, candidate.type, candidate.secure, host, network);
    }

    @SuppressWarnings("deprecation")
    private static String chooseAddress(NsdServiceInfo info, LocalNsd discovery, Network network) {
        List<InetAddress> addresses = Build.VERSION.SDK_INT >= 34
                ? Api34.addresses(info) : Collections.singletonList(info.getHost());
        String preferred = null;
        int rank = 0;
        for (InetAddress address : addresses) {
            if (address == null || address.isAnyLocalAddress() || address.isMulticastAddress()
                    || address.isLoopbackAddress()) continue;
            String host = address.getHostAddress();
            int candidateRank = address instanceof Inet4Address ? 3 : address.isLinkLocalAddress() ? 1 : 2;
            if (candidateRank <= rank) continue;
            if (candidateRank == 1 && host.indexOf('%') < 0) {
                String scope = discovery.scopeName(network);
                if (scope == null || !scope.matches("[a-zA-Z0-9_.-]+")) continue;
                host += "%" + scope;
            }
            preferred = host;
            rank = candidateRank;
        }
        return preferred;
    }

    private static final class Session {
        final LocalNsd discovery;
        final Network network;
        final Found found;
        final Failure failure;
        final List<NsdManager.DiscoveryListener> browsers = new ArrayList<>();
        final Map<String, Candidate> services = new HashMap<>();
        final Set<String> emitted = new HashSet<>();
        WifiManager.MulticastLock multicast;

        Session(LocalNsd discovery, Network network, Found found, Failure failure) {
            this.discovery = discovery;
            this.network = network;
            this.found = found;
            this.failure = failure;
        }
    }

    private static final class Candidate {
        final Session owner;
        final NsdServiceInfo info;
        final String key;
        final String type;
        final boolean secure;
        final Network network;
        int retries;
        String emitted;

        Candidate(Session owner, NsdServiceInfo info, String key, String type, boolean secure, Network network) {
            this.type = type;
            this.owner = owner;
            this.info = info;
            this.key = key;
            this.secure = secure;
            this.network = network;
        }

        boolean stillPresent() {
            return owner.discovery.session == owner && owner.services.get(key) == this;
        }
    }

    private static final class Resolver {
        private final ArrayDeque<Candidate> pending = new ArrayDeque<>();
        private Resolution active;

        void enqueue(Candidate candidate) {
            pending.add(candidate);
            next();
        }

        void cancel(Session owner) {
            pending.removeIf(candidate -> candidate.owner == owner);
            if (active != null && active.candidate.owner == owner) stopIfSupported(active);
        }

        void cancel(Candidate candidate) {
            pending.remove(candidate);
            if (active != null && active.candidate == candidate) stopIfSupported(active);
        }

        @SuppressWarnings("deprecation")
        private void next() {
            while (active == null && !pending.isEmpty()) {
                Candidate candidate = pending.remove();
                if (!candidate.stillPresent()) continue;
                Resolution attempt = new Resolution(this, candidate);
                active = attempt;
                try {
                    NsdManager nsd = candidate.owner.discovery.nsd;
                    MAIN.postDelayed(attempt.timeout, RESOLVE_TIMEOUT_MS);
                    if (Build.VERSION.SDK_INT >= 33) Api33.resolve(nsd, candidate.info, attempt);
                    else nsd.resolveService(candidate.info, attempt);
                } catch (RuntimeException rejected) {
                    MAIN.removeCallbacks(attempt.timeout);
                    active = null;
                    candidate.owner.services.remove(candidate.key, candidate);
                }
            }
        }

        private void stopIfSupported(Resolution attempt) {
            if (Build.VERSION.SDK_INT >= 34 && !attempt.stopping) {
                attempt.stopping = true;
                try {
                    Api34.stop(attempt.candidate.owner.discovery.nsd, attempt);
                } catch (RuntimeException ignored) {
                    // Keep waiting for the resolution callback or the watchdog.
                }
            }
        }

        private void timedOut(Resolution attempt) {
            if (active != attempt) return;
            stopIfSupported(attempt);
            finish(attempt, null, NsdManager.FAILURE_INTERNAL_ERROR);
        }

        private void finish(Resolution attempt, NsdServiceInfo resolved, int error) {
            if (active != attempt) return;
            MAIN.removeCallbacks(attempt.timeout);
            active = null;
            Candidate candidate = attempt.candidate;
            Session owner = candidate.owner;
            if (candidate.stillPresent()) {
                Service service = resolved == null ? null : service(candidate, resolved);
                if (service != null) {
                    candidate.emitted = candidate.key + '\n' + service.host + ':' + resolved.getPort();
                    if (owner.emitted.add(candidate.emitted)) owner.found.accept(service);
                } else if (error == NsdManager.FAILURE_ALREADY_ACTIVE && candidate.retries < 4) {
                    long delay = 250L << candidate.retries++;
                    MAIN.postDelayed(() -> {
                        if (candidate.stillPresent()) enqueue(candidate);
                    }, delay);
                } else {
                    owner.services.remove(candidate.key, candidate);
                }
            }
            next();
        }
    }

    private static final class Resolution implements NsdManager.ResolveListener {
        final Candidate candidate;
        final Resolver resolver;
        final Runnable timeout;
        boolean stopping;

        Resolution(Resolver resolver, Candidate candidate) {
            this.resolver = resolver;
            this.candidate = candidate;
            timeout = () -> resolver.timedOut(this);
        }

        @Override public void onServiceResolved(NsdServiceInfo service) {
            onMain(() -> resolver.finish(this, service, 0));
        }

        @Override public void onResolveFailed(NsdServiceInfo service, int error) {
            onMain(() -> resolver.finish(this, null, error));
        }

        @Override public void onResolutionStopped(NsdServiceInfo service) {
            onMain(() -> resolver.finish(this, null, NsdManager.FAILURE_INTERNAL_ERROR));
        }
    }

    @TargetApi(33)
    private static final class Api33 {
        static Network network(NsdServiceInfo info) {
            return info.getNetwork();
        }

        static void browse(NsdManager nsd, String type, Network network, NsdManager.DiscoveryListener listener) {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, network, MAIN_EXECUTOR, listener);
        }

        @SuppressWarnings("deprecation")
        static void resolve(NsdManager nsd, NsdServiceInfo info, NsdManager.ResolveListener listener) {
            nsd.resolveService(info, MAIN_EXECUTOR, listener);
        }
    }

    @TargetApi(34)
    private static final class Api34 {
        static List<InetAddress> addresses(NsdServiceInfo info) {
            return info.getHostAddresses();
        }

        static void stop(NsdManager nsd, NsdManager.ResolveListener listener) {
            nsd.stopServiceResolution(listener);
        }
    }

    @TargetApi(36)
    private static final class Api36 {
        static String hostname(NsdServiceInfo info) {
            String name = info.getHostname();
            if (name == null || !name.matches("(?i)[a-z0-9-]+(?:\\.local\\.?)?")) return null;
            if (!name.contains(".")) return name + ".local";
            return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        }
    }
}
