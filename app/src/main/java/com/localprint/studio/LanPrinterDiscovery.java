package com.localprint.studio;

import android.content.Context;
import android.net.Network;

import java.util.Objects;

/** Finds advertised IPP and raw print services on the local network. */
public final class LanPrinterDiscovery {
    private static final String RAW_PRINT_TYPE = "_pdl-datastream._tcp";
    public interface Listener {
        void onPrinterFound(Printer printer);
        default void onError(String message) { }
    }

    public static final class Printer {
        public final String name;
        /** IPP queue URI, or null for a raw print advertisement. */
        public final String endpoint;
        /** A numeric address that can also identify an eSCL service on the same network. */
        public final String host;
        public final Network network;

        private Printer(String name, String endpoint, String host, Network network) {
            this.name = name;
            this.endpoint = endpoint;
            this.host = host;
            this.network = network;
        }
    }

    private final LocalNsd discovery;

    public LanPrinterDiscovery(Context context) {
        discovery = new LocalNsd(context, "Print", "_ipp._tcp", "_ipps._tcp", RAW_PRINT_TYPE);
    }

    public void start(Listener listener) {
        start(null, listener);
    }

    /** Browses on the requested network when Android supports it. Callbacks run on the UI thread. */
    public void start(Network network, Listener listener) {
        Objects.requireNonNull(listener, "listener");
        discovery.start(network, service -> {
            if (RAW_PRINT_TYPE.equals(service.type)) {
                listener.onPrinterFound(new Printer(service.name, null, service.host, service.network));
                return;
            }
            String endpoint = service.endpoint("ipp", "ipps", "rp", "ipp/print");
            if (endpoint != null) {
                listener.onPrinterFound(new Printer(service.name, endpoint, service.host, service.network));
            }
        }, listener::onError);
    }

    public void stop() {
        discovery.stop();
    }
}
