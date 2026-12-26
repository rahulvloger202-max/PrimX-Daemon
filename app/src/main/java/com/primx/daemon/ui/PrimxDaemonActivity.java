package com.primx.daemon.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.primx.daemon.core.PrimxDaemonBridge;
import com.primx.daemon.core.PrimxDaemonConfig;

public class PrimxDaemonActivity extends Activity {

    private static final int MAX_CONSOLE_CHARS = 24000;
    private static final String TEST_WX_CMD =
            "id; echo \"TMP=$(ls -ld " + PrimxDaemonConfig.TMP_ENV_DIR + " 2>&1)\"; "
            + "printf '#!/system/bin/sh\\necho WX_EXEC_OK_UID=$(id -u)\\n' > "
            + PrimxDaemonConfig.TMP_ENV_DIR + "/bin/wx_test && "
            + "chmod 755 " + PrimxDaemonConfig.TMP_ENV_DIR + "/bin/wx_test && "
            + PrimxDaemonConfig.TMP_ENV_DIR + "/bin/wx_test; "
            + "echo \"AAPT2=$(command -v aapt2 || echo not-installed-yet)\"";

    private Palette pal;
    private int currentNightMode;

    private StatusRingView statusRing;
    private TextView tvBadge;
    private TextView tvStatusTitle;
    private TextView tvStatusMeta;
    private EditText etCommand;
    private ScrollView consoleScroll;
    private TextView tvConsole;
    private final SpannableStringBuilder consoleBuf = new SpannableStringBuilder();

    private PrimxDaemonBridge.StreamHandle activeStream;
    private boolean daemonOnline = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        currentNightMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        pal = Palette.create(currentNightMode == Configuration.UI_MODE_NIGHT_YES);

        setContentView(buildRootView());
        applySystemBarTheme();


        appendLine("INFO", "PrimX Daemon Test Console ready (targetSdk 35).", pal.accent);
        appendLine("INFO", "App UID: " + PrimxDaemonBridge.getAppUid()
                + "  |  SDK: " + Build.VERSION.SDK_INT
                + "  |  ABI: " + primaryAbi(), pal.textSub);
        checkDaemonStatus(false);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        int nextNight = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (nextNight != currentNightMode) {
            recreate();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (statusRing != null) statusRing.stopSpin();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (statusRing != null) statusRing.stopSpin();
        if (activeStream != null) {
            activeStream.cancel();
            activeStream = null;
        }
    }

    private void applySystemBarTheme() {
        Window w = getWindow();
        if (w == null) return;
        View decor = w.getDecorView();
        if (decor == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            WindowInsetsController ctrl = decor.getWindowInsetsController();
            if (ctrl == null) {
                try {
                    ctrl = w.getInsetsController();
                } catch (Throwable ignored) {}
            }
            if (ctrl != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ctrl.setSystemBarsAppearance(pal.isDark ? 0 : mask, mask);
            }
            decor.requestApplyInsets();
        } else if (Build.VERSION.SDK_INT >= 21) {
            w.setStatusBarColor(pal.bg);
            w.setNavigationBarColor(pal.bg);
            if (Build.VERSION.SDK_INT >= 23) {
                int flags = w.getDecorView().getSystemUiVisibility();
                if (!pal.isDark) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= 26) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= 26) {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                }
                w.getDecorView().setSystemUiVisibility(flags);
            }
        }
    }

    private View buildRootView() {
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pal.bg);

        final int basePad = dp(14);
        root.setPadding(basePad, basePad, basePad, basePad);
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets sys = insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.ime());
                    v.setPadding(basePad + sys.left, basePad + sys.top,
                            basePad + sys.right, basePad + sys.bottom);
                } else {
                    v.setPadding(basePad + insets.getSystemWindowInsetLeft(),
                            basePad + insets.getSystemWindowInsetTop(),
                            basePad + insets.getSystemWindowInsetRight(),
                            basePad + insets.getSystemWindowInsetBottom());
                }
                return insets;
            }
        });

        root.addView(buildHeader());
        root.addView(buildStatusCard());
        root.addView(buildActionFabRow());
        root.addView(buildQuickChips());
        root.addView(buildCommandBar());

        LinearLayout consoleCard = buildConsoleCard();
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(consoleCard, ccLp);

        return root;
    }

    private View buildHeader() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        row.setLayoutParams(lp);

        BrandShieldView logo = new BrandShieldView(this);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        lLp.rightMargin = dp(12);
        row.addView(logo, lLp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tvTitle = new TextView(this);
        tvTitle.setText("PrimX Daemon");
        tvTitle.setTextSize(20f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(pal.text);
        col.addView(tvTitle);

        TextView tvSub = new TextView(this);
        tvSub.setText("com.primx.daemon  •  SDK 35 Engine");
        tvSub.setTextSize(11.5f);
        tvSub.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvSub.setTextColor(pal.textSub);
        col.addView(tvSub);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvBadge = new TextView(this);
        tvBadge.setText("CHECKING");
        tvBadge.setTextSize(10.5f);
        tvBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvBadge.setTextColor(Color.WHITE);
        tvBadge.setPadding(dp(12), dp(7), dp(12), dp(7));
        tvBadge.setBackground(roundRect(pal.warn, 0, 0, dp(16)));
        row.addView(tvBadge);
        return row;
    }

    private View buildStatusCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(roundRect(pal.card, pal.border, dp(2), dp(22)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        statusRing = new StatusRingView(this, pal);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(dp(84), dp(84));
        rLp.rightMargin = dp(14);
        card.addView(statusRing, rLp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);

        tvStatusTitle = new TextView(this);
        tvStatusTitle.setText("Checking Socket...");
        tvStatusTitle.setTextSize(16.5f);
        tvStatusTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvStatusTitle.setTextColor(pal.text);
        info.addView(tvStatusTitle);

        tvStatusMeta = new TextView(this);
        tvStatusMeta.setText("Socket: @" + PrimxDaemonConfig.SOCKET_NAME
                + "\nApp UID: " + PrimxDaemonBridge.getAppUid()
                + "  •  ABI: " + primaryAbi());
        tvStatusMeta.setTextSize(11.5f);
        tvStatusMeta.setTypeface(Typeface.MONOSPACE);
        tvStatusMeta.setTextColor(pal.textSub);
        tvStatusMeta.setPadding(0, dp(5), 0, 0);
        info.addView(tvStatusMeta);

        card.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return card;
    }

    private View buildActionFabRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(dp(6), dp(10), dp(6), dp(10));
        row.setBackground(roundRect(pal.card, pal.border, dp(2), dp(22)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        row.setLayoutParams(lp);

        row.addView(makeLabeledFab("START", "wifi", pal.ok, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openWirelessStarterDialog();
            }
        }));
        row.addView(makeLabeledFab("CHECK", "sync", pal.accent, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                checkDaemonStatus(true);
            }
        }));
        row.addView(makeLabeledFab("COPY CMD", "copy", pal.warn, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyLaunchCommand(true);
            }
        }));
        row.addView(makeLabeledFab("TEST W^X", "bolt", 0xFF7C3AED, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runDaemonCommand(TEST_WX_CMD);
            }
        }));
        row.addView(makeLabeledFab("STOP", "power", pal.danger, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showStopConfirmDialog();
            }
        }));

        return row;
    }

    private View buildQuickChips() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.bottomMargin = dp(10);
        scroll.setLayoutParams(sLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        scroll.addView(row);

        final String[] labels = new String[]{
                "id", "Download", "Android/data", "User Apps", "SDK", "aapt2", "Guide"
        };
        final String[] cmds = new String[]{
                "id",
                "ls -la /sdcard/Download | head -n 20",
                "ls -la /sdcard/Android/data | head -n 20",
                "pm list packages -3 | head -n 15",
                "getprop ro.build.version.sdk && getprop ro.build.version.release",
                "command -v aapt2 && aapt2 version || echo aapt2_not_staged_yet",
                "__GUIDE__"
        };

        for (int i = 0; i < labels.length; i++) {
            final String cmd = cmds[i];
            boolean isGuide = "__GUIDE__".equals(cmd);
            TextView pill = makePill(labels[i], isGuide ? pal.accent : pal.pillBg,
                    isGuide ? Color.WHITE : pal.text, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            if ("__GUIDE__".equals(cmd)) {
                                showLaunchGuideDialog();
                            } else {
                                etCommand.setText(cmd);
                                etCommand.setSelection(cmd.length());
                                runDaemonCommand(cmd);
                            }
                        }
                    });
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i < labels.length - 1) pLp.rightMargin = dp(8);
            row.addView(pill, pLp);
        }
        return scroll;
    }

    private View buildCommandBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.bottomMargin = dp(12);
        bar.setLayoutParams(bLp);

        etCommand = new EditText(this);
        etCommand.setHint("Enter UID 2000 shell command...");
        etCommand.setTextColor(pal.text);
        etCommand.setHintTextColor(pal.textSub);
        etCommand.setTextSize(13f);
        etCommand.setTypeface(Typeface.MONOSPACE);
        etCommand.setSingleLine(true);
        etCommand.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etCommand.setImeOptions(EditorInfo.IME_ACTION_SEND);
        etCommand.setPadding(dp(14), dp(12), dp(14), dp(12));
        etCommand.setBackground(roundRect(pal.inputBg, pal.border, dp(2), dp(18)));
        etCommand.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    runDaemonCommand(etCommand.getText().toString());
                    return true;
                }
                return false;
            }
        });

        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        etLp.rightMargin = dp(10);
        bar.addView(etCommand, etLp);

        CircularFab runFab = new CircularFab(this, "play", 50, pal.accent, Color.WHITE,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        runDaemonCommand(etCommand.getText().toString());
                    }
                });
        bar.addView(runFab);
        return bar;
    }

    private LinearLayout buildConsoleCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(12));
        card.setBackground(roundRect(pal.card, pal.border, dp(2), dp(22)));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.bottomMargin = dp(8);
        card.addView(top, tLp);

        TextView lbl = new TextView(this);
        lbl.setText("DAEMON CONSOLE");
        lbl.setTextSize(11.5f);
        lbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        lbl.setTextColor(pal.textSub);
        top.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btnClear = makePill("CLEAR", pal.pillBg, pal.text, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                consoleBuf.clear();
                tvConsole.setText("");
            }
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.rightMargin = dp(6);
        top.addView(btnClear, cLp);

        TextView btnCancel = makePill("ABORT", pal.danger, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (activeStream != null) {
                    activeStream.cancel();
                    activeStream = null;
                    appendLine("ERR", "Active command cancelled.", pal.danger);
                }
            }
        });
        top.addView(btnCancel);

        consoleScroll = new ScrollView(this);
        consoleScroll.setVerticalScrollBarEnabled(false);
        consoleScroll.setBackground(roundRect(pal.inputBg, pal.border, dp(2), dp(14)));
        consoleScroll.setPadding(dp(12), dp(10), dp(12), dp(10));

        tvConsole = new TextView(this);
        tvConsole.setTextSize(12f);
        tvConsole.setTypeface(Typeface.MONOSPACE);
        tvConsole.setTextColor(pal.text);
        tvConsole.setTextIsSelectable(true);
        consoleScroll.addView(tvConsole, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.addView(consoleScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return card;
    }

    private void checkDaemonStatus(final boolean logResult) {
        statusRing.setState(StatusRingView.STATE_WAIT, "WAIT", "PING");
        statusRing.startSpin();
        tvBadge.setText("CHECKING");
        tvBadge.setBackground(roundRect(pal.warn, 0, 0, dp(16)));
        tvStatusTitle.setText("Checking @" + PrimxDaemonConfig.SOCKET_NAME);

        PrimxDaemonBridge.pingAsync(this, new PrimxDaemonBridge.StatusCallback() {
            @Override
            public void onResult(PrimxDaemonBridge.StatusResult st) {
                if (isUiDead()) return;
                statusRing.stopSpin();
                daemonOnline = st.alive;
                if (st.alive) {
                    statusRing.setState(StatusRingView.STATE_LIVE, "LIVE", "UID " + st.uid);
                    tvBadge.setText("UID " + st.uid);
                    tvBadge.setBackground(roundRect(pal.ok, 0, 0, dp(16)));
                    tvStatusTitle.setText("Daemon Active (" + (st.uid == 2000 ? "ADB Shell" : (st.uid == 0 ? "Root" : "UID " + st.uid)) + ")");
                    tvStatusMeta.setText("PID: " + st.pid + "  •  App UID: " + PrimxDaemonBridge.getAppUid()
                            + "\nDir: " + PrimxDaemonConfig.TMP_ENV_DIR);
                    if (logResult) {
                        appendLine("OK", "PONG uid=" + st.uid + " pid=" + st.pid, pal.ok);
                    }
                } else {
                    statusRing.setState(StatusRingView.STATE_OFF, "OFF", "WAIT ADB");
                    tvBadge.setText("OFFLINE");
                    tvBadge.setBackground(roundRect(pal.danger, 0, 0, dp(16)));
                    tvStatusTitle.setText(st.message);
                    int lastPort = PrimxDaemonConfig.getLastAdbPort(PrimxDaemonActivity.this);
                    String portHint = lastPort > 0 ? (" • Last Port: " + lastPort) : "";
                    tvStatusMeta.setText("Tap START (Wireless ADB) or COPY CMD.\nSocket: @"
                            + PrimxDaemonConfig.SOCKET_NAME + portHint);

                    if (logResult) {
                        appendLine("ERR", st.message, pal.danger);
                    }
                }
            }
        });
    }

    private void runDaemonCommand(String rawCmd) {
        final String cmd = rawCmd != null ? rawCmd.trim() : "";
        if (cmd.isEmpty()) {
            appendLine("INFO", "Command khaali hai.", pal.warn);
            return;
        }
        if (activeStream != null) {
            activeStream.cancel();
            activeStream = null;
        }
        appendLine("$", cmd, pal.accent);
        activeStream = PrimxDaemonBridge.execAsync(this, PrimxDaemonConfig.TMP_ENV_DIR, cmd,
                new PrimxDaemonBridge.OutputCallback() {
                    @Override
                    public void onLine(String line) {
                        if (!isUiDead()) appendLine("OUT", line, pal.text);
                    }

                    @Override
                    public void onError(String err) {
                        if (!isUiDead()) appendLine("ERR", err, pal.danger);
                    }

                    @Override
                    public void onComplete(int exitCode) {
                        activeStream = null;
                        if (isUiDead()) return;
                        int col = exitCode == 0 ? pal.ok : pal.danger;
                        appendLine("EXIT", "code=" + exitCode, col);
                        if (exitCode == -1 && !daemonOnline) {
                            checkDaemonStatus(false);
                        }
                    }
                });
    }

    private void openWirelessStarterDialog() {
        PrimxAdbStarterDialog.show(this, new PrimxAdbStarterDialog.Listener() {
            @Override
            public void onDaemonStarted(int uid, int pid) {
                if (isUiDead()) return;
                appendLine("OK", "Wireless ADB started daemon (UID " + uid + ", PID " + pid + ").", pal.ok);
                checkDaemonStatus(false);
            }

            @Override
            public void onLogLine(String line) {
                if (isUiDead()) return;
                appendLine("ADB", line, pal.textSub);
            }
        });
    }

    private void copyLaunchCommand(boolean openGuide) {
        String launchCmd = PrimxDaemonBridge.getLaunchCommand(this);
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("PrimX Daemon Launch", launchCmd));
            appendLine("OK", "ADB launch command copied to clipboard.", pal.ok);
        }
        if (openGuide) {
            showLaunchGuideDialog();
        }
    }

    private void showLaunchGuideDialog() {
        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        card.setBackground(roundRect(pal.card, pal.accent, dp(2.5f), dp(24)));

        TextView title = new TextView(this);
        title.setText("Launch PrimX Daemon (Phase 1)");
        title.setTextSize(17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(pal.text);
        card.addView(title);

        TextView steps = new TextView(this);
        steps.setText("1. Wireless Debugging ya ADB shell kholo.\n"
                + "2. Neeche wala command paste karke run karo.\n"
                + "3. App mein CHECK dabao — ring green LIVE (UID 2000) ho jayega.\n"
                + "4. TEST W^X dabao — SDK 35 mein tmp/bin script execute test hoga.");
        steps.setTextSize(12.5f);
        steps.setTextColor(pal.textSub);
        steps.setPadding(0, dp(8), 0, dp(10));
        card.addView(steps);

        final String cmd = PrimxDaemonBridge.getLaunchCommand(this);
        ScrollView cmdScroll = new ScrollView(this);
        cmdScroll.setBackground(roundRect(pal.inputBg, pal.border, dp(2), dp(14)));
        cmdScroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView tvCmd = new TextView(this);
        tvCmd.setText(cmd);
        tvCmd.setTextSize(11.5f);
        tvCmd.setTypeface(Typeface.MONOSPACE);
        tvCmd.setTextColor(pal.accent);
        tvCmd.setTextIsSelectable(true);
        cmdScroll.addView(tvCmd);
        LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(120));
        csLp.bottomMargin = dp(14);
        card.addView(cmdScroll, csLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView btnCopy = makePill("COPY COMMAND", pal.warn, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyLaunchCommand(false);
                dlg.dismiss();
            }
        });
        btnCopy.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cpLp.rightMargin = dp(12);
        btnRow.addView(btnCopy, cpLp);
        btnRow.addView(new CircularFab(this, "close", 44, pal.pillBg, pal.text, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        }));
        card.addView(btnRow);

        dlg.setContentView(card);
        dlg.show();
        if (dlg.getWindow() != null) {
            int w = Math.min(dp(400), (int) (getResources().getDisplayMetrics().widthPixels * 0.92f));
            dlg.getWindow().setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void showStopConfirmDialog() {
        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        card.setBackground(roundRect(pal.card, pal.danger, dp(2.5f), dp(24)));

        TextView title = new TextView(this);
        title.setText("Stop PrimX Daemon?");
        title.setTextSize(17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(pal.text);
        card.addView(title);

        TextView msg = new TextView(this);
        msg.setText("Running UID 2000 background socket server band ho jayega. Dobara start karne ke liye launch command chalana padega.");
        msg.setTextSize(12.5f);
        msg.setTextColor(pal.textSub);
        msg.setPadding(0, dp(8), 0, dp(16));
        card.addView(msg);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.addView(makeLabeledFab("STOP", "power", pal.danger, Color.WHITE, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
                PrimxDaemonBridge.stopDaemonAsync(PrimxDaemonActivity.this,
                        new PrimxDaemonBridge.SimpleCallback() {
                            @Override
                            public void onDone(boolean ok, String m) {
                                if (isUiDead()) return;
                                appendLine(ok ? "OK" : "ERR", m, ok ? pal.ok : pal.danger);
                                checkDaemonStatus(false);
                            }
                        });
            }
        }));
        row.addView(makeLabeledFab("CANCEL", "close", pal.pillBg, pal.text, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        }));
        card.addView(row);

        dlg.setContentView(card);
        dlg.show();
        if (dlg.getWindow() != null) {
            int w = Math.min(dp(360), (int) (getResources().getDisplayMetrics().widthPixels * 0.88f));
            dlg.getWindow().setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void appendLine(String tag, String text, int tagColor) {
        if (consoleBuf.length() > MAX_CONSOLE_CHARS) {
            consoleBuf.delete(0, consoleBuf.length() - (MAX_CONSOLE_CHARS / 2));
        }
        if (consoleBuf.length() > 0) consoleBuf.append('\n');

        int start = consoleBuf.length();
        String prefix = "[" + tag + "] ";
        consoleBuf.append(prefix);
        consoleBuf.setSpan(new ForegroundColorSpan(tagColor), start,
                start + prefix.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        int bodyStart = consoleBuf.length();
        consoleBuf.append(text != null ? text : "");
        if ("$".equals(tag) || "OK".equals(tag) || "ERR".equals(tag) || "EXIT".equals(tag)) {
            consoleBuf.setSpan(new ForegroundColorSpan(tagColor), bodyStart,
                    consoleBuf.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        tvConsole.setText(consoleBuf);
        consoleScroll.post(new Runnable() {
            @Override
            public void run() {
                consoleScroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private LinearLayout makeLabeledFab(String label, String sym, int bg, int fg,
                                        View.OnClickListener click) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(new CircularFab(this, sym, 46, bg, fg, click));


        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(10f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setTextColor(pal.textSub);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(5);
        col.addView(tv, lp);
        return col;
    }

    private TextView makePill(String text, int bg, int fg, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(fg);
        tv.setPadding(dp(13), dp(9), dp(13), dp(9));
        tv.setBackground(roundRect(bg, 0, 0, dp(16)));
        tv.setClickable(true);
        tv.setOnClickListener(click);
        return tv;
    }

    private GradientDrawable roundRect(int fill, int stroke, int strokePx, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fill);
        gd.setCornerRadius(radiusPx);
        if (strokePx > 0 && stroke != Color.TRANSPARENT) {
            gd.setStroke(strokePx, stroke);
        }
        return gd;
    }

    private boolean isUiDead() {
        return isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed());
    }

    private String primaryAbi() {
        if (Build.VERSION.SDK_INT >= 21 && Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
            return Build.SUPPORTED_ABIS[0];
        }
        return "unknown";
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static final class Palette {
        final boolean isDark;
        final int bg, card, inputBg, border, pillBg, text, textSub, accent, ok, warn, danger;

        private Palette(boolean isDark, int bg, int card, int inputBg, int border, int pillBg,
                        int text, int textSub, int accent, int ok, int warn, int danger) {
            this.isDark = isDark;
            this.bg = bg;
            this.card = card;
            this.inputBg = inputBg;
            this.border = border;
            this.pillBg = pillBg;
            this.text = text;
            this.textSub = textSub;
            this.accent = accent;
            this.ok = ok;
            this.warn = warn;
            this.danger = danger;
        }

        static Palette create(boolean dark) {
            if (dark) {
                return new Palette(true,
                        0xFF0B1120, 0xFF151F32, 0xFF0F172A, 0xFF334155, 0xFF223047,
                        0xFFF8FAFC, 0xFF94A3B8, 0xFF38BDF8, 0xFF10B981, 0xFFF59E0B, 0xFFEF4444);
            }
            return new Palette(false,
                    0xFFF1F5F9, 0xFFFFFFFF, 0xFFF8FAFC, 0xFFCBD5E1, 0xFFE2E8F0,
                    0xFF0F172A, 0xFF475569, 0xFF0284C7, 0xFF059669, 0xFFD97706, 0xFFDC2626);
        }
    }

    private final class BrandShieldView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shield = new Path();
        private final Path bolt = new Path();
        private final RectF box = new RectF();

        BrandShieldView(Context ctx) {
            super(ctx);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), s = Math.min(w, h) / 108f;
            box.set(4f * s, 4f * s, 104f * s, 104f * s);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF0F172A);
            c.drawRoundRect(box, 22f * s, 22f * s, p);

            shield.reset();
            shield.moveTo(54f * s, 16f * s);
            shield.lineTo(84f * s, 28f * s);
            shield.lineTo(84f * s, 52f * s);
            shield.cubicTo(84f * s, 71f * s, 71f * s, 87f * s, 54f * s, 93f * s);
            shield.cubicTo(37f * s, 87f * s, 24f * s, 71f * s, 24f * s, 52f * s);
            shield.lineTo(24f * s, 28f * s);
            shield.close();
            p.setColor(0xFF1E293B);
            c.drawPath(shield, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(5f * s);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(0xFF38BDF8);
            c.drawPath(shield, p);

            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(0xFF10B981);
            c.drawLine(43f * s, 43f * s, 34f * s, 52f * s, p);
            c.drawLine(34f * s, 52f * s, 43f * s, 61f * s, p);
            c.drawLine(65f * s, 43f * s, 74f * s, 52f * s, p);
            c.drawLine(74f * s, 52f * s, 65f * s, 61f * s, p);

            bolt.reset();
            bolt.moveTo(56.5f * s, 36f * s);
            bolt.lineTo(46f * s, 54f * s);
            bolt.lineTo(53.5f * s, 54f * s);
            bolt.lineTo(51.5f * s, 70f * s);
            bolt.lineTo(62f * s, 52f * s);
            bolt.lineTo(54.5f * s, 52f * s);
            bolt.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFF59E0B);
            c.drawPath(bolt, p);
        }
    }

    private final class StatusRingView extends View {
        static final int STATE_OFF = 0;
        static final int STATE_WAIT = 1;
        static final int STATE_LIVE = 2;

        private final Palette pal;
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private ValueAnimator spinAnim;
        private float angle = 0f;
        private int state = STATE_WAIT;
        private String mainText = "WAIT";
        private String subText = "PING";

        StatusRingView(Context ctx, Palette pal) {
            super(ctx);
            this.pal = pal;
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeCap(Paint.Cap.ROUND);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(Typeface.MONOSPACE);
        }

        void setState(int st, String main, String sub) {
            this.state = st;
            this.mainText = main;
            this.subText = sub;
            invalidate();
        }

        void startSpin() {
            if (spinAnim != null && spinAnim.isRunning()) return;
            spinAnim = ValueAnimator.ofFloat(0f, 360f);
            spinAnim.setDuration(1050L);
            spinAnim.setRepeatCount(ValueAnimator.INFINITE);
            spinAnim.setInterpolator(new LinearInterpolator());
            spinAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    angle = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
            spinAnim.start();
        }

        void stopSpin() {
            if (spinAnim != null) {
                spinAnim.cancel();
                spinAnim = null;
            }
            angle = 0f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), stroke = dp(7.5f);
            float pad = stroke * 0.65f;
            oval.set(pad, pad, w - pad, h - pad);

            ringPaint.setStrokeWidth(stroke);
            ringPaint.setColor(pal.pillBg);
            c.drawArc(oval, 0f, 360f, false, ringPaint);

            if (state == STATE_LIVE) {
                ringPaint.setColor(pal.ok);
                c.drawArc(oval, -90f, 360f, false, ringPaint);
            } else if (state == STATE_WAIT) {
                ringPaint.setColor(pal.warn);
                c.drawArc(oval, -90f + angle, 110f, false, ringPaint);
            } else {
                ringPaint.setColor(pal.danger);
                c.drawArc(oval, -90f, 360f, false, ringPaint);
            }

            float cx = w * 0.5f, cy = h * 0.5f;
            textPaint.setFakeBoldText(true);
            textPaint.setColor(state == STATE_LIVE ? pal.ok : (state == STATE_WAIT ? pal.warn : pal.danger));
            textPaint.setTextSize(dp(15));
            c.drawText(mainText, cx, cy + dp(1), textPaint);

            textPaint.setColor(pal.textSub);
            textPaint.setTextSize(dp(9.5f));
            c.drawText(subText, cx, cy + dp(14), textPaint);
        }
    }

    private final class CircularFab extends View {
        private final String sym;
        private final int bg, fg;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path tri = new Path();
        private final RectF rf = new RectF();

        CircularFab(Context ctx, String sym, int sizeDp, int bg, int fg, OnClickListener click) {
            super(ctx);
            this.sym = sym;
            this.bg = bg;
            this.fg = fg;
            setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
            setClickable(true);
            setOnClickListener(click);
            if (Build.VERSION.SDK_INT >= 21) setElevation(dp(3));
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                setAlpha(0.76f);
            } else if (event.getAction() == MotionEvent.ACTION_UP
                    || event.getAction() == MotionEvent.ACTION_CANCEL) {
                setAlpha(1f);
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f, r = Math.min(cx, cy) - dp(1.5f);
            p.setStyle(Paint.Style.FILL);
            p.setColor(bg);
            c.drawCircle(cx, cy, r, p);

            p.setStyle(Paint.Style.STROKE);
            p.setColor(fg);
            p.setStrokeWidth(Math.max(dp(2.4f), r * 0.14f));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            float g = r * 0.40f;

            if ("sync".equals(sym)) {
                rf.set(cx - g, cy - g, cx + g, cy + g);
                c.drawArc(rf, -45f, 275f, false, p);
                c.drawLine(cx + g * 0.35f, cy - g, cx + g * 0.85f, cy - g * 0.25f, p);
                c.drawLine(cx + g * 0.85f, cy - g * 0.95f, cx + g * 0.85f, cy - g * 0.25f, p);
            } else if ("copy".equals(sym)) {
                rf.set(cx - g * 0.72f, cy - g * 0.90f, cx + g * 0.35f, cy + g * 0.40f);
                c.drawRoundRect(rf, dp(2), dp(2), p);
                rf.set(cx - g * 0.30f, cy - g * 0.35f, cx + g * 0.78f, cy + g * 0.90f);
                c.drawRoundRect(rf, dp(2), dp(2), p);
            } else if ("bolt".equals(sym)) {
                tri.reset();
                tri.moveTo(cx + g * 0.20f, cy - g * 1.05f);
                tri.lineTo(cx - g * 0.68f, cy + g * 0.10f);
                tri.lineTo(cx - g * 0.02f, cy + g * 0.10f);
                tri.lineTo(cx - g * 0.22f, cy + g * 1.05f);
                tri.lineTo(cx + g * 0.68f, cy - g * 0.10f);
                tri.lineTo(cx + g * 0.02f, cy - g * 0.10f);
                tri.close();
                p.setStyle(Paint.Style.FILL);
                c.drawPath(tri, p);
            } else if ("power".equals(sym)) {
                rf.set(cx - g * 0.85f, cy - g * 0.78f, cx + g * 0.85f, cy + g * 0.92f);
                c.drawArc(rf, -52f, 284f, false, p);
                c.drawLine(cx, cy - g * 1.05f, cx, cy - g * 0.15f, p);
            } else if ("wifi".equals(sym)) {
                rf.set(cx - g * 1.05f, cy - g * 0.72f, cx + g * 1.05f, cy + g * 1.38f);
                c.drawArc(rf, -140f, 100f, false, p);
                rf.set(cx - g * 0.62f, cy - g * 0.28f, cx + g * 0.62f, cy + g * 0.96f);
                c.drawArc(rf, -140f, 100f, false, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy + g * 0.56f, Math.max(dp(2.5f), r * 0.14f), p);
            } else if ("play".equals(sym)) {
                tri.reset();
                tri.moveTo(cx - g * 0.55f, cy - g * 0.82f);
                tri.lineTo(cx + g * 0.82f, cy);
                tri.lineTo(cx - g * 0.55f, cy + g * 0.82f);
                tri.close();
                p.setStyle(Paint.Style.FILL);
                c.drawPath(tri, p);
            } else {
                c.drawLine(cx - g * 0.85f, cy - g * 0.85f, cx + g * 0.85f, cy + g * 0.85f, p);
                c.drawLine(cx + g * 0.85f, cy - g * 0.85f, cx - g * 0.85f, cy + g * 0.85f, p);
            }
        }
    }
}