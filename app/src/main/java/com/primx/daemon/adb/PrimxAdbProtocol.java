package com.primx.daemon.adb;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.primx.daemon.core.PrimxDaemonConfig;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;

public final class PrimxAdbProtocol {

    private static final int A_CNXN = 0x4E584E43; // "CNXN"
    private static final int A_AUTH = 0x48545541; // "AUTH"
    private static final int A_STLS = 0x534C5453; // "STLS"
    private static final int A_OPEN = 0x4E45504F; // "OPEN"
    private static final int A_OKAY = 0x59414B4F; // "OKAY"
    private static final int A_CLSE = 0x45534C43; // "CLSE"
    private static final int A_WRTE = 0x45545257; // "WRTE"

    private static final int A_VERSION = 0x01000001;
    private static final int A_MAXDATA = 256 * 1024;
    private static final int A_STLS_VERSION = 0x01000000;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    public static final int CODE_OK = 0;
    public static final int CODE_NEEDS_PAIRING = 1;
    public static final int CODE_CONNECT_FAILED = 2;
    public static final int CODE_PROTOCOL_ERROR = 3;
    public static final int CODE_DAEMON_VERIFY_FAILED = 4;

    public static final class LaunchResult {
        public final int code;
        public final int uid;
        public final int pid;
        public final String message;
        public final String shellOutput;

        LaunchResult(int code, int uid, int pid, String message, String shellOutput) {
            this.code = code;
            this.uid = uid;
            this.pid = pid;
            this.message = message;
            this.shellOutput = shellOutput;
        }

        public boolean isSuccess() {
            return code == CODE_OK;
        }
    }

    public interface LaunchCallback {
        void onStep(String stepMessage);
        void onComplete(LaunchResult result);
    }

    private static final class AdbPacket {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] payload;

        AdbPacket(int command, int arg0, int arg1, byte[] payload) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload != null ? payload : new byte[0];
        }
    }

    private static final class PingInfo {
        final boolean alive;
        final int uid;
        final int pid;

        PingInfo(boolean alive, int uid, int pid) {
            this.alive = alive;
            this.uid = uid;
            this.pid = pid;
        }
    }

    private PrimxAdbProtocol() {}

    public static void launchDaemonAsync(
            final Context ctx,
            final String discoveredHost,
            final int port,
            final LaunchCallback callback) {
        final Context appCtx = ctx.getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());

        new Thread(new Runnable() {
            @Override
            public void run() {
                final LaunchResult res = launchDaemonSync(appCtx, discoveredHost, port, new StepEmitter() {
                    @Override
                    public void emit(final String msg) {
                        if (callback != null) {
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    callback.onStep(msg);
                                }
                            });
                        }
                    }
                });
                if (callback != null) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onComplete(res);
                        }
                    });
                }
            }
        }, "PrimxAdbLaunch").start();
    }

    private interface StepEmitter {
        void emit(String msg);
    }

    public static LaunchResult launchDaemonSync(Context ctx, String discoveredHost, int port, StepEmitter emitter) {
        if (port <= 0 || port > 65535) {
            return new LaunchResult(CODE_CONNECT_FAILED, -1, -1, "Invalid ADB port: " + port, "");
        }

        PingInfo prePing = pingDaemonDirect(ctx);
        if (prePing.alive) {
            emitStep(emitter, "Daemon already alive (UID " + prePing.uid + ", PID " + prePing.pid + ")");
            return new LaunchResult(CODE_OK, prePing.uid, prePing.pid,
                    "Daemon already active (UID " + prePing.uid + ")", "");
        }

        Socket rawSocket = null;
        SSLSocket sslSocket = null;
        try {
            emitStep(emitter, "Preparing RSA-2048 X.509 identity...");
            PrimxAdbKeyManager.getOrCreate(ctx);

            String connectedHost = "127.0.0.1";
            emitStep(emitter, "Connecting TCP 127.0.0.1:" + port + "...");
            try {
                rawSocket = connectTcp("127.0.0.1", port, 2500);
            } catch (IOException loopbackErr) {
                if (discoveredHost != null && !discoveredHost.isEmpty() && !"127.0.0.1".equals(discoveredHost)) {
                    connectedHost = discoveredHost;
                    emitStep(emitter, "Loopback refused, trying " + discoveredHost + ":" + port + "...");
                    rawSocket = connectTcp(discoveredHost, port, 3500);
                } else {
                    throw loopbackErr;
                }
            }

            rawSocket.setTcpNoDelay(true);
            rawSocket.setSoTimeout(8000);
            InputStream in = rawSocket.getInputStream();
            OutputStream out = rawSocket.getOutputStream();

            emitStep(emitter, "Sending ADB CNXN banner...");
            byte[] banner = "host::\0".getBytes("UTF-8");
            writePacket(out, A_CNXN, A_VERSION, A_MAXDATA, banner);

            boolean authenticated = false;
            boolean sentSignature = false;
            boolean sentPubKey = false;
            boolean tlsUpgraded = false;
            String remoteBanner = "";

            for (int step = 0; step < 8 && !authenticated; step++) {
                AdbPacket pkt;
                try {
                    pkt = readPacket(in);
                } catch (SSLHandshakeException sslErr) {
                    return new LaunchResult(CODE_NEEDS_PAIRING, -1, -1,
                            "TLS handshake rejected. Pair this app key via Wireless Debugging (Phase 3) first.", "");
                } catch (EOFException eof) {
                    if (tlsUpgraded) {
                        return new LaunchResult(CODE_NEEDS_PAIRING, -1, -1,
                                "adbd closed TLS session (certificate not paired yet).", "");
                    }
                    return new LaunchResult(CODE_PROTOCOL_ERROR, -1, -1,
                            "Connection closed by adbd during handshake.", "");
                }

                if (pkt.command == A_CNXN) {
                    authenticated = true;
                    remoteBanner = trimNull(pkt.payload);
                    emitStep(emitter, "ADB authenticated: " + (remoteBanner.isEmpty() ? "device" : remoteBanner));
                } else if (pkt.command == A_STLS) {
                    emitStep(emitter, "Upgrading socket to TLS 1.3 (STLS)...");
                    writePacket(out, A_STLS, A_STLS_VERSION, 0, null);
                    SSLContext sslCtx = PrimxAdbKeyManager.createSslContext(ctx);
                    sslSocket = (SSLSocket) sslCtx.getSocketFactory().createSocket(rawSocket, connectedHost, port, true);
                    configureTls13IfSupported(sslSocket);
                    sslSocket.setSoTimeout(8000);
                    try {
                        sslSocket.startHandshake();
                    } catch (IOException tlsErr) {
                        return new LaunchResult(CODE_NEEDS_PAIRING, -1, -1,
                                "TLS 1.3 rejected by adbd: key not paired yet (" + tlsErr.getMessage() + ")", "");
                    }
                    tlsUpgraded = true;
                    in = sslSocket.getInputStream();
                    out = sslSocket.getOutputStream();
                    emitStep(emitter, "TLS 1.3 active. Waiting for adbd CNXN...");
                } else if (pkt.command == A_AUTH && pkt.arg0 == AUTH_TOKEN) {
                    if (!sentSignature) {
                        emitStep(emitter, "Signing ADB AUTH challenge...");
                        byte[] sig = PrimxAdbKeyManager.signAdbAuthToken(ctx, pkt.payload);
                        writePacket(out, A_AUTH, AUTH_SIGNATURE, 0, sig);
                        sentSignature = true;
                    } else if (!sentPubKey) {
                        emitStep(emitter, "Sending RSA public key (confirm Allow prompt if shown)...");
                        byte[] pubPayload = PrimxAdbKeyManager.getAdbPublicKeyPayload(ctx);
                        if (sslSocket != null) sslSocket.setSoTimeout(20000);
                        else rawSocket.setSoTimeout(20000);
                        writePacket(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, pubPayload);
                        sentPubKey = true;
                    } else {
                        return new LaunchResult(CODE_NEEDS_PAIRING, -1, -1,
                                "ADB authorization declined or timed out.", "");
                    }
                } else {
                    return new LaunchResult(CODE_PROTOCOL_ERROR, -1, -1,
                            "Unexpected ADB command during handshake: 0x" + Integer.toHexString(pkt.command), "");
                }
            }

            if (!authenticated) {
                return new LaunchResult(CODE_NEEDS_PAIRING, -1, -1,
                        "ADB handshake did not complete. Verify Wireless Debugging pairing.", "");
            }

            PrimxDaemonConfig.saveLastAdbPort(ctx, port);
            String launchCmd = PrimxDaemonConfig.buildLaunchShellCommand(ctx);
            emitStep(emitter, "Opening ADB shell to launch PrimxShellServer...");
            String shellOut = executeShellStream(in, out, sslSocket != null ? sslSocket : rawSocket, launchCmd);

            emitStep(emitter, "Verifying @primx_daemon_v1 socket...");
            for (int attempt = 0; attempt < 10; attempt++) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                PingInfo pi = pingDaemonDirect(ctx);
                if (pi.alive) {
                    emitStep(emitter, "ONLINE: PONG UID=" + pi.uid + " PID=" + pi.pid);
                    return new LaunchResult(CODE_OK, pi.uid, pi.pid,
                            "Daemon started via ADB (UID " + pi.uid + ", PID " + pi.pid + ")", shellOut);
                }
            }

            return new LaunchResult(CODE_DAEMON_VERIFY_FAILED, -1, -1,
                    "Shell command sent, but daemon did not answer PING. Check /data/local/tmp/primx_env/daemon.log",
                    shellOut);

        } catch (IOException io) {
            return new LaunchResult(CODE_CONNECT_FAILED, -1, -1,
                    "ADB connect failed on port " + port + ": " + io.getMessage(), "");
        } catch (Throwable t) {
            return new LaunchResult(CODE_PROTOCOL_ERROR, -1, -1,
                    "ADB error: " + t.getMessage(), "");
        } finally {
            closeQuietly(sslSocket);
            closeQuietly(rawSocket);
        }
    }

    private static String executeShellStream(InputStream in, OutputStream out, Socket sock, String command) throws IOException {
        int localId = 1;
        int remoteId = 0;
        byte[] dest = ("shell:" + command + "\0").getBytes("UTF-8");
        writePacket(out, A_OPEN, localId, 0, dest);

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + 5000L;
        sock.setSoTimeout(1500);

        while (System.currentTimeMillis() < deadline) {
            AdbPacket pkt;
            try {
                pkt = readPacket(in);
            } catch (SocketTimeoutException ste) {
                if (remoteId != 0) {
                    break;
                }
                continue;
            } catch (EOFException eof) {
                break;
            }

            if (pkt.arg1 != localId && pkt.command != A_CNXN) {
                continue;
            }

            if (pkt.command == A_OKAY) {
                remoteId = pkt.arg0;
                // Wait briefly for any output or CLSE, but nohup background job may close quickly
                sock.setSoTimeout(900);
            } else if (pkt.command == A_WRTE) {
                if (remoteId == 0) remoteId = pkt.arg0;
                if (pkt.payload.length > 0 && captured.size() < 8192) {
                    captured.write(pkt.payload, 0, pkt.payload.length);
                }
                writePacket(out, A_OKAY, localId, remoteId, null);
            } else if (pkt.command == A_CLSE) {
                if (remoteId == 0) remoteId = pkt.arg0;
                try {
                    writePacket(out, A_CLSE, localId, remoteId, null);
                } catch (IOException ignored) {}
                break;
            }
        }
        return new String(captured.toByteArray(), "UTF-8").trim();
    }

    private static PingInfo pingDaemonDirect(Context ctx) {
        LocalSocket ls = null;
        try {
            ls = new LocalSocket();
            ls.connect(new LocalSocketAddress(PrimxDaemonConfig.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
            ls.setSoTimeout(1500);
            OutputStream out = ls.getOutputStream();
            String token = PrimxDaemonConfig.getOrCreateToken(ctx);
            String req = token + "\nPING\n";
            out.write(req.getBytes("UTF-8"));
            out.flush();

            BufferedReader br = new BufferedReader(new InputStreamReader(ls.getInputStream(), "UTF-8"));
            String line = br.readLine();
            if (line != null && line.startsWith("PONG|")) {
                String[] parts = line.split("\\|");
                int uid = parts.length > 1 ? parseIntSafe(parts[1], -1) : -1;
                int pid = parts.length > 2 ? parseIntSafe(parts[2], -1) : -1;
                return new PingInfo(true, uid, pid);
            }
        } catch (Throwable ignored) {
        } finally {
            if (ls != null) {
                try { ls.close(); } catch (Throwable ignored) {}
            }
        }
        return new PingInfo(false, -1, -1);
    }

    private static Socket connectTcp(String host, int port, int timeoutMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), timeoutMs);
        return s;
    }

    private static void configureTls13IfSupported(SSLSocket sslSocket) {
        if (Build.VERSION.SDK_INT < 29) {
            return;
        }
        String[] supported = sslSocket.getSupportedProtocols();
        if (supported == null) return;
        for (int i = 0; i < supported.length; i++) {
            if ("TLSv1.3".equals(supported[i])) {
                sslSocket.setEnabledProtocols(new String[] { "TLSv1.3" });
                return;
            }
        }
    }

    private static void writePacket(OutputStream out, int cmd, int arg0, int arg1, byte[] payload) throws IOException {
        int len = payload != null ? payload.length : 0;
        int crc = 0;
        if (payload != null) {
            for (int i = 0; i < len; i++) {
                crc += (payload[i] & 0xFF);
            }
        }
        int magic = cmd ^ 0xFFFFFFFF;
        byte[] header = new byte[24];
        putIntLe(header, 0, cmd);
        putIntLe(header, 4, arg0);
        putIntLe(header, 8, arg1);
        putIntLe(header, 12, len);
        putIntLe(header, 16, crc);
        putIntLe(header, 20, magic);
        out.write(header);
        if (len > 0) {
            out.write(payload, 0, len);
        }
        out.flush();
    }

    private static AdbPacket readPacket(InputStream in) throws IOException {
        byte[] header = new byte[24];
        readFully(in, header, 0, 24);
        int cmd = getIntLe(header, 0);
        int arg0 = getIntLe(header, 4);
        int arg1 = getIntLe(header, 8);
        int len = getIntLe(header, 12);
        int magic = getIntLe(header, 20);
        if (magic != (cmd ^ 0xFFFFFFFF)) {
            throw new IOException("Invalid ADB packet magic");
        }
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw new IOException("Invalid ADB payload length: " + len);
        }
        byte[] payload = new byte[len];
        if (len > 0) {
            readFully(in, payload, 0, len);
        }
        return new AdbPacket(cmd, arg0, arg1, payload);
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int r = in.read(buf, off + got, len - got);
            if (r < 0) {
                throw new EOFException("Stream ended after " + got + "/" + len + " bytes");
            }
            got += r;
        }
    }

    private static void putIntLe(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static int getIntLe(byte[] src, int off) {
        return (src[off] & 0xFF)
                | ((src[off + 1] & 0xFF) << 8)
                | ((src[off + 2] & 0xFF) << 16)
                | ((src[off + 3] & 0xFF) << 24);
    }

    private static String trimNull(byte[] data) {
        if (data == null || data.length == 0) return "";
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) end--;
        try {
            return new String(data, 0, end, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static void emitStep(StepEmitter emitter, String msg) {
        if (emitter != null && msg != null) {
            emitter.emit(msg);
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }
}