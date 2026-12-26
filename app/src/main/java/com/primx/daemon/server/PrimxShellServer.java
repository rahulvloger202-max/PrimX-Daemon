package com.primx.daemon.server;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Process;

import com.primx.daemon.core.PrimxDaemonConfig;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PrimxShellServer {

    private static final AtomicBoolean RUNNING = new AtomicBoolean(true);
    private static final ExecutorService WORKERS = Executors.newCachedThreadPool();

    public static void main(String[] args) {
        String expectedToken = (args != null && args.length > 0 && args[0] != null)
                ? args[0].trim() : "";
        if (expectedToken.isEmpty()) {
            System.err.println("PrimxShellServer: missing auth token");
            System.exit(2);
            return;
        }

        ensureTmpWorkspace();
        LocalServerSocket server = null;
        try {
            server = new LocalServerSocket(PrimxDaemonConfig.SOCKET_NAME);
            System.out.println("PrimxShellServer ONLINE uid=" + Process.myUid()
                    + " pid=" + Process.myPid());

            while (RUNNING.get()) {
                final LocalSocket client = server.accept();
                if (client == null) continue;
                WORKERS.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(client, expectedToken);
                    }
                });
            }
        } catch (Throwable t) {
            System.err.println("PrimxShellServer fatal: " + t.getMessage());
        } finally {
            if (server != null) {
                try { server.close(); } catch (Throwable ignored) {}
            }
            WORKERS.shutdownNow();
        }
    }

    private static void ensureTmpWorkspace() {
        try {
            File base = new File(PrimxDaemonConfig.TMP_ENV_DIR);
            File bin = new File(base, "bin");
            File tmp = new File(base, "tmp");
            if (!bin.exists()) bin.mkdirs();
            if (!tmp.exists()) tmp.mkdirs();
        } catch (Throwable ignored) {}
    }

    private static void handleClient(LocalSocket client, String expectedToken) {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter bw = new BufferedWriter(
                new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))) {

            String authLine = br.readLine();
            if (authLine == null || !expectedToken.equals(authLine.trim())) {
                bw.write("ERR:UNAUTHORIZED\n");
                bw.flush();
                return;
            }

            String op = br.readLine();
            if (op == null) return;
            op = op.trim();

            if ("PING".equals(op)) {
                bw.write("PONG|" + Process.myUid() + "|" + Process.myPid() + "\n");
                bw.flush();
                return;
            }

            if ("STOP".equals(op)) {
                bw.write("BYE\n");
                bw.flush();
                RUNNING.set(false);
                System.exit(0);
                return;
            }

            if ("INSTALL".equals(op)) {
                String apkPath = br.readLine();
                if (apkPath == null || apkPath.trim().isEmpty()) {
                    bw.write("ERR:EMPTY_APK_PATH\n");
                    bw.flush();
                    return;
                }
                String safePath = apkPath.trim().replace("'", "'\"'\"'");
                runShellAndStream("pm install -r -g '" + safePath + "'", "", bw);
                return;
            }

            if ("EXEC".equals(op)) {
                String workDir = br.readLine();
                String cmd = br.readLine();
                if (cmd == null) cmd = "";
                runShellAndStream(cmd, workDir, bw);
                return;
            }

            bw.write("ERR:UNKNOWN_OP:" + op + "\n");
            bw.flush();
        } catch (Throwable ignored) {
        } finally {
            try { client.close(); } catch (Throwable ignored) {}
        }
    }

    private static void runShellAndStream(String cmd, String workDir, BufferedWriter bw) {
        java.lang.Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            if (workDir != null && !workDir.trim().isEmpty()) {
                File dir = new File(workDir.trim());
                if (dir.exists() && dir.isDirectory()) {
                    pb.directory(dir);
                }
            }
            Map<String, String> env = pb.environment();
            String oldPath = env.get("PATH");
            String extra = PrimxDaemonConfig.TMP_ENV_DIR + "/bin";
            env.put("PATH", oldPath == null || oldPath.isEmpty() ? extra : (extra + ":" + oldPath));
            env.put("TMPDIR", PrimxDaemonConfig.TMP_ENV_DIR + "/tmp");
            env.put("HOME", PrimxDaemonConfig.TMP_ENV_DIR);

            proc = pb.start();
            try (BufferedReader pr = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = pr.readLine()) != null) {
                    bw.write("OUT:" + line + "\n");
                    bw.flush();
                }
            }
            int code = proc.waitFor();
            bw.write("EXIT:" + code + "\n");
            bw.flush();
        } catch (Throwable t) {
            try {
                bw.write("ERR:" + (t.getMessage() != null ? t.getMessage() : "exec_failed") + "\n");
                bw.write("EXIT:-1\n");
                bw.flush();
            } catch (Throwable ignored) {}
        } finally {
            if (proc != null) {
                try { proc.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
}