package com.primx.daemon.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

public final class PrimxDaemonConfig {

    public static final String SOCKET_NAME = "primx_daemon_v1";
    public static final String TMP_ENV_DIR = "/data/local/tmp/primx_env";
    public static final String SERVER_CLASS = "com.primx.daemon.server.PrimxShellServer";

    private static final String PREF_NAME = "primx_daemon_prefs";
    private static final String KEY_AUTH_TOKEN = "session_auth_token";
    private static final String KEY_LAST_PORT = "last_adb_port";

    private PrimxDaemonConfig() {}

    public static synchronized String getOrCreateToken(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String tok = sp.getString(KEY_AUTH_TOKEN, "");
        if (tok != null && tok.length() >= 32) {
            return tok;
        }
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(raw.length * 2);
        for (byte b : raw) {
            sb.append(String.format("%02x", b & 0xff));
        }
        String fresh = sb.toString();
        sp.edit().putString(KEY_AUTH_TOKEN, fresh).apply();
        return fresh;
    }

    public static void saveLastAdbPort(Context ctx, int port) {
        if (ctx == null || port <= 0) return;
        ctx.getApplicationContext()
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_LAST_PORT, port)
                .apply();
    }

    public static int getLastAdbPort(Context ctx) {
        if (ctx == null) return 0;
        return ctx.getApplicationContext()
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_LAST_PORT, 0);
    }

    public static String buildLaunchShellCommand(Context ctx) {
        String apkPath = ctx.getApplicationInfo().sourceDir;
        String token = getOrCreateToken(ctx);
        return "mkdir -p " + TMP_ENV_DIR + "/bin " + TMP_ENV_DIR + "/tmp; "
                + "chmod 755 " + TMP_ENV_DIR + " " + TMP_ENV_DIR + "/bin " + TMP_ENV_DIR + "/tmp; "
                + "CLASSPATH='" + apkPath + "' "
                + "nohup app_process /system/bin " + SERVER_CLASS + " '" + token + "' "
                + "> " + TMP_ENV_DIR + "/daemon.log 2>&1 </dev/null &";
    }
}