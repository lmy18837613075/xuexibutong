package com.dsh.cxtodo;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 代签到：协议签到页（不拉起学习通 App）。
 *
 * 数据来自 {@link CxSignClient}：课程 → 进行中的签到活动 → 预签 → analysis → stuSignajax。
 * 支持普通、拍照、手势、位置、二维码、签到码六种类型；
 * 「自动签到」打开后页面存活期间每 60 秒轮询一次，能自动完成的类型直接提交。
 */
public class SignActivity extends Activity {

    private static final String SANS = "sans-serif";
    private static final String SANS_MEDIUM = "sans-serif-medium";
    private static final String SANS_BLACK = "sans-serif-black";
    private static final long AUTO_INTERVAL = 60000L;
    private static final int REQ_LOC = 0x51;

    private FrameLayout root;
    private AuroraView aurora;
    private ScrollView scroll;
    private LinearLayout listBox;
    private TextView statusLine;
    private TextView heroCount;
    private TextView heroMeta;
    private TextView autoPill;
    private TextView locPill;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences sp;
    private String cookie = "";
    private CxSignClient.Account acc;
    private final List<CxSignClient.Activity> acts = new ArrayList<CxSignClient.Activity>();
    private final boolean[] cancelFlag = new boolean[]{false};
    private boolean scanning = false;
    private boolean autoOn = false;
    private boolean backdropReady = false;
    private long lastScan = 0;
    private String debugLog = "";
    private double posLat = 0;
    private double posLon = 0;
    private String posAddr = "";
    private Runnable autoTick;
    private LocationCallback pendingLoc;
    private List<CxClient.Course> courseCache;
    private boolean demoMode = false;
    /** adb 调试：--el window 2592000000 放宽扫描时间窗（默认 3 小时） */
    private long winOverride = 0;

    private long windowMs() {
        return winOverride > 0 ? winOverride : 3L * 60 * 60 * 1000;
    }

    private int cPrimary;
    private int cFg;

    /** 一次性定位回调。 */
    private interface LocationCallback {
        void onLocation(double lat, double lon, String source);
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("cxtodo", Context.MODE_PRIVATE);
        cPrimary = color("primary");
        cFg = color("fg");
        cookie = sp.getString("cookie", "");
        autoOn = sp.getBoolean("sign_auto", false);
        posLat = Double.longBitsToDouble(sp.getLong("sign_lat", Double.doubleToLongBits(0)));
        posLon = Double.longBitsToDouble(sp.getLong("sign_lon", Double.doubleToLongBits(0)));
        posAddr = sp.getString("sign_addr", "");
        buildUi();
        setContentView(root);
        demoMode = getIntent().getBooleanExtra("demo", false);
        winOverride = getIntent().getLongExtra("window", 0);
        if (winOverride <= 0) {
            String ws = getIntent().getStringExtra("window");
            if (ws != null) {
                try {
                    winOverride = Long.parseLong(ws.trim());
                } catch (Exception ignored) {
                }
            }
        }
        acc = CxSignClient.account(cookie, ensureDeviceCode());
        if (demoMode) {
            // 演示数据：不联网，只看卡片/按钮/类型渲染
            acc.cookie = "_uid=81234567; fid=9999";
            acc.uid = "81234567";
            acc.fid = "9999";
            acc.name = "演示同学";
            lastScan = System.currentTimeMillis();
            loadDemo();
            setStatus("演示数据 · 不发请求");
            render();
            handleIntent(getIntent());
            return;
        }
        if (!acc.ready()) {
            setStatus("还没登录 · 回上一页点「切换账号」登录后再来");
            render();
        } else {
            startScan(true);
        }
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    /** adb 调试：am start -n com.dsh.cxtodo/.SignActivity --es qr "二维码内容或 activeId" */
    private void handleIntent(Intent it) {
        if (it == null) {
            return;
        }
        final String qr = it.getStringExtra("qr");
        if (qr != null && !qr.trim().isEmpty()) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    manualSign(qr.trim());
                }
            }, 800);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        scheduleAuto();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopAuto();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopAuto();
        ui.removeCallbacksAndMessages(null);
    }

    private int color(String name) {
        int id = getResources().getIdentifier(name, "color", getPackageName());
        return id == 0 ? Color.GRAY : getResources().getColor(id);
    }

    private String ensureDeviceCode() {
        String d = sp.getString("sign_device", "");
        if (d == null || d.isEmpty()) {
            d = java.util.UUID.randomUUID().toString().replace("-", "");
            sp.edit().putString("sign_device", d).apply();
        }
        return d;
    }

    // ------------------------------------------------------------ 界面

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFFF8F5FD);

        aurora = new AuroraView(this);
        root.addView(aurora, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        column.addView(buildTopBar(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(6), dp(14), dp(96));

        col.addView(buildHero(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusLine = text("准备中…", 11.5f, 0x993B2A66, SANS);
        statusLine.setSingleLine(true);
        statusLine.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        statusLine.setPadding(dp(4), dp(8), dp(4), 0);
        statusLine.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (debugLog.length() > 0) {
                    copy(debugLog, "已复制签到日志");
                }
                return true;
            }
        });
        col.addView(statusLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lbLp.topMargin = dp(10);
        col.addView(listBox, lbLp);

        scroll.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildDock(), dockParams());

        // 极光模糊底：给玻璃提供采样源
        root.post(new Runnable() {
            @Override
            public void run() {
                buildBackdrop();
            }
        });
        setStatusBar();
    }

    private void setStatusBar() {
        Window w = getWindow();
        try {
            w.setStatusBarColor(0xFFEDE7FA);
            w.setNavigationBarColor(0xFFEDE7FA);
            if (Build.VERSION.SDK_INT >= 23) {
                w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            }
        } catch (Throwable ignored) {
        }
    }

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(14), dp(14), dp(14), dp(4));

        TextView back = pill("← 返回", 0xFF3B2A66, 0x4DFFFFFF);
        back.setPadding(dp(12), dp(7), dp(12), dp(7));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back);

        TextView title = text("代签到", 19, cFg, SANS_MEDIUM);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = dp(12);
        bar.addView(title, tLp);

        TextView share = pill("分享", 0xFF3B2A66, 0x4DFFFFFF);
        share.setPadding(dp(13), dp(7), dp(13), dp(7));
        share.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                shareLink();
            }
        });
        bar.addView(share);

        TextView ref = pill("扫描", 0xFF3B2A66, 0x4DFFFFFF);
        ref.setPadding(dp(13), dp(7), dp(13), dp(7));
        ref.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (acc == null || !acc.ready()) {
                    Toast.makeText(SignActivity.this, "先登录学习通账号", Toast.LENGTH_SHORT).show();
                    return;
                }
                startScan(true);
            }
        });
        bar.addView(ref);
        return bar;
    }

    private View buildHero() {
        GlassView glass = new GlassView(this);
        glass.radius(28).tint(0x59FFFFFF).edge(0xB3FFFFFF).highlight(0x66);
        softShadow(glass, 6);

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(18), dp(14), dp(18), dp(16));

        LinearLayout numRow = new LinearLayout(this);
        numRow.setOrientation(LinearLayout.HORIZONTAL);
        numRow.setGravity(Gravity.BOTTOM);
        heroCount = text("0", 46, 0xFF3B2A66, SANS_BLACK);
        heroCount.setIncludeFontPadding(false);
        numRow.addView(heroCount);
        TextView unit = text("项可签", 13, 0xFF5A4B78, SANS);
        unit.setPadding(0, 0, 0, dp(9));
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uLp.leftMargin = dp(9);
        numRow.addView(unit, uLp);
        hero.addView(numRow);

        heroMeta = text("扫描课程里进行中的签到", 12, 0xB33B2A66, SANS);
        hero.addView(heroMeta);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = dp(10);

        autoPill = pill(autoOn ? "自动签到 开" : "自动签到 关", 0xFF3B2A66, 0x4DFFFFFF);
        autoPill.setPadding(dp(12), dp(7), dp(12), dp(7));
        autoPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoOn = !autoOn;
                sp.edit().putBoolean("sign_auto", autoOn).apply();
                paintAutoPill();
                scheduleAuto();
                Toast.makeText(SignActivity.this,
                        autoOn ? "自动签到已开：每 60 秒查一次，普通/拍照/有位置的位置签到自动提交"
                                : "自动签到已关",
                        Toast.LENGTH_LONG).show();
            }
        });
        row.addView(autoPill);

        locPill = pill(locLabel(), 0xFF3B2A66, 0x4DFFFFFF);
        locPill.setPadding(dp(12), dp(7), dp(12), dp(7));
        locPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLocationDialog();
            }
        });
        LinearLayout.LayoutParams lpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpLp.leftMargin = dp(8);
        row.addView(locPill, lpLp);

        TextView code = pill("手势/签到码……", 0xFF3B2A66, 0x4DFFFFFF);
        code.setPadding(dp(12), dp(7), dp(12), dp(7));
        code.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showManualDialog();
            }
        });
        LinearLayout.LayoutParams cP = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cP.leftMargin = dp(8);
        row.addView(code, cP);

        hero.addView(row, rLp);

        glass.addView(hero, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return glass;
    }

    private FrameLayout.LayoutParams dockParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        return lp;
    }

    private View buildDock() {
        GlassView dock = new GlassView(this);
        dock.radiusBottom(26).tint(0xA6FFFFFF).edge(0x99FFFFFF).highlight(0x55);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(14), dp(10), dp(14), dp(14));

        TextView scan = pill("扫描签到", Color.WHITE, cPrimary);
        scan.setPadding(dp(18), dp(11), dp(18), dp(11));
        scan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (acc == null || !acc.ready()) {
                    Toast.makeText(SignActivity.this, "先登录学习通账号", Toast.LENGTH_SHORT).show();
                    return;
                }
                startScan(true);
            }
        });
        row.addView(scan, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView manual = pill("手动签到", 0xFF3B2A66, 0x33FFFFFF);
        manual.setPadding(dp(16), dp(11), dp(16), dp(11));
        manual.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showManualDialog();
            }
        });
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mLp.leftMargin = dp(10);
        row.addView(manual, mLp);

        dock.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return dock;
    }

    private String locLabel() {
        if (posLat != 0 || posLon != 0) {
            return "位置 " + String.format(Locale.US, "%.4f,%.4f", posLat, posLon);
        }
        return "位置未设";
    }

    private void paintAutoPill() {
        if (autoPill == null) {
            return;
        }
        autoPill.setText(autoOn ? "自动签到 开" : "自动签到 关");
        autoPill.setBackground(round(autoOn ? 0xFFD7F5DE : 0x4DFFFFFF, 999,
                autoOn ? 0xFF8FD9A2 : 0x59FFFFFF));
        autoPill.setTextColor(autoOn ? 0xFF146C2E : 0xFF3B2A66);
    }

    private void paintLocPill() {
        if (locPill != null) {
            locPill.setText(locLabel());
        }
    }

    /**
     * 生成一条代签链接发给朋友：服务端托管会话，朋友打开链接就能替你签，
     * 二维码签到让朋友现场拍二维码照片上传（页面用 jsQR 解 enc）。
     */
    private void shareLink() {
        if (acc == null || !acc.ready()) {
            Toast.makeText(this, "先登录学习通账号再分享", Toast.LENGTH_SHORT).show();
            return;
        }
        setStatus("正在生成代签链接…");
        final StringBuilder dbg = new StringBuilder();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String[] err = new String[1];
                final String url = CxShare.create(acc.cookie, acc.deviceCode, acc.name,
                        posLat, posLon, posAddr, 2 * 60 * 60, dbg, err);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (url == null) {
                            setStatus("分享失败 · " + (err[0] == null ? "未知原因" : err[0]));
                            Toast.makeText(SignActivity.this,
                                    "分享失败：" + (err[0] == null ? "未知原因" : err[0]),
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        copy(url, "链接已复制");
                        setStatus("代签链接已生成 · 2 小时内有效 · " + url);
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("text/plain");
                        send.putExtra(Intent.EXTRA_SUBJECT, "帮我签个到");
                        send.putExtra(Intent.EXTRA_TEXT,
                                "帮我签个到，点开这个链接就能签（2 小时内有效）：" + "\n" + url);
                        try {
                            startActivity(Intent.createChooser(send, "发给朋友代签"));
                        } catch (Throwable t) {
                            Toast.makeText(SignActivity.this, "没有可用的分享应用，链接已复制",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }).start();
    }

    /** 演示用：五种签到类型各一条，验证卡片渲染与按钮状态。 */
    private void loadDemo() {
        long now = System.currentTimeMillis();
        acts.add(demoAct("形势与政策（3）", "签到", "5", true, now, now + 8 * 60000, "todo",
                ""));
        acts.add(demoAct("数据结构", "签到", "4", false, now, now + 12 * 60000, "todo", ""));
        acts.add(demoAct("大学英语（三）", "签到", "3", false, now, now + 20 * 60000, "failed",
                "手势码不对？用「手势/签到码」重填"));
        acts.add(demoAct("线性代数", "签到", "2", false, now, now + 3 * 60000, "todo", ""));
        acts.add(demoAct("概率论", "签到", "0", false, now + 3600000, now + 5400000, "signed",
                "签到成功"));
    }

    private CxSignClient.Activity demoAct(String course, String title, String otherId,
                                          boolean photo, long start, long end, String state,
                                          String note) {
        CxSignClient.Activity a = new CxSignClient.Activity();
        a.activeId = "9" + Math.abs((course + otherId).hashCode());
        a.courseId = "2000" + Math.abs(course.hashCode() % 1000);
        a.classId = "3000" + Math.abs(course.hashCode() % 1000);
        a.courseName = course;
        a.title = title;
        a.otherId = otherId;
        a.ifphoto = photo;
        a.startTime = start;
        a.endTime = end;
        a.state = state;
        a.note = note;
        return a;
    }

    // ------------------------------------------------------------ 扫描

    private void startScan(final boolean loud) {
        if (scanning) {
            return;
        }
        scanning = true;
        cancelFlag[0] = false;
        if (loud) {
            setStatus("正在读取课程列表…");
        }
        final StringBuilder dbg = new StringBuilder();
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (acc.name.isEmpty()) {
                    CxSignClient.fillName(acc, dbg);
                }
                CxSignClient.ScanResult r = CxSignClient.scan(acc, courseCache,
                        new CxSignClient.Progress() {
                    @Override
                    public void step(final int done, final int total, final String course) {
                        if (!loud) {
                            return;
                        }
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                setStatus("查签到 " + done + "/" + total + " · " + course);
                            }
                        });
                    }
                }, cancelFlag, windowMs());
                if (r.courses != null && !r.courses.isEmpty()) {
                    courseCache = r.courses;
                }
                final CxSignClient.ScanResult res = r;
                dbg.append(r.debug);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        scanning = false;
                        lastScan = System.currentTimeMillis();
                        debugLog = dbg.toString();
                        merge(res.items);
                        render();
                        if (res.error != null) {
                            setStatus(res.error);
                        } else {
                            String src = res.courses == null || res.courses.isEmpty()
                                    ? res.courseCount + " 个群" : res.scanned + " 门课";
                            setStatus(src + " · " + acts.size() + " 个签到 · "
                                    + timeOf(lastScan) + (autoOn ? " · 自动值守" : ""));
                        }
                        if (autoOn) {
                            autoSignIdle();
                        }
                    }
                });
            }
        }).start();
    }

    /** 扫描结果合并：保留本地已签 / 失败状态，不把用户的操作记录冲掉。 */
    private void merge(List<CxSignClient.Activity> fresh) {
        for (int i = 0; i < fresh.size(); i++) {
            CxSignClient.Activity a = fresh.get(i);
            int idx = indexOf(a.activeId);
            if (idx >= 0) {
                CxSignClient.Activity old = acts.get(idx);
                a.state = old.state;
                a.note = old.note;
            }
        }
        acts.clear();
        acts.addAll(fresh);
    }

    private int indexOf(String activeId) {
        for (int i = 0; i < acts.size(); i++) {
            if (activeId.equals(acts.get(i).activeId)) {
                return i;
            }
        }
        return -1;
    }

    private void autoSignIdle() {
        if (!autoOn) {
            return;
        }
        for (int i = 0; i < acts.size(); i++) {
            CxSignClient.Activity a = acts.get(i);
            if ("todo".equals(a.state) && canAuto(a)) {
                submit(a, null, null, null);
            }
        }
    }

    private boolean canAuto(CxSignClient.Activity a) {
        if ("0".equals(a.otherId)) {
            return true;
        }
        if ("4".equals(a.otherId)) {
            return posLat != 0 || posLon != 0;
        }
        return false;
    }

    // ------------------------------------------------------------ 渲染

    private void render() {
        if (listBox == null) {
            return;
        }
        listBox.removeAllViews();
        int todo = 0;
        int signed = 0;
        for (int i = 0; i < acts.size(); i++) {
            String st = acts.get(i).state;
            if ("signed".equals(st)) {
                signed++;
            } else if ("todo".equals(st) || "failed".equals(st)) {
                todo++;
            }
        }
        heroCount.setText(String.valueOf(todo));
        heroMeta.setText(acts.size() == 0
                ? "课程里没有进行中的签到"
                : ("上次扫描 " + timeOf(lastScan) + " · 共 " + acts.size()
                        + " 条 · 已签 " + signed));
        paintAutoPill();
        paintLocPill();

        if (acts.isEmpty()) {
            listBox.addView(buildEmptyCard());
            return;
        }
        for (int i = 0; i < acts.size(); i++) {
            View card = buildCard(acts.get(i));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(10);
            listBox.addView(card, lp);
        }
        TextView tail = text("— 列表随扫描更新，长按状态行可复制日志 —", 11, 0x663B2A66, SANS);
        tail.setGravity(Gravity.CENTER);
        tail.setPadding(0, dp(10), 0, 0);
        listBox.addView(tail);
    }

    private View buildEmptyCard() {
        GlassView glass = new GlassView(this);
        glass.radius(22).tint(0x40FFFFFF).edge(0x66FFFFFF).highlight(0x33);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(20), dp(18), dp(20));
        TextView t1 = text("暂时没有要签的到", 15, 0xFF3B2A66, SANS_MEDIUM);
        box.addView(t1);
        TextView t2 = text("老师发起签到后，点「扫描签到」重新查询；\n把「自动签到」打开可以在页面里自动等。\n"
                + "手势/签到码/二维码签到请用「手动签到」。", 12, 0x993B2A66, SANS);
        t2.setPadding(0, dp(8), 0, 0);
        t2.setLineSpacing(dp(3), 1f);
        box.addView(t2);
        glass.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return glass;
    }

    private View buildCard(final CxSignClient.Activity a) {
        GlassView glass = new GlassView(this);
        glass.radius(22).tint(0x59FFFFFF).edge(0x99FFFFFF).highlight(0x55);
        softShadow(glass, 4);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(15), dp(13), dp(13), dp(13));

        // 类型色点
        View dot = new View(this);
        dot.setBackground(round(typeColor(a), 999, 0));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dLp.rightMargin = dp(11);
        row.addView(dot, dLp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView course = text(a.courseName, 12, 0xFF6B5B8C, SANS);
        course.setSingleLine(true);
        course.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(course);

        TextView title = text(a.title == null || a.title.isEmpty() ? "签到" : a.title,
                16, 0xFF241C3D, SANS_MEDIUM);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = dp(2);
        col.addView(title, tLp);

        String meta = a.typeLabel() + " · 开始 " + timeOf(a.startTime) + " · " + remain(a);
        TextView metaTv = text(meta, 11.5f, 0x993B2A66, SANS);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mLp.topMargin = dp(3);
        col.addView(metaTv, mLp);

        if (a.note != null && !a.note.isEmpty()) {
            TextView note = text(a.note, 11.5f,
                    "failed".equals(a.state) ? 0xFFB3261E : 0xFF146C2E, SANS_MEDIUM);
            LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nLp.topMargin = dp(4);
            note.setLineSpacing(dp(2), 1f);
            col.addView(note, nLp);
        }

        row.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btn = signButton(a);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.leftMargin = dp(10);
        row.addView(btn, bLp);

        glass.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 长按卡片：复制一行便于反馈
        glass.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                copy(a.courseName + " / " + a.title + " / " + a.typeLabel()
                        + " / id=" + a.activeId, "已复制签到信息");
                return true;
            }
        });
        return glass;
    }

    private TextView signButton(final CxSignClient.Activity a) {
        String label = "签到";
        int bg = cPrimary;
        int fg = Color.WHITE;
        if ("signed".equals(a.state)) {
            label = "已签";
            bg = 0xFFD7F5DE;
            fg = 0xFF146C2E;
        } else if ("signing".equals(a.state)) {
            label = "签到中";
            bg = 0x33FFFFFF;
            fg = 0xFF3B2A66;
        } else if ("failed".equals(a.state)) {
            label = "重试";
            bg = 0xFFFDE8E8;
            fg = 0xFFB3261E;
        }
        TextView btn = pill(label, fg, bg);
        btn.setPadding(dp(14), dp(9), dp(14), dp(9));
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if ("signing".equals(a.state)) {
                    return;
                }
                if ("signed".equals(a.state)) {
                    Toast.makeText(SignActivity.this, "这条已经签过了", Toast.LENGTH_SHORT).show();
                    return;
                }
                dispatchSign(a);
            }
        });
        return btn;
    }

    private int typeColor(CxSignClient.Activity a) {
        if ("2".equals(a.otherId)) {
            return 0xFFB45309;
        }
        if ("3".equals(a.otherId)) {
            return 0xFF4F46E5;
        }
        if ("4".equals(a.otherId)) {
            return 0xFF0F766E;
        }
        if ("5".equals(a.otherId)) {
            return 0xFF9333EA;
        }
        return a.ifphoto ? 0xFF7C3AED : 0xFF6750A4;
    }

    private String remain(CxSignClient.Activity a) {
        if (a.endTime <= 0) {
            return "进行中";
        }
        long left = a.endTime - System.currentTimeMillis();
        if (left <= 0) {
            return "已结束";
        }
        long min = left / 60000;
        return min <= 0 ? ("剩 " + Math.max(1, left / 1000) + " 秒") : ("剩 " + min + " 分钟");
    }

    // ------------------------------------------------------------ 签到

    private void dispatchSign(final CxSignClient.Activity a) {
        if ("4".equals(a.otherId)) {
            if (posLat == 0 && posLon == 0) {
                askLocation(new LocationCallback() {
                    @Override
                    public void onLocation(double lat, double lon, String source) {
                        submit(a, null, null, null);
                    }
                });
                return;
            }
            submit(a, null, null, null);
            return;
        }
        if ("3".equals(a.otherId)) {
            askCode(a, "手势签到", "按 9 点阵编号（左上 1、右上 3、左下 7、右下 9）\n填连线的节点顺序，例如 12369", "3");
            return;
        }
        if ("5".equals(a.otherId)) {
            askCode(a, "签到码签到", "输入老师给的签到码（通常是 4 位数字）", "5");
            return;
        }
        if ("2".equals(a.otherId)) {
            askQr(a);
            return;
        }
        submit(a, null, null, null);
    }

    /** 后台跑预签 + 正式签。signCode / enc / objectId 按类型给。 */
    private void submit(final CxSignClient.Activity a, final String code, final String enc,
                        final String objectId) {
        if ("signing".equals(a.state)) {
            return;
        }
        a.state = "signing";
        a.note = "";
        render();
        setStatus("正在签到 · " + a.courseName);
        final StringBuilder dbg = new StringBuilder();
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (acc.name.isEmpty()) {
                    CxSignClient.fillName(acc, dbg);
                }
                String err = CxSignClient.preSign(acc, a, dbg);
                if (err != null) {
                    final String errMsg = err;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            a.state = "failed";
                            a.note = errMsg;
                            debugLog = dbg.toString();
                            render();
                            setStatus("签到失败 · " + a.courseName + " · " + errMsg);
                        }
                    });
                    return;
                }
                final CxSignClient.SignResult got = CxSignClient.sign(acc, a, code, enc, objectId,
                        posLat, posLon, posAddr, dbg);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        applyResult(a, got);
                        debugLog = dbg.toString();
                        render();
                    }
                });
            }
        }).start();
    }

    private void applyResult(final CxSignClient.Activity a, final CxSignClient.SignResult r) {
        if (r.ok) {
            a.state = "signed";
            a.note = "already".equals(r.hint) ? "之前已经签过（服务端确认）" : "签到成功";
            setStatus("已签到 · " + a.courseName + " · " + a.note);
            Toast.makeText(this, a.courseName + " 签到成功", Toast.LENGTH_SHORT).show();
            return;
        }
        a.state = "failed";
        String msg = r.message;
        if ("location".equals(r.hint)) {
            msg = "位置超范围" + (r.distance >= 0 ? ("（距签到点约 " + Math.round(r.distance) + " 米）") : "")
                    + "，改「位置」再试";
        } else if ("needqr".equals(r.hint)) {
            msg = "这条要二维码里的 enc，用「手动签到」粘贴二维码内容";
        } else if ("captcha".equals(r.hint)) {
            msg = "服务端要滑块验证码，去学习通 App 里签一次";
        } else if ("face".equals(r.hint)) {
            msg = "这条要人脸核验，协议签不了";
        } else if ("ended".equals(r.hint)) {
            msg = "签到已结束（或迟到）";
        } else if ("device".equals(r.hint)) {
            msg = "同一设备重复签到被拦，换设备或去 App 里签";
        } else if ("login".equals(r.hint)) {
            msg = "登录态失效：回作业页点「切换账号」重新登录后再来";
        } else if ("noactive".equals(r.hint)) {
            msg = "服务端没找到这个签到，可能已结束";
        }
        a.note = msg;
        setStatus("签到失败 · " + a.courseName + " · " + msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------ 码输入

    private void askCode(final CxSignClient.Activity a, String title, String hint,
                         final String kind) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView tip = text(hint, 12, 0xFF5A4B78, SANS);
        tip.setLineSpacing(dp(3), 1f);
        box.addView(tip);
        final EditText input = new EditText(this);
        input.setHint("3".equals(kind) ? "如 12369" : "4 位签到码");
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setTextSize(17);
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        iLp.topMargin = dp(6);
        box.addView(input, iLp);

        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("签到", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        String code = input.getText().toString().trim();
                        if (code.isEmpty()) {
                            Toast.makeText(SignActivity.this, "没填码", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        submit(a, code, null, null);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askQr(final CxSignClient.Activity a) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView tip = text("把二维码里的链接或 SIGNIN: 内容粘进来（要带 enc）", 12, 0xFF5A4B78, SANS);
        tip.setLineSpacing(dp(3), 1f);
        box.addView(tip);
        final EditText input = new EditText(this);
        input.setHint("https://...enc=xxxx 或 SIGNIN:aid=...&enc=...");
        input.setTextSize(14);
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        iLp.topMargin = dp(6);
        box.addView(input, iLp);

        new AlertDialog.Builder(this)
                .setTitle("二维码签到")
                .setView(box)
                .setPositiveButton("签到", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        String raw = input.getText().toString().trim();
                        String enc = pickParam(raw, "enc");
                        if (enc.isEmpty()) {
                            Toast.makeText(SignActivity.this, "内容里没有 enc", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        submit(a, null, enc, null);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showManualDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView tip = text("粘贴签到二维码里的链接 / SIGNIN: 内容，或只填 activeId。\n"
                + "会给这条记录做预签 + 正式签，类型自动判断。", 12, 0xFF5A4B78, SANS);
        tip.setLineSpacing(dp(3), 1f);
        box.addView(tip);
        final EditText input = new EditText(this);
        input.setHint("https://mobilelearn...activeId=123&enc=abc / 或 123");
        input.setTextSize(14);
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        iLp.topMargin = dp(6);
        box.addView(input, iLp);

        new AlertDialog.Builder(this)
                .setTitle("手动签到")
                .setView(box)
                .setPositiveButton("签", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        String raw = input.getText().toString().trim();
                        if (raw.isEmpty()) {
                            return;
                        }
                        manualSign(raw);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 解析二维码 / 链接 / 纯 activeId，补一条活动记录并提交。 */
    private void manualSign(final String raw) {
        if (acc == null || !acc.ready()) {
            Toast.makeText(this, "先登录学习通账号", Toast.LENGTH_SHORT).show();
            return;
        }
        final String aid = pickActiveId(raw);
        final String enc = pickParam(raw, "enc");
        if (aid.isEmpty() && enc.isEmpty()) {
            Toast.makeText(this, "没认出 activeId / enc", Toast.LENGTH_LONG).show();
            return;
        }
        if (cookie.isEmpty()) {
            cookie = sp.getString("cookie", "");
            acc = CxSignClient.account(cookie, ensureDeviceCode());
        }
        setStatus("查询活动信息…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                StringBuilder dbg = new StringBuilder();
                if (acc.name.isEmpty()) {
                    CxSignClient.fillName(acc, dbg);
                }
                final CxSignClient.Activity a = aid.isEmpty()
                        ? null : CxSignClient.activityOf(acc, aid, dbg);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (a == null) {
                            setStatus("活动信息查询失败 · 只有 enc 没有 activeId 时请把 id 一起贴上");
                            Toast.makeText(SignActivity.this, "缺少 activeId", Toast.LENGTH_LONG).show();
                            return;
                        }
                        int idx = indexOf(a.activeId);
                        if (idx < 0) {
                            acts.add(0, a);
                        } else {
                            a.state = acts.get(idx).state;
                            a.note = acts.get(idx).note;
                            acts.set(idx, a);
                        }
                        render();
                        if ("2".equals(a.otherId) && enc.isEmpty()) {
                            setStatus("这是二维码签到，还需要 enc · 粘完整二维码内容");
                            askQr(a);
                            return;
                        }
                        submit(a, null, enc.isEmpty() ? null : enc, null);
                    }
                });
            }
        }).start();
    }

    private String pickParam(String raw, String key) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        try {
            int i = s.indexOf(key + "=");
            if (i >= 0) {
                String tail = s.substring(i + key.length() + 1);
                int end = tail.length();
                char[] stops = {'&', '#', ' ', '"', '\''};
                for (int k = 0; k < stops.length; k++) {
                    int p = tail.indexOf(stops[k]);
                    if (p >= 0 && p < end) {
                        end = p;
                    }
                }
                String v = tail.substring(0, end);
                return v.trim();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private String pickActiveId(String raw) {
        String[] keys = {"activeId", "activePrimaryId", "aid", "id"};
        for (int i = 0; i < keys.length; i++) {
            String v = pickParam(raw, keys[i]);
            if (!v.isEmpty() && v.matches("\\d{3,}")) {
                return v;
            }
        }
        String s = raw == null ? "" : raw.trim();
        if (s.matches("\\d{3,}")) {
            return s;
        }
        return "";
    }

    // ------------------------------------------------------------ 位置

    private void showLocationDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView tip = text("位置签到用这里的坐标提交。可以直接取本机定位，也可以手填老师设的点。", 12, 0xFF5A4B78, SANS);
        tip.setLineSpacing(dp(3), 1f);
        box.addView(tip);

        final EditText lat = new EditText(this);
        lat.setHint("纬度 latitude，如 34.7912");
        lat.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        lat.setText(posLat == 0 ? "" : String.format(Locale.US, "%.6f", posLat));
        box.addView(lat);

        final EditText lon = new EditText(this);
        lon.setHint("经度 longitude，如 113.6581");
        lon.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        lon.setText(posLon == 0 ? "" : String.format(Locale.US, "%.6f", posLon));
        box.addView(lon);

        final EditText addr = new EditText(this);
        addr.setHint("地址文本（可空，例如 河南工程学院 教学楼）");
        addr.setText(posAddr);
        box.addView(addr);

        new AlertDialog.Builder(this)
                .setTitle("签到位置")
                .setView(box)
                .setNeutralButton("取当前定位", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        askLocation(new LocationCallback() {
                            @Override
                            public void onLocation(double la, double lo, String source) {
                                posLat = la;
                                posLon = lo;
                                savePos();
                                paintLocPill();
                                Toast.makeText(SignActivity.this,
                                        "已取 " + source + " " + String.format(Locale.US, "%.5f,%.5f", la, lo),
                                        Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                })
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        try {
                            String la = lat.getText().toString().trim();
                            String lo = lon.getText().toString().trim();
                            if (!la.isEmpty()) {
                                posLat = Double.parseDouble(la);
                            }
                            if (!lo.isEmpty()) {
                                posLon = Double.parseDouble(lo);
                            }
                        } catch (Throwable t) {
                            Toast.makeText(SignActivity.this, "坐标要填数字", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if ((posLat == 0) != (posLon == 0)) {
                            Toast.makeText(SignActivity.this,
                                    "纬度和经度要一起填，或者点「取当前定位」", Toast.LENGTH_LONG).show();
                            return;
                        }
                        posAddr = addr.getText().toString().trim();
                        savePos();
                        paintLocPill();
                        render();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void savePos() {
        sp.edit()
                .putLong("sign_lat", Double.doubleToLongBits(posLat))
                .putLong("sign_lon", Double.doubleToLongBits(posLon))
                .putString("sign_addr", posAddr)
                .apply();
    }

    /** 取一次定位：优先最近缓存点，其次 GPS/网络单次请求。 */
    private void askLocation(final LocationCallback cb) {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            pendingLoc = cb;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            Toast.makeText(this, "系统没有定位服务，手填坐标", Toast.LENGTH_SHORT).show();
            showLocationDialog();
            return;
        }
        Location best = null;
        try {
            String[] ps = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER};
            for (int i = 0; i < ps.length; i++) {
                Location l = lm.getLastKnownLocation(ps[i]);
                if (l == null) {
                    continue;
                }
                if (best == null || l.getTime() > best.getTime()) {
                    best = l;
                }
            }
        } catch (Throwable ignored) {
        }
        if (best != null && System.currentTimeMillis() - best.getTime() < 10 * 60 * 1000) {
            cb.onLocation(best.getLatitude(), best.getLongitude(), "定位");
            return;
        }
        final boolean[] done = new boolean[]{false};
        final LocationCallback finish = new LocationCallback() {
            @Override
            public void onLocation(double la, double lo, String source) {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                cb.onLocation(la, lo, source);
            }
        };
        final LocationManager mgr = lm;
        final LocationListener[] holder = new LocationListener[1];
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location l) {
                finish.onLocation(l.getLatitude(), l.getLongitude(), "定位");
                try {
                    mgr.removeUpdates(holder[0]);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onStatusChanged(String p, int s, Bundle e) {
            }

            @Override
            public void onProviderEnabled(String p) {
            }

            @Override
            public void onProviderDisabled(String p) {
            }
        };
        holder[0] = listener;
        try {
            mgr.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0, 0, listener,
                    Looper.getMainLooper());
            mgr.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, listener,
                    Looper.getMainLooper());
        } catch (Throwable ignored) {
        }
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    mgr.removeUpdates(holder[0]);
                } catch (Throwable ignored) {
                }
                if (!done[0]) {
                    done[0] = true;
                    Toast.makeText(SignActivity.this,
                            "没拿到定位（室内/未开定位），手填坐标或用上次保存的位置",
                            Toast.LENGTH_LONG).show();
                    showLocationDialog();
                }
            }
        }, 9000);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != REQ_LOC) {
            return;
        }
        LocationCallback cb = pendingLoc;
        pendingLoc = null;
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            askLocation(cb);
        } else if (cb != null) {
            Toast.makeText(this, "没给定位权限，位置签到请手填坐标", Toast.LENGTH_LONG).show();
            showLocationDialog();
        }
    }

    // ------------------------------------------------------------ 自动值守

    private void scheduleAuto() {
        stopAuto();
        if (!autoOn || demoMode) {
            return;
        }
        autoTick = new Runnable() {
            @Override
            public void run() {
                if (acc != null && acc.ready() && !scanning) {
                    startScan(false);
                }
                ui.postDelayed(this, AUTO_INTERVAL);
            }
        };
        ui.postDelayed(autoTick, AUTO_INTERVAL);
    }

    private void stopAuto() {
        if (autoTick != null) {
            ui.removeCallbacks(autoTick);
            autoTick = null;
        }
    }

    // ------------------------------------------------------------ 背景 / 工具

    private void buildBackdrop() {
        if (aurora == null || root == null) {
            return;
        }
        int w = root.getWidth(), h = root.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        try {
            int scale = 4;
            int sw = Math.max(1, w / scale), sh = Math.max(1, h / scale);
            Bitmap small = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(small);
            c.scale(1f / scale, 1f / scale);
            aurora.draw(c);
            int[] pix = new int[sw * sh];
            small.getPixels(pix, 0, sw, 0, 0, sw, sh);
            GlassView.blur(pix, sw, sh, 6);
            small.setPixels(pix, 0, sw, 0, 0, sw, sh);
            int[] loc = new int[2];
            root.getLocationInWindow(loc);
            GlassView.setBackdrop(small, (float) sw / w, loc[0], loc[1]);
            backdropReady = true;
            if (scroll != null) {
                scroll.invalidate();
            }
        } catch (Throwable ignored) {
        }
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void softShadow(View v, int elevDp) {
        v.setElevation(dp(elevDp));
        if (Build.VERSION.SDK_INT >= 28) {
            v.setOutlineSpotShadowColor(0x333B2A66);
            v.setOutlineAmbientShadowColor(0x1A3B2A66);
        }
    }

    private TextView text(CharSequence s, float sp, int textColor, String family) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(textColor);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        return t;
    }

    private TextView pill(String label, int textColor, int bgColor) {
        TextView t = text(label, 12, textColor, SANS_MEDIUM);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        t.setBackground(round(bgColor, 999, 0x59FFFFFF));
        return t;
    }

    private GradientDrawable round(int fill, float radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            d.setStroke(dp(1), strokeColor);
        }
        return d;
    }

    private void setStatus(String s) {
        if (statusLine != null) {
            statusLine.setText(s);
        }
    }

    private String timeOf(long t) {
        if (t <= 0) {
            return "--:--";
        }
        return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(t));
    }

    private void copy(String text, String toast) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("cxtodo", text));
            Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}