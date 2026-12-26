package com.primx.daemon.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.primx.daemon.adb.PrimxAdbKeyManager;
import com.primx.daemon.adb.PrimxAdbProtocol;
import com.primx.daemon.adb.PrimxMdnsScanner;
import com.primx.daemon.core.PrimxDaemonConfig;

public final class PrimxAdbStarterDialog {

    public interface Listener {
        void onDaemonStarted(int uid, int pid);
        void onLogLine(String line);
    }

    private PrimxAdbStarterDialog() {}

    public static void show(final Context ctx, final Listener listener) {
        final boolean dark = isDarkTheme(ctx);
        final int bgCard = dark ? 0xFF141821 : 0xFFF7F9FC;
        final int bgBox = dark ? 0xFF1D2432 : 0xFFEBF0F7;
        final int strokeCol = dark ? 0xFF2D384D : 0xFFC5D1E3;
        final int textPrimary = dark ? 0xFFF1F5F9 : 0xFF0F172A;
        final int textSub = dark ? 0xFF94A3B8 : 0xFF475569;
        final int accentBlue = 0xFF2563EB;
        final int accentGreen = 0xFF16A34A;
        final int accentAmber = 0xFFD97706;
        final int accentRed = 0xFFDC2626;

        final Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        final int pad = dp(ctx, 18);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundDrawable(makeCardBg(ctx, bgCard, strokeCol, 22, 2));

        // Header Row
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        View radarIcon = new VectorIconView(ctx, VectorIconView.KIND_RADAR, accentBlue);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36));
        iconLp.rightMargin = dp(ctx, 12);
        header.addView(radarIcon, iconLp);

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView tvTitle = new TextView(ctx);
        tvTitle.setText("WIRELESS ADB START");
        tvTitle.setTextColor(textPrimary);
        tvTitle.setTextSize(17f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(tvTitle);

        TextView tvSub = new TextView(ctx);
        tvSub.setText("mDNS Auto-Discovery + TLS 1.3 Launch");
        tvSub.setTextColor(textSub);
        tvSub.setTextSize(12f);
        titleCol.addView(tvSub);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View closeFab = makeCircularFab(ctx, VectorIconView.KIND_CLOSE, bgBox, textPrimary, strokeCol, 40);
        closeFab.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(closeFab);
        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Discovery Status Box
        LinearLayout statusBox = new LinearLayout(ctx);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
        statusBox.setBackgroundDrawable(makeCardBg(ctx, bgBox, strokeCol, 14, 2));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(ctx, 14);
        root.addView(statusBox, stLp);

        final TextView tvScanStatus = new TextView(ctx);
        tvScanStatus.setText("SCANNING: _adb-tls-connect._tcp ...");
        tvScanStatus.setTextColor(accentBlue);
        tvScanStatus.setTextSize(13f);
        tvScanStatus.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        statusBox.addView(tvScanStatus);

        final TextView tvKeyFp = new TextView(ctx);
        tvKeyFp.setText("KEY SHA-256: " + PrimxAdbKeyManager.getShortFingerprint(ctx));
        tvKeyFp.setTextColor(textSub);
        tvKeyFp.setTextSize(11.5f);
        tvKeyFp.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams fpLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fpLp.topMargin = dp(ctx, 4);
        statusBox.addView(tvKeyFp, fpLp);

        // Port Input Row
        LinearLayout portRow = new LinearLayout(ctx);
        portRow.setOrientation(LinearLayout.HORIZONTAL);
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.topMargin = dp(ctx, 14);
        root.addView(portRow, prLp);

        final EditText etPort = new EditText(ctx);
        etPort.setHint("ADB Port (e.g. 38451 or 5555)");
        etPort.setHintTextColor(textSub);
        etPort.setTextColor(textPrimary);
        etPort.setTextSize(15f);
        etPort.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        etPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        etPort.setSingleLine(true);
        etPort.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
        etPort.setBackgroundDrawable(makeCardBg(ctx, bgBox, strokeCol, 14, 2));
        int savedPort = PrimxDaemonConfig.getLastAdbPort(ctx);
        if (savedPort > 0) {
            etPort.setText(String.valueOf(savedPort));
        }
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        etLp.rightMargin = dp(ctx, 10);
        portRow.addView(etPort, etLp);

        View btnRescan = makeCircularFab(ctx, VectorIconView.KIND_REFRESH, bgBox, accentBlue, accentBlue, 46);
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(dp(ctx, 46), dp(ctx, 46));
        rsLp.rightMargin = dp(ctx, 8);
        portRow.addView(btnRescan, rsLp);

        View btnDevSettings = makeCircularFab(ctx, VectorIconView.KIND_SETTINGS, bgBox, accentAmber, accentAmber, 46);
        portRow.addView(btnDevSettings);

        // Log Box
        final ScrollView logScroll = new ScrollView(ctx);
        logScroll.setBackgroundDrawable(makeCardBg(ctx, dark ? 0xFF0C0F16 : 0xFFE2E8F0, strokeCol, 14, 2));
        logScroll.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        LinearLayout.LayoutParams lsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 148));
        lsLp.topMargin = dp(ctx, 14);
        root.addView(logScroll, lsLp);

        final TextView tvLog = new TextView(ctx);
        tvLog.setText("Turn ON Wireless Debugging in Developer Options, then tap START DAEMON.");
        tvLog.setTextColor(textPrimary);
        tvLog.setTextSize(12f);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextIsSelectable(true);
        logScroll.addView(tvLog);

        // Primary Start Button
        final TextView btnStart = new TextView(ctx);
        btnStart.setText("START DAEMON NOW");
        btnStart.setTextColor(Color.WHITE);
        btnStart.setTextSize(15f);
        btnStart.setTypeface(Typeface.DEFAULT_BOLD);
        btnStart.setGravity(Gravity.CENTER);
        btnStart.setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14));
        btnStart.setBackgroundDrawable(makeCardBg(ctx, accentGreen, accentGreen, 16, 2));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = dp(ctx, 14);
        root.addView(btnStart, sbLp);

        final StringBuilder logBuf = new StringBuilder();
        final String[] discoveredHostRef = new String[] { "127.0.0.1" };
        final boolean[] busyRef = new boolean[] { false };

        final Runnable appendLogHelper = new Runnable() {
            @Override
            public void run() {
                tvLog.setText(logBuf.toString());
                logScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        logScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        };

        final PrimxMdnsScanner scanner = new PrimxMdnsScanner(ctx);
        final PrimxMdnsScanner.ScanListener scanListener = new PrimxMdnsScanner.ScanListener() {
            @Override
            public void onConnectEndpointFound(PrimxMdnsScanner.Endpoint endpoint) {
                discoveredHostRef[0] = endpoint.host;
                tvScanStatus.setText("FOUND: " + endpoint.host + ":" + endpoint.port);
                tvScanStatus.setTextColor(accentGreen);
                etPort.setText(String.valueOf(endpoint.port));
                appendLine(logBuf, "[mDNS] Connect port found: " + endpoint.host + ":" + endpoint.port, appendLogHelper, listener);
            }

            @Override
            public void onPairingEndpointFound(PrimxMdnsScanner.Endpoint endpoint) {
                appendLine(logBuf, "[mDNS] Pairing port seen: " + endpoint.host + ":" + endpoint.port + " (Phase 3)", appendLogHelper, listener);
            }

            @Override
            public void onEndpointLost(String serviceName, boolean isPairing) {
                if (!isPairing) {
                    tvScanStatus.setText("SCANNING: Waiting for Wireless Debugging...");
                    tvScanStatus.setTextColor(accentAmber);
                }
            }

            @Override
            public void onScanStatus(String status) {
                appendLine(logBuf, "[mDNS] " + status, appendLogHelper, listener);
            }
        };

        btnRescan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tvScanStatus.setText("RESCANNING: _adb-tls-connect._tcp ...");
                tvScanStatus.setTextColor(accentBlue);
                scanner.restart(scanListener);
            }
        });

        btnDevSettings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                } catch (Throwable t) {
                    try {
                        Intent fallback = new Intent(Settings.ACTION_SETTINGS);
                        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(fallback);
                    } catch (Throwable ignored) {}
                }
            }
        });

        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busyRef[0]) return;
                String portText = etPort.getText().toString().trim();
                int port;
                try {
                    port = Integer.parseInt(portText);
                } catch (Throwable t) {
                    appendLine(logBuf, "[ERR] Enter a valid ADB port first.", appendLogHelper, listener);
                    return;
                }
                if (port <= 0 || port > 65535) {
                    appendLine(logBuf, "[ERR] Port must be 1..65535.", appendLogHelper, listener);
                    return;
                }

                busyRef[0] = true;
                btnStart.setText("CONNECTING ADB...");
                btnStart.setBackgroundDrawable(makeCardBg(ctx, accentBlue, accentBlue, 16, 2));
                appendLine(logBuf, "---- Starting ADB Launch on port " + port + " ----", appendLogHelper, listener);

                PrimxAdbProtocol.launchDaemonAsync(ctx, discoveredHostRef[0], port, new PrimxAdbProtocol.LaunchCallback() {
                    @Override
                    public void onStep(String stepMessage) {
                        appendLine(logBuf, "[ADB] " + stepMessage, appendLogHelper, listener);
                    }

                    @Override
                    public void onComplete(PrimxAdbProtocol.LaunchResult result) {
                        busyRef[0] = false;
                        if (result.isSuccess()) {
                            btnStart.setText("DAEMON ACTIVE (UID " + result.uid + ")");
                            btnStart.setBackgroundDrawable(makeCardBg(ctx, accentGreen, accentGreen, 16, 2));
                            appendLine(logBuf, "[OK] " + result.message, appendLogHelper, listener);
                            if (listener != null) {
                                listener.onDaemonStarted(result.uid, result.pid);
                            }
                        } else if (result.code == PrimxAdbProtocol.CODE_NEEDS_PAIRING) {
                            btnStart.setText("PAIRING REQUIRED");
                            btnStart.setBackgroundDrawable(makeCardBg(ctx, accentAmber, accentAmber, 16, 2));
                            appendLine(logBuf, "[PAIR] " + result.message, appendLogHelper, listener);
                            appendLine(logBuf, "[TIP] Android 11+ requires 6-digit Pairing (Phase 3) OR use 'adb tcpip 5555' on port 5555.", appendLogHelper, listener);
                        } else {
                            btnStart.setText("RETRY START DAEMON");
                            btnStart.setBackgroundDrawable(makeCardBg(ctx, accentRed, accentRed, 16, 2));
                            appendLine(logBuf, "[FAIL] " + result.message, appendLogHelper, listener);
                        }
                    }
                });
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                scanner.stop();
            }
        });

        dialog.setContentView(root);
        if (dialog.getWindow() != null) {
            int width = (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.92f);
            dialog.getWindow().setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        scanner.start(scanListener);
    }

    private static void appendLine(StringBuilder buf, String line, Runnable uiUpdater, Listener listener) {
        if (buf.length() > 0) buf.append('\n');
        buf.append(line);
        uiUpdater.run();
        if (listener != null) {
            listener.onLogLine(line);
        }
    }

    private static boolean isDarkTheme(Context ctx) {
        int mask = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static GradientDrawable makeCardBg(Context ctx, int fill, int stroke, float radiusDp, float strokeDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fill);
        gd.setCornerRadius(dp(ctx, radiusDp));
        gd.setStroke(dp(ctx, strokeDp), stroke);
        return gd;
    }

    private static View makeCircularFab(Context ctx, int kind, int fill, int fg, int stroke, int sizeDp) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(fill);
        gd.setStroke(dp(ctx, 2), stroke);
        wrap.setBackgroundDrawable(gd);
        int px = dp(ctx, sizeDp);
        wrap.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        View ic = new VectorIconView(ctx, kind, fg);
        int icPx = dp(ctx, sizeDp * 0.52f);
        wrap.addView(ic, new LinearLayout.LayoutParams(icPx, icPx));
        return wrap;
    }

    private static final class VectorIconView extends View {
        static final int KIND_RADAR = 1;
        static final int KIND_CLOSE = 2;
        static final int KIND_REFRESH = 3;
        static final int KIND_SETTINGS = 4;

        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final Path path = new Path();

        VectorIconView(Context ctx, int kind, int color) {
            super(ctx);
            this.kind = kind;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, dp(ctx, 2.2f)));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float r = Math.min(w, h) * 0.40f;

            if (kind == KIND_CLOSE) {
                float d = r * 0.72f;
                c.drawLine(cx - d, cy - d, cx + d, cy + d, paint);
                c.drawLine(cx + d, cy - d, cx - d, cy + d, paint);
            } else if (kind == KIND_RADAR) {
                c.drawCircle(cx, cy, r, paint);
                c.drawCircle(cx, cy, r * 0.55f, paint);
                c.drawLine(cx, cy, cx + r * 0.72f, cy - r * 0.72f, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy, r * 0.16f, paint);
                paint.setStyle(Paint.Style.STROKE);
            } else if (kind == KIND_REFRESH) {
                arcRect.set(cx - r, cy - r, cx + r, cy + r);
                c.drawArc(arcRect, -50f, 290f, false, paint);
                float ax = cx + r * 0.72f;
                float ay = cy - r * 0.68f;
                c.drawLine(ax, ay, ax - r * 0.36f, ay, paint);
                c.drawLine(ax, ay, ax, ay + r * 0.36f, paint);
            } else if (kind == KIND_SETTINGS) {
                c.drawCircle(cx, cy, r * 0.42f, paint);
                for (int i = 0; i < 6; i++) {
                    double ang = Math.toRadians(i * 60.0);
                    float x1 = cx + (float) Math.cos(ang) * (r * 0.65f);
                    float y1 = cy + (float) Math.sin(ang) * (r * 0.65f);
                    float x2 = cx + (float) Math.cos(ang) * (r * 1.02f);
                    float y2 = cy + (float) Math.sin(ang) * (r * 1.02f);
                    c.drawLine(x1, y1, x2, y2, paint);
                }
            }
        }
    }
}