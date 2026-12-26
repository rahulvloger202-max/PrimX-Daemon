package com.primx.daemon.core;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PrimxDaemonBridge {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService POOL = Executors.newCachedThreadPool();

    private static final int PING_TIMEOUT_MS = 2500;
    private static final int EXEC_TIMEOUT_MS = 180000;

    public static final class StatusResult {
        public final boolean alive;
        public final int uid;
        public final int pid;
        public final String message;

        public StatusResult(boolean alive, int uid, int pid, String message) {
            this.alive = alive;
            this.uid = uid;
            this.pid = pid;
            this.message = message != null ? message : "";
        }
    }

    public static final class ExecResult {
        public final int exitCode;
        public final String output;
        public final String error;

        public ExecResult(int exitCode, String output, String error) {
            this.exitCode = exitCode;
            this.output = output != null ? output : "";
            this.error = error != null ? error : "";
        }
    }

    public static final class StreamHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile LocalSocket socket;

        void attach(LocalSocket s) {
            this.socket = s;
            if (cancelled.get()) {
                closeQuietly(s);
            }
        }

        public void cancel() {
            cancelled.set(true);
            closeQuietly(socket);
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    public interface StatusCallback {
        void onResult(StatusResult status);
    }

    public interface OutputCallback {
        void onLine(String line);
        void onError(String err);
        void onComplete(int exitCode);
    }

    public interface SimpleCallback {
        void onDone(boolean ok, String message);
    }

    private PrimxDaemonBridge() {}

    public static int getAppUid() {
        return Process.myUid();
    }

    public static String getLaunchCommand(Context ctx) {
        return PrimxDaemonConfig.buildLaunchShellCommand(ctx);
    }

    public static boolean isAlive(Context ctx) {
        return pingSync(ctx).alive;
    }

    public static StatusResult pingSync(Context ctx) {
        if (ctx == null) {
            return new StatusResult(false, -1, -1, "Missing context");
        }
        String token = PrimxDaemonConfig.getOrCreateToken(ctx);
        LocalSocket socket = null;
        try {
            socket = connectSocket(PING_TIMEOUT_MS);
            BufferedWriter bw = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            bw.write(token + "\n");
            bw.write("PING\n");
            bw.flush();

            String line = br.readLine();
            if (line == null) {
                return new StatusResult(false, -1, -1, "Empty daemon response");
            }
            if (line.startsWith("PONG|")) {
                String[] parts = line.split("\\|");
                int uid = parts.length > 1 ? safeParseInt(parts[1], -1) : -1;
                int pid = parts.length > 2 ? safeParseInt(parts[2], -1) : -1;
                return new StatusResult(true, uid, pid, "Daemon online");
            }
            if ("ERR:UNAUTHORIZED".equals(line.trim())) {
                return new StatusResult(false, -1, -1, "Auth token mismatch (relaunch daemon)");
            }
            return new StatusResult(false, -1, -1, line);
        } catch (IOException e) {
            return new StatusResult(false, -1, -1, "Daemon offline");
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : "Ping failed";
            return new StatusResult(false, -1, -1, msg);
        } finally {
            closeQuietly(socket);
        }
    }

    public static void pingAsync(final Context ctx, final StatusCallback cb) {
        if (cb == null) return;
        final Context appCtx = ctx != null ? ctx.getApplicationContext() : null;
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                final StatusResult res = pingSync(appCtx);
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onResult(res);
                    }
                });
            }
        });
    }

    public static ExecResult execSync(Context ctx, String workDir, String command, int timeoutMs) {
        if (ctx == null) {
            return new ExecResult(-1, "", "Missing context");
        }
        String token = PrimxDaemonConfig.getOrCreateToken(ctx);
        String cleanDir = stripLineBreaks(workDir);
        String cleanCmd = flattenCommandLines(command);
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        int exitCode = -1;
        LocalSocket socket = null;
        try {
            socket = connectSocket(timeoutMs > 0 ? timeoutMs : EXEC_TIMEOUT_MS);
            BufferedWriter bw = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            bw.write(token + "\n");
            bw.write("EXEC\n");
            bw.write(cleanDir + "\n");
            bw.write(cleanCmd + "\n");
            bw.flush();

            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("OUT:")) {
                    if (out.length() > 0) out.append('\n');
                    out.append(line.substring(4));
                } else if (line.startsWith("ERR:")) {
                    if (err.length() > 0) err.append('\n');
                    err.append(line.substring(4));
                } else if (line.startsWith("EXIT:")) {
                    exitCode = safeParseInt(line.substring(5).trim(), -1);
                    break;
                }
            }
            return new ExecResult(exitCode, out.toString(), err.toString());
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : "Daemon exec failed";
            if (err.length() > 0) err.append('\n');
            err.append(msg);
            return new ExecResult(-1, out.toString(), err.toString());
        } finally {
            closeQuietly(socket);
        }
    }

    public static StreamHandle execAsync(Context ctx, String workDir, String command, OutputCallback cb) {
        return streamOpAsync(ctx, "EXEC", workDir, command, cb);
    }

    public static StreamHandle installApkSilentAsync(Context ctx, String apkPath, OutputCallback cb) {
        return streamOpAsync(ctx, "INSTALL", apkPath, null, cb);
    }

    public static void stopDaemonAsync(final Context ctx, final SimpleCallback cb) {
        final Context appCtx = ctx != null ? ctx.getApplicationContext() : null;
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String msg = "Daemon offline";
                LocalSocket socket = null;
                try {
                    if (appCtx == null) {
                        msg = "Missing context";
                    } else {
                        String token = PrimxDaemonConfig.getOrCreateToken(appCtx);
                        socket = connectSocket(PING_TIMEOUT_MS);
                        BufferedWriter bw = new BufferedWriter(
                                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                        BufferedReader br = new BufferedReader(
                                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                        bw.write(token + "\n");
                        bw.write("STOP\n");
                        bw.flush();
                        String resp = br.readLine();
                        if ("BYE".equals(resp != null ? resp.trim() : "")) {
                            ok = true;
                            msg = "Daemon stopped";
                        } else {
                            msg = resp != null ? resp : "No reply from daemon";
                        }
                    }
                } catch (Throwable t) {
                    msg = t.getMessage() != null ? t.getMessage() : "Stop failed";
                } finally {
                    closeQuietly(socket);
                }
                final boolean fOk = ok;
                final String fMsg = msg;
                if (cb != null) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            cb.onDone(fOk, fMsg);
                        }
                    });
                }
            }
        });
    }

    private static StreamHandle streamOpAsync(final Context ctx, final String op,
                                              final String arg1, final String arg2,
                                              final OutputCallback cb) {
        final StreamHandle handle = new StreamHandle();
        final Context appCtx = ctx != null ? ctx.getApplicationContext() : null;
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                int exitCode = -1;
                LocalSocket socket = null;
                try {
                    if (appCtx == null) {
                        postError(cb, "Missing context");
                        return;
                    }
                    String token = PrimxDaemonConfig.getOrCreateToken(appCtx);
                    socket = connectSocket(EXEC_TIMEOUT_MS);
                    handle.attach(socket);

                    BufferedWriter bw = new BufferedWriter(
                            new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

                    bw.write(token + "\n");
                    bw.write(op + "\n");
                    bw.write(stripLineBreaks(arg1) + "\n");
                    if ("EXEC".equals(op)) {
                        bw.write(flattenCommandLines(arg2) + "\n");
                    }
                    bw.flush();

                    String line;
                    while (!handle.isCancelled() && (line = br.readLine()) != null) {
                        if (line.startsWith("OUT:")) {
                            postLine(cb, line.substring(4));
                        } else if (line.startsWith("ERR:")) {
                            postError(cb, line.substring(4));
                        } else if (line.startsWith("EXIT:")) {
                            exitCode = safeParseInt(line.substring(5).trim(), -1);
                            break;
                        }
                    }
                } catch (Throwable t) {
                    if (!handle.isCancelled()) {
                        String msg = t.getMessage() != null ? t.getMessage() : "Connection failed";
                        postError(cb, msg);
                    }
                } finally {
                    closeQuietly(socket);
                    postComplete(cb, handle.isCancelled() ? -2 : exitCode);
                }
            }
        });
        return handle;
    }

    private static LocalSocket connectSocket(int timeoutMs) throws IOException {
        LocalSocket socket = new LocalSocket();
        LocalSocketAddress addr = new LocalSocketAddress(
                PrimxDaemonConfig.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT);
        socket.connect(addr);
        socket.setSoTimeout(timeoutMs);
        return socket;
    }

    private static void postLine(final OutputCallback cb, final String line) {
        if (cb == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                cb.onLine(line);
            }
        });
    }

    private static void postError(final OutputCallback cb, final String err) {
        if (cb == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                cb.onError(err);
            }
        });
    }

    private static void postComplete(final OutputCallback cb, final int exitCode) {
        if (cb == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                cb.onComplete(exitCode);
            }
        });
    }

    private static String stripLineBreaks(String s) {
        if (s == null) return "";
        return s.replace("\r", "").replace("\n", "").trim();
    }

    private static String flattenCommandLines(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "; ").replace("\n", "; ").replace("\r", "; ").trim();
    }

    private static int safeParseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void closeQuietly(LocalSocket s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }
}