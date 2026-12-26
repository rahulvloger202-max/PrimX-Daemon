package com.primx.daemon.adb;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import com.primx.daemon.core.PrimxDaemonConfig;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

public final class PrimxMdnsScanner {

    public static final String SERVICE_CONNECT = "_adb-tls-connect._tcp";
    public static final String SERVICE_PAIRING = "_adb-tls-pairing._tcp";

    public static final class Endpoint {
        public final String host;
        public final int port;
        public final String serviceName;
        public final boolean isPairing;

        public Endpoint(String host, int port, String serviceName, boolean isPairing) {
            this.host = host;
            this.port = port;
            this.serviceName = serviceName;
            this.isPairing = isPairing;
        }
    }

    public interface ScanListener {
        void onConnectEndpointFound(Endpoint endpoint);
        void onPairingEndpointFound(Endpoint endpoint);
        void onEndpointLost(String serviceName, boolean isPairing);
        void onScanStatus(String status);
    }

    private final Context appCtx;
    private final NsdManager nsdManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<NsdServiceInfo>();
    private final Set<String> queuedKeys = new HashSet<String>();

    private WifiManager.MulticastLock multicastLock = null;
    private NsdManager.DiscoveryListener connectListener = null;
    private NsdManager.DiscoveryListener pairingListener = null;
    private ScanListener userListener = null;

    private volatile boolean scanning = false;
    private boolean resolving = false;
    private volatile Endpoint lastConnect = null;
    private volatile Endpoint lastPairing = null;

    public PrimxMdnsScanner(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.nsdManager = (NsdManager) appCtx.getSystemService(Context.NSD_SERVICE);
    }

    public boolean isScanning() {
        return scanning;
    }

    public Endpoint getLastConnectEndpoint() {
        return lastConnect;
    }

    public Endpoint getLastPairingEndpoint() {
        return lastPairing;
    }

    public void start(ScanListener listener) {
        synchronized (lock) {
            this.userListener = listener;
            if (scanning) {
                return;
            }
            if (nsdManager == null) {
                emitStatus("NsdManager unavailable on this device");
                return;
            }
            scanning = true;
            resolveQueue.clear();
            queuedKeys.clear();
            resolving = false;
            acquireMulticastLock();

            connectListener = createDiscoveryListener(false);
            pairingListener = createDiscoveryListener(true);

            try {
                nsdManager.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectListener);
            } catch (Throwable t) {
                connectListener = null;
                emitStatus("Connect mDNS failed: " + t.getMessage());
            }
            try {
                nsdManager.discoverServices(SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingListener);
            } catch (Throwable t) {
                pairingListener = null;
            }
            emitStatus("Scanning Wireless Debugging ports...");
        }
    }

    public void restart(ScanListener listener) {
        stop();
        start(listener);
    }

    public void stop() {
        synchronized (lock) {
            scanning = false;
            resolveQueue.clear();
            queuedKeys.clear();
            resolving = false;
            if (nsdManager != null) {
                if (connectListener != null) {
                    try {
                        nsdManager.stopServiceDiscovery(connectListener);
                    } catch (Throwable ignored) {}
                    connectListener = null;
                }
                if (pairingListener != null) {
                    try {
                        nsdManager.stopServiceDiscovery(pairingListener);
                    } catch (Throwable ignored) {}
                    pairingListener = null;
                }
            }
            releaseMulticastLock();
        }
    }

    private NsdManager.DiscoveryListener createDiscoveryListener(final boolean isPairing) {
        return new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (!scanning || serviceInfo == null) return;
                String st = serviceInfo.getServiceType();
                if (st == null) return;
                boolean match = isPairing
                        ? st.contains("adb-tls-pairing")
                        : st.contains("adb-tls-connect");
                if (!match) return;
                enqueueResolve(serviceInfo, isPairing);
            }

            @Override
            public void onServiceLost(final NsdServiceInfo serviceInfo) {
                if (serviceInfo == null) return;
                final String name = serviceInfo.getServiceName();
                if (isPairing) {
                    if (lastPairing != null && name != null && name.equals(lastPairing.serviceName)) {
                        lastPairing = null;
                    }
                } else {
                    if (lastConnect != null && name != null && name.equals(lastConnect.serviceName)) {
                        lastConnect = null;
                    }
                }
                final ScanListener cb = userListener;
                if (cb != null) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            cb.onEndpointLost(name != null ? name : "", isPairing);
                        }
                    });
                }
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                if (!isPairing) {
                    emitStatus("mDNS start failed (code " + errorCode + ")");
                }
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
        };
    }

    private void enqueueResolve(NsdServiceInfo info, boolean isPairing) {
        synchronized (lock) {
            String key = (isPairing ? "P:" : "C:") + info.getServiceName();
            if (queuedKeys.contains(key)) return;
            queuedKeys.add(key);
            resolveQueue.addLast(info);
            drainResolveQueueLocked();
        }
    }

    @SuppressWarnings("deprecation")
    private void drainResolveQueueLocked() {
        if (!scanning || resolving || resolveQueue.isEmpty() || nsdManager == null) {
            return;
        }
        final NsdServiceInfo next = resolveQueue.pollFirst();
        if (next == null) return;
        final boolean isPairing = next.getServiceType() != null && next.getServiceType().contains("adb-tls-pairing");
        final String key = (isPairing ? "P:" : "C:") + next.getServiceName();
        resolving = true;

        try {
            nsdManager.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    synchronized (lock) {
                        queuedKeys.remove(key);
                        resolving = false;
                        drainResolveQueueLocked();
                    }
                }

                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    synchronized (lock) {
                        queuedKeys.remove(key);
                        resolving = false;
                    }
                    handleResolved(resolved, isPairing);
                    synchronized (lock) {
                        drainResolveQueueLocked();
                    }
                }
            });
        } catch (Throwable t) {
            queuedKeys.remove(key);
            resolving = false;
        }
    }

    private void handleResolved(NsdServiceInfo resolved, final boolean isPairing) {
        if (resolved == null) return;
        int port = resolved.getPort();
        if (port <= 0 || port > 65535) return;
        InetAddress addr = resolved.getHost();
        String host = "127.0.0.1";
        if (addr instanceof Inet4Address) {
            host = addr.getHostAddress();
        } else if (addr != null && addr.getHostAddress() != null) {
            String raw = addr.getHostAddress();
            int pct = raw.indexOf('%');
            host = pct > 0 ? raw.substring(0, pct) : raw;
        }

        final Endpoint ep = new Endpoint(
                host,
                port,
                resolved.getServiceName() != null ? resolved.getServiceName() : "",
                isPairing
        );

        if (isPairing) {
            lastPairing = ep;
        } else {
            lastConnect = ep;
            PrimxDaemonConfig.saveLastAdbPort(appCtx, port);
        }

        final ScanListener cb = userListener;
        if (cb != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (isPairing) {
                        cb.onPairingEndpointFound(ep);
                    } else {
                        cb.onConnectEndpointFound(ep);
                    }
                }
            });
        }
    }

    private void emitStatus(final String status) {
        final ScanListener cb = userListener;
        if (cb != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    cb.onScanStatus(status);
                }
            });
        }
    }

    private void acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("primx_adb_mdns");
                    multicastLock.setReferenceCounted(false);
                }
            }
            if (multicastLock != null && !multicastLock.isHeld()) {
                multicastLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Throwable ignored) {}
    }
}