package io.carbit.probe;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.view.MotionEvent;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements Net.Log {

    static Context appCtx;

    private TextView statusView;
    private TextView runView;
    private TextView readyView;      // 本轮体检：什么时候可以换下一个变体
    private Button nextVarBtn;       // “变体+1”，可换时高亮
    private android.graphics.drawable.Drawable nextVarBtnBg;
    private Runnable roundTick;
    private TextView lastView;
    private TextView logView;
    private TextView infoView;
    private EditText ipField;
    private ImageView previewView;
    private TextureView previewTexture;
    private H264Preview preview;
    private Button menuBtn;
    private LinearLayout panel;
    private Capture capture;
    private FakeHu fakeHu;
    // 8.34：熄屏观测——屏灭期间每 5 秒打一行全链路数字
    private volatile boolean screenOffFlag;
    private android.os.Handler screenObsH;
    private Rig rig;

    private final StringBuilder logBuffer = new StringBuilder();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Net.Listener> listeners = new ArrayList<Net.Listener>();
    private volatile boolean busy;

    private static final int RC_P2P_PERM = 900;

    private static final int MAX_LOG_CHARS = 200_000;
    /** 主屏日志保留的行数与分级字号：新→旧 12sp→7sp。 */
    private final java.util.ArrayList<String> logLines = new java.util.ArrayList<>();
    private IconBtn updateBtn;                 // 更新按钮：检查时改成转圈动画
    private IconBtn directBtn;                 // 直连按钮：组网时转圈
    private long updateStartedAt = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        appCtx = getApplicationContext();
        FakeHu.curActivity = this;   // 8.104：拉起厂商车联时优先用 Activity 上下文
        // 每次启动都从 0（PCM 走通道、本机 AudioTrack 出声）开始，不记忆上次的切换，
        // 免得上一轮按成了 1（CarLife 静默）把后面每次上车都带成哑的。
        if (!hadCleanExit()) {
            line("");
            line("⚠ 上次没有正常退出记录（可能被系统直接带走，也可能只是被手动划掉，没有 Java 栈）");
            line("· 断流时只用一张预先编好的「投屏准备中」占位帧反复发，不做持续编码，不占 MediaCodec");
        }
        // 8.71：占位帧无条件开启。8.70 只在上次非正常退出时才允许预编，于是正常启动的那一轮
        // 仪表第一次 0x0072 拉帧时队列还是空的 → 我们"先不回" → 仪表等不到帧就整条会话关掉，
        // 之后再也不会重新拉（16:56 那份日志：只拉帧 #1，7 秒后 10920/10921 双双关闭，之后
        // 仪表重连 30 次都只在 PXC 打转，推给仪表恒为 0）。占位帧只在内存里编一次，之后复用。
        Rig.allowTestCanvas = true;
        try { new java.io.File(getFilesDir(), "clean-exit.flag").delete(); } catch (Throwable ignored) { }
        restoreLastSession();
        installCrashHandler();
        startCrashWatch();
        pickUpWatchdog();
        setContentView(buildUi());
        // 8.90：通知权限。8.89 的「点通知回到极享」在 Android 13 上被静默丢掉——
        // dumpsys 里 POST_NOTIFICATIONS: granted=false，通知根本没发出来。启动时补一次申请。
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 0x9001);
            }
        } catch (Throwable ignored) { }
        loadDashPrefs();   // 上次扫码记下的仪表身份（ssid/pwd/modelid/sn/uuid），没有就用默认值
        refreshNetworkInfo();
        try {
            vn = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) { }
        line("极享 · 车机投屏  v" + vn + "（" + BuildChannel.label() + "） — 手机画面投到摩托仪表，音频留在本机");
        try {
            LogPush.Cfg pc = LogPush.get(this);
            if (pc != null && pc.enabled) line("· 推日志：已读到本地配置 " + pc.describe());
            else line("· 推日志：没有 logpush.json，本轮不自动推（不影响投屏）");
        } catch (Throwable ignored) { }
        line(TouchBridgeService.ready() ? "· 触摸注入：无障碍已就绪（能点输入法键盘）"
                : ("· 触摸注入：无障碍没开 —— " + accessibilityState()));

        line("目标车: " + Proto.modelName(Proto.DASH_MODEL_ID) + "　modelid " + Proto.DASH_MODEL_ID
                + "　sn " + Proto.DASH_SN + "　热点 " + Proto.DASH_SSID);
        line("流程：先在系统 Wi-Fi 里连上仪表（Wi-Fi Direct 组网或仪表热点）→ 扫描 → 探针 → 监听");


        roundTick = new Runnable() {
            @Override public void run() {
                updateRound();
                ui.postDelayed(this, 1000);
            }
        };
        ui.post(roundTick);
        startStallProbe();
        ui.postDelayed(new Runnable() { @Override public void run() { watchdogTick(); } }, 1500);
        // 启动自检：测试版不自启投屏推流，拉起能力由主页「自动识别拉起」手动触发。
        // ui.postDelayed(new Runnable() { @Override public void run() { bootPoll(); } }, 1500);

        // 手动锁屏 / 息屏会让 CarWith 的 MediaProjection 结束、10920/10921 全断，
        // 以前只能手动重来。这里监听亮屏/解锁，只要之前是在投屏，就自动重连一次。
        screenRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent it) {
                if (it == null) return;
                String a = it.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                    // 灭屏 = CarWith 的 MediaProjection 被系统停掉，10920/10921 必然断，我们拦不住，
                    // 只能保证解锁后自动把整段会话重建回来（下面 SCREEN_ON/USER_PRESENT 分支）。
                    screenOffFlag = true;
                    screenOffAt = System.currentTimeMillis();
                    line("· 灭屏：开始观测（旧判断说「CarWith 录屏会被停掉」，用数字验一下）"
                            + "｜rvArmed=" + Rig.rvArmedFlag()
                            + "｜常亮锁=" + (screenLock != null && screenLock.isHeld() ? "持有中（多半是人为按电源键）" : "不在（系统自动息的）"));
                    obsTick();
                    if (previewOn) { try { stopPreviewNow("锁屏了，预览已自动关闭（省电省 CPU）"); } catch (Throwable ignored) { } }
                    return;
                }
                if (!(Intent.ACTION_SCREEN_ON.equals(a) || Intent.ACTION_USER_PRESENT.equals(a))) return;
                screenOffFlag = false;
                if (screenOffAt > 0) {
                    long d = (System.currentTimeMillis() - screenOffAt) / 1000;
                    line("· 这次黑屏持续 " + d + " 秒｜rvArmed=" + Rig.rvArmedFlag()
                            + "｜常亮锁=" + (screenLock != null && screenLock.isHeld() ? "持有中" : "不在"));
                    screenOffAt = 0;
                }
                obsTick();
                if (!wasStreaming) return;
                line("√ 亮屏了：上次投屏被锁屏打断，等解锁后自动重连");
                resumeWhenUnlocked(0);
            }
        };
        IntentFilter sif = new IntentFilter();
        sif.addAction(Intent.ACTION_SCREEN_OFF);
        sif.addAction(Intent.ACTION_SCREEN_ON);
        sif.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenRx, sif);
        startScreenObsLoop();   // 8.34：熄屏观测（只在屏灭时输出）
        try {
            android.content.IntentFilter axf = new android.content.IntentFilter("io.carbit.probe.AXDUMP");
            if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(axRx, axf, 2);
            else registerReceiver(axRx, axf);
        } catch (Throwable ignored) { }

        // adb 触发入口（MIUI 不给 shell 注入点击权限，只能这样跑验证）
        String mode = null;
        try { mode = getIntent().getStringExtra("mode"); } catch (Throwable ignored) { }
        if ("iccoa".equals(mode)) {
            line("[adb 触发] mode=iccoa");
            ui.postDelayed(new Runnable() { @Override public void run() { doIccoa(); } }, 500);
        }
        if ("rig".equals(mode)) { ui.postDelayed(new Runnable() { @Override public void run() { doRig(); } }, 300); }
        // 8.92：mode=fakehuauth —— 带 CarLife 2.0 身份认证+内容加密的假车机（默认不开，原因见 HuAuth.enabled）
        if ("fakehuauth".equals(mode)) {
            HuAuth.enabled = true;
            line("[adb 触发] mode=fakehuauth —— 假车机 + 身份认证/AES 加密");
            ui.postDelayed(new Runnable() { @Override public void run() { doFakeHu(); } }, 500);
        }
        if ("fakehu".equals(mode)) {
            line("[adb 触发] mode=fakehu —— 假车机");
            ui.postDelayed(new Runnable() { @Override public void run() { doFakeHu(); } }, 500);
        }
        if ("fakehu".equals(mode)) {
            final String tap = getIntent().getStringExtra("tap");
            if (tap != null && tap.contains(",")) {
                ui.postDelayed(new Runnable() { @Override public void run() {
                    if (fakeHu == null) return;
                    String[] p = tap.split(",");
                    int tx = Integer.parseInt(p[0].trim()), ty = Integer.parseInt(p[1].trim());
                    fakeHu.sendTouch(FakeHu.TOUCH_DOWN, tx, ty);
                    ui.postDelayed(new Runnable() { @Override public void run() {
                        fakeHu.sendTouch(FakeHu.TOUCH_UP, tx, ty);
                        line("[自测] 已向车机发送点击 " + tx + "," + ty);
                    } }, 120);
                } }, 14000);
            }
        }
        if ("axdump".equals(mode)) {
            line("[adb 触发] mode=axdump —— 假车机 + 无障碍窗口树 dump");
            ui.postDelayed(new Runnable() { @Override public void run() { doFakeHu(); } }, 500);
            int[] ds = {22000, 34000, 46000, 58000};
            for (final int dd : ds) ui.postDelayed(new Runnable() { @Override public void run() { TouchBridgeService.dumpWindows(); } }, dd);
        }
        if ("tone".equals(mode)) {
            ui.postDelayed(new Runnable() { @Override public void run() { MediaAudio.playTestTone(1500); } }, 400);
        }
        if ("scan".equals(mode)) {
            ui.postDelayed(new Runnable() { @Override public void run() { startActivityForResult(new android.content.Intent(MainActivity.this, ScanActivity.class), 11); } }, 700);
        }
        if ("oneclick".equals(mode)) {
            ui.postDelayed(new Runnable() { @Override public void run() { doOneClick(); } }, 800);
        }
        if ("mic".equals(mode)) {
            ui.postDelayed(new Runnable() { @Override public void run() { AudioSelfTest.run(3); } }, 800);
        }
        if ("crashdemo".equals(mode)) {
            ui.postDelayed(new Runnable() { @Override public void run() { writeFakeWatchdog(); } }, 600);
        }
        if ("panel".equals(mode)) {
            ui.postDelayed(new Runnable() { @Override public void run() { if (menuBtn != null) menuBtn.performClick(); } }, 600);
        }
    }


    /** 宽撑满、高按给定比例算的容器：画面等比，不拉伸。 */
    static class AspectBox extends FrameLayout {
        private float ratioW, ratioH;
        AspectBox(Context c, float w, float h) {
            super(c);
            ratioW = w; ratioH = h;
            setClipToPadding(false);
        }
        /** 8.75：比例要跟着真实视频尺寸走。以前写死 1024:608，遇到 1920x1080 的流，
         *  画面被横向压扁，手指在预览上点的位置就和 CarWith 里的位置差一截（"飘逸"）。 */
        void setRatio(float w, float h) {
            if (w <= 0 || h <= 0) return;
            if (Math.abs(w - ratioW) < 0.5f && Math.abs(h - ratioH) < 0.5f) return;
            ratioW = w; ratioH = h;
            requestLayout();
        }
        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec);
            if (w <= 0) w = getResources().getDisplayMetrics().widthPixels;
            int h = (int) ((w * ratioH) / ratioW);
            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        }
    }

    /** 统一圆角背景：色块 + 可选 1dp 描边，给卡片/胶囊用。 */
    private android.graphics.drawable.GradientDrawable roundBg(int color, int radiusDp, int strokeColor) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private View buildUi() {
        FrameLayout page = new FrameLayout(this);
        // 参考常见深色 App：不是纯黑，而是上浅下深的深蓝灰渐变 + 卡片层次
        android.graphics.drawable.GradientDrawable pageBg = new android.graphics.drawable.GradientDrawable();
        pageBg.setOrientation(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM);
        pageBg.setColors(new int[]{0xFF151C26, 0xFF0B0F14});
        page.setBackground(pageBg);

        LinearLayout base = new LinearLayout(this);
        base.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        base.setPadding(pad, pad, pad, pad);
        page.addView(base, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ── 顶部不再放标题和菜单按钮：全部操作统一收到最下面一排 ──
        menuBtn = new Button(this);
        menuBtn.setVisibility(View.GONE);

        // 运行状态条：不用进菜单就能看到当前在干什么
        runView = new TextView(this);
        runView.setText("空闲");
        runView.setTextColor(Color.parseColor("#9AA4B2"));
        runView.setTextSize(11);
        runView.setTypeface(Typeface.DEFAULT_BOLD);
        runView.setBackground(roundBg(0xFF1B2430, 10, 0));
        runView.setPadding(dp(6), dp(4), dp(6), dp(4));
        LinearLayout.LayoutParams rvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rvLp.topMargin = dp(6);
        runView.setVisibility(View.GONE);

        readyView = new TextView(this);
        readyView.setText("状态：还没开始，点“开始投屏”");
        readyView.setTextColor(0xFF9AA4B2);
        readyView.setTextSize(11);
        readyView.setTypeface(Typeface.DEFAULT_BOLD);
        readyView.setBackgroundColor(0xFF1B2430);
        readyView.setPadding(dp(6), dp(5), dp(6), dp(5));
        LinearLayout.LayoutParams rdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rdLp.topMargin = dp(4);
        readyView.setVisibility(View.GONE);

        // ── 顶部卡片：参照 CarWithin 的 hero card（图标 + 标题 + 状态胶囊 + 主按钮）──
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(roundBg(0xFF121A23, 20, 0xFF22303D));
        hero.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout heroTop = new LinearLayout(this);
        heroTop.setOrientation(LinearLayout.HORIZONTAL);
        heroTop.setGravity(Gravity.CENTER_VERTICAL);

        TextView heroIcon = new TextView(this);
        heroIcon.setText("极");
        heroIcon.setTextColor(0xFFFFFFFF);
        heroIcon.setTextSize(20);
        heroIcon.setTypeface(Typeface.DEFAULT_BOLD);
        heroIcon.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable iconBg = new android.graphics.drawable.GradientDrawable();
        iconBg.setOrientation(android.graphics.drawable.GradientDrawable.Orientation.TL_BR);
        iconBg.setColors(new int[]{0xFF2E8CFF, 0xFF1B5FD6});
        iconBg.setCornerRadius(dp(13));
        heroIcon.setBackground(iconBg);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(44), dp(44));
        ilp.rightMargin = dp(12);
        heroTop.addView(heroIcon, ilp);

        LinearLayout heroTitleCol = new LinearLayout(this);
        heroTitleCol.setOrientation(LinearLayout.VERTICAL);
        TextView heroTitle = new TextView(this);
        heroTitle.setText("极享");
        heroTitle.setSingleLine(true);
        heroTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heroTitle.setTextColor(0xFFF2F6FA);
        heroTitle.setTextSize(20);
        heroTitle.setTypeface(Typeface.DEFAULT_BOLD);
        TextView heroSub = new TextView(this);
        heroSub.setText("车联拉起测试 · 本机回环");
        heroSub.setSingleLine(true);
        heroSub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heroSub.setTextColor(0xFF8C97A6);
        heroSub.setTextSize(11);
        heroTitleCol.addView(heroTitle);
        heroTitleCol.addView(heroSub);
        heroTop.addView(heroTitleCol, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        heroPill = new TextView(this);
        heroPill.setText("● 空闲");
        heroPill.setTextColor(0xFFCFE7FF);
        heroPill.setTextSize(11);
        heroPill.setTypeface(Typeface.DEFAULT_BOLD);
        heroPill.setPadding(dp(9), dp(5), dp(9), dp(5));
        heroPill.setBackground(roundBg(0x264C8DFF, 11, 0));
        // ── 状态胶囊竖着排成一列放在标题右边：8.32 之前并排会把标题挤成一字一行 ──
        LinearLayout pillCol = new LinearLayout(this);
        pillCol.setOrientation(LinearLayout.VERTICAL);
        pillCol.setGravity(Gravity.END);
        pillCol.addView(heroPill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ── WiFi 体检胶囊：WiFi 关着就不让扫/不让投，点它弹出系统 WiFi 面板 ──
        wifiChip = new TextView(this);
        wifiChip.setText("WiFi …");
        wifiChip.setTextSize(10);
        wifiChip.setTypeface(Typeface.DEFAULT_BOLD);
        wifiChip.setPadding(dp(7), dp(3), dp(7), dp(3));
        wifiChip.setBackground(roundBg(0x1A57C88A, 11, 0));
        wifiChip.setTextColor(0xFF57C88A);
        wifiChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onWifiChipClick(); }
        });
        LinearLayout.LayoutParams wcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wcLp.topMargin = dp(3);
        pillCol.addView(wifiChip, wcLp);

        // ── 车机分辨率胶囊：显示仪表（RV_CONFIG_CAPTURE）当前要的尺寸和码率，进车机调的时候照着对 ──
        dashChip = new TextView(this);
        dashChip.setText("车机 —");
        dashChip.setTextSize(10);
        dashChip.setTypeface(Typeface.DEFAULT_BOLD);
        dashChip.setPadding(dp(7), dp(3), dp(7), dp(3));
        dashChip.setBackground(roundBg(0x1A8C97A6, 11, 0));
        dashChip.setTextColor(0xFF9FB0C4);
        dashChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onDashChipClick(); }
        });
        LinearLayout.LayoutParams dcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dcLp.topMargin = dp(3);
        pillCol.addView(dashChip, dcLp);

        LinearLayout.LayoutParams pcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pcLp.leftMargin = dp(8);
        heroTop.addView(pillCol, pcLp);

        hero.addView(heroTop);

        // 主按钮：自动识别本机已装车联组件并逐级拉起（测试版，不做投屏推流）
        heroBtn = new TextView(this);
        heroBtn.setText("自动识别拉起");
        heroBtn.setTextColor(0xFFFFFFFF);
        heroBtn.setTextSize(16);
        heroBtn.setTypeface(Typeface.DEFAULT_BOLD);
        heroBtn.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable btnBg = new android.graphics.drawable.GradientDrawable();
        btnBg.setOrientation(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT);
        btnBg.setColors(new int[]{0xFF2E8CFF, 0xFF0A52DB});
        btnBg.setCornerRadius(dp(14));
        heroBtn.setBackground(btnBg);
        heroBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { autoLaunchVendors(); }
        });
        // 主按钮不再占 hero 卡——挪到最底下那条空带里：不挡内容，也不用再为它留 2cm


        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.topMargin = dp(2);
        heroLp.bottomMargin = dp(4);
        base.addView(hero, heroLp);

        // ── 黑框预览：宽撑满屏幕，高按 CarWith 实际出流比例 1024:608 等比算，不拉伸 ──
        AspectBox pvWrap = new AspectBox(this, 1024f, 608f);
        pvWrapBox = pvWrap;
        pvWrap.setBackground(roundBg(0xFF0A0E13, 16, 0xFF243040));
        pvWrap.setClipToOutline(true);
        pvWrap.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(16));
            }
        });
        previewView = new ImageView(this);
        previewView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pvWrap.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        previewTexture = new TextureView(this);
        previewTexture.setOpaque(false);
        pvWrap.addView(previewTexture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        previewOffTip = new TextView(this);
        previewOffTip.setText("预览已关闭\n（省掉一路 MediaCodec，省电也省内存）");
        previewOffTip.setTextColor(0xFF7E8A98);
        previewOffTip.setTextSize(12);
        previewOffTip.setGravity(Gravity.CENTER);
        previewOffTip.setBackground(roundBg(0xFF0E1319, 0, 0));
        previewOffTip.setVisibility(View.GONE);
        pvWrap.addView(previewOffTip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 打字小胶囊：不点投屏里的键盘，直接在本机打字、把文本推进 CarWith 的输入框（不需要无障碍）
        pvInputChip = new TextView(this);
        pvInputChip.setText("⌨ 打字");
        pvInputChip.setTextSize(11);
        pvInputChip.setTextColor(0xFFCFE7FF);
        pvInputChip.setPadding(dp(9), dp(5), dp(9), dp(5));
        pvInputChip.setBackground(roundBg(0xCC16212E, 12, 0xFF3A4E63));
        pvInputChip.setVisibility(View.GONE);
        pvInputChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openTypeDialog(); }
        });
        FrameLayout.LayoutParams chipLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.gravity = Gravity.END | Gravity.BOTTOM;
        chipLp.rightMargin = dp(8);
        chipLp.bottomMargin = dp(8);
        // 8.28：胶囊已删除，不再挂到预览层

        TextView pvToneChip = new TextView(this);
        pvToneChip.setText("♪试听");
        pvToneChip.setTextSize(11);
        pvToneChip.setTextColor(0xFFCFE7FF);
        pvToneChip.setPadding(dp(9), dp(5), dp(9), dp(5));
        pvToneChip.setBackground(roundBg(0xCC16212E, 12, 0xFF3A4E63));
        pvToneChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                line("· 试听：往当前输出设备打 1.5 秒 440Hz（和设备/CarWith 无关）");
                line("· 试听时设备状态 " + MediaAudio.status());
                new Thread(new Runnable() { @Override public void run() { MediaAudio.playTestTone(1500); } }, "tone").start();
                ui.postDelayed(new Runnable() { @Override public void run() {
                    line("· 试听后设备状态 " + MediaAudio.status());
                } }, 1900);
            }
        });
        FrameLayout.LayoutParams toneLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toneLp.gravity = Gravity.END | Gravity.BOTTOM;
        toneLp.rightMargin = dp(160);
        toneLp.bottomMargin = dp(8);
        // 8.28：胶囊已删除，不再挂到预览层
        pvToneChipRef = pvToneChip;

        // 输出档位：自动 / 本机扬声器 / 蓝牙 —— 蓝牙耳机到底有没有出声，用这个当场切
        pvOutChip = new TextView(this);
        pvOutChip.setText("输出:" + MediaAudio.prefName());
        pvOutChip.setTextSize(11);
        pvOutChip.setTypeface(Typeface.DEFAULT_BOLD);
        pvOutChip.setTextColor(0xFFCFE7FF);
        pvOutChip.setPadding(dp(9), dp(5), dp(9), dp(5));
        pvOutChip.setBackground(roundBg(0xCC16212E, 12, 0xFF3A4E63));
        // 长按「输出」= 切音频模式：本机播(1) / 走通道(0)。导航没声时可用来对比。
        pvOutChip.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                FakeHu.AUDIO_MODE = FakeHu.AUDIO_MODE == 1 ? 0 : 1;
                line("· 音频模式切成 " + FakeHu.AUDIO_MODE + "（"
                        + (FakeHu.AUDIO_MODE == 1 ? "本机播：导航/VR 由手机出，但实测音乐可能整条没声" : "走通道：PCM 由本机 AudioTrack 放，音乐有声、导航播报可能没声") + "），重开投屏生效；下次启动仍回到 0");
                Toast.makeText(MainActivity.this, "音频模式 " + FakeHu.AUDIO_MODE + "，请重开投屏", Toast.LENGTH_SHORT).show();
                try { if (fakeHu != null) fakeHu.resendFeatureConfig(); } catch (Throwable ignored) { }
                return true;
            }
        });
        pvOutChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String n = MediaAudio.cyclePref();
                pvOutChip.setText("输出:" + n);
                line("· 音频输出档位 → " + n + "，实际路由=" + MediaAudio.routedNow());
            }
        });
        FrameLayout.LayoutParams outLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        outLp.gravity = Gravity.END | Gravity.BOTTOM;
        outLp.rightMargin = dp(224);
        outLp.bottomMargin = dp(8);
        // 8.28：胶囊已删除，不再挂到预览层

        pvSpaceChip = new TextView(this);
        pvSpaceChip.setText("坐标:" + SPACE_NAMES[touchSpace]);
        pvSpaceChip.setTextSize(11);
        pvSpaceChip.setTextColor(0xFFCFE7FF);
        pvSpaceChip.setPadding(dp(9), dp(5), dp(9), dp(5));
        pvSpaceChip.setBackground(roundBg(0xCC16212E, 12, 0xFF3A4E63));
        pvSpaceChip.setVisibility(View.GONE);
        pvSpaceChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                touchSpace = (touchSpace + 1) % SPACE_NAMES.length;
                pvSpaceChip.setText("坐标:" + SPACE_NAMES[touchSpace]);
                line("· 触控坐标空间 → " + SPACE_NAMES[touchSpace]
                        + "（屏幕 " + screenW() + "x" + screenH() + " / 画面 " + FakeHu.targetW + "x" + FakeHu.targetH + "）");
                if (!TouchBridgeService.ready()) {
                    line("  （无障碍没开：这一档只影响系统注入，CarLife 通道始终按画面坐标原样送，不受影响）");
                }
            }
        });
        FrameLayout.LayoutParams spaceLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spaceLp.gravity = Gravity.END | Gravity.BOTTOM;
        spaceLp.rightMargin = dp(288);
        spaceLp.bottomMargin = dp(8);
        // 8.28：胶囊已删除，不再挂到预览层

        pvTapChip = new TextView(this);
        pvTapChip.setText("触摸:正常");
        pvTapChip.setTextSize(11);
        pvTapChip.setTypeface(Typeface.DEFAULT_BOLD);
        pvTapChip.setTextColor(0xFFCFE7FF);
        pvTapChip.setPadding(dp(9), dp(5), dp(9), dp(5));
        pvTapChip.setBackground(roundBg(0xCC16212E, 12, 0xFF3A4E63));
        pvTapChip.setVisibility(View.GONE);
        pvTapChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cycleTouchMode(); }
        });
        FrameLayout.LayoutParams tapLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tapLp.gravity = Gravity.END | Gravity.BOTTOM;
        tapLp.rightMargin = dp(96);
        tapLp.bottomMargin = dp(8);
        // 8.28：胶囊已删除，不再挂到预览层

        pvModeBadge = new TextView(this);
        pvModeBadge.setText("· 只发按下 ·");
        pvModeBadge.setTextColor(0xFFFFD60A);
        pvModeBadge.setTextSize(10);
        pvModeBadge.setTypeface(Typeface.DEFAULT_BOLD);
        pvModeBadge.setPadding(dp(6), dp(3), dp(6), dp(3));
        pvModeBadge.setBackground(roundBg(0xB3000000, 8, 0xFFFFD60A));
        pvModeBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.leftMargin = dp(6);
        badgeLp.topMargin = dp(6);
        pvWrap.addView(pvModeBadge, badgeLp);

        pvDot = new View(this);
        android.graphics.drawable.GradientDrawable dotBg = new android.graphics.drawable.GradientDrawable();
        dotBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        dotBg.setColor(0x00000000);
        dotBg.setStroke(dp(2), 0xFFFF3B30);
        pvDot.setBackground(dotBg);
        pvDot.setVisibility(View.INVISIBLE);
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dp(14), dp(14));
        pvWrap.addView(pvDot, dotLp);
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pvLp.topMargin = dp(6);
        pvLp.bottomMargin = dp(6);
        // 8.134：右上角「校准」小胶囊。触控偏一点的车/机型，用两根比例 + 两根偏移调准，存本机长期生效。
        TextView pvCalChip = new TextView(this);
        pvCalChip.setText("校准");
        pvCalChip.setTextSize(10);
        pvCalChip.setTextColor(0xFFCFE7FF);
        pvCalChip.setPadding(dp(8), dp(4), dp(8), dp(4));
        pvCalChip.setBackground(roundBg(0xCC16212E, 10, 0xFF3A4E63));
        pvCalChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openTouchCalDialog(); }
        });
        FrameLayout.LayoutParams calLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        calLp.gravity = Gravity.TOP | Gravity.END;
        calLp.topMargin = dp(6);
        calLp.rightMargin = dp(6);
        pvWrap.addView(pvCalChip, calLp);

        // 预览即车机屏：手指在预览上滑动 = 给车机发触控（仪表本身没有触屏）
        pvWrap.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (fakeHu == null || !fakeHu.isRunning()) return false;
                // 8.81：只在按下那一刻同步预览比例。原来每个 MOVE 都调一次，setRatio 会 requestLayout，
                // 布局在主线程重排的瞬间 Android 会把后续 MOVE 变成 CANCEL —— 用户手感就是"滑不动"。
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) syncPreviewRatio();
                int[] pt = FakeHu.mapToVideo(e.getX(), e.getY(),
                        v.getWidth(), v.getHeight(), touchW(), touchH());
                applyCal(pt);
                // 无障碍已开启 → 走系统级注入（能打进系统输入法窗口，键盘字母才点得动）；
                // 没开 → 退回老路（CarLife 触控通道，只能打进 CarWith 自己的窗口）。
                if (TouchBridgeService.ready()) {
                    float[] scr = mapToScreen(pt[0], pt[1]);
                    float sx = scr[0], sy = scr[1];
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            // 输入法窗口在真实窗口层里 → 直接点它的按键节点（比手势注入可靠，不会被 cancelled）
                            if (TouchBridgeService.clickIme(sx, sy)) return true;
                            if (System.currentTimeMillis() - lastImeMissAt > 3000) {
                                lastImeMissAt = System.currentTimeMillis();
                                line("· 键盘直点未命中（输入法窗口=" + (TouchBridgeService.imeSeen() ? "在" : "不在")
                                        + "）→ 这一次走手势/CarLife，点击会落到 CarWith 自己那层");
                            }
                            TouchBridgeService.down(sx, sy);
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            TouchBridgeService.move(sx, sy);
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            TouchBridgeService.up(sx, sy);
                            if (!TouchBridgeService.lastOk()) {
                                // 系统注入被拒（MIUI 常见）→ 这一下退回 CarLife 触控通道，保证还能点
                                final int lx = pt[0], ly = pt[1];
                                fakeHu.sendTouch(FakeHu.TOUCH_DOWN, lx, ly);
                                ui.postDelayed(new Runnable() { @Override public void run() {
                                    fakeHu.sendTouch(FakeHu.TOUCH_UP, lx, ly);
                                } }, 130);
                            }
                            if (System.currentTimeMillis() - lastTouchLogAt > 3000) {
                                lastTouchLogAt = System.currentTimeMillis();
                                line("注入屏幕 (" + (int) sx + "," + (int) sy + ") ← 画面 (" + pt[0] + "," + pt[1]
                                        + ")  屏 " + screenW() + "x" + screenH()
                                        + (TouchBridgeService.lastOk() ? " 已送达"
                                        : (" 被拒绝(返回=" + TouchBridgeService.lastDispatchReturn
                                            + (TouchBridgeService.lastDispatchError == null ? "" : " " + TouchBridgeService.lastDispatchError) + ")")));
                            }
                            return true;
                    }
                    return false;
                }
                markTouch(pt[0], pt[1]);
                long nowMs = System.currentTimeMillis();
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        // 先不发：若是"长按切模式"，发了 DOWN 会漏一个按下到画面里，把键盘点掉
                        touchDownAt = nowMs;
                        dragging = false;
                        dragFromX = pt[0];
                        dragFromY = pt[1];
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        // 位移超 14px 才算拖动：这时补发 DOWN(起点)，之后每 20ms 一帧带真实起点的 MOVE
                        if (!dragging && (Math.abs(pt[0] - dragFromX) > 8 || Math.abs(pt[1] - dragFromY) > 8)) {
                            dragging = true;
                            dragLastSendAt = nowMs;
                            fakeHu.sendTouch(FakeHu.TOUCH_DOWN, cx((int) dragFromX), cy((int) dragFromY));
                            dragMoveCount = 0;
                            line("· 开始拖动 起点(" + (int) dragFromX + "," + (int) dragFromY + ")");
                        }
                        if (dragging) {
                            if (nowMs - dragLastSendAt >= 20) {
                                dragLastSendAt = nowMs;
                                // 8.81：中间帧改用和点击完全同一套 2 字段 MOVE 包（field1=x field2=y）。
                                // 原来走的是带 (fromX,fromY) 4 字段的 sendDragMove，CarWith 收到后并不当成滑动。
                                fakeHu.sendTouch(FakeHu.TOUCH_MOVE, cx(pt[0]), cy(pt[1]));
                                if (dragMoveCount < 3 || dragMoveCount % 20 == 0) {
                                    line("· 拖动中 #" + dragMoveCount + " (" + cx(pt[0]) + "," + cy(pt[1]) + ")");
                                }
                                dragMoveCount++;
                            }
                            return true;
                        }
                        fakeHu.sendTouch(FakeHu.TOUCH_MOVE, pt[0], pt[1]);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        // 拖动收尾：发最后一帧 MOVE + UP(终点)，然后不再走"点击"逻辑，否则会多点一下
                        if (dragging) {
                            dragging = false;
                            fakeHu.sendTouch(FakeHu.TOUCH_MOVE, cx(pt[0]), cy(pt[1]));
                            fakeHu.sendTouch(FakeHu.TOUCH_UP, cx(pt[0]), cy(pt[1]));
                            line("· 拖动结束 终点(" + pt[0] + "," + pt[1] + ") 中间移动 " + dragMoveCount + " 帧"
                                    + (e.getActionMasked() == MotionEvent.ACTION_CANCEL ? "（被系统 CANCEL 收尾）" : ""));
                            return true;
                        }
                        // 长按 1.5 秒 = 切换"只发按下"模式：用来判断键盘是被"抬指"收起的，还是根本没收到我们
                        if (nowMs - touchDownAt > 1500) {
                            cycleTouchMode();
                            return true;
                        }
                        // 坐标空间：画面=1024x608（CarWith 发过来的视频坐标）；屏幕=手机真实分辨率
                        final int ux = cx(pt[0]);
                        final int uy = cy(pt[1]);
                        final FakeHu fh = fakeHu;
                        if (fh == null) return true;
                        if (System.currentTimeMillis() - lastTouchLogAt > 1000) {
                            lastTouchLogAt = System.currentTimeMillis();
                            line("· 触控(CarLife通道) 点 画面(" + ux + "," + uy + ") 屏 "
                                    + v.getWidth() + "x" + v.getHeight() + " → " + touchW() + "x" + touchH()
                                    + (H264Preview.LAST_W > 0 ? "（空间=SPS实测）" : "（空间=仪表声明·SPS未取到）")
                                    + "  [" + TOUCH_NAMES[touchMode] + " / CarLife画面坐标·不缩放]");
                        }
                        fh.sendTouch(FakeHu.TOUCH_DOWN, ux, uy);
                        if (touchMode == 3) { line("· 仅按下：没发抬起（画面 " + ux + "," + uy + "）"); return true; }
                        if (touchMode == 1) {
                            ui.postDelayed(new Runnable() { @Override public void run() {
                                if (fakeHu != null) fakeHu.sendTouch(FakeHu.TOUCH_UP, ux, uy);
                            } }, 8);
                        } else if (touchMode == 2) {
                            ui.postDelayed(new Runnable() { @Override public void run() {
                                if (fakeHu != null) fakeHu.sendTouch(FakeHu.TOUCH_UP, ux, uy);
                            } }, 150);
                        } else {
                            ui.postDelayed(new Runnable() { @Override public void run() {
                                if (fakeHu != null) fakeHu.sendTouch(FakeHu.TOUCH_MOVE, ux, uy);
                            } }, 40);
                            ui.postDelayed(new Runnable() { @Override public void run() {
                                if (fakeHu != null) fakeHu.sendTouch(FakeHu.TOUCH_UP, ux, uy);
                            } }, 90);
                        }
                        return true;
                }
                return false;
            }
        });

        base.addView(pvWrap, pvLp);
        pvWrapBox.setVisibility(View.VISIBLE);   // 本机回环预览框（假车机取帧画面）

        // ── 功能胶囊挪到预览框外：一行五个，宽度均分，预览框里只留落点圈 ──
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams chipRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipRowLp.bottomMargin = dp(6);
        base.addView(chipRow, chipRowLp);
        chipRow.setVisibility(View.GONE);      // 测试版隐藏推流参数胶囊行

        // ── 8.67：预览框下面那排按钮全部收进设置页，这里只留一个入口 ──
        Button settingsEntry = new Button(this);
        settingsEntry.setAllCaps(false);
        settingsEntry.setText("⚙ 设置 · 按钮 / 车型 / 车机互联");
        settingsEntry.setTextSize(12);
        settingsEntry.setTextColor(0xFFCFE7FF);
        settingsEntry.setGravity(Gravity.CENTER);
        settingsEntry.setPadding(0, 0, 0, 0);
        settingsEntry.setMinHeight(0);
        settingsEntry.setMinimumHeight(0);
        settingsEntry.setBackground(roundBg(0xFF16212E, 10, 0xFF2E3D4C));
        settingsEntry.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openSettings(); }
        });
        LinearLayout.LayoutParams seLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
        seLp.bottomMargin = dp(6);
        base.addView(settingsEntry, seLp);
        if (pvInputChip != null && pvInputChip.getParent() != null)
            ((ViewGroup) pvInputChip.getParent()).removeView(pvInputChip);
        if (pvTapChip != null && pvTapChip.getParent() != null)
            ((ViewGroup) pvTapChip.getParent()).removeView(pvTapChip);
        if (pvToneChipRef != null && pvToneChipRef.getParent() != null)
            ((ViewGroup) pvToneChipRef.getParent()).removeView(pvToneChipRef);
        if (pvOutChip != null && pvOutChip.getParent() != null)
            ((ViewGroup) pvOutChip.getParent()).removeView(pvOutChip);
        if (pvSpaceChip != null && pvSpaceChip.getParent() != null)
            ((ViewGroup) pvSpaceChip.getParent()).removeView(pvSpaceChip);
        // 8.53：panel 早已不挂到界面上（见文件末尾那段注释），8.52 塞在 panel 里的切换按钮根本看不见。
        // 所以挪到主屏这条空胶囊带里——就在预览框下面、日志上面，一抬手就能按。
        try { silentHalfMode = getSharedPreferences("rig", MODE_PRIVATE).getBoolean("silentHalf", true); } catch (Throwable ignored) { }
        try { p2pForce = getSharedPreferences("rig", MODE_PRIVATE).getBoolean("p2pForce", false); } catch (Throwable ignored) { }
        FakeHu.loadAudioMode(this);
        silentModeBtn = new Button(this);
        silentModeBtn.setAllCaps(false);
        silentModeBtn.setTextSize(11.5f);
        silentModeBtn.setPadding(0, 0, 0, 0);
        silentModeBtn.setMinHeight(0);
        silentModeBtn.setMinimumHeight(0);
        silentModeBtn.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
        refreshSilentBtn();
        silentModeBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            silentHalfMode = !silentHalfMode;
            try { getSharedPreferences("rig", MODE_PRIVATE).edit().putBoolean("silentHalf", silentHalfMode).apply(); } catch (Throwable ignored) { }
            refreshSilentBtn();
            line("· 静默恢复方式已切到「" + (silentHalfMode ? "半重连" : "全量重连") + "」"
                    + (silentHalfMode ? "（只卸仪表侧会话，CarWith 取流不动）" : "（停掉取流整段重来）"));
        } });
        chipRow.addView(silentModeBtn, new LinearLayout.LayoutParams(0, dp(34), 1f));

        // 8.56：缓冲深度——15 跟手 / 30 折中 / 60 / 90 最稳
        try { bufDepth = getSharedPreferences("rig", MODE_PRIVATE).getInt("bufDepth", -1); } catch (Throwable ignored) { }
        applyBufDepth();
        bufDepthBtn = new Button(this);
        bufDepthBtn.setAllCaps(false);
        bufDepthBtn.setTextSize(11.5f);
        bufDepthBtn.setPadding(0, 0, 0, 0);
        bufDepthBtn.setMinHeight(0);
        bufDepthBtn.setMinimumHeight(0);
        bufDepthBtn.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
        refreshBufBtn();
        bufDepthBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            // -1 表示自动；之后按 8/15/25/40/60/90 手动档循环
            if (bufDepth < 0) bufDepth = 8;
            else if (bufDepth == 8) bufDepth = 15;
            else if (bufDepth == 15) bufDepth = 25;
            else if (bufDepth == 25) bufDepth = 40;
            else if (bufDepth == 40) bufDepth = 60;
            else if (bufDepth == 60) bufDepth = 90;
            else bufDepth = -1;
            applyBufDepth();
            try { getSharedPreferences("rig", MODE_PRIVATE).edit().putInt("bufDepth", bufDepth).apply(); } catch (Throwable ignored) { }
            refreshBufBtn();
            if (bufDepth < 0) line("· 缓冲深度 → 自动：平时 10 帧（≈330ms），仪表停顿就临时加深，5 秒平稳后再收回");
            else line("· 缓冲深度 → " + bufDepth + " 帧（约 " + (bufDepth * 1000 / 30) + "ms）——立刻生效，不用重开投屏");
        } });
        LinearLayout.LayoutParams bdLp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        bdLp.leftMargin = dp(5);
        chipRow.addView(bufDepthBtn, bdLp);

        // 8.53：推流方式切换——透传 / 转码（就是 CarWithin 那种全程解码重编）
        try { txStreamMode = getSharedPreferences("rig", MODE_PRIVATE).getBoolean("txMode", false); } catch (Throwable ignored) { }
        Rig.txMode = txStreamMode;
        txModeBtn = new Button(this);
        txModeBtn.setAllCaps(false);
        txModeBtn.setTextSize(11.5f);
        txModeBtn.setPadding(0, 0, 0, 0);
        txModeBtn.setMinHeight(0);
        txModeBtn.setMinimumHeight(0);
        txModeBtn.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
        refreshTxBtn();
        txModeBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            txStreamMode = !txStreamMode;
            Rig.txMode = txStreamMode;
            try { getSharedPreferences("rig", MODE_PRIVATE).edit().putBoolean("txMode", txStreamMode).apply(); } catch (Throwable ignored) { }
            refreshTxBtn();
            line("· 推流方式已切到「" + (txStreamMode ? "转码" : "透传") + "」"
                    + (txStreamMode ? "（解码进 Surface 再重编，GOP/帧率自己说了算）" : "（CarWith 帧原样转发）")
                    + "——下一次「开始投屏」生效");
        } });
        LinearLayout.LayoutParams txLp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        txLp.leftMargin = dp(5);
        chipRow.addView(txModeBtn, txLp);

        // 8.141：P2P 优先开关——自己确认过这台车能走 Wi‑Fi Direct 就打开，别让程序自动退去连热点。
        p2pForceBtn = new Button(this);
        p2pForceBtn.setAllCaps(false);
        p2pForceBtn.setTextSize(11.5f);
        p2pForceBtn.setPadding(0, 0, 0, 0);
        p2pForceBtn.setMinHeight(0);
        p2pForceBtn.setMinimumHeight(0);
        p2pForceBtn.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
        refreshP2pBtn();
        p2pForceBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            p2pForce = !p2pForce;
            try { getSharedPreferences("rig", MODE_PRIVATE).edit().putBoolean("p2pForce", p2pForce).apply(); } catch (Throwable ignored) { }
            refreshP2pBtn();
            line("· P2P 优先已" + (p2pForce ? "打开" : "关闭") + (p2pForce
                    ? "：只走 Wi‑Fi Direct 组网，扫描失败也不会自动退去连仪表热点（最多连着重扫 3 轮）"
                    : "：恢复老行为，P2P 走不通就退一步连仪表热点"));
        } });
        // 8.142：胶囊条只有三格，P2P 开关这里不挂，改放设置页（见下面 btnBox 里的 adoptIntoBox）

        // 8.28：打字 / 试听 / 输出 / 坐标 / 触摸 五个胶囊全部删除，底部胶囊条不再放它们
        TextView[] chips = { };
        for (TextView c : chips) {
            if (c == null) continue;
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(34), 1f);
            clp.rightMargin = dp(4);
            c.setGravity(Gravity.CENTER);
            c.setPadding(0, 0, 0, 0);
            c.setTextSize(11);
            c.setSingleLine(true);
            c.setVisibility(View.VISIBLE);
            chipRow.addView(c, clp);
        }

        // ── 主屏底部常显日志：不用点进菜单也能看到跑成什么样 ──
        logView = new TextView(this);
        logView.setTextColor(Color.parseColor("#D7DEE8"));
        logView.setTextSize(12);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(false);   // 可选中会多一遍排版并长按弹菜单，日志区更爱跳
        logView.setPadding(dp(10), dp(8), dp(10), dp(8));
        logView.setBackground(roundBg(0xFF121A23, 16, 0xFF22303D));
        ScrollView mainLogScroll = new ScrollView(this);
        mainLogScroll.addView(logView);
        LinearLayout.LayoutParams mlsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        mlsLp.topMargin = dp(4);
        base.addView(mainLogScroll, mlsLp);

        // ── 底部操作区：两排六列，按使用频次从高到低排，整屏不用滑 ──
        // 两排按钮。常用两个（开始/停止）给更大权重和字号；最下一排整体抬高，
        // 让整套按钮离屏幕底边约 2cm，手机支架上的手指够得到。
        // 8.29：删掉「直连投屏」和「探测」——直连已经并进「开始投屏」的自动链，探测是早期摸底用的老路径
        int[] r1Ico = {IconBtn.PREVIEW, IconBtn.SCAN};
        String[] r1Txt = {"预览", "扫描"};
        float[] r1W = {1f, 1f};
        View.OnClickListener[] r1Act = {
                new View.OnClickListener() { @Override public void onClick(View v) { togglePreview(); } },
                new View.OnClickListener() { @Override public void onClick(View v) { scanQr(); } }
        };
        // 测试版主页按钮：诱骗假车机、导出日志、检查更新（GitHub）
        int[] r2Ico = {IconBtn.LINK, IconBtn.FILE, IconBtn.LOOP};
        String[] r2Txt = {"假车机", "导出", "更新"};
        View.OnClickListener[] r2Act = {
                new View.OnClickListener() { @Override public void onClick(View v) { doFakeHu(); } },
                new View.OnClickListener() { @Override public void onClick(View v) { exportLog(); } },
                new View.OnClickListener() { @Override public void onClick(View v) { doUpdate(); } }
        };

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        for (int c = 0; c < r1Ico.length; c++) {
            IconBtn b = new IconBtn(this, r1Ico[c], r1Txt[c], 22, 9f);
            if (c == 0) { previewBtn = b; b.setActive(previewOn); }

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(56), r1W[c]);
            if (c > 0) lp.leftMargin = dp(5);
            row1.addView(b, lp);
            b.setOnClickListener(r1Act[c]);
        }
        row1.setVisibility(View.VISIBLE);   // 预览 / 扫描按钮行
        LinearLayout.LayoutParams r1lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r1lp.topMargin = dp(4);
        base.addView(row1, r1lp);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        for (int c = 0; c < r2Ico.length; c++) {
            IconBtn b = new IconBtn(this, r2Ico[c], r2Txt[c], 17, 8.5f);
            if (c == 2) updateBtn = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), 1f);
            if (c > 0) lp.leftMargin = dp(5);
            row2.addView(b, lp);
            b.setOnClickListener(r2Act[c]);
        }
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = dp(4);
        r2lp.bottomMargin = dp(6);
        base.addView(row2, r2lp);

        // ── 底部主按钮：占掉原来那条 2cm 空带，做大做满，支架挡一点也按得到 ──
        LinearLayout.LayoutParams hbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(62));
        hbLp.topMargin = dp(10);
        base.addView(heroBtn, hbLp);

        // ── 二级菜单：全屏覆盖层，默认隐藏 ──
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(pad, pad, pad, pad);
        panel.setBackgroundColor(Color.parseColor("#101216"));

        LinearLayout panelHead = new LinearLayout(this);
        panelHead.setOrientation(LinearLayout.HORIZONTAL);
        panelHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView panelTitle = new TextView(this);
        panelTitle.setText("设置 / 诊断");
        panelTitle.setTextColor(Color.WHITE);
        panelTitle.setTextSize(15);
        panelTitle.setTypeface(Typeface.DEFAULT_BOLD);
        panelHead.addView(panelTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button closeBtn = new Button(this);
        closeBtn.setText("返回");
        closeBtn.setAllCaps(false);
        closeBtn.setTextSize(11);
        closeBtn.setPadding(0, 0, 0, 0);
        closeBtn.setMinHeight(0);
        closeBtn.setMinimumHeight(0);
        panelHead.addView(closeBtn, new LinearLayout.LayoutParams(dp(56), dp(28)));
        panel.addView(panelHead);

        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#9AA4B2"));
        statusView.setTextSize(12);
        statusView.setPadding(0, dp(10), 0, dp(4));
        panel.addView(statusView);

        infoView = new TextView(this);
        infoView.setText(dashInfoText(Proto.DASH_SSID, Proto.DASH_PWD,
                Proto.DASH_MODEL_ID, Proto.DASH_SN, Proto.DASH_UUID));
        infoView.setTextColor(Color.parseColor("#7FD1AE"));
        infoView.setTextSize(12);
        infoView.setTypeface(Typeface.MONOSPACE);
        infoView.setBackgroundColor(Color.parseColor("#14181D"));
        infoView.setPadding(dp(8), dp(8), dp(8), dp(8));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ivLp.topMargin = dp(6);
        panel.addView(infoView, ivLp);

        LinearLayout ipRow = new LinearLayout(this);
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        ipRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView ipLabel = new TextView(this);
        ipLabel.setText("仪表 IP ");
        ipLabel.setTextColor(Color.parseColor("#C7D0DB"));
        ipLabel.setTextSize(14);
        ipRow.addView(ipLabel);
        ipField = new EditText(this);
        ipField.setHint("192.168.49.1");
        ipField.setTextColor(Color.WHITE);
        ipField.setHintTextColor(Color.parseColor("#5A6472"));
        ipField.setTextSize(14);
        ipField.setInputType(InputType.TYPE_CLASS_TEXT);
        ipField.setSingleLine(true);
        ipField.setBackgroundColor(Color.parseColor("#1B2430"));
        ipField.setPadding(dp(8), dp(6), dp(8), dp(6));
        ipRow.addView(ipField, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(ipRow);

        // ── 8.63 车型：自动按本机网段认；也可手动钉死（25 款=192.168.0.1，老款=192.168.13.1）──
        LinearLayout genRow = new LinearLayout(this);
        genRow.setOrientation(LinearLayout.HORIZONTAL);
        genRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView genLabel = new TextView(this);
        genLabel.setText("车型 ");
        genLabel.setTextColor(Color.parseColor("#C7D0DB"));
        genLabel.setTextSize(14);
        genRow.addView(genLabel);
        genChips = new TextView[GEN_NAMES.length];
        for (int i = 0; i < GEN_NAMES.length; i++) {
            final int idx = i;
            TextView c = new TextView(this);
            c.setText(GEN_NAMES[i]);
            c.setTextSize(12);
            c.setPadding(dp(12), dp(6), dp(12), dp(6));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(8);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dashGen = idx;
                    saveDashPrefs();
                    refreshGenChips();
                    String gw = genGateway();
                    if (gw != null) {
                        foundHost = gw;
                        p2pReady = false;
                        if (ipField != null) ipField.setText(gw);
                        line("· 车型切到「" + GEN_NAMES[idx] + "」，仪表地址钉为 " + gw);
                    } else {
                        line("· 车型切到「自动」，按本机网段认仪表（25 款 192.168.0.x / 老款 192.168.13.x）");
                    }
                }
            });
            genChips[i] = c;
            genRow.addView(c, clp);
        }
        panel.addView(genRow);
        refreshGenChips();

        // ── 8.67 按钮设置：预览框下面那排按钮（静默恢复 / 缓冲 / 推流）全部收进这里 ──
        panel.addView(panelSectionTitle("按钮设置"));
        LinearLayout btnBox = new LinearLayout(this);
        btnBox.setOrientation(LinearLayout.VERTICAL);
        adoptIntoBox(silentModeBtn, btnBox);
        adoptIntoBox(bufDepthBtn, btnBox);
        adoptIntoBox(txModeBtn, btnBox);
        adoptIntoBox(p2pForceBtn, btnBox);   // 8.142：P2P 自动/强制 从主屏挪进设置

        // ── 8.78 声音输出：这几台车的仪表没有喇叭，声音必须留在手机（扬声器/有线/蓝牙耳机） ──
        final Button audioBtn = new Button(this);
        audioBtn.setAllCaps(false);
        audioBtn.setTextSize(13);
        audioBtn.setGravity(Gravity.CENTER);
        audioBtn.setTextColor(0xFFCFE7FF);
        audioBtn.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
        refreshAudioBtn(audioBtn);
        audioBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int m = FakeHu.AUDIO_MODE == 1 ? 0 : 1;
                FakeHu.saveAudioMode(MainActivity.this, m);
                refreshAudioBtn(audioBtn);
                line("· 声音输出 → " + FakeHu.audioModeDesc() + "（已存盘，" + (fakeHu != null ? "已重发配置，本轮生效" : "下次开投屏生效") + "）");
                if (fakeHu != null) fakeHu.resendFeatureConfig();
            }
        });
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        aLp.topMargin = dp(6);
        btnBox.addView(audioBtn, aLp);


        // 8.93：按钮从「假车机（单机取流）」改成「诱骗车机连接」——
        // 上面选哪一家手机端车机，我们就只诱骗那一家（不再固定先试小米 CarWith）。
        FakeHu.SOURCE = FakeHu.loadSource(MainActivity.this);
        panel.addView(panelSectionTitle("诱骗目标（手机端车机）"));
        final TextView srcTip = new TextView(this);
        srcTip.setTextColor(Color.parseColor("#9AA4B2"));
        srcTip.setTextSize(11.5f);
        srcTip.setText("当前：" + FakeHu.sourceName(FakeHu.SOURCE));
        srcTip.setPadding(0, dp(2), 0, dp(6));
        panel.addView(srcTip);

        final LinearLayout srcRow = new LinearLayout(this);
        srcRow.setOrientation(LinearLayout.HORIZONTAL);
        final java.util.List<Button> srcChips = new java.util.ArrayList<Button>();
        // 8.101：加到荣耀后按钮变 6 个，横排放不下就改成可横向滚动
        android.widget.HorizontalScrollView srcScroll = new android.widget.HorizontalScrollView(this);
        srcScroll.setHorizontalScrollBarEnabled(false);
        srcScroll.addView(srcRow);
        for (int i = 0; i <= FakeHu.SRC_LAST; i++) {
            final int idx = i;
            Button chip = new Button(this);
            chip.setAllCaps(false);
            chip.setText(FakeHu.sourceName(i));
            chip.setTextSize(11);
            chip.setTextColor(0xFFCFE7FF);
            chip.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
            chip.setPadding(dp(4), 0, dp(4), 0);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    FakeHu.saveSource(MainActivity.this, idx);
                    srcTip.setText("当前：" + FakeHu.sourceName(idx));
                    for (int k = 0; k < srcChips.size(); k++) {
                        srcChips.get(k).setBackground(roundBg(
                                k == idx ? 0xFF1D3B57 : 0xFF1B2430, 10,
                                k == idx ? 0xFF3C7FB0 : 0xFF2E3D4C));
                    }
                    line("· 诱骗目标改为 " + FakeHu.sourceName(idx) + "，下次点按钮只拉它");
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
            clp.rightMargin = dp(3);
            srcRow.addView(chip, clp);
            if (i == FakeHu.SOURCE) {
                chip.setBackground(roundBg(0xFF1D3B57, 10, 0xFF3C7FB0));
            }
            srcChips.add(chip);
        }
        panel.addView(srcScroll);

        // 8.95：把"这台手机到底装了什么车机客户端"直接摆出来，省得点半天没反应
        final TextView instTip = new TextView(this);
        String haveClients = FakeHu.detectClients(this);
        instTip.setText(haveClients.isEmpty()
                ? "本机已装车机：无 —— 诱骗必然拉不起来，先装一个（推荐百度 CarLife+）"
                : "本机已装车机：" + haveClients);
        instTip.setTextColor(haveClients.isEmpty() ? Color.parseColor("#E0A030") : Color.parseColor("#7FB98A"));
        instTip.setTextSize(11.5f);
        instTip.setPadding(0, dp(4), 0, 0);
        panel.addView(instTip);

        final Button fakeHuBtn = new Button(this);
        fakeHuBtn.setAllCaps(false);
        fakeHuBtn.setText("诱骗车机连接（目标：" + FakeHu.sourceName(FakeHu.SOURCE) + "）");
        fakeHuBtn.setTextSize(13);
        fakeHuBtn.setGravity(Gravity.CENTER);
        fakeHuBtn.setTextColor(0xFFCFE7FF);
        fakeHuBtn.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
        fakeHuBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (fakeHu != null && fakeHu.isRunning()) {
                    line("· 诱骗已在跑（目标 " + FakeHu.sourceName(FakeHu.SOURCE) + "，取流 "
                            + fakeHu.getVideoBytes() + "B / " + fakeHu.getVideoFrames() + " 帧）");
                    setRun("诱骗已在跑", C_OK);
                    return;
                }
                fakeHuBtn.setText("诱骗车机连接（目标：" + FakeHu.sourceName(FakeHu.SOURCE) + "）");
                doFakeHu();
                setRun("诱骗启动中 · " + FakeHu.sourceName(FakeHu.SOURCE), C_RUN);
            }
        });
        LinearLayout.LayoutParams fhLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        fhLp.topMargin = dp(6);
        btnBox.addView(fakeHuBtn, fhLp);

        panel.addView(btnBox);
        if (chipRow != null) chipRow.setVisibility(View.GONE);

        // ── 8.67 车机互联：厂商拉起（测试版收进主页「自动识别拉起」，面板旧入口隐藏） ──
        panel.addView(panelSectionTitle("车机互联（ICCOA）"));
        vendorState = new TextView(this);
        vendorState.setTextColor(Color.parseColor("#9AA4B2"));
        vendorState.setTextSize(11.5f);
        vendorState.setPadding(0, dp(2), 0, dp(4));
        vendorState.setVisibility(View.VISIBLE);
        panel.addView(vendorState);
        vendorRow = new LinearLayout(this);
        vendorRow.setOrientation(LinearLayout.HORIZONTAL);
        vendorRow.setVisibility(View.VISIBLE);
        panel.addView(vendorRow);
        buildVendorChips();

        // 8.140 实验：拉起厂商组件后，以「车机」身份连本机 CarLife 的 7 个端口，看能不能把服务叫醒。
        final TextView localHuBtn = new TextView(this);
        localHuBtn.setText("厂商车联拉起矩阵（不接仪表）");
        localHuBtn.setTextSize(13);
        localHuBtn.setGravity(Gravity.CENTER);
        localHuBtn.setTextColor(0xFFCFE7FF);
        localHuBtn.setBackground(roundBg(0xFF1B2430, 10, 0xFF2E3D4C));
        localHuBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doVendorLaunchTest(); }
        });
        localHuBtn.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams lhLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        lhLp.topMargin = dp(6);
        panel.addView(localHuBtn, lhLp);

        // 8.68：这里原来还有一个「检查更新」，和主界面 row2 的「更新」重复（同一个 doUpdate）。
        // 只保留主界面那一个，这里剩 NAS 设置。
        panel.addView(iconRow(new int[]{IconBtn.GEAR},
                new String[]{"NAS 设置"},
                new View.OnClickListener[]{
                        new View.OnClickListener() { @Override public void onClick(View v) { nasSettings(); } }
                }));

        lastView = new TextView(this);
        lastView.setText("上次操作结果会显示在这里");
        lastView.setTextColor(Color.parseColor("#9AA4B2"));
        lastView.setTextSize(12);
        lastView.setTypeface(Typeface.DEFAULT_BOLD);
        lastView.setBackgroundColor(Color.parseColor("#1B2430"));
        lastView.setPadding(dp(8), dp(6), dp(8), dp(6));
        LinearLayout.LayoutParams lvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lvLp.topMargin = dp(6);
        panel.addView(lastView, lvLp);

        ScrollView panelScroll = new ScrollView(this);
        panelScroll.setBackgroundColor(Color.parseColor("#101216"));
        panelScroll.addView(panel);
        panelScroll.setVisibility(View.GONE);
        // 8.67：以前这段根本不挂到 page 上，所以设置页永远打不开（车型胶囊也就没人见过）。
        // 现在挂成全屏覆盖层，由主界面「⚙ 设置」打开。
        page.addView(panelScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        panelOverlay = panelScroll;
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { panelScroll.setVisibility(View.GONE); refreshGenChips(); }
        });

        return page;
    }

    /** 8.78：声音输出按钮文案。 */
    private void refreshAudioBtn(Button b) {
        if (b == null) return;
        b.setText(FakeHu.AUDIO_MODE == 0
                ? "声音：手机播放（扬声器/有线/蓝牙耳机）"
                : "声音：交给车机（实测会全哑，别选）");
    }

    /** 每秒刷新“本轮体检”一行：告诉用户什么时候可以点下一个变体。 */
    private void updateRound() {
        updateWifiChip();
        updateDashChip();
        updateDashChip();
        if (readyView == null) return;
        long start = Rig.roundStartAt;
        if (start == 0) {
            readyView.setText("状态：还没开始，点“开始投屏”");
            readyView.setTextColor(0xFF9AA4B2);
            readyView.setBackgroundColor(0xFF1B2430);
            if (nextVarBtn != null) { nextVarBtn.setText("变体+1"); nextVarBtn.setBackground(nextVarBtnBg); }
            return;
        }
        int secs = (int) ((System.currentTimeMillis() - start) / 1000);
        String head = "第" + Rig.roundNo + "轮 · " + Rig.variantName(Rig.variant);
        if (Rig.roundSuccess) {
            readyView.setText("★ " + head + "：有反应了（MIRROR_START / 0x40000）已跑 " + secs
                    + "s → 先别换，等它连 10710/10711");
            readyView.setTextColor(0xFFFFC04D);
            readyView.setBackgroundColor(0xFF2A2415);
            if (nextVarBtn != null) { nextVarBtn.setText("变体+1"); nextVarBtn.setBackground(nextVarBtnBg); }
        } else if (Rig.roundAuthFails > 0) {
            readyView.setText("✔ " + head + " 已判死：AUTH_FAIL×" + Rig.roundAuthFails + "（" + secs
                    + "s）→ 可以点“变体+1”，再点“换一轮”");
            readyView.setTextColor(0xFF57C88A);
            readyView.setBackgroundColor(0xFF14301F);
            if (nextVarBtn != null) { nextVarBtn.setText("变体+1 ▶"); nextVarBtn.setBackgroundColor(0xFF57C88A); }
        } else if (Rig.roundSessions >= 3) {
            readyView.setText("✔ " + head + " 已重连 " + Rig.roundSessions + " 次、每次只握手不说话（" + secs
                    + "s）→ 判死，点“变体+1”，再点“换一轮”");
            readyView.setTextColor(0xFF57C88A);
            readyView.setBackgroundColor(0xFF14301F);
            if (nextVarBtn != null) { nextVarBtn.setText("变体+1 ▶"); nextVarBtn.setBackgroundColor(0xFF57C88A); }
        } else if (secs >= 40) {
            readyView.setText("✔ " + head + " 跑满 " + secs + "s 无成功迹象 → 可以点“变体+1”，再点“换一轮”");
            readyView.setTextColor(0xFF57C88A);
            readyView.setBackgroundColor(0xFF14301F);
            if (nextVarBtn != null) { nextVarBtn.setText("变体+1 ▶"); nextVarBtn.setBackgroundColor(0xFF57C88A); }
        } else {
            readyView.setText("● " + head + " 已跑 " + secs + "s／" + 40 + "s（满 40s 或收到 AUTH_FAIL 才提示换）");
            readyView.setTextColor(0xFF9AA4B2);
            readyView.setBackgroundColor(0xFF1B2430);
            if (nextVarBtn != null) { nextVarBtn.setText("变体+1"); nextVarBtn.setBackground(nextVarBtnBg); }
        }
    }

    private void pickVariant(int v) {
        Rig.autoRotate = false;
        Rig.variant = v;
        line("当前变体 → " + Rig.variantName(v));
    }

    private LinearLayout iconRow(int[] icons, String[] labels, View.OnClickListener[] handlers) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(6);
        row.setLayoutParams(rowLp);
        for (int i = 0; i < labels.length; i++) {
            IconBtn b = new IconBtn(this, icons[i], labels[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
            if (i > 0) lp.leftMargin = dp(5);
            row.addView(b, lp);
            b.setOnClickListener(handlers[i]);
        }
        return row;
    }

    private LinearLayout buttonRow(String[] labels, View.OnClickListener[] handlers) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(8);
        row.setLayoutParams(rowLp);
        for (int i = 0; i < labels.length; i++) {
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setAllCaps(false);
            b.setTextSize(11);
            b.setPadding(0, 0, 0, 0);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(30), 1f);
            if (i > 0) lp.leftMargin = dp(6);
            row.addView(b, lp);
            b.setOnClickListener(handlers[i]);
        }
        return row;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------------- 网络信息 ----------------

    private void refreshNetworkInfo() {
        StringBuilder sb = new StringBuilder();
        List<String> ips = Net.localIpv4();
        sb.append("本机地址: ").append(ips.isEmpty() ? "（无）" : join(ips));
        String gw = gateway();
        sb.append("　网关: ").append(gw == null ? "（取不到）" : gw);
        statusView.setText(sb.toString());
        if (ipField.getText().toString().trim().isEmpty() && gw != null) {
            ipField.setText(gw);
        }
        line("本机 IPv4: " + (ips.isEmpty() ? "（无）" : join(ips)) + "，网关: " + gw);
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(" / ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private String gateway() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            // 连仪表时蜂窝只会误导：优先 Wi-Fi，其次以太网，蜂窝垫底
            String wifi = null, eth = null, any = null;
            for (Network n : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                String nic = lp.getInterfaceName();
                if (nic != null && (nic.startsWith("rmnet") || nic.startsWith("ccmni"))) continue;
                String v4 = null, v6 = null;
                for (RouteInfo r : lp.getRoutes()) {
                    if (!r.isDefaultRoute() || r.getGateway() == null) continue;
                    String a = r.getGateway().getHostAddress();
                    if (r.getGateway() instanceof java.net.Inet4Address) { v4 = a; break; }
                    if (v6 == null) v6 = a;
                }
                String cand = v4 != null ? v4 : v6;
                if (cand == null) continue;
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = cand;
                else if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) eth = cand;
                else if (any == null) any = cand;
            }
            if (wifi != null) return wifi;
            if (eth != null) return eth;
            if (any != null) return any;
            // 兜底：活动网络的 /24 网关
            Network active = cm.getActiveNetwork();
            LinkProperties lp = active == null ? null : cm.getLinkProperties(active);
            if (lp != null) {
                for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof java.net.Inet4Address) {
                        String a = la.getAddress().getHostAddress();
                        int dot = a.lastIndexOf('.');
                        if (dot > 0) return a.substring(0, dot) + ".1";
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 目标地址：地址框优先；fe80:: 没带 scope 时自动补 %wlan 接口名。 */
    private String target() {
        String t = ipField == null ? "" : ipField.getText().toString().trim();
        if (t.isEmpty()) t = "192.168.49.1";
        if (t.startsWith("fe80") && t.indexOf('%') < 0) {
            String nic = Net.wlanName();
            if (nic != null) t = t + "%" + nic;
        }
        return t;
    }

    // ---------------- 动作 ----------------

    private int pipelineStage = 0;
    private volatile String foundHost;
    private final Runnable pipelineTick = new Runnable() {
        @Override public void run() {
            if (busy) { ui.postDelayed(this, 800); return; }
            if (pipelineStage == 1) {
                if (foundHost != null) {
                    line("mDNS 已定位 " + foundHost + "，跳过子网扫描");
                    pipelineStage = 3;
                    setRun("● 运行中：一键探测（第 3/4 步 唤醒探针）", C_RUN);
                    doProbe();
                } else {
                    pipelineStage = 2;
                    setRun("● 运行中：一键探测（第 2/4 步 子网扫描兜底）", C_RUN);
                    doSubnet();
                }
                ui.postDelayed(this, 800);
            } else if (pipelineStage == 2) {
                pipelineStage = 3;
                setRun("● 运行中：一键探测（第 3/4 步 唤醒探针）", C_RUN);
                doProbe();
                ui.postDelayed(this, 800);
            } else if (pipelineStage == 3) {
                pipelineStage = 0;
                doListen();
                setRun("● 监听中：一键探测已走完，等仪表连入 10920–10922", C_RUN);
                line("流程走完：等 30 秒 → 点“停止监听” → “推送日志到NAS”");
            }
        }
    };

    private static final int C_IDLE = 0xFF9AA4B2;
    private static final int C_RUN = 0xFFFFC04D;
    private static final int C_OK = 0xFF57C88A;
    private static final int C_BAD = 0xFFE05B5B;

    /** 顶部运行条 + 底部结果横条同时更新；完成/失败顺带弹 Toast。 */
    private volatile String lastRun = "-";
    private String vn = "?";

    private void setRun(final String text, final int color) {
        lastRun = text;
        ui.post(new Runnable() {
            @Override public void run() {
                if (runView != null) {
                    runView.setText(text);
                    runView.setTextColor(color);
                    runView.setBackgroundColor(color == C_RUN ? 0xFF2A2415 : 0xFF1B2430);
                }
                if (heroPill != null) {
                    heroPill.setText("● " + (text.length() > 16 ? text.substring(0, 16) + "…" : text));
                    heroPill.setTextColor(color == C_OK ? 0xFF9CE8B8 : (color == C_BAD ? 0xFFFF9C9C : 0xFFCFE7FF));
                    heroPill.setBackground(roundBg(color == C_OK ? 0x2635C97F : (color == C_BAD ? 0x26FF5C5C : 0x264C8DFF), 11, 0));
                }
                if (heroBtn != null) {
                    boolean running = rig != null && rig.isRunning();
                    heroBtn.setText(running ? "全部停止" : "开始投屏");
                    android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
                    g.setOrientation(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT);
                    g.setColors(running ? new int[]{0xFFE05555, 0xFFB32323} : new int[]{0xFF2E8CFF, 0xFF0A52DB});
                    g.setCornerRadius(dp(14));
                    heroBtn.setBackground(g);
                }
                if (lastView != null) {
                    lastView.setText(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date())
                            + "  " + text);
                    lastView.setTextColor(color);
                }
                if (color == C_OK || color == C_BAD) {
                    Toast.makeText(MainActivity.this, text, Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    private void doOneClick() {
        if (!requireWifi("一键探测")) return;
        if (pipelineStage != 0) {
            line("一键探测已经在跑，别重复点");
            return;
        }
        line("");
        foundHost = null;
        line("=== 一键探测：mDNS 发现 → 子网扫描兜底 → 唤醒探针 → 被动监听 ===");
        setRun("● 运行中：一键探测（第 1/4 步 mDNS）", C_RUN);
        pipelineStage = 1;
        doMdns();
        ui.postDelayed(pipelineTick, 1500);
    }

    /**
     * mDNS 发现 _EasyConn._tcp.local. ——官方 SDK 就是靠这个找到仪表的。
     * 比盲扫子网靠谱：应答里直接带 packagename / flavor / huid / channel。
     */
    private void doMdns() {
        if (busy) {
            line("mDNS 发现跳过：当前有其他探测在跑");
            return;
        }
        busy = true;
        final List<String> targets = new ArrayList<String>();
        String gw = gateway();
        if (gw != null && !gw.contains(":")) targets.add(gw);
        for (String p : Net.prefixes24()) {
            if (targets.size() >= 4) break;
            targets.add(p + ".1");
        }
        line("");
        line("=== mDNS 发现 " + Mdns.SERVICE + " ===");
        line("单播目标: " + (targets.isEmpty() ? "（无，只发多播）" : join(targets)));
        new Thread(new Runnable() {
            @Override public void run() {
                final Mdns.Log mlg = new Mdns.Log() {
                    @Override public void line(String s) { MainActivity.this.line(s); }
                };
                final List<Mdns.Entry> list = Mdns.discover(targets, mlg, 4500);
                if (!list.isEmpty()) {
                    String t = Mdns.pickTarget(list);
                    java.util.List<String> selfs = Net.localIpv4();
                    if (t != null && t.equals("0")) t = null;
                    if (t != null && selfs != null && selfs.contains(t)) {
                        line("mDNS 命中的是本机自己 " + t + "，不是仪表，忽略");
                        t = null;
                    }
                    if (t != null && !t.contains(":")) {
                        // 只有 10930 真的开着才算仪表：手机自己的地址也会在 mDNS 里冒出来
                        if (!Net.portOpen(t, Proto.WAKE_PORT, 800)) {
                            line("mDNS 候选 " + t + " 的 10930 不通，不是仪表，忽略");
                            t = null;
                        }
                    }
                    final String tf = t;
                    if (tf != null && !tf.contains(":")) {
                        foundHost = tf;
                        ui.post(new Runnable() {
                            @Override public void run() { ipField.setText(tf); }
                        });
                        line("已把仪表地址写进地址框: " + tf);
                    }
                    String flavor = null;
                    for (Mdns.Entry e : list) {
                        String f = e.get("flavor");
                        if (f != null && !f.isEmpty() && flavor == null) flavor = f;
                    }
                    if (flavor != null) {
                        line("仪表广播的 flavor = " + flavor + "（这就是它认的白名单编号）");
                        for (String[] row : Proto.FLAVOR_TABLE) {
                            if (row[0].equals(flavor)) {
                                line("  该 flavor 对应包名: " + row[1]);
                            }
                        }
                    }
                } else {
                    line("mDNS 没应答。下一步走子网扫描也可以，但更可能是没连上仪表链路。");
                }
                busy = false;
            }
        }, "mdns").start();
    }

    /** 扫本机所在所有 /24 网段，找开着 Carbit 端口的仪表，命中就填进地址框。 */
    private void doSubnet() {
        if (busy) return;
        busy = true;
        final List<String> prefixes = Net.prefixes24();
        line("");
        line("=== 子网扫描 " + (prefixes.isEmpty() ? "（本机没有 IPv4 网段）" : join(prefixes)) + " ===");
        new Thread(new Runnable() {
            @Override public void run() {
                Net.Log lg = new Net.Log() {
                    @Override public void line(String s) { MainActivity.this.line(s); }
                };
                foundHost = null;
                final java.util.List<String> self = Net.localIpv4();
                for (String p : prefixes) {
                    List<String> hits = Net.scan24(p, Proto.WAKE_PORT, 250, lg);
                    for (String h : hits) { if (!self.contains(h)) { foundHost = h; break; } }
                    if (foundHost != null) break;
                }
                if (foundHost == null && prefixes.isEmpty()) {
                    line("没有 IPv4 网段（可能是纯 IPv6 链路），改用手填地址试探针");
                } else if (foundHost == null) {
                    line("10930 全段没人应答，改扫 10920-10922（仪表可能已经在等连入）");
                    for (String p : prefixes) {
                        for (int port : Proto.PXC_PORTS) {
                            List<String> hits = Net.scan24(p, port, 250, lg);
                            for (String h : hits) { if (!self.contains(h)) { foundHost = h; break; } }
                            if (foundHost != null) break;
                        }
                        if (foundHost != null) break;
                    }
                }
                if (foundHost != null) {
                    line("命中主机 " + foundHost + "，已写进地址框");
                    ui.post(new Runnable() {
                        @Override public void run() { ipField.setText(foundHost); }
                    });
                } else {
                    line("整段扫完没找到：要么仪表没连上手机，要么链路只有 IPv6");
                }
                busy = false;
            }
        }, "subnet").start();
    }

    private void doScan() {
        if (busy) return;
        busy = true;
        final String host = target();
        line("");
        line("=== 端口扫描 " + host + " ===");
        new Thread(new Runnable() {
            @Override public void run() {
                int[] ports = new int[]{10920, 10921, 10922, Proto.WAKE_PORT};
                for (int p : ports) {
                    long t0 = System.currentTimeMillis();
                    boolean open = Net.portOpen(host, p, 2500);
                    line("  :" + p + (open ? "  开放" : "  拒绝/超时")
                            + "  (" + (System.currentTimeMillis() - t0) + "ms)");
                }
                line("扫描结束。10930 开放但探针无应答 → 身份问题；10920-10922 开放 → 仪表可能主动连入。");
                busy = false;
            }
        }, "scan").start();
    }

    private void doProbe() {
        if (busy) return;
        busy = true;
        final String host = target();
        line("");
        line("=== 唤醒探针 " + host + ":" + Proto.WAKE_PORT + " ===");
        setRun("● 运行中：唤醒探针（6 种身份 × 3s）", C_RUN);
        new Thread(new Runnable() {
            @Override public void run() {
                String winner = null;
                for (String identity : Proto.IDENTITIES) {
                    line("- 身份 " + identity);
                    String ack = Net.wake(host, identity, MainActivity.this);
                    if (ack != null) {
                        winner = identity;
                        line("  ✔ 被应答: " + ack);
                        break;
                    }
                }
                if (winner == null) {
                    line("全部身份未被应答。若 10930 端口本身连不上，检查是否真的连上了仪表的 Wi-Fi。");
                    setRun("探针结束：6 种身份全无应答", C_BAD);
                } else {
                    line("结论：仪表承认身份 " + winner + "。接下来点“被动监听”，等它连 10920/10710/10711。");
                    setRun("探针成功：仪表承认 " + winner, C_OK);
                    rvDirection(host);
                }
                busy = false;
            }
        }, "probe").start();
    }

    /**
     * 单机路线验证：让本机自己既当“车机”又是“手机”。
     * 步骤：拉起 CarWith 的导出组件 CarlifeAdbActivity（进入 adb 服务端模式）
     *      → 本机建 p2p 组（让 192.168.49.x 地址重新存在）
     *      → 对 10113 逐个候选地址打 EasyConn 握手，把回包全部记录。
     */
    private void doIccoa() {
        if (directBtn != null) directBtn.setBusy(true, "组网中");
        if (!hasP2pPerm()) {
            if (directBtn != null) directBtn.setBusy(false, null);
            java.util.ArrayList<String> need = new java.util.ArrayList<String>();
            need.add("android.permission.ACCESS_FINE_LOCATION");
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                need.add("android.permission.NEARBY_WIFI_DEVICES");
            }
            permResume = 1;
            requestPermissions(need.toArray(new String[0]), RC_P2P_PERM);
            line("需要“附近设备/位置”权限才能建 Wi‑Fi Direct 组，请在弹窗里点允许。");
            return;
        }
        line("");
        line("=== 单机试探：CarWith 服务端(10113) ← 本机扮演车机 ===");
        setRun("● 单机试探中…", C_RUN);

        line("建 p2p 组…（要先有地址，CarWith 才有地方绑服务端）");
        P2p.createGroup(this, new P2p.Cb() {
            @Override public void done(boolean ok, String detail) {
                line(ok ? ("p2p 组已建立：" + detail) : ("p2p 建组失败：" + detail));
                if (!ok) { probe10113(); return; }
                line("地址就绪，现在拉起 CarWith 的 adb 模式入口，让它在新地址上监听…");
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        try {
                            Intent it = new Intent();
                            it.setClassName("com.miui.carlink",
                                    "com.miui.carlink.castfwk.usb.CarlifeAdbActivity");
                            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(it);
                            line("已拉起 CarlifeAdbActivity");
                        } catch (Throwable t) {
                            line("拉起失败: " + t.getClass().getSimpleName() + " " + t.getMessage());
                        }
                        line("等 3 秒让它绑端口…");
                        ui.postDelayed(new Runnable() {
                            @Override public void run() { probe10113(); }
                        }, 3000);
                    }
                }, 1500);
            }
        });
    }

    /** 一键上车：先起假车机取流，2.5 秒后再把端口和推流开起来。 */
    private void doStartAll() {
        if (!requireWifi("开始投屏")) return;
        // 8.138：12-02 23:25-23:26 那轮日志里「开始投屏」被 0.2 秒一次地反复触发（网关探测/直连/重连
        // 几条路互相回调），一路刷了上千行、还把 CPU 顶着跑。这里在没进到真正投屏之前做 0.8 秒节流。
        long nowAll = System.currentTimeMillis();
        if (!wasStreaming && nowAll - lastStartAllAt < 800) {
            if (++startAllSkip % 20 == 1) {
                line("· 「开始投屏」在 0.8 秒内被重复触发（第 " + startAllSkip + " 次），已节流；说明有回调在死循环");
            }
            return;
        }
        lastStartAllAt = nowAll;
        // 8.138：白名单申请提到这里——一点「开始投屏」就弹，不再挂在假车机后面（那步常常走不到）
        ensureBatteryWhitelist();
        // 8.38：实测每次重连都会连开两遍（相隔约 1 秒），第二遍把刚建好的 10920/10921 与 PXC 会话
        // 再拆一次，仪表那边会话编号一路涨到第 2/3 次。这里做 1.5 秒内的重复启动拦截。
        long now = System.currentTimeMillis();
        if (wasStreaming && now - lastStartAt >= 0 && now - lastStartAt < 1500) {
            line("· 忽略重复的「开始投屏」请求（距上次 " + (now - lastStartAt) + "ms，投屏已在跑）");
            return;
        }
        lastStartAt = now;
        // 8.36：手动开投屏就当重置「静默重连」计数；自动重连那次不算，免得死循环重试
        if (!autoReboot) { silentFixes = 0; silentGaveUp = false; }
        autoPushDone = false;
        bootAutoDone = true;   // 一旦开始（手动或自检命中），启动轮询就收手
        // 联动：还没和仪表组网，就先直连，连上后自动接着开流（一个动作走到底）
        if (!p2pReady && foundHost == null) {
            // 8.63：手动选了车型就直接连；8.64：自动模式先探网关端口，命中再进来
            if (!adoptDashNet()) {
                if (dashGen == 0 && probeDashNet(new Runnable() {
                    @Override public void run() { doStartAll(); }
                })) {
                    line("· 正在探仪表网关端口，命中后自动接着开投屏");
                    return;
                }
                line("");
                if (directBusy) {
                    // 直连已经在跑（可能是权限弹窗刚回来那一下发起的）：连上就自动投，不用再点第二下
                    directThenStart = true;
                    line("· 直连还在跑，连上就直接开投屏，不用再点");
                    return;
                }
                line("还没连上仪表 → 先自动直连，组网成功即自动开投屏");
                doDirect(true);
                return;
            }
        }
        line("");
        line("=== 开始投屏（诱骗 " + FakeHu.sourceName(FakeHu.SOURCE) + " 取流 → 投给仪表） ===");
        wasStreaming = true;
        // 8.23：投屏期间禁止自动息屏/自动锁屏。灭屏会让 CarWith 的 MediaProjection 被系统停掉，
        // 后面的 10920/10921 全断，靠解锁重连只是补救，不如一开始就别让它灭。
        try {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            line("· 已开「投屏期间禁止息屏」（手动按电源键锁屏仍会断，那是主动行为）");
        } catch (Throwable t) { line("· 常亮标志没挂上：" + t); }
        acquireScreenLock();   // 8.108：CarWith 顶到前台后仍按得住屏
        // 尊重你最后一次的手动选择：上次开预览就继续开，上次关着就保持关（不再无脑关掉）
        if (previewPref) {
            H264Preview pv = ensurePreview();
            if (fakeHu != null) fakeHu.setPreview(pv);
            line("· 按上次的选择，预览保持开启");
        } else if (previewOn) {
            stopPreviewNow("开始投屏，预览自动关闭（要打字时点预览或右下角「⌨ 打字」）");
        }
        // 8.74：先把监听口占住，再拉 CarWith。17:51 那份日志暴露了顺序问题——先起假车机，
        // CarWith 抢先绑走 10920/10921/10922，我们 3 秒重试完还是 EADDRINUSE，
        // 仪表就永远连不进来（推给仪表恒 0、控制口 0 台）。
        doRig();
        ui.postDelayed(new Runnable() {
            @Override public void run() { doFakeHu(); }
        }, 600);
    }

    /** 8.108：投屏期间持屏幕常亮锁，脱离自己窗口也有效（CarWith 顶到前台时仍按得住）。 */
    private void acquireScreenLock() {
        try {
            if (screenLock == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (pm == null) { line("· 屏幕常亮锁：拿不到 PowerManager"); return; }
                screenLock = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                        | android.os.PowerManager.ON_AFTER_RELEASE, "carbit:screen");
                screenLock.setReferenceCounted(false);
            }
            if (!screenLock.isHeld()) {
                screenLock.acquire();
                line("· 已持屏幕常亮锁（SCREEN_BRIGHT_WAKE_LOCK）：CarWith 盖到前面也不会息屏");
            }
        } catch (Throwable t) { line("· 屏幕常亮锁获取失败：" + t); }
    }

    private void releaseScreenLock() {
        try {
            if (screenLock != null && screenLock.isHeld()) {
                screenLock.release();
                line("· 已释放屏幕常亮锁");
            }
        } catch (Throwable ignored) { }
    }

    private void doStopAll() {
        bootAutoDone = true;   // 手动停下就别再被启动自检拉起来
        wasStreaming = false;
        silentObserving = false;   // 8.50：停就清掉观测窗口，别带到下一轮
        try { getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); } catch (Throwable ignored) { }
        releaseScreenLock();
        releaseDashWifi();
        line("");
        line("=== 全部停止 ===");
        if (fakeHu != null) { try { fakeHu.stop(); } catch (Throwable ignored) { } fakeHu = null; }
        if (preview != null) {
            try { preview.stop(); } catch (Throwable ignored) { }
            preview = null;
        }
        if (previewTexture != null && previewOn) previewTexture.setVisibility(View.VISIBLE);
        if (previewOffTip != null) previewOffTip.setVisibility(previewOn ? View.GONE : View.VISIBLE);
        if (pvInputChip != null) pvInputChip.setVisibility(previewOn ? View.VISIBLE : View.GONE);
        if (pvTapChip != null) pvTapChip.setVisibility(previewOn ? View.VISIBLE : View.GONE);
        if (chipRow != null) chipRow.setVisibility(View.VISIBLE);
        stopKeepAlive();
        stopRig();
        p2pReady = false;
        directBusy = false;
        directThenStart = false;
        permResume = 0;
        setRun("● 已全部停止", C_IDLE);
        // 8.38：用户自己按的停止（不是看门狗重连），且有本地 json 配置，就把本轮日志自动推上去
        if (!autoReboot && !silentRebooting) maybeAutoPush();
    }


    private long lastTouchLogAt;
    private long lastImeMissAt;
    private boolean wasStreaming;
    /**
     * 8.108：投屏期间真正按住屏幕。FLAG_KEEP_SCREEN_ON 只对「自己的窗口在最前」有效，
     * CarWith/CarLife 一顶到前台，极享的窗口就不可见，那个标志立刻失效，屏幕按系统超时熄掉，
     * 接着 MediaProjection 被系统停、CarWith 断帧，仪表那边就是"投三十秒掉了"。
     */
    private android.os.PowerManager.WakeLock screenLock;
    private long screenOffAt;
    private boolean silentRebooting;   // 8.36：正在因「仪表静默」整段重连，防止看门狗重入
    private boolean silentObserving;   // 8.50：仪表停拉后先空等 15 秒观测，不急着重连
    private boolean silentHalfMode = true;   // 8.52：静默恢复方式——true=半重连(只卸仪表侧会话) / false=全量重连
    private Button silentModeBtn;
    private int bufDepth = -1;               // 8.57：-1=自动，否则手动深度 8/15/25/40/60/90
    private Button bufDepthBtn;
    private boolean txStreamMode = false;    // 8.53：推流方式——false=透传(CarWith 帧原样转发) / true=转码(解到 Surface 再重编)
    private Button txModeBtn;
    // 8.141：P2P 优先开关。默认关＝保持老行为（P2P 走不通就退连仪表热点）；
    // 自己确认过这台车能走 Wi‑Fi Direct，就打开它，只走 P2P，扫描失败也不自动退热点。
    private boolean p2pForce = false;
    private Button p2pForceBtn;
    private int p2pForceTries;
    private long silentObserveAt;
    private boolean silentGaveUp;
    private boolean localStallSeen;   // 8.100：仪表停拉的同时 CarWith 也断帧（多半是本机卡顿）
    private boolean localStallFixed;  // 8.100：本机断帧超 12 秒，已经当取流死处理过一次
    private volatile boolean stallProbeOn;
    private long lastStallReportAt;
    private int silentFixes;
    private boolean autoReboot;        // 8.36：这次 doStartAll 是看门狗发起的
    private long lastStartAt;          // 8.38：上次真正开投屏的时刻，用于拦住重复启动
    private long lastStartAllAt;       // 8.138：上次进 doStartAll 的时刻，用于 0.8 秒节流
    private int startAllSkip;          // 8.138：被节流次数
    private boolean autoPushDone;      // 8.38：本轮已自动推过日志
    private BroadcastReceiver screenRx;

    private final BroadcastReceiver axRx = new BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, android.content.Intent i) {
            line("[广播] 触发无障碍窗口 dump");
            TouchBridgeService.dumpWindows();
        }
    };

    private int screenW() {
        try { return getResources().getDisplayMetrics().widthPixels; } catch (Throwable t) { return 1080; }
    }

    private int screenH() {
        try { return getResources().getDisplayMetrics().heightPixels; } catch (Throwable t) { return 2400; }
    }

    /** 直连：走 Wi‑Fi Direct 找仪表，用的是 p2p 独立接口，手机原来的流量/Wi‑Fi 不受影响。 */
    private volatile boolean directBusy = false;
    /** 权限弹窗回来后接着干什么：1=单机试探 2=直连 3=直连后自动开投屏。第一下点完不许断链。 */
    private volatile int permResume = 0;
    /** 这一轮直连连上后要不要直接开投屏（用户中途又点了一次「开始投屏」时置上）。 */
    private volatile boolean directThenStart = false;
    /** 本机预览开关：关掉就完全不建 MediaCodec，用来对比"有没有预览对推流的影响"。 */
    private volatile boolean previewOn = true;
    private volatile boolean previewPref = true;
    private IconBtn previewBtn;
    private TextView previewOffTip;
    private TextView pvInputChip;
    private TextView heroBtn, heroPill;
    /** P2P 组网是否已完成：直连成功后为 true，开始投屏时据此决定要不要先组网。 */
    private volatile boolean p2pReady = false;
    /** 顶部 WiFi 体检胶囊：WiFi 关着就拦下扫描/投屏。 */
    private TextView wifiChip;
    /** 8.122：车机当前请求的分辨率/码率，常驻标题右侧。 */
    private TextView dashChip;
    private volatile boolean wifiPanelShown;   // WiFi 关着期间只自动弹一次面板，别反复打断 */
    private int wifiOffTicks;


    // ── 8.112：先连仪表热点再谈投屏 ──
    // 依据：11:08 / 13:07 两次真投上去的轮次，仪表都在 192.168.0.1（仪表自己开的热点）；
    // 13:33 之后走 Wi-Fi Direct，本机拿到 192.168.13.20 但组主 5 个仪表端口全死，connect 也没有回调。
    // 所以扫码后先主动加入 ssid/pwd 这条热点，并把本进程 socket 绑到这条网，端口通了才开投。
    private volatile android.net.Network dashWifiNet;
    private volatile android.net.ConnectivityManager dashCm;
    private volatile android.net.ConnectivityManager.NetworkCallback dashWifiCb;
    private volatile boolean wifiJoinBusy;
    private volatile boolean hotspotTried;
    private volatile String dashSelfIp;
    private volatile String dashWifiBssid;          // 8.127：码里带 mac 时用它锁定热点 BSSID
    private volatile String dashSsidTail;           // 8.132：这张码的 SSID 末四位，连上后拿真 BSSID 反向验
    private volatile boolean dashWifiRetriedNoBssid;

    private void releaseDashWifi() {
        android.net.ConnectivityManager cm = dashCm;
        if (cm != null) {
            try { cm.bindProcessToNetwork(null); } catch (Throwable ignored) { }
            if (dashWifiCb != null) {
                try { cm.unregisterNetworkCallback(dashWifiCb); } catch (Throwable ignored) { }
            }
        }
        dashWifiCb = null; dashWifiNet = null; dashSelfIp = null; wifiJoinBusy = false;
    }

    private static String ipv4Of(android.net.ConnectivityManager cm, android.net.Network net) {
        try {
            if (net == null || cm == null) return null;
            android.net.LinkProperties lp = cm.getLinkProperties(net);
            if (lp == null) return null;
            for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                if (la.getAddress() instanceof java.net.Inet4Address) {
                    return la.getAddress().getHostAddress();
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private void joinDashHotspot(final String ssid, final String pwd, final Runnable onFail) {
        if (ssid == null || pwd == null || ssid.length() == 0) {
            if (onFail != null) onFail.run();
            return;
        }
        if (wifiJoinBusy) {
            line("· 热点连接已经在跑，不重复发起");
            return;
        }
        wifiJoinBusy = true;
        line("");
        line("=== 先连仪表热点「" + ssid + "」（历史能投上的两轮仪表都在 192.168.0.1） ===");
        try {
            android.net.wifi.WifiNetworkSpecifier.Builder sb =
                    new android.net.wifi.WifiNetworkSpecifier.Builder()
                            .setSsid(ssid).setWpa2Passphrase(pwd);
            // 8.132：码里没 mac 时，用上一轮握手从 HUID 反推出的 MAC 兜底（DS625X 这类车只能这么拿到 BSSID）
            String bssidSrc = dashWifiBssid;
            boolean bssidFromHuid = false;
            if (bssidSrc == null && Proto.dashMacHint != null
                    && Proto.ssidTailMatchesMac(ssid, Proto.dashMacHint)) {
                bssidSrc = Proto.dashMacHint;
                bssidFromHuid = true;
            }
            final String bssid = dashWifiRetriedNoBssid ? null : bssidSrc;
            final boolean bssidHuid = bssidFromHuid;
            boolean locked = false;
            if (bssid != null && bssid.trim().length() == 17 && android.os.Build.VERSION.SDK_INT >= 29) {
                try {
                    sb.setBssid(android.net.MacAddress.fromString(bssid.trim()));
                    locked = true;
                } catch (Throwable t) {
                    line("· 码里的 mac 用不了（" + bssid + "）：" + t + " → 只按 SSID 连");
                }
            }
            if (locked) line("· 按" + (bssidHuid ? "握手反推的" : "码里的") + " MAC 锁定热点 BSSID " + bssid + "（防止旁边同名车）");
            final boolean lockedBssid = locked;
            android.net.wifi.WifiNetworkSpecifier spec = sb.build();
            android.net.NetworkRequest req = new android.net.NetworkRequest.Builder()
                    .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(spec).build();
            final android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            dashCm = cm;
            final android.net.ConnectivityManager.NetworkCallback cb =
                    new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(final android.net.Network net) {
                    dashWifiNet = net;
                    try { cm.bindProcessToNetwork(net); } catch (Throwable t) {
                        line("· 进程网络没绑上：" + t);
                    }
                    // 8.132：连上之后反验一把——厂商拿 MAC 后两字节当 SSID 末四位，七台实测全对，
                    // 对不上说明连到的是旁边另一台同名车（这台车不是我们要投的那台）。
                    try {
                        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                                getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                        String ab = wm == null ? null : wm.getConnectionInfo().getBSSID();
                        if (ab == null || ab.length() != 17 || ab.equalsIgnoreCase("02:00:00:00:00:00")) {
                            line("· 系统没给当前热点的 BSSID，尾号 " + Proto.ssidTail(ssid) + " 这次验不了");
                        } else if (Proto.ssidTailMatchesMac(ssid, ab)) {
                            line("· 校验通过：已连热点 BSSID " + ab + " 后两字节 = SSID 末四位 "
                                    + Proto.ssidTail(ssid) + "，连的就是这台车");
                        } else {
                            line("！注意：已连热点 BSSID " + ab + " 与 SSID 末四位 " + Proto.ssidTail(ssid)
                                    + " 不一致 —— 可能连到了另一台同名车");
                        }
                    } catch (Throwable ignored) {
                    }
                    line("· 热点已连上，正在验仪表端口…");
                    new Thread(new Runnable() {
                        @Override public void run() {
                            String self = null;
                            for (int i = 0; i < 10 && self == null; i++) {
                                self = ipv4Of(cm, net);
                                if (self == null) {
                                    try { Thread.sleep(300); } catch (Throwable ignored) { }
                                }
                            }
                            final String selfIp = self;
                            final int port = selfIp == null ? 0 : probeDashPorts(Proto.gatewayOf(selfIp));
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (selfIp == null) {
                                        line("· 热点连上了但没拿到 IPv4");
                                    } else {
                                        String gw = Proto.gatewayOf(selfIp);
                                        dashSelfIp = selfIp;
                                        if (port > 0) {
                                            line("· 本机 " + selfIp + " → 仪表 " + gw + " 端口 " + port
                                                    + " 通 → 走热点这条路投屏");
                                            p2pReady = true;
                                            foundHost = gw;
                                            if (ipField != null) ipField.setText(gw);
                                            wifiJoinBusy = false;
                                            bootAutoDone = true;
                                            doStartAll();
                                            return;
                                        }
                                        line("· 本机 " + selfIp + " → " + gw + " 的 "
                                                + Proto.DASH_PROBE_PORTS.length + " 个仪表端口还是全不通");
                                    }
                                    releaseDashWifi();
                                    if (onFail != null) {
                                        line("· 热点这条路不通 → 改走 Wi‑Fi Direct");
                                        onFail.run();
                                    }
                                }
                            });
                        }
                    }, "dashwifi").start();
                }

                @Override public void onUnavailable() {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (lockedBssid && !dashWifiRetriedNoBssid) {
                                dashWifiRetriedNoBssid = true;
                                line("· 锁 BSSID 没连上（热点可能换了口/换了 BSSID）→ 去掉锁按 SSID 再连一次");
                                releaseDashWifi();
                                wifiJoinBusy = false;
                                joinDashHotspot(ssid, pwd, onFail);
                                return;
                            }
                            line("· 热点「" + ssid + "」连不上（仪表没开热点 / 密码不对 / 系统拦了）");
                            releaseDashWifi();
                            if (onFail != null) {
                                line("· 改走 Wi‑Fi Direct");
                                onFail.run();
                            }
                        }
                    });
                }

                @Override public void onLost(android.net.Network net) {
                    ui.post(new Runnable() {
                        @Override public void run() { line("· 仪表热点掉了"); }
                    });
                }
            };
            dashWifiCb = cb;
            cm.requestNetwork(req, cb, 20000);
            line("· 已发出热点连接请求，最多等 20 秒");
        } catch (Throwable t) {
            line("· 热点连接发起失败：" + t + " → 直接走 Wi‑Fi Direct");
            wifiJoinBusy = false;
            if (onFail != null) onFail.run();
        }
    }

    private void doDirect() { doDirect(false); }

    private void doDirect(final boolean thenStart) {
        if (!requireWifi("直连仪表")) return;
        if (directBusy) {
            if (thenStart) directThenStart = true;
            line("直连正在进行，等这一轮结束" + (thenStart ? "就自动开投屏" : "再点"));
            return;
        }
        directBusy = true;
        ui.postDelayed(new Runnable() { @Override public void run() { directBusy = false; } }, 25000);
        if (!hasP2pPerm()) {
            java.util.ArrayList<String> need = new java.util.ArrayList<String>();
            need.add("android.permission.ACCESS_FINE_LOCATION");
            if (android.os.Build.VERSION.SDK_INT >= 33) need.add("android.permission.NEARBY_WIFI_DEVICES");
            permResume = thenStart ? 3 : 2;
            requestPermissions(need.toArray(new String[0]), RC_P2P_PERM);
            line("先用“附近设备/位置”权限，才能做 Wi‑Fi Direct 搜索。");
            return;
        }
        p2pForceTries = 0;
        P2p.forceScan = p2pForce;
        line("");
        line("=== Wi‑Fi Direct 直连仪表（不切热点、不影响手机流量）" + (p2pForce ? "【P2P 强制】" : "") + " ===");
        if (P2p.wantName != null || P2p.wantMac != null) {
            line("目标：name=" + P2p.wantName + " mac=" + P2p.wantMac + "（来自扫码）");
        } else {
            line("没扫码记录 → 现场扫描：Wi‑Fi Direct 直接搜附近设备，按名字含 VOGE/DS625/EASYCONN 或唯一设备来认仪表");
        }
        setRun("● 搜索 P2P 设备中…", C_RUN);
        P2p.directConnect(this, new P2p.Cb2() {
            @Override public void log(final String s) { line("  " + s); }
            @Override public void done(final boolean ok, final String msg) {
                if (!ok) {
                    if (directBtn != null) directBtn.setBusy(false, null);
                    boolean wanted = thenStart || directThenStart;
                    directThenStart = false;
                    line("直连失败：" + msg);
                    p2pReady = false;
                    setRun("✗ Wi‑Fi Direct 直连失败", C_BAD);
                    // 8.141：开关打开时不吃"退热点"这条兜底，连着再扫几轮；关着就走老路。
                    if (p2pForce) {
                        p2pForceTries++;
                        if (p2pForceTries <= 3) {
                            final boolean t2 = wanted;
                            line("· P2P 强制模式：第 " + p2pForceTries + "/3 轮扫描失败（" + msg
                                    + "）→ 4 秒后重扫，不退热点");
                            ui.postDelayed(new Runnable() { @Override public void run() {
                                directBusy = false;
                                doDirect(t2);
                            } }, 4000);
                            return;
                        }
                        p2pForceTries = 0;
                        line("· P2P 强制模式：连扫 3 轮都没成 → 不再自动退回热点，"
                                + "要连热点请在「设置 → WLAN」手动连 " + Proto.DASH_SSID);
                        setRun("✗ P2P 强制模式没扫到仪表", C_BAD);
                        return;
                    }
                    if (wanted && !hotspotTried) {
                        hotspotTried = true;
                        line("· P2P 走不通 → 退一步连仪表热点（" + Proto.DASH_SSID + "）再试");
                        joinDashHotspot(Proto.DASH_SSID, Proto.DASH_PWD, null);
                    }
                    return;
                }
                p2pForceTries = 0;
                line("组网成功：" + msg);
                String ip = msg.contains("组主地址 ") ? msg.substring(msg.lastIndexOf(' ') + 1) : null;
                if ((ip == null || !ip.contains(".")) && msg.contains("已有组")) {
                    // 兜底：复用已有组时即使没解析出地址，也要认"已组网"，否则会一直循环直连、永远开不了流
                    CharSequence t = ipField == null ? null : ipField.getText();
                    if (t != null && t.toString().contains(".")) ip = t.toString().trim();
                    else ip = io.carbit.probe.P2p.goIpGuess();
                    line("复用已有组，按组主地址 " + ip + " 直接开流");
                }
                if (ip != null && ip.contains(".")) {
                    final String ipFixed = ip;
                    ui.post(new Runnable() {
                        @Override public void run() { if (ipField != null) ipField.setText(ipFixed); }
                    });
                    foundHost = ip;
                    p2pReady = true;
                }
                boolean doStart = thenStart || directThenStart;
                directThenStart = false;
                if (directBtn != null) { directBtn.setBusy(false, null); directBtn.ping(); }
                startHeartbeat();
                if (doStart) {
                    setRun("✓ 组网成功，1 秒后自动开始投屏…", C_OK);
                    line("✓ 组网成功 → 自动开始投屏（不用再点第二个按钮）");
                    ui.postDelayed(new Runnable() {
                        @Override public void run() { doStartAll(); }
                    }, 1000);
                } else {
                    setRun("✓ 直连成功，可以投给仪表了", C_OK);
                }
            }
        });
    }

    /** 启动自检轮询：每 3 秒查一次有没有现成的 P2P 组，有组就自己开投屏（最多 30 次 ≈ 90 秒，命中/手动点/停止就收）。 */
    private int bootPollTick;
    private volatile boolean bootAutoDone;

    private boolean isWifiOn() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Throwable t) { return true; }   // 读不到就别拦着用户
    }

    private void updateWifiChip() {
        if (wifiChip == null) return;
        // 每秒都会刷：状态没变就别重建背景，省得一直产生垃圾
        boolean on = isWifiOn();
        String want = on ? "WiFi 开" : "WiFi 关";
        if (want.contentEquals(wifiChip.getText())) return;
        if (on) {
            wifiChip.setText("WiFi 开");
            wifiChip.setTextColor(0xFF57C88A);
            wifiChip.setBackground(roundBg(0x1A57C88A, 11, 0));
        } else {
            wifiChip.setText("WiFi 关");
            wifiChip.setTextColor(0xFFFF7A7A);
            wifiChip.setBackground(roundBg(0x1AFF6B6B, 11, 0));
        }
    }

    /** 8.122：每秒刷新车机分辨率胶囊。仪表一报 RV_CONFIG_CAPTURE 就会立刻变。 */
    private void updateDashChip() {
        if (dashChip == null) return;
        String want;
        try { want = Rig.dashSpecText(); } catch (Throwable t) { return; }
        if (want.contentEquals(dashChip.getText())) return;
        dashChip.setText(want);
        boolean declared = FakeHu.dashDeclared;
        dashChip.setTextColor(declared ? 0xFF9FD8FF : 0xFF9FB0C4);
        dashChip.setBackground(roundBg(declared ? 0x264C8DFF : 0x1A8C97A6, 11, 0));
    }

    /** 8.122：点一下把"仪表要的尺寸 / 我们实际出的 / 走哪条路"整行复制走，方便进车机对照或发我。 */
    private void onDashChipClick() {
        String t;
        try { t = Rig.dashSpecDetail(); } catch (Throwable e) { t = "读不到车机分辨率"; }
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("车机分辨率", t));
            Toast.makeText(MainActivity.this, "已复制：" + t, Toast.LENGTH_LONG).show();
        } catch (Throwable e) {
            line("· " + t);
        }
    }

    private void onWifiChipClick() {
        if (isWifiOn()) { line("· WiFi 已开，可以直接扫仪表了"); return; }
        openWifiPanel();
    }

    /** 拉起系统 WiFi 开关面板。Android 10+ 普通 App 无权直接改 WiFi 开关（CHANGE_WIFI_STATE 对 setWifiEnabled 已失效），
     *  只能把人送到那个开关前，点一下系统自己就开。 */
    private void openWifiPanel() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                Intent wifiPanel = new Intent(android.provider.Settings.Panel.ACTION_WIFI);
                wifiPanel.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(wifiPanel);
                line("· 已拉起系统 WiFi 面板：把开关拨开，回来就能扫（App 自己改不了 WiFi 状态）");
                return;
            }
        } catch (Throwable t) { line("· 面板打不开（" + t + "），改开设置页"); }
        try {
            Intent wifiSet = new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS);
            wifiSet.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(wifiSet);
            line("· 已打开系统 WiFi 设置页，开开关再回来");
        } catch (Throwable t) { line("· 打不开 WiFi 设置：" + t); }
    }

    /** 所有"要联网才能干活"的入口先过这一关：WiFi 关着就不往下走。 */
    private boolean requireWifi(String what) {
        if (isWifiOn()) { wifiPanelShown = false; updateWifiChip(); return true; }
        line("· WiFi 没开 → " + what + "先不做，开 WiFi 再来");
        setRun("✗ WiFi 没开，先开 WiFi", C_BAD);
        updateWifiChip();
        if (!wifiPanelShown) { wifiPanelShown = true; openWifiPanel(); }
        return false;
    }

    /** 8.63：本机在仪表热点网段上的 IPv4（wlan/p2p 介面），不在仪表网段返回 null。 */
    private String dashLocalIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            if (en == null) return null;
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (ni == null || !ni.isUp()) continue;
                String nm = ni.getName();
                if (nm == null || !(nm.startsWith("wlan") || nm.startsWith("p2p") || nm.startsWith("ap"))) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (!(a instanceof java.net.Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    for (String p : Proto.DASH_NET_PREFIXES) {
                        if (ip.startsWith(p)) return ip;
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 8.64：任意 wlan/p2p/ap 介面上的 IPv4（不看网段，网段未知的车型靠它猜网关）。 */
    private String anyWlanIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            if (en == null) return null;
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (ni == null || !ni.isUp()) continue;
                String nm = ni.getName();
                if (nm == null || !(nm.startsWith("wlan") || nm.startsWith("p2p") || nm.startsWith("ap"))) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (!(a instanceof java.net.Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (ip.startsWith("127.")) continue;
                    return ip;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /**
     * 8.133：本机是否已经挂在一个 P2P 组里（介面名以 p2p 开头且有非回环 IPv4）。
     * 22:34 那份日志：p2p-wlan0-0 = 192.168.0.2，组主 192.168.0.1，5 个端口全不通。
     * 组是活的（地址都拿上了），只是仪表不像"常驻服务端"——它要等我们开监听才反连 10922。
     * 以前只认 192.168.13. 这一段的复用，192.168.0.x 的咕咕行车机一律被判"不认这个网段"，
     * 于是拿着能用的组反而不开流。这里改成按介面名判定，跟网段无关。
     */
    private boolean selfOnP2pIface() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            if (en == null) return false;
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (ni == null || !ni.isUp()) continue;
                String nm = ni.getName();
                if (nm == null || !nm.startsWith("p2p")) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (!(a instanceof java.net.Inet4Address)) continue;
                    if (!a.getHostAddress().startsWith("127.")) return true;
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** 8.64：把网关上的仪表端口扫一遍，返回第一个通的端口号，全不通返回 0。 */
    private int probeDashPorts(String gw) {
        for (int p : Proto.DASH_PROBE_PORTS) {
            if (Net.portOpen(gw, p, 700)) return p;
        }
        return 0;
    }

    private volatile boolean dashProbing;
    /** 8.111：网关探测的真实结果。adoptDashNet 只按网段就认仪表，会把残留 P2P 组的假网关
     *  当成仪表（13:33 / 13:40 那两轮：192.168.13.1 五个端口全死还不组网）。这里记下命中的端口。 */
    private volatile int gwPortHit;
    private volatile long gwPortHitAt;
    private volatile String gwPortHost;

    /**
     * 8.64：网关自动认——不再只看 192.168.0./192.168.13. 两个写死的段，
     * 而是拿本机 wlan 地址推网关（x.y.z.1）再扫端口，通一个就认这台是仪表。
     * 命中后在 UI 线程回调 hit。全部不通就只留一条探测日志，不阻断组网流程。
     */
    private boolean probeDashNet(final Runnable hit) {
        if (dashProbing) return true;
        dashProbing = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final String self = anyWlanIp();
                    if (self == null) {
                        ui.post(new Runnable() { @Override public void run() {
                            line("· 网关探测：本机没有 wlan IPv4（还没连上仪表热点？）");
                        } });
                        return;
                    }
                    final String gw = Proto.gatewayOf(self);
                    final int port = probeDashPorts(gw);
                    gwPortHit = port;
                    gwPortHitAt = System.currentTimeMillis();
                    gwPortHost = gw;
                    ui.post(new Runnable() { @Override public void run() {
                        if (port > 0) {
                            p2pReady = true;
                            if (foundHost == null) foundHost = gw;
                            if (ipField != null) ipField.setText(foundHost);
                            line("· 网关探测：本机 " + self + " → " + gw + " 端口 " + port
                                    + " 通 → 直接连（" + Proto.modelName(Proto.DASH_MODEL_ID) + "）");
                            if (hit != null) hit.run();
                        } else {
                            line("· 网关探测：本机 " + self + " → " + gw
                                    + " 的 " + Proto.DASH_PROBE_PORTS.length + " 个仪表端口全不通"
                                    + "（可能不在仪表网段，或仪表还没开投屏）");
                        }
                    } });
                } catch (Throwable t) {
                    final String m = String.valueOf(t);
                    ui.post(new Runnable() { @Override public void run() { line("· 网关探测异常：" + m); } });
                } finally {
                    dashProbing = false;
                }
            }
        }, "dashprobe").start();
        return true;
    }

    private volatile int dashGen;   // 0=自动 1=25款(192.168.0.1) 2=老款(192.168.13.1)

    private TextView[] genChips;

    /** 车型胶囊配色：选中高亮，未选中暗底。 */
    private void refreshGenChips() {
        if (genChips == null) return;
        for (int i = 0; i < genChips.length; i++) {
            TextView c = genChips[i];
            if (c == null) continue;
            boolean on = (i == dashGen);
            c.setTextColor(on ? 0xFF0B1116 : 0xFFCFE7FF);
            c.setBackground(roundBg(on ? 0xFF7FD1AE : 0xCC16212E, 12, on ? 0xFF7FD1AE : 0xFF3A4E63));        }
    }

    private static final String[] GEN_NAMES = {"自动", "25款", "老款"};

    // ── 8.67 设置页里的分组标题 ──
    private ScrollView panelOverlay;

    private void openSettings() {
        if (panelOverlay == null) { line("· 设置页还没建好，稍等一下再点"); return; }
        refreshGenChips();
        buildVendorChips();
        panelOverlay.setVisibility(View.VISIBLE);
        refreshSilentBtn(); refreshBufBtn(); refreshTxBtn();
    }

    private TextView panelSectionTitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.parseColor("#7FD1AE"));
        t.setTextSize(12.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(12), 0, dp(4));
        return t;
    }

    /** 把主界面上已有的按钮搬进设置页的一列里（同一个 View，点击逻辑不用重写）。 */
    private void adoptIntoBox(Button b, LinearLayout box) {
        if (b == null || box == null) return;
        if (b.getParent() instanceof ViewGroup) ((ViewGroup) b.getParent()).removeView(b);
        b.setTextSize(13);
        b.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        lp.topMargin = dp(6);
        box.addView(b, lp);
    }

    // ── 8.67 车机互联：厂商拉起（从 Plus 的 VendorBootstrap 移植） ──
    private LinearLayout vendorRow;
    private TextView vendorState;
    private java.util.List<VendorBootstrap.Vendor> vendorList;

    private void buildVendorChips() {
        if (vendorRow == null) return;
        vendorRow.removeAllViews();
        try { vendorList = VendorBootstrap.scan(this); }
        catch (Throwable t) { vendorList = new java.util.ArrayList<VendorBootstrap.Vendor>(); }
        for (final VendorBootstrap.Vendor v : vendorList) {
            TextView c = new TextView(this);
            String name = v.brand == VendorBootstrap.Brand.XIAOMI ? "小米 CarWith"
                    : v.brand == VendorBootstrap.Brand.VIVO ? "vivo Jovi InCar"
                    : v.brand == VendorBootstrap.Brand.HONOR ? "荣耀车联" : "OPPO 车机";
            c.setText(name);
            c.setTextSize(11.5f);
            c.setGravity(Gravity.CENTER);
            c.setPadding(dp(8), dp(7), dp(8), dp(7));
            boolean ok = v.installed && v.enabled;
            c.setTextColor(ok ? 0xFF0B1116 : 0xFF9AA4B2);
            c.setBackground(roundBg(ok ? 0xFF7FD1AE : 0xFF1B2430, 10, ok ? 0xFF7FD1AE : 0xFF2E3D4C));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = dp(6);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    String nm = view instanceof TextView ? ((TextView) view).getText().toString() : "";
                    // 已经连着就别再踢一次：先断掉再看结果，用户按第二次才是重连
                    VendorBootstrap.Code code = VendorBootstrap.guide(MainActivity.this, v);
                    line("· 拉起「" + nm + "」→ " + code + "：" + VendorBootstrap.explain(code));
                    if (code == VendorBootstrap.Code.OK) {
                        setRun("✓ 已拉起 " + nm + "，在上面按提示连一次", C_OK);
                    } else {
                        setRun("× " + nm + " 没拉起来：" + VendorBootstrap.explain(code), C_BAD);
                    }
                    refreshVendorState();
                }
            });
            vendorRow.addView(c, lp);
        }
        refreshVendorState();
    }

    /**
     * 8.141 实验：厂商车联「拉起矩阵」，只在本机跑，不接仪表。
     *
     * 不预设协议：逐个厂商拉起，对比拉起前后本机 LISTEN 端口，看它到底开了哪一套
     * （CarLife 七端口 / 亿连 PXC / ICCOA 10113 / 未知端口），并对新端口做被动指纹；
     * 只有 7240 冒出来才接着跑 CarLife 握手。
     */
    private void doVendorLaunchTest() {
        if (localHuRunning) {
            line("· 厂商拉起矩阵已经在跑，等它出结果");
            return;
        }
        localHuRunning = true;
        line("");
        line("=== 厂商车联拉起矩阵：只在本机跑，不接仪表、不发 mDNS ===");
        line("  逐个拉起 CarWith / Car+ / vivo / 荣耀 / CarLife，看它们各自开了哪些端口");
        setRun("● 厂商拉起矩阵测试中…", C_RUN);
        VendorLaunchProbe.run(this, new VendorLaunchProbe.Sink() {
            @Override public void line(String s) { MainActivity.this.line(s); }
        }, new VendorLaunchProbe.Done() {
            @Override public void done(final boolean gotPicture, final String summary) {
                localHuRunning = false;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (gotPicture) {
                            setRun("✓ 已拉起并收到画面：" + summary, C_OK);
                        } else {
                            setRun("× 矩阵结果：" + summary, C_BAD);
                        }
                    }
                });
            }
        });
    }

    private volatile boolean localHuRunning;

    private void refreshVendorState() {
        if (vendorState == null) return;
        StringBuilder sb = new StringBuilder();
        if (vendorList != null) {
            for (VendorBootstrap.Vendor v : vendorList) {
                if (sb.length() > 0) sb.append("　|　");
                String shortName = v.brand == VendorBootstrap.Brand.XIAOMI ? "小米"
                        : v.brand == VendorBootstrap.Brand.VIVO ? "vivo"
                        : v.brand == VendorBootstrap.Brand.HONOR ? "荣耀" : "OPPO";
                sb.append(shortName).append(": ").append(v.status);
            }
        }
        vendorState.setText(sb.length() == 0 ? "没探到任何厂商组件" : sb.toString());
    }

    /** 手动指定车型时直连的网关；自动返回 null。 */
    private String genGateway() {
        if (dashGen == 1) return Proto.DASH_GW_25;
        if (dashGen == 2) return Proto.DASH_GW_OLD;
        return null;
    }

    /** 8.63：已在仪表网段 / 手动选了车型 → 直接定 host 跳过 P2P。命中返回 true。 */
    private boolean adoptDashNet() {
        String gw = genGateway();
        if (gw == null) {
            String self = dashLocalIp();
            if (self == null) return false;
            String guess = Proto.gatewayForSelf(self);
            if (guess == null) return false;
            // 8.111：网段对不代表网关就是仪表。必须以"端口真的通"为准，
            // 否则遇到残留 P2P 组（192.168.13.x 但组主早没了）会一直连一个死地址、还不去组网。
            // 没探过、换了网关、或结果过期，就先同步探一次（只有起投时花这 1~3 秒）
            if (gwPortHitAt == 0 || !guess.equals(gwPortHost)
                    || System.currentTimeMillis() - gwPortHitAt > 60000) {
                int p = probeDashPorts(guess);
                gwPortHit = p; gwPortHitAt = System.currentTimeMillis(); gwPortHost = guess;
                line("· 起投前先验网关 " + guess + "：" + (p > 0 ? "端口 " + p + " 通" : "5 个端口全不通"));
            }
            boolean verified = gwPortHit > 0 && guess.equals(gwPortHost)
                    && System.currentTimeMillis() - gwPortHitAt < 60000;
            if (!verified) {
                // 8.119：15:44 那轮就死在这。手机已经在 P2P 组里（192.168.13.20，组主 192.168.13.1），
                // 但仪表不是常驻服务端：它要等我们开监听才反连，所以"端口全不通"根本不是死组的证据。
                // 以前一律判死组去拆组重连，结果 removeGroup 报 wifi 正忙拆不掉、connect 又因为组已存在
                // 拿不到回调 → 卡在那儿一动不动。P2P 客户端地址就说明组是活的，先复用开监听。
                if (self.startsWith("192.168.13.") || selfOnP2pIface()) {
                    line("· 本机在 P2P 组里 " + self + "（组主 " + guess + "），仪表端口还没开——"
                            + "仪表是等我们开监听才反连的，先复用这个组直接开（15 秒 0 台仪表连入再拆组重连）");
                    gw = guess;
                    ui.postDelayed(new Runnable() { @Override public void run() {
                        if (Rig.roundNo > 0 || (rig != null && rig.ctrlClients() + rig.dataClients() > 0)) return;
                        line("· 复用的组 15 秒内 0 台仪表连入 → 确认是死组，拆掉重新组网");
                        stopRig();
                        doDirect(true);
                    } }, 15000);
                } else {
                    line("· 本机在 " + self + "（网关 " + guess + "），但 " + Proto.DASH_PROBE_PORTS.length
                            + " 个仪表端口全不通 → 不认这个网段，改走 Wi‑Direct 组网（残留组会被拆掉）");
                    return false;
                }
            }
            gw = guess;
            line("· 本机已在仪表网段（" + self + "），网关 " + gw + " 端口 " + gwPortHit
                    + " 通 → 直接连，不做组网");
        } else {
            line("· 车型手动选定「" + GEN_NAMES[dashGen] + "」→ 直接连 " + gw);
        }
        p2pReady = true;
        if (foundHost == null) foundHost = gw;
        final String h = foundHost;
        ui.post(new Runnable() { @Override public void run() { if (ipField != null) ipField.setText(h); } });
        return true;
    }

    private void bootPoll() {
        if (bootAutoDone || wasStreaming) return;
        updateWifiChip();
        if (!isWifiOn()) {
            // WiFi 关着就别扫了：每 3 秒再看一眼，开了立刻接上。这期间不消耗 90 秒预算，也不自动弹面板
            if (++wifiOffTicks % 10 == 1) line("· 启动自检暂停：WiFi 没开（点顶部红色胶囊可拉起开关）");
            ui.postDelayed(new Runnable() { @Override public void run() { bootPoll(); } }, 3000);
            return;
        }
        wifiOffTicks = 0;
        // 8.64：先按本机网段 + 端口探测认仪表，认出来就不用组网直接开；
        // 探测在后台跑，这一轮先让出去，没命中下一轮（3 秒后）继续
        if (!p2pReady && foundHost == null && dashGen == 0 && probeDashNet(new Runnable() {
            @Override public void run() {
                if (bootAutoDone || wasStreaming) return;
                bootAutoDone = true;
                line("");
                line("· 启动自检：网关就是仪表 → 不用点，直接开投屏");
                setRun("✓ 启动自检命中，正在开投屏…", C_OK);
                doStartAll();
            }
        })) {
            if (p2pReady) return;
            ui.postDelayed(new Runnable() { @Override public void run() { bootPoll(); } }, 3000);
            return;
        }
        if (bootPollTick++ >= 30) {
            line("· 启动自检：90 秒没查到仪表组网，先不自动扫（点「开始投屏」手动直连）");
            return;
        }
        P2p.queryGroup(this, new P2p.CbGroup() {
            @Override public void done(final boolean ok, final String detail) {
                ui.post(new Runnable() { @Override public void run() {
                    if (bootAutoDone || wasStreaming) return;
                    if (!ok) {
                        ui.postDelayed(new Runnable() { @Override public void run() { bootPoll(); } }, 3000);
                        return;
                    }
                    bootAutoDone = true;
                    String ip = detail.contains("组主地址 ")
                            ? detail.substring(detail.lastIndexOf(' ') + 1) : P2p.goIpGuess();
                    if (ip != null && ip.contains(".")) {
                        foundHost = ip;
                        final String ipFixed = ip;
                        ui.post(new Runnable() { @Override public void run() { if (ipField != null) ipField.setText(ipFixed); } });
                    }
                    p2pReady = true;
                    line("");
                    line("· 启动自检：仪表组网已在（" + detail + "）→ 不用点，直接开投屏");
                    setRun("✓ 启动自检命中，正在开投屏…", C_OK);
                    doStartAll();
                } });
            }
        });
    }

    /** 组网成功后每秒打一条心跳：进程若在组网瞬间被系统收走，日志会停在最后一条心跳处。 */
    private void startHeartbeat() {
        // 只在关键节点报一次（原来每秒一条，把日志区刷满了，正常跑的时候完全没必要）
        int[] marks = {1, 5, 15, 30, 60, 120};
        for (final int n : marks) {
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    line("♥ 组网后 " + n + "s 仍然存活");
                }
            }, 1000L * n);
        }
    }


    /** 无障碍的系统层真实状态：开关是关的，还是开着但服务没连上。 */
    private String accessibilityState() {
        try {
            String enabled = android.provider.Settings.Secure.getString(getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            boolean on = enabled != null && enabled.toLowerCase().contains("io.carbit.launcher");
            return on ? "系统开关=已启用，但服务没连上（多半是更新后绑定丢了，去设置里关掉再开一次）"
                      : "系统开关=未启用（设置 → 无障碍 → 极享 把开关打开）";
        } catch (Throwable t) { return "读不到状态 " + t; }
    }


    /** 亮屏后不一定已经解锁，锁着屏起不了投屏：等到真正解锁再重连，最多等 40 秒。 */
    private void resumeWhenUnlocked(final int attempt) {
        if (!wasStreaming) return;
        android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        boolean locked = km != null && km.isKeyguardLocked();
        if (locked && attempt < 20) {
            if (attempt == 0) line("· 还锁着屏，等解锁后自动重连（最多等 40 秒）");
            ui.postDelayed(new Runnable() { @Override public void run() { resumeWhenUnlocked(attempt + 1); } }, 2000);
            return;
        }
        if (rigAlive()) { line("· 投屏其实还活着，不用重连"); return; }
        line("√ 解锁了：自动重连投屏（不想自动就点「全部停止」）");
        doStartAll();
        // 重连后再确认一次，不行就再拉一遍
        ui.postDelayed(new Runnable() { @Override public void run() {
            if (wasStreaming && !rigAlive()) { line("· 第一次重连没起来，再试一次"); doStartAll(); }
        } }, 4000);
    }

    private boolean rigAlive() {
        return rig != null && rig.isRunning() && !Rig.starved();
    }

    /** 8.56：把当前缓冲深度刷到按钮上 */
    /** 8.57：把档位落到 Rig 上（运行中也能改，下一帧就按新深度走） */
    private void applyBufDepth() {
        Rig.rvDepthAuto = (bufDepth < 0);
        if (bufDepth > 0) Rig.rvDepth = bufDepth;
    }

    private void refreshBufBtn() {
        if (bufDepthBtn == null) return;
        if (bufDepth < 0) {
            bufDepthBtn.setText("缓冲：自动");
            bufDepthBtn.setTextColor(0xFF7FD1A0);
        } else {
            bufDepthBtn.setText("缓冲：" + bufDepth + "帧");
            bufDepthBtn.setTextColor(bufDepth <= 15 ? 0xFF7FD1A0 : (bufDepth <= 40 ? 0xFFD9C441 : 0xFFD98A41));
        }
    }

    /** 8.53：把当前推流方式刷到按钮上 */
    private void refreshTxBtn() {
        if (txModeBtn == null) return;
        txModeBtn.setText("推流：" + (txStreamMode ? "转码（点切换）" : "透传（点切换）"));
        txModeBtn.setTextColor(txStreamMode ? 0xFF7FB6E8 : 0xFF9AA4B2);
    }

    /** 8.52：把当前静默恢复方式刷到按钮上 */
    private void refreshSilentBtn() {
        if (silentModeBtn == null) return;
        silentModeBtn.setText("静默恢复：" + (silentHalfMode ? "半重连（点切换）" : "全量重连（点切换）"));
        silentModeBtn.setTextColor(silentHalfMode ? 0xFF7FD1A0 : 0xFFD9A441);
    }

    /** 8.141：把当前 P2P 策略刷到按钮上 */
    private void refreshP2pBtn() {
        if (p2pForceBtn == null) return;
        p2pForceBtn.setText(p2pForce
                ? "P2P 连接：强制（只走 Wi‑Fi Direct，扫不到也不退连热点）"
                : "P2P 连接：自动（P2P 不成会退一步连仪表热点）");
        p2pForceBtn.setTextColor(p2pForce ? 0xFF7FB6E8 : 0xFF9AA4B2);
    }

    /** 8.100：主线程卡顿探针。日志里只会看到"卡了 7.7 秒"，看不到卡在哪；这里每 400ms 往主线程
     *  投一个测时任务，它被拖多久就说明主线程被占多久，顺手带上当时的投屏计数，方便对上时间线。 */
    private void startStallProbe() {
        if (stallProbeOn) return;
        stallProbeOn = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (stallProbeOn) {
                    final long t0 = System.currentTimeMillis();
                    final java.util.concurrent.CountDownLatch latch =
                            new java.util.concurrent.CountDownLatch(1);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            try {
                                long d = System.currentTimeMillis() - t0;
                                if (d >= 1000 && System.currentTimeMillis() - lastStallReportAt >= 5000) {
                                    lastStallReportAt = System.currentTimeMillis();
                                    long pull = Rig.msSincePull();
                                    long car = Rig.msSinceCarFrame();
                                    line("· ⚠ 主线程卡顿 " + d + "ms（CarWith帧=" + Rig.carFrames()
                                            + " ｜距上一帧 " + (car < 0 ? "从未" : car + "ms")
                                            + " ｜仪表停拉 " + (pull < 0 ? "从未" : pull + "ms")
                                            + "）");
                                }
                            } catch (Throwable ignored) { }
                            latch.countDown();
                        }
                    });
                    try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignored) { }
                    try { Thread.sleep(400); } catch (Throwable ignored) { }
                }
            }
        }, "stall-probe");
        t.setDaemon(true);
        t.start();
    }

    /** 每 3 秒看一眼：投屏"活着"但其实收不到关键帧了（锁屏/熄屏后 CarWith 不再发 IDR），就整段重连。 */
    private void watchdogTick() {
        try {
            if (wasStreaming) {
                // 8.100：CarWith 帧一恢复就把"本机卡顿"两个标记清掉
                long cg0 = Rig.msSinceCarFrame();
                if (cg0 >= 0 && cg0 < 1500) { localStallSeen = false; localStallFixed = false; }
                if (rig == null || !rig.isRunning()) {
                    if (Rig.carFrames() > 0) { line("· 投屏断了，自动重连一次"); doStartAll(); }
                } else if (Rig.starved()) {
                    line("· 画面卡死（锁屏后 CarWith 不再发关键帧），自动重连一次");
                    doStartAll();
                } else if (Rig.pullSilent(2500) && !silentRebooting) {
                    // 8.36：仪表静默撒手——它既不要帧也不要心跳，但 TCP 还挂着，光等是等不回来的。
                    // 8.50：先开一个 15 秒观测窗口，什么都不做，只看它会不会自己回来。
                    // 这一步是为了区分"仪表 App 崩了/切走了"和"它在等我们某个东西"：
                    // 崩了就一直不说话；等东西的话，窗口里往往能看到它先探一下再恢复。
                    // 8.100：先分清"仪表撒手"还是"我们自己卡住了"。08:23 那份日志里仪表停拉 7.7 秒，
                    // 同一段时间 CarWith 帧只涨了 2 帧 —— 是整进程卡顿，却被按"仪表撒手"做了半重连。
                    long carGap = Rig.msSinceCarFrame();
                    if (carGap >= 12000 && !localStallFixed) {
                        localStallFixed = true;
                        line("· ⚠ CarWith 也断帧已 " + (carGap / 1000) + " 秒（仪表停拉 "
                                + (Rig.msSincePull() / 1000) + " 秒）→ 这不像仪表，当取流死了，全量重连一次");
                        silentRebooting = true;
                        doStopAll();
                        ui.postDelayed(new Runnable() { @Override public void run() {
                            silentRebooting = false;
                            autoReboot = true;
                            try { doStartAll(); } finally { autoReboot = false; }
                        } }, 1500);
                    } else if (carGap > 2500) {
                        if (!localStallSeen) {
                            localStallSeen = true;
                            line("· ⚠ 仪表停拉 " + (Rig.msSincePull() / 1000) + " 秒，但 CarWith 也断了 "
                                    + (carGap / 1000) + " 秒 → 更像本机卡顿/取流停，不判仪表撒手，先等它自己回");
                        }
                    } else if (!silentHalfMode) {
                        // 全量模式（8.48 及以前的老办法）：不观测，停掉取流整段重来。
                        // 8.52：既然半重连有风险（万一仪表就认“重开一次”），两种都留着，界面上按钮切。
                        if (silentFixes >= 3) {
                            if (!silentGaveUp) {
                                silentGaveUp = true;
                                line("· ⚠ 仪表已连续 3 次静默停拉（全量模式），不再自动重连了——"
                                        + "先排查是不是仪表那边自己退出了投屏，或 Wi-Fi 被蓝牙掐了");
                            }
                        } else {
                            silentFixes++;
                            silentRebooting = true;
                            line("· ⚠ 仪表停拉 " + (Rig.msSincePull() / 1000) + " 秒，全量重连第 " + silentFixes + " 次（当前是「全量重连」模式）");
                            doStopAll();
                            ui.postDelayed(new Runnable() { @Override public void run() {
                                silentRebooting = false;
                                autoReboot = true;
                                try { doStartAll(); } finally { autoReboot = false; }
                            } }, 1500);
                        }
                    } else if (!silentObserving) {
                        silentObserving = true;
                        silentObserveAt = System.currentTimeMillis();
                        long hb = Rig.msSinceHb();
                        line("");
                        line("· ⚠ 仪表停拉 " + (Rig.msSincePull() / 1000) + " 秒（心跳 "
                                + (hb < 0 ? "从未收到" : "已停 " + (hb / 1000) + " 秒") + "，TCP 未断）"
                                + "→ 先半重连再观测 6 秒");
                        // 8.59：把两条通道"停下来的时刻"对齐看——同一毫秒内一起死，说明是仪表侧
                        // 单个线程/进程僵住（它在读一条没写完的帧）；差几百毫秒，才可能是网络或我们这侧。
                        if (hb >= 0) {
                            long d = Rig.msSincePull() - hb;
                            line("   通道对齐：拉帧停 " + Rig.msSincePull() + "ms / 心跳停 " + hb
                                    + "ms / 差值 " + (d >= 0 ? "+" : "") + d + "ms");
                        }
                        // 8.51：不等 15 秒空耗。先只卸仪表侧会话（10930/10922/10921/10920），
                        // CarWith 取流和编码器保持不动，让仪表看到一条全新的 10930 再握手。
                        try { if (rig != null) rig.rearmSession(); } catch (Throwable ignored) { }
                    } else {
                        long waited = (System.currentTimeMillis() - silentObserveAt) / 1000;
                        if (!Rig.pullSilent(2500)) {
                            silentObserving = false;
                            line("· √ 仪表自己回来了（半重连后 " + waited + " 秒重新拉帧）——没重启取流，直接续上");
                        } else if (waited >= 6) {
                            silentObserving = false;
                            if (silentFixes >= 3) {
                                if (!silentGaveUp) {
                                    silentGaveUp = true;
                                    line("· ⚠ 仪表已连续 3 次静默停拉，不再自动重连了——"
                                            + "先排查是不是仪表那边自己退出了投屏，或 Wi-Fi 被蓝牙掐了");
                                }
                            } else {
                                silentFixes++;
                                silentRebooting = true;
                                long hb = Rig.msSinceHb();
                                line("· ⚠ 半重连后观测满 6 秒，仪表仍不拉帧"
                                        + (hb < 0 ? "（心跳从未收到）" : "（心跳已停 " + (hb / 1000) + " 秒）")
                                        + "→ 判定它真撒手，全量重连第 " + silentFixes + " 次");
                                doStopAll();
                                ui.postDelayed(new Runnable() { @Override public void run() {
                                    silentRebooting = false;
                                    autoReboot = true;
                                    try { doStartAll(); } finally { autoReboot = false; }
                                } }, 1500);
                            }
                        } else {
                            line("   …观测 " + waited + "s：仍无 0x0072（心跳 "
                                    + (Rig.msSinceHb() < 0 ? "从未" : "停 " + (Rig.msSinceHb() / 1000) + "s")
                                    + "），TCP 未断");
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        ui.postDelayed(new Runnable() { @Override public void run() { watchdogTick(); } }, 1500);
    }

    private TextView pvModeBadge, pvTapChip, pvToneChipRef, pvOutChip;
    private LinearLayout chipRow;
    private int touchMode;   // 0=按下+移动+抬(40/90ms) 1=快(按下+抬 同一拍) 2=慢(按下,150ms,抬) 3=只发按下

    // ── 8.134：触控微调（通用解）──
    // 预览框 → 画面坐标的换算本身是「等比 + 居中留边」，只要视频尺寸准就不会偏。
    // 但 CarLife 到底按哪个空间解释 9340 的触控点，是它自己的事，各机型/各版本会差一点点，
    // 表现为"能点，但点右边偏右、越靠边越偏"。既不能写死某个机型，也不能靠猜，
    // 就给一组可调的 比例/偏移（存在本机，默认 1.000 / 0.0% = 完全等于原行为），一次调好以后一直用。
    private float calKx = 1f, calKy = 1f, calOx = 0f, calOy = 0f;
    private boolean calLoaded;

    private void loadCal() {
        if (calLoaded) return;
        calLoaded = true;
        try {
            android.content.SharedPreferences p = getSharedPreferences("rig", MODE_PRIVATE);
            calKx = p.getInt("calKx", 1000) / 1000f;
            calKy = p.getInt("calKy", 1000) / 1000f;
            calOx = p.getInt("calOx", 0) / 1000f;
            calOy = p.getInt("calOy", 0) / 1000f;
        } catch (Throwable ignored) { }
    }

    private void saveCal() {
        try {
            getSharedPreferences("rig", MODE_PRIVATE).edit()
                    .putInt("calKx", Math.round(calKx * 1000))
                    .putInt("calKy", Math.round(calKy * 1000))
                    .putInt("calOx", Math.round(calOx * 1000))
                    .putInt("calOy", Math.round(calOy * 1000))
                    .apply();
        } catch (Throwable ignored) { }
    }

    /** 把画面坐标按微调参数再算一遍：x' = x*kx + ox*W，y' = y*ky + oy*H。默认参数下结果与输入完全相同。 */
    private void applyCal(int[] pt) {
        loadCal();
        if (calKx == 1f && calKy == 1f && calOx == 0f && calOy == 0f) return;
        int w = touchW(), h = touchH();
        int x = Math.round(pt[0] * calKx + calOx * w);
        int y = Math.round(pt[1] * calKy + calOy * h);
        pt[0] = x < 0 ? 0 : (x > w - 1 ? w - 1 : x);
        pt[1] = y < 0 ? 0 : (y > h - 1 ? h - 1 : y);
    }

    private long touchDownAt;
    // 拖动（滑动手势）：DOWN 只在真正判定为拖动时才补发，起点/当前点分开送
    private boolean dragging;
    /** 8.81：本次拖动已经发了多少帧中间 MOVE（用来诊断"滑不动"） */
    private int dragMoveCount;
    private float dragFromX, dragFromY;
    private long dragLastSendAt;

    /**
     * 8.65 修正：CarLife 触控通道吃的是「画面坐标」（视频像素 0..targetW/0..targetH），
     * 必须原样送，套屏幕映射会全部越界 → 仪表那端什么都点不到。只做夹紧，不再缩放。
     */
    /** 8.68：触控坐标系 = CarWith 实际出流尺寸（SPS 解出来的），没有才退回仪表要的尺寸。 */
    private int touchW() { return H264Preview.videoW(FakeHu.targetW); }

    private int touchH() { return H264Preview.videoH(FakeHu.targetH); }

    private int cx(int v) { return v < 0 ? 0 : (v > touchW() - 1 ? touchW() - 1 : v); }

    private int cy(int v) { return v < 0 ? 0 : (v > touchH() - 1 ? touchH() - 1 : v); }

    private int mapX_old(int v) { return Math.round(mapSx(v)); }

    /**
     * 画面像素 → 注入/触控用的屏幕像素。三种坐标系：
     *  0 等比：min(屏宽/画面宽, 屏高/画面高) 等比缩放 + 居中留黑边 —— 换任何分辨率都不会把画面拉歪（8.62 默认）
     *  1 屏幕：X/Y 各自独立拉伸到整屏（旧行为，只有画面比例==屏幕比例时才对）
     *  2 画面：原样透传（给 CarLife 通道直接吃画面坐标用）
     */
    private float[] mapToScreen(int vx, int vy) {
        int sw = screenW(), sh = screenH();
        // 8.72：这里以前拿 FakeHu.targetW/targetH（仪表声明尺寸，默认 800x480）当"视频宽度"用，
        // 而传进来的是视频空间坐标（SPS 实测 1024x576）→ 比例被放大 1202/800=1.5 倍，
        // 落点整体右移、越靠右偏得越多。17:18 那份 RR500S 日志里 1202x713 屏、画面 (621,184)
        // 被算到 (933,273)，实测就是"有点偏右"。改成用真实视频尺寸，这层换算就和机型无关。
        int vw = Math.max(1, touchW()), vh = Math.max(1, touchH());
        if (touchSpace == 2) return new float[]{vx, vy};
        if (touchSpace == 1) return new float[]{vx * sw / (float) vw, vy * sh / (float) vh};
        float s = Math.min(sw / (float) vw, sh / (float) vh);
        return new float[]{vx * s + (sw - vw * s) / 2f, vy * s + (sh - vh * s) / 2f};
    }

    private float mapSx(int v) { return mapToScreen(v, 0)[0]; }

    private float mapSy(int v) { return mapToScreen(0, v)[1]; }
    private View pvDot;
    private AspectBox pvWrapBox;

    /** 8.75：预览框长宽比必须跟真实视频一致。写死 1024:608 去显示 1920x1080 的流，
     *  画面在横向上被压扁，手指点的位置就跟 CarWith 里看到的位置错开（用户说的"飘逸"）。
     *  每次触摸前同步一次，尺寸一变就改比例重排。 */
    private void syncPreviewRatio() {
        if (pvWrapBox == null) return;
        int vw = touchW(), vh = touchH();
        if (vw > 0 && vh > 0) pvWrapBox.setRatio(vw, vh);
    }
    /** 在预览画面上打一个落点十字，用来核对"是不是点飘了"。 */
    private static final String[] SPACE_NAMES = {"等比", "屏幕", "画面"};
    private int touchSpace = 0;
    private TextView pvSpaceChip;

    private static final String[] TOUCH_NAMES = {"正常", "快点", "慢点", "仅按下"};
    private static final String[] TOUCH_DESC = {
            "按下 → 同点移动(40ms) → 抬起(90ms)",
            "按下 → 抬起（同一拍，无移动）",
            "按下 → 等 150ms → 抬起（无移动）",
            "只发按下，不发抬起"};

    /** 胶囊按钮和长按都走这里，保证状态与提示一致。 */
    private void cycleTouchMode() {
        touchMode = (touchMode + 1) % TOUCH_NAMES.length;
        String msg = "触摸序列：" + TOUCH_NAMES[touchMode] + "（" + TOUCH_DESC[touchMode] + "）";
        line("· " + msg);
        if (pvModeBadge != null) pvModeBadge.setVisibility(touchMode == 3 ? View.VISIBLE : View.GONE);
        if (pvTapChip != null) {
            pvTapChip.setText("触摸:" + TOUCH_NAMES[touchMode]);
            pvTapChip.setTextColor(touchMode == 0 ? 0xFFCFE7FF : 0xFFFFD60A);
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    /** 8.134：把当前微调参数写成一行文字，给校准对话框实时显示。 */
    private void calRefresh(TextView tv) {
        if (tv == null) return;
        int pw = pvWrapBox == null ? 0 : pvWrapBox.getWidth();
        int ph = pvWrapBox == null ? 0 : pvWrapBox.getHeight();
        tv.setText("x′ = x×" + String.format(java.util.Locale.US, "%.3f", calKx)
                + String.format(java.util.Locale.US, " %+.1f", calOx * 100) + "%W\n"
                + "y′ = y×" + String.format(java.util.Locale.US, "%.3f", calKy)
                + String.format(java.util.Locale.US, " %+.1f", calOy * 100) + "%H\n"
                + "画面 " + touchW() + "x" + touchH() + "　预览 " + pw + "x" + ph
                + "\n（默认 1.000 / +0.0% = 不动。调到两头还偏，说明是 CarLife 换了坐标空间，"
                + "把日志里「点 画面(…) 屏 …」那行发我）");
    }

    /** 8.134：触控校准。四根滑杆：X/Y 各自的比例和偏移，改完立刻生效并存本机。 */
    private void openTouchCalDialog() {
        loadCal();
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(4), dp(18), dp(4));

        final TextView tv = new TextView(this);
        tv.setTextSize(11);
        tv.setTextColor(0xFF9FD3C0);
        box.addView(tv);

        final int[] mins = {900, -100, 900, -100};
        final int[] maxs = {1100, 100, 1100, 100};
        final String[] names = {"X 比例（‰，1000=不动）", "X 偏移（‰ 画面宽，往右为正）",
                "Y 比例（‰，1000=不动）", "Y 偏移（‰ 画面高，往下为正）"};
        final int[] init = {Math.round(calKx * 1000), Math.round(calOx * 1000),
                Math.round(calKy * 1000), Math.round(calOy * 1000)};
        for (int i = 0; i < 4; i++) {
            TextView lab = new TextView(this);
            lab.setTextSize(11);
            lab.setTextColor(0xFF8FA3B8);
            lab.setText(names[i]);
            lab.setPadding(0, dp(6), 0, 0);
            box.addView(lab);
            android.widget.SeekBar sb = new android.widget.SeekBar(this);
            sb.setMax(maxs[i] - mins[i]);
            sb.setProgress(init[i] - mins[i]);
            final int idx = i;
            sb.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(android.widget.SeekBar s, int p, boolean fromUser) {
                    int v = mins[idx] + p;
                    if (idx == 0) calKx = v / 1000f;
                    else if (idx == 1) calOx = v / 1000f;
                    else if (idx == 2) calKy = v / 1000f;
                    else calOy = v / 1000f;
                    saveCal();
                    calRefresh(tv);
                }
                @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
                @Override public void onStopTrackingTouch(android.widget.SeekBar s) {
                    line("· 触控校准 kx=" + String.format(java.util.Locale.US, "%.3f", calKx)
                            + " ky=" + String.format(java.util.Locale.US, "%.3f", calKy)
                            + " ox=" + String.format(java.util.Locale.US, "%+.1f", calOx * 100) + "%"
                            + " oy=" + String.format(java.util.Locale.US, "%+.1f", calOy * 100) + "%");
                }
            });
            box.addView(sb);
        }
        calRefresh(tv);

        new android.app.AlertDialog.Builder(this)
                .setTitle("触控校准（点偏了才动）")
                .setView(scrollWrap(box))
                .setPositiveButton("好", null)
                .setNeutralButton("复位 1.000/+0.0%", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        calKx = calKy = 1f; calOx = calOy = 0f;
                        saveCal();
                        line("· 触控校准已复位（1.000 / +0.0%）");
                    }
                })
                .show();
    }

    /** 对话框内容偶尔比屏幕高，包一层滚动，避免小屏上「好」被顶出去。 */
    private View scrollWrap(View v) {
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private void markTouch(int vx, int vy) {
        try {
            if (pvDot == null || pvDot.getParent() == null) return;
            View wrap = (View) pvDot.getParent();
            int w = wrap.getWidth(), h = wrap.getHeight();
            if (w <= 0) return;
            pvDot.setVisibility(View.VISIBLE);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pvDot.getLayoutParams();
            // 8.134：落点圈以前按仪表声明的尺寸（800x480/1024x608）换算，而触摸用的是实际出流尺寸
            // （比如 1024x384），两边不一致时这个红点本身就画偏了——拿它当"漂不漂"的参照会误导。
            int vw = Math.max(1, touchW()), vh = Math.max(1, touchH());
            lp.leftMargin = Math.max(0, vx * w / vw - dp(7));
            lp.topMargin = Math.max(0, vy * h / vh - dp(7));
            pvDot.setLayoutParams(lp);
            pvDot.removeCallbacks(dotHide);
            pvDot.postDelayed(dotHide, 900);
        } catch (Throwable ignored) { }
    }

    private final Runnable dotHide = new Runnable() { @Override public void run() {
        if (pvDot != null) pvDot.setVisibility(View.INVISIBLE);
    } };

    private boolean hasP2pPerm() {
        try {
            if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
            if (android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
        } catch (Throwable t) {
            return false;
        }
        return true;
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != RC_P2P_PERM) return;
        boolean ok = res.length > 0 && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        int target = permResume;
        permResume = 0;
        if (!ok) {
            line("权限未授予，p2p 建不了组（可在系统设置里给“附近设备”权限后重试）");
            if (directBtn != null) directBtn.setBusy(false, null);
            if (target == 3) setRun("✗ 没给权限，投屏取消", C_BAD);
            return;
        }
        // 只授了一半（比如给了位置没给“附近设备”）：再要一次会弹窗循环，直接说清楚停在这里
        if (!hasP2pPerm()) {
            line("权限只授了一部分（还差“附近设备”），去系统设置里补上再来");
            if (directBtn != null) directBtn.setBusy(false, null);
            if (target == 3) setRun("✗ 权限不全，投屏取消", C_BAD);
            return;
        }
        line("权限已授权 → 接着刚才那一步走");
        if (target == 3) {
            ui.postDelayed(new Runnable() { @Override public void run() { doStartAll(); } }, 300);
        } else if (target == 2) {
            ui.postDelayed(new Runnable() { @Override public void run() { doDirect(); } }, 300);
        } else {
            ui.postDelayed(new Runnable() { @Override public void run() { doIccoa(); } }, 300);
        }
    }

    private void probe10113() {
        new Thread(new Runnable() {
            @Override public void run() {
                line("--- 试探 10113 ---");
                List<String> cands = new ArrayList<String>();
                cands.add("127.0.0.1");
                cands.add("192.168.49.1");
                cands.add("192.168.49.23");
                for (String ip : Net.localIpv4()) {
                    String a = ip.contains(" ") ? ip.substring(ip.indexOf(' ') + 1) : ip;
                    if (!cands.contains(a)) cands.add(a);
                }
                for (String h : cands) {
                    Net.tap(h, Proto.ICCOA_PORT, new Net.Log() {
                        @Override public void line(String s) { MainActivity.this.line(s); }
                    });
                }
                line("--- 试探结束。有回包=协议同源，可继续；全超时=p2p 地址仍不可用 ---");
                setRun("单机试探结束（看日志结论）", C_OK);
            }
        }, "iccoa").start();
    }

    /** 探针成功后立刻判断 RV 通道方向：仪表是监听方还是连接方。 */
    private void rvDirection(final String host) {
        new Thread(new Runnable() {
            @Override public void run() {
                line("--- RV 通道方向探测 ---");
                for (int p : Proto.RV_PORTS) {
                    boolean open = Net.portOpen(host, p, 1500);
                    line("  " + host + ":" + p + (open ? "  仪表在监听（手机需连入）" : "  无人监听（应等仪表连来手机）"));
                }
                line("--- 方向探测结束 ---");
            }
        }, "rvdir").start();
    }

    private void doListen() {
        if (!listeners.isEmpty()) {
            line("监听已在运行。");
            return;
        }
        line("");
        line("=== 被动监听 10920-10922 + RV 10710/10711 ===");
        setRun("● 监听中：等仪表连入 1092x / 1071x", C_RUN);
        for (int[] ports : new int[][]{Proto.PXC_PORTS, Proto.RV_PORTS}) {
            for (int p : ports) {
                Net.Listener l = Net.listen(p, this);
                listeners.add(l);
                l.start();
            }
        }
        line("现在去仪表上操作：按仪表按键进入投屏/扫码流程，让它主动连手机。");
    }

    private void stopListen() {
        if (listeners.isEmpty()) {
            line("没有在跑的监听。");
            setRun("没有在跑的监听", C_IDLE);
            return;
        }
        for (Net.Listener l : listeners) l.stop();
        listeners.clear();
        line("监听已停止。");
        setRun("监听已停止（可点“推送日志到NAS”）", C_OK);
    }

    private String dashInfoText(String ssid, String pwd, String modelId, String sn, String uuid) {
        return "仪表热点  " + ssid + "   密码  " + pwd + "\n"
                + "modelid " + modelId + "   sn " + sn + "\n"
                + "UUID " + uuid;
    }

    // ---------------- CarWith 调起与捕获 ----------------

    private void pickCarWith() {
        final List<String[]> list = CarWith.all(this);
        line("");
        line("=== 车机互联类应用（已安装）===");
        if (list.isEmpty()) {
            line("一个都没扫到。CarWith 是小米系统内置件（com.miui.carlink），没有桌面图标，");
            line("入口在 设置 → 连接与共享 → CarWith。也可以手动输入包名试");
            manualPackage();
            return;
        }
        for (String[] r : list) line("  · " + r[1] + "  (" + r[0] + ")");
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) items[i] = list.get(i)[1] + "\n" + list.get(i)[0];
        new android.app.AlertDialog.Builder(this)
                .setTitle("调起哪个")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which) {
                        openPkg(list.get(which)[0], list.get(which)[1]);
                    }
                })
                .setNeutralButton("手动输入包名", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { manualPackage(); }
                })
                .show();
    }

    /** 先走启动器入口，不行就列出该包所有导出 Activity 让人挑。 */
    private void openPkg(String pkg, String label) {
        if (CarWith.launch(this, pkg)) {
            line("已调起 " + label + " (" + pkg + ")");
            Toast.makeText(this, "起来后点\u201c开始捕获\u201d，系统弹窗选\u201c仅此应用\u201d", Toast.LENGTH_LONG).show();
            return;
        }
        final List<String> acts = CarWith.activities(this, pkg);
        if (acts.isEmpty()) {
            line(pkg + " 没有可用的启动入口（可能需要在系统设置里打开）");
            return;
        }
        line(pkg + " 没有启动器入口，列出其 " + acts.size() + " 个 Activity");
        new android.app.AlertDialog.Builder(this)
                .setTitle("选一个 Activity 启动")
                .setItems(acts.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which) {
                        boolean ok = CarWith.launchActivity(MainActivity.this, pkg, acts.get(which));
                        line((ok ? "已启动 " : "启动失败 ") + acts.get(which));
                    }
                })
                .show();
    }

    private void manualPackage() {
        final EditText e = new EditText(this);
        e.setHint("com.miui.carlink");
        e.setSingleLine(true);
        e.setTextColor(Color.WHITE);
        new android.app.AlertDialog.Builder(this)
                .setTitle("手动输入包名")
                .setView(e)
                .setPositiveButton("启动", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String pkg = e.getText().toString().trim();
                        if (pkg.isEmpty()) return;
                        if (!CarWith.installed(MainActivity.this, pkg)) {
                            line("没有安装 " + pkg);
                            return;
                        }
                        openPkg(pkg, CarWith.label(MainActivity.this, pkg));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void requestCapture() {
        try {
            android.media.projection.MediaProjectionManager mpm =
                    (android.media.projection.MediaProjectionManager)
                            getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), 21);
        } catch (Throwable t) {
            line("请求录屏授权失败: " + t.getMessage());
        }
    }

    private void startCaptureNow(int resultCode, android.content.Intent data) {
        if (capture != null && capture.isRunning()) {
            line("捕获已经在跑");
            return;
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        if (w % 2 != 0) w--;
        if (h % 2 != 0) h--;
        capture = new Capture();
        boolean ok = capture.start(this, resultCode, data, w, h, dm.densityDpi,
                new Capture.Log() {
                    @Override public void line(String s) { MainActivity.this.line(s); }
                },
                new Capture.Preview() {
                    @Override public void onFrame(final android.graphics.Bitmap bmp, final int frames, final double fps) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (previewTexture != null) previewTexture.setVisibility(View.GONE);
                                if (previewView != null) previewView.setImageBitmap(bmp);
                            }
                        });
                    }
                });
        if (ok) {
            line("捕获尺寸 " + w + "x" + h + "，已接入 ImageReader；下一步接 MediaCodec H264 推 10710");
        }
    }

    private void stopCapture() {
        if (capture == null || !capture.isRunning()) {
            line("没有在跑的捕获");
            return;
        }
        line("停止捕获：共 " + capture.frames() + " 帧，平均 "
                + String.format(Locale.US, "%.1f", capture.fps()) + " fps");
        capture.stop();
        capture = null;
    }

    // ---------------- CarWith 取证：解剖 / 逐页截帧 --------------

    private static final String PKG_CARWITH = "com.miui.carlink";
    private static final String PKG_CARLIFE = "com.baidu.carlife.xiaomi";

    /** 把 CarWith 的全部组件摊开打印，并自动推一份 txt 到 NAS。 */
    private void dissect() {
        line("");
        line("=== 解剖 CarWith ===");
        setRun("● 运行中：解剖 CarWith 组件", C_RUN);
        new Thread(new Runnable() {
            @Override public void run() {
                StringBuilder all = new StringBuilder();
                String[] pkgs = new String[]{PKG_CARWITH, PKG_CARLIFE};
                for (String pkg : pkgs) {
                    if (!CarWith.installed(MainActivity.this, pkg)) {
                        line("跳过（未安装）" + pkg);
                        continue;
                    }
                    line("");
                    all.append(Dump.report(MainActivity.this, pkg, new Dump.Log() {
                        @Override public void line(String s) { MainActivity.this.line(s); }
                    })).append("\n\n");
                }
                if (all.length() == 0) return;
                String name = "dump-" + ts() + ".txt";
                pushBytes(all.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), name);
                setRun("解剖完成（结果已尝试推 NAS，见上方日志）", C_OK);
            }
        }, "dissect").start();
    }

    /**
     * 逐页试启：把 CarWith 每个导出 Activity 依次拉到前台，1.4s 后截一帧推 NAS。
     * 人不用盯着屏幕，日志 + 图片会把"这个 App 到底有哪些页面"直接摊出来。
     */
    private void sweep() {
        if (capture == null || !capture.isRunning()) {
            line("先点「开始捕获」并授权——逐页截帧要靠 MediaProjection 出图");
            return;
        }
        line("");
        line("=== 逐页试启 CarWith 并截帧 ===");
        setRun("● 运行中：逐页试启 + 截帧", C_RUN);
        new Thread(new Runnable() {
            @Override public void run() {
                List<String> acts = Dump.allActivities(MainActivity.this, PKG_CARWITH);
                if (acts.isEmpty()) {
                    line("拿不到 " + PKG_CARWITH + " 的 Activity 列表（可能被系统隐藏）");
                    return;
                }
                int total = acts.size();
                line("共 " + total + " 个 Activity，导出的一律试启");
                int shots = 0;
                for (int i = 0; i < total; i++) {
                    String tag = acts.get(i);
                    String cls = tag.substring(2);
                    boolean exported = tag.charAt(0) == 'E';
                    String seq = "[" + (i + 1) + "/" + total + "] ";
                    if (!exported) {
                        line(seq + "跳过（未导出，第三方拉不起）" + cls);
                        continue;
                    }
                    String err = launchErr(cls);
                    if (err != null) {
                        line(seq + "起不来 " + shortName(cls) + " : " + err);
                        continue;
                    }
                    line(seq + "已启动 " + shortName(cls));
                    sleep(1400);
                    android.graphics.Bitmap b = capture.snap();
                    if (b == null) {
                        line("      没抓到帧（可能这页是空的/还在加载）");
                        continue;
                    }
                    String nm = "shot-" + pad(i) + "-" + safe(shortName(cls)) + ".jpg";
                    shots++;
                    uploadShot(b, nm);
                    sleep(250);
                }
                line("=== 结束：成功截了 " + shots + " 张，已推 NAS ===");
                setRun("逐页试启完成：截 " + shots + " 张", shots > 0 ? C_OK : C_BAD);
                ui.post(new Runnable() {
                    @Override public void run() {
                        try {
                            android.content.Intent back = new android.content.Intent(
                                    MainActivity.this, MainActivity.class);
                            back.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                            startActivity(back);
                        } catch (Throwable ignored) { }
                    }
                });
            }
        }, "sweep").start();
    }

    /** 手动截当前一帧推 NAS（比如手动在 CarWith 里翻到某页后按）。 */
    private void snapUpload() {
        if (capture == null || !capture.isRunning()) {
            line("先点「开始捕获」并授权");
            return;
        }
        final android.graphics.Bitmap b = capture.snap();
        if (b == null) {
            line("还没有画面，等一两秒再按");
            return;
        }
        line("抓帧 " + b.getWidth() + "×" + b.getHeight() + "，正在推");
        setRun("● 上传中：抓帧", C_RUN);
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = uploadShot(b, "frame-" + ts() + ".jpg");
                setRun(ok ? "✓ 抓帧已上传" : "抓帧上传失败（已存本地）", ok ? C_OK : C_BAD);
            }
        }, "snap-up").start();
    }

    /** 启动指定 Activity，成功返回 null，失败返回原因。 */
    private String launchErr(String cls) {
        try {
            android.content.Intent i = new android.content.Intent();
            i.setClassName(PKG_CARWITH, cls);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return null;
        } catch (Throwable t) {
            String m = t.getMessage();
            return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
        }
    }

    /** 推一张 JPEG：先外网、再内网，都不行就落本地下载目录。 */
    private boolean uploadShot(android.graphics.Bitmap b, String name) {
        byte[] jpg = jpeg(b);
        if (jpg == null) return false;
        String[] cfg = nasCfg();
        String base = trimSlash(cfg[0]);
        String lan = trimSlash(cfg[1]);
        boolean ok = !base.isEmpty() && doUpload(base, name, jpg, cfg[2]);
        if (!ok && !lan.isEmpty() && !lan.equals(base)) {
            line("外网不通，回退内网: " + name);
            ok = doUpload(lan, name, jpg, cfg[2]);
        }
        if (!ok) {
            saveToDownloads(name, jpg);
            line("两条地址都没推上去，已存本地 下载/CarbitProbe/" + name);
        }
        return ok;
    }

    private void pushBytes(byte[] data, String name) {
        String[] cfg = nasCfg();
        String base = trimSlash(cfg[0]);
        String lan = trimSlash(cfg[1]);
        line("");
        line("推送 " + name + "  " + data.length + "B");
        boolean ok = !base.isEmpty() && doUpload(base, name, data, cfg[2]);
        if (!ok && !lan.isEmpty() && !lan.equals(base)) ok = doUpload(lan, name, data, cfg[2]);
        if (!ok) line("没推上去：确认网络与 NAS 地址");
    }

    private byte[] jpeg(android.graphics.Bitmap b) {
        try {
            int max = 720;
            int w = b.getWidth(), h = b.getHeight();
            android.graphics.Bitmap out = b;
            if (w > max && w > 0) {
                int nw = max;
                int nh = (int) ((long) h * max / w);
                if (nh < 1) nh = 1;
                out = android.graphics.Bitmap.createScaledBitmap(b, nw, nh, true);
            }
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 68, bo);
            if (out != b) out.recycle();
            return bo.toByteArray();
        } catch (Throwable t) {
            line("JPEG 编码失败: " + t.getMessage());
            return null;
        }
    }

    private static String ts() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
    }

    private static String pad(int i) {
        return i < 10 ? "0" + i : String.valueOf(i);
    }

    private static String shortName(String cls) {
        int p = cls.lastIndexOf('.');
        return p >= 0 ? cls.substring(p + 1) : cls;
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (Throwable ignored) { }
    }

    private void scanQr() {
        if (!requireWifi("扫码")) return;
        startActivityForResult(new android.content.Intent(this, ScanActivity.class), 11);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 21) {
            if (resultCode == RESULT_OK && data != null) {
                startCaptureNow(resultCode, data);
            } else {
                line("录屏授权被取消");
            }
            return;
        }
        if (requestCode != 11 || resultCode != RESULT_OK || data == null) return;
        String qr = data.getStringExtra("qr");
        if (qr == null) return;
        line("");
        line("=== 扫到二维码 ===");
        line(qr);
        android.net.Uri u = android.net.Uri.parse(qr);
        String ssid = u.getQueryParameter("ssid");
        String pwd = u.getQueryParameter("pwd");
        String modelId = u.getQueryParameter("modelid");
        String sn = u.getQueryParameter("sn");
        if (ssid == null || pwd == null) {
            line("这条码里没有 ssid/pwd，可能不是仪表配网码");
            Toast.makeText(this, "识别到的内容不含 Wi-Fi 信息", Toast.LENGTH_LONG).show();
            return;
        }
        String uuid = u.getQueryParameter("uuid");
        String qrName = u.getQueryParameter("name");
        String qrMac = u.getQueryParameter("mac");
        P2p.wantName = qrName;
        P2p.wantMac = qrMac;
        if (qrName != null || qrMac != null) line("码里的 P2P 目标：name=" + qrName + " mac=" + qrMac);
        // 8.31：不再只显示 —— 扫码值直接接管成当前仪表身份并落盘，下次开 App 自动带上
        Proto.DASH_SSID = ssid;
        Proto.DASH_PWD = pwd;
        if (modelId != null && modelId.length() > 0) Proto.DASH_MODEL_ID = modelId;
        if (sn != null && sn.length() > 0) Proto.DASH_SN = sn;
        if (uuid != null && uuid.length() > 0) Proto.DASH_UUID = uuid;
        saveDashPrefs();
        line("· 已接管仪表身份：modelid=" + Proto.DASH_MODEL_ID + "  sn=" + Proto.DASH_SN
                + "  uuid=" + Proto.DASH_UUID + "（已存盘，下次开 App 不用再扫）");
        infoView.setText(dashInfoText(Proto.DASH_SSID, Proto.DASH_PWD,
                Proto.DASH_MODEL_ID, Proto.DASH_SN, Proto.DASH_UUID));
        line("ssid=" + ssid + "  pwd=" + pwd + "  modelid=" + modelId + "  sn=" + sn);
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("wifi", pwd));
            Toast.makeText(this, "已识别并复制密码 " + pwd + "，去连 " + ssid, Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
        }
        // 8.127：按码的内容分策略，不一刀切
        //   新码（250GT 一类：带 mac + VOGE-5G-*/WPA2）→ 先连热点，并用 MAC 锁 BSSID，不通再 P2P
        //   老码（DS625X：无 mac、VOGE-*/WPA-PSK）        → 先 P2P，不通再热点
        String auth = u.getQueryParameter("auth");
        String action = u.getQueryParameter("action");
        boolean fiveG = ssid != null && ssid.toUpperCase().contains("-5G-");
        boolean hasMac = qrMac != null && qrMac.trim().length() == 17;
        dashWifiBssid = hasMac ? qrMac.trim() : null;
        dashWifiRetriedNoBssid = false;
        line("· 码参数：auth=" + auth + "  action=" + action + "  mac=" + qrMac
                + "  " + (fiveG ? "5GHz 热点" : "2.4G 热点"));
        // 8.128：恢复 P2P 优先。8.127 让"带 mac 的码"先连热点，P2P 扫描整段不出现，
        // 现场看着就像"Wi-Fi Direct 扫描被删了"。码之间的差异只留在"热点兜底怎么连"上。
        final boolean hotspotFirst = false;
        hotspotTried = false;
        dashSsidTail = Proto.ssidTail(ssid);
        if (hasMac) line("· 热点兜底时会用码里的 MAC 锁 BSSID；P2P 仍然优先");
        else line("· 这张码没带 mac（部分批次没有）→ 热点兜底先按 SSID 连，连上后再用真 BSSID 后两字节对尾号 "
                + dashSsidTail + " 验一次");
        // 8.129：码内自洽校验 —— 厂商用 MAC 末四位当 SSID 后缀（13d1/b98c 都对得上），
        // 不一致说明这张码贴错车或者扫串了。
        if (hasMac) {
            String s4 = Proto.ssidTail(ssid);
            if (Proto.ssidTailMatchesMac(ssid, qrMac)) {
                line("· 校验通过：SSID 末四位 " + s4 + " = mac 末四位 " + s4 + "，这张码和这台车对得上");
            } else {
                line("！注意：SSID 末四位 " + s4 + " 与 mac 后两字节对不上，码可能贴错车 / 扫串了");
            }
        } else {
            line("· 这张码没有 mac 可比，尾号 " + dashSsidTail + " 先记下，连上热点后拿真 BSSID 复核");
        }
        if (hotspotFirst) {
            line("扫码完成 → 策略：先连热点「" + ssid + "」（BSSID 锁定）→ 不通再走 Wi‑Fi Direct");
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    joinDashHotspot(ssid, pwd, new Runnable() {
                        @Override public void run() { doDirect(true); }
                    });
                }
            }, 300);
        } else {
            line("扫码完成 → 策略：先 Wi‑Fi Direct 直连（仪表当组主）→ 不通再走热点");
            ui.postDelayed(new Runnable() { @Override public void run() { doDirect(true); } }, 500);
        }
    }

    private static final String PREF_DASH = "dash_identity";

    private void loadDashPrefs() {
        try {
            android.content.SharedPreferences p = getSharedPreferences(PREF_DASH, MODE_PRIVATE);
            Proto.DASH_SSID = p.getString("ssid", Proto.DASH_SSID);
            Proto.DASH_PWD = p.getString("pwd", Proto.DASH_PWD);
            Proto.DASH_MODEL_ID = p.getString("modelid", Proto.DASH_MODEL_ID);
            Proto.DASH_SN = p.getString("sn", Proto.DASH_SN);
            Proto.DASH_UUID = p.getString("uuid", Proto.DASH_UUID);
            dashGen = p.getInt("gen", 0);
        } catch (Throwable ignored) { }
    }

    private void saveDashPrefs() {
        try {
            getSharedPreferences(PREF_DASH, MODE_PRIVATE).edit()
                    .putString("ssid", Proto.DASH_SSID)
                    .putString("pwd", Proto.DASH_PWD)
                    .putString("modelid", Proto.DASH_MODEL_ID)
                    .putString("sn", Proto.DASH_SN)
                    .putString("uuid", Proto.DASH_UUID)
                    .putInt("gen", dashGen)
                    .apply();
        } catch (Throwable ignored) { }
    }

    private void clearLog() {
        logBuffer.setLength(0);
        logLines.clear();
        logView.setText("");
        line("日志已清空");
    }

    private void copyPassword() {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("wifi", Proto.DASH_PWD));
            Toast.makeText(this, "已复制密码 " + Proto.DASH_PWD + "，去 Wi-Fi 里连 " + Proto.DASH_SSID,
                    Toast.LENGTH_LONG).show();
            line("已复制热点密码 " + Proto.DASH_PWD + "（热点名 " + Proto.DASH_SSID + "）");
        } catch (Exception e) {
            Toast.makeText(this, "复制失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void openWifiSettings() {
        try {
            android.content.Intent i = new android.content.Intent("android.settings.WIFI_SETTINGS");
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            line("已打开 Wi-Fi 设置：连 " + Proto.DASH_SSID + " / " + Proto.DASH_PWD);
        } catch (Exception e) {
            Toast.makeText(this, "打不开 Wi-Fi 设置: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 写一份到公共“下载”目录，返回 content Uri；不支持则返回 null。 */
    private android.net.Uri saveToDownloads(String name, byte[] data) {
        if (android.os.Build.VERSION.SDK_INT < 29) return null;
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS + "/CarbitProbe");
            android.net.Uri uri = getContentResolver()
                    .insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return null;
            java.io.OutputStream os = getContentResolver().openOutputStream(uri);
            os.write(data);
            os.close();
            return uri;
        } catch (Exception e) {
            line("写下载目录失败: " + e.getMessage());
            return null;
        }
    }

    /** 把旧版（以及本版）留在 App 私有目录里的 carbit-*.txt 全部捞到“下载”目录。 */
    private void extractOldLogs() {
        line("");
        line("=== 提取历史日志 ===");
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        File[] all = dir.listFiles();
        if (all == null || all.length == 0) {
            line("私有目录为空: " + dir.getAbsolutePath());
            Toast.makeText(this, "这个目录里没有日志文件", Toast.LENGTH_LONG).show();
            return;
        }
        java.util.List<File> found = new java.util.ArrayList<File>();
        for (File f : all) {
            if (f.isFile() && f.getName().startsWith("carbit-") && f.getName().endsWith(".txt")) {
                found.add(f);
            }
        }
        line("私有目录 " + dir.getAbsolutePath() + " 下找到 " + found.size() + " 个日志");
        if (found.isEmpty()) {
            Toast.makeText(this, "没找到 carbit-*.txt，可能那份还在别的路径", Toast.LENGTH_LONG).show();
            return;
        }
        // 按修改时间倒序，最新的排前面
        java.util.Collections.sort(found, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        android.net.Uri newest = null;
        int ok = 0;
        for (File f : found) {
            try {
                byte[] data = readAll(f);
                android.net.Uri uri = saveToDownloads(f.getName(), data);
                if (uri != null) {
                    ok++;
                    if (newest == null) newest = uri;
                    line("  已提取 " + f.getName() + "  (" + data.length + "B, "
                            + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(f.lastModified())) + ")");
                } else {
                    // Android 9 及以下没有 MediaStore.Downloads，就只列出来
                    line("  无法写下载目录（系统版本过低）: " + f.getAbsolutePath());
                }
            } catch (Exception e) {
                line("  读取失败 " + f.getName() + ": " + e.getMessage());
            }
        }
        Toast.makeText(this, "已提取 " + ok + " 份到 下载/CarbitProbe/", Toast.LENGTH_LONG).show();
        line("共提取 " + ok + " 份，位置 下载/CarbitProbe/");
        if (newest != null) shareLog(newest);
    }

    private static byte[] readAll(File f) throws java.io.IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    // ---------------- 上传到 NAS（HTTP 接收器） ----------------

    private static final String NAS_PREF = "nas_cfg";
    private static final String DEF_URL = "http://YOUR-NAS-HOST:8088/carbit";
    private static final String DEF_URL_LAN = "http://192.168.1.10:8088/carbit";
    /** 更新清单按渠道分目录：beta 测试版 / prod 正式版；NAS 站点只做日志推送，不作更新源。 */
    private static final String GH_RAW_ROOT =
            "https://raw.githubusercontent.com/7rzjnd7rw5-ops/carbit-probe/main/dist";
    /** GitHub 加速镜像（大陆直连 raw 常超时，再兜一层） */
    private static final String GH_MIRROR_ROOT =
            "https://gh-proxy.com/https://raw.githubusercontent.com/7rzjnd7rw5-ops/carbit-probe/main/dist";

    private static final String DEF_TOKEN = "YOUR_TOKEN_HERE";

    // 返回 [外网地址, 内网地址, token]
    private String[] nasCfg() {
        // 8.38：优先读本地 json（logpush.json），没有再退回 SharedPreferences 里手填的
        LogPush.Cfg c = LogPush.get(this);
        if (c != null && c.enabled) {
            String u = c.url.isEmpty() ? c.lan : c.url;
            String l = c.lan.isEmpty() ? c.url : c.lan;
            return new String[]{u, l, c.token};
        }
        android.content.SharedPreferences sp = getSharedPreferences(NAS_PREF, MODE_PRIVATE);
        return new String[]{
                sp.getString("url", DEF_URL),
                sp.getString("lan", DEF_URL_LAN),
                sp.getString("token", DEF_TOKEN)
        };
    }

    /** 热更新走 GitHub：按渠道选 dist/beta 或 dist/prod 清单，raw 优先、gh-proxy 镜像兜底；NAS 仅推日志。 */
    private String[] updateSources() {
        String dir = BuildChannel.IS_PROD ? "prod" : "beta";
        return new String[]{
                bust(GH_RAW_ROOT + "/" + dir + "/carbit-version.json"),
                bust(GH_MIRROR_ROOT + "/" + dir + "/carbit-version.json")
        };
    }

    /** 8.41：GitHub CDN 与镜像都会缓存清单，加时间戳强制回源，否则会拿到上一版。 */
    private static String bust(String url) {
        return url + (url.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis();
    }

    /** 8.38 过渡版：停止后若有本地 json 配置，本轮日志自动推一次（只推一次）。 */
    private void maybeAutoPush() {
        try {
            LogPush.Cfg c = LogPush.get(this);
            if (c == null || !c.enabled) return;
            if (autoPushDone) return;
            autoPushDone = true;
            line("· 读到本地推日志配置 → 2 秒后自动推送本轮日志");
            ui.postDelayed(new Runnable() { @Override public void run() {
                try { uploadLogToNas(); } catch (Throwable t) { line("自动推日志失败：" + t); }
            } }, 2000);
        } catch (Throwable ignored) { }
    }

    private void nasSettings() {
        final String[] cfg = nasCfg();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, p, p, p);

        final EditText fUrl = field(box, "外网地址（优先使用）", cfg[0], InputType.TYPE_CLASS_TEXT);
        final EditText fLan = field(box, "内网地址（外网不通时回退）", cfg[1], InputType.TYPE_CLASS_TEXT);
        final EditText fToken = field(box, "令牌 token", cfg[2], InputType.TYPE_CLASS_TEXT);

        TextView tip = new TextView(this);
        tip.setText("外网 " + DEF_URL + "\n内网 " + DEF_URL_LAN
                + "\n推送时先试外网，失败自动回退内网；连着仪表热点时两个都不通");
        tip.setTextSize(11);
        tip.setTextColor(Color.parseColor("#6B7684"));
        tip.setPadding(0, dp(8), 0, 0);
        box.addView(tip);

        new android.app.AlertDialog.Builder(this)
                .setTitle("日志推送设置")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        getSharedPreferences(NAS_PREF, MODE_PRIVATE).edit()
                                .putString("url", fUrl.getText().toString().trim())
                                .putString("lan", fLan.getText().toString().trim())
                                .putString("token", fToken.getText().toString().trim())
                                .apply();
                        line("推送设置已保存: " + fUrl.getText() + " / " + fLan.getText());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private EditText field(LinearLayout parent, String hint, String value, int inputType) {
        TextView label = new TextView(this);
        label.setText(hint);
        label.setTextSize(12);
        label.setTextColor(Color.parseColor("#6B7684"));
        parent.addView(label);
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setTextSize(14);
        parent.addView(e);
        return e;
    }

    private static String trimSlash(String url) {
        String u = url == null ? "" : url.trim();
        while (u.length() > 0 && u.charAt(u.length() - 1) == '/') {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    // ---------------- App 内更新 ----------------

    private void doUpdate() {
        if (updateStartedAt != 0) { line("正在检查中，别急着点第二下"); return; }
        updateStartedAt = System.currentTimeMillis();
        if (updateBtn != null) { updateBtn.setBusy(true, "检查中"); updateBtn.ping(); }
        final String[] cfg = nasCfg();
        final String[] srcs = updateSources();
        final int cur = Updater.installedVersionCode(this);
        line("");
        line("=== 检查更新（" + BuildChannel.label() + "渠道，本机 versionCode " + cur + "）===");
        new Thread(new Runnable() {
            @Override public void run() {
                final StringBuilder trace = new StringBuilder();
                Updater.Log ulog = new Updater.Log() {
                    @Override public void line(String s) {
                        MainActivity.this.line("  " + s);
                        trace.append(s).append("\n");
                    }
                };
                // 8.40：逐个源问，谁先报出比本机新的版本就用谁；都没新版本就沿用第一个成功的结果
                Updater.Info found = null, firstOk = null;
                for (String one : srcs) {
                    if (one == null || one.isEmpty()) continue;
                    Updater.Info r = Updater.check(new String[]{one}, ulog);
                    if (r == null) continue;
                    if (firstOk == null) firstOk = r;
                    if (r.versionCode > cur) { found = r; break; }
                }
                final Updater.Info info = found != null ? found : firstOk;
                if (info == null) {
                    finishUpdate("检查失败：更新源全都没连上");
                    final String detail = trace.toString();
                    ui.post(new Runnable() { @Override public void run() { showUpdateFailDialog(detail); } });
                    return;
                }
                if (info.versionCode <= cur) {
                    finishUpdate("已是最新 v" + info.versionName + "(" + info.versionCode + ")");
                    return;
                }
                finishUpdate("发现新版 v" + info.versionName + "(" + info.versionCode + ")");
                final String base0 = trimSlash(cfg[0]);
                final String base1 = trimSlash(cfg[1]);
                ui.post(new Runnable() {
                    @Override public void run() {
                        new android.app.AlertDialog.Builder(MainActivity.this)
                                .setTitle("更新到 v" + info.versionName)
                                .setMessage("大小 " + info.size + " 字节\nsha256 " + info.sha256
                                        + "\n\n现在下载并安装？")
                                .setPositiveButton("下载安装", new android.content.DialogInterface.OnClickListener() {
                                    @Override public void onClick(android.content.DialogInterface d, int w) {
                                        startUpdateDownload(info, base0, base1);
                                    }
                                })
                                .setNegativeButton("稍后", null)
                                .show();
                    }
                });
            }
        }, "update-check").start();
    }

    /**
     * 8.42：所有更新源都拉取失败时，别让人自己瞎猜——把这段检查日志一键复制出来，
     * 丢给豆包（工作模式），由豆包判断是网络问题、清单问题还是包的问题，并代为拉取/发布。
     */
    private void showUpdateFailDialog(final String detail) {
        if (isFinishing()) return;
        final String text = "极享更新检查失败 · 本机 v" + vn + "（versionCode "
                + Updater.installedVersionCode(this) + "）\n时间 " + new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(new java.util.Date())
                + "\n\n===== 检查过程 =====\n" + detail
                + "\n（把以上内容整段发给豆包，说一句「极享更新拉取失败，帮我看看/帮我拉最新包」）";
        try {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("更新源都没连上")
                    .setMessage("NAS、GitHub、镜像四个源都没有回应——可能正连着仪表热点，或外网被限制。\n\n"
                            + "点「复制检查日志」，然后把内容发给豆包，在「工作模式」里说：\n"
                            + "「极享更新拉取失败，帮我看看是哪一步，顺便帮我拉最新包」。\n\n"
                            + "我这边能直接读日志、查清单、必要时重发一版，比你自己排查快。")
                    .setPositiveButton("复制检查日志", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) {
                            try {
                                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                        getSystemService(Context.CLIPBOARD_SERVICE);
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("极享更新日志", text));
                                Toast.makeText(MainActivity.this, "已复制，粘给豆包就行", Toast.LENGTH_LONG).show();
                                line("· 已把本次检查日志复制到剪贴板");
                            } catch (Throwable t) {
                                Toast.makeText(MainActivity.this, "复制失败：" + t, Toast.LENGTH_LONG).show();
                            }
                        }
                    })
                    .setNegativeButton("知道了", null)
                    .show();
        } catch (Throwable ignored) { }
    }

    /** 收尾：至少让转圈动画走满 1.2 秒，然后恢复到原图标并给一个明确结果。 */
    private void finishUpdate(final String result) {
        line(result);
        long spent = System.currentTimeMillis() - updateStartedAt;
        long wait = Math.max(0, 1200 - spent);
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                updateStartedAt = 0;
                if (updateBtn != null) { updateBtn.setBusy(false, null); updateBtn.ping(); }
                try { Toast.makeText(MainActivity.this, result, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { }
            }
        }, wait);
    }

    private void startUpdateDownload(final Updater.Info info, final String base0, final String base1) {
        line("开始下载…");
        new Thread(new Runnable() {
            @Override public void run() {
                Updater.Log ulog = new Updater.Log() {
                    @Override public void line(String s) { MainActivity.this.line("  " + s); }
                };
                File apk = Updater.download(MainActivity.this, base0, info, ulog, null);
                if (apk == null && !base1.isEmpty() && !base1.equals(base0)) {
                    line("外网下载不通，回退内网…");
                    apk = Updater.download(MainActivity.this, base1, info, ulog, null);
                }
                if (apk == null) {
                    line("下载失败，未安装（文件可能不完整或被 sha256 校验拦下）");
                    return;
                }
                line("下载完成 " + apk.getAbsolutePath() + "（" + apk.length() + "B）");
                Updater.install(MainActivity.this, apk, ulog);
            }
        }, "update-dl").start();
    }

    private void uploadLogToNas() {
        final String[] cfg = nasCfg();
        final String base = trimSlash(cfg[0]);
        final String lan = trimSlash(cfg[1]);
        if (base.isEmpty() && lan.isEmpty()) {
            Toast.makeText(this, "先点“NAS 设置”填服务地址", Toast.LENGTH_LONG).show();
            nasSettings();
            return;
        }
        final String name = "carbit-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        String body = logBuffer.toString();
        // 一次多抓点：上次崩溃现场（看门狗）+ 上次会话快照，都直接塞进同一个上传文件
        try {
            StringBuilder extra = new StringBuilder();
            for (String n : watchdogFiles) {
                java.io.File f = new java.io.File(getFilesDir(), n);
                if (!f.exists()) continue;
                extra.append("\n\n========== 看门狗现场 ").append(n).append(" ==========\n")
                     .append(new String(readAll(f), java.nio.charset.StandardCharsets.UTF_8));
            }
            java.io.File ls = new java.io.File(getFilesDir(), "last-session.txt");
            if (ls.exists()) {
                extra.append("\n\n========== 上轮会话快照 last-session.txt ==========\n")
                     .append(new String(readAll(ls), java.nio.charset.StandardCharsets.UTF_8));
            }
            body = body + extra;
        } catch (Throwable ignored) { }
        try {
            java.io.File tf = new java.io.File(getFilesDir(), "trace.txt");
            if (tf.exists()) {
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tf, "r");
                long len = raf.length();
                long from = Math.max(0, len - 200000);
                raf.seek(from);
                StringBuilder sb = new StringBuilder("\n\n========== 秒级落盘 trace（进程被杀也留得下） ==========\n");
                byte[] buf = new byte[(int) (len - from)];
                raf.readFully(buf);
                raf.close();
                sb.append(new String(buf, java.nio.charset.StandardCharsets.UTF_8));
                body = body + sb;
            }
        } catch (Throwable ignored) { }
        final byte[] data = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        line("");
        line("=== 推送日志到服务器 ===");
        line("外网 " + base + " / 内网 " + lan + "  文件 " + name + "  " + data.length + "B");
        // 先在本地留一份，免得网络不通时日志丢在半路
        saveToDownloads(name, data);
        setRun("● 上传中：正在推送日志…", C_RUN);
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = !base.isEmpty() && doUpload(base, name, data, cfg[2]);
                if (!ok && !lan.isEmpty() && !lan.equals(base)) {
                    line("外网不通，回退内网重试…");
                    ok = doUpload(lan, name, data, cfg[2]);
                }
                if (!ok) {
                    line("两条地址都没推上去：确认 Wi‑Fi、地址、token（连着仪表热点 VOGE-XXXX 时外网和内网都不通）");
                    line("日志已在本地留了一份：下载/CarbitProbe/" + name);
                    setRun("上传失败 · 已存本地 " + name, C_BAD);
                } else {
                    setRun("✓ 日志已上传 " + name, C_OK);
                }
            }
        }, "nas-upload").start();
    }

    /** 上传一次，成功返回 true；失败原因写进日志 */
    private boolean doUpload(String base, String name, byte[] data, String token) {
        java.net.HttpURLConnection c = null;
        try {
            String q = "?name=" + java.net.URLEncoder.encode(name, "UTF-8");
            if (token != null && !token.isEmpty()) {
                q += "&token=" + java.net.URLEncoder.encode(token, "UTF-8");
            }
            java.net.URL u = new java.net.URL(base + "/upload" + q);
            c = (java.net.HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            c.setFixedLengthStreamingMode(data.length);
            java.io.OutputStream os = c.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = "";
            if (in != null) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                in.close();
                body = new String(bo.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            }
            if (code == 200) {
                line("✓ " + base + " 推送成功 HTTP 200  " + body);
                return true;
            } else if (code == 401) {
                line("✗ " + base + " 被拒 HTTP 401：token 不对  " + body);
            } else {
                line("✗ " + base + " 失败 HTTP " + code + "  " + body);
            }
        } catch (Exception e) {
            line("✗ " + base + " 异常 " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
        return false;
    }

    private void exportLog() {
        String name = "carbit-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        String content = logBuffer.toString();
        android.net.Uri shared = null;
        String shownPath = null;

        // 1) 写进 App 私有目录（adb pull 用）
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            File f = new File(dir, name);
            FileWriter w = new FileWriter(f);
            w.write(content);
            w.close();
            line("私有目录副本 → " + f.getAbsolutePath());
        } catch (Exception e) {
            line("私有目录写入失败: " + e.getMessage());
        }

        // 2) 写进公共“下载”目录，文件管理器直接可见（Android 10+ 走 MediaStore，免权限）
        shared = saveToDownloads(name, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (shared != null) shownPath = "下载/CarbitProbe/" + name;

        if (shownPath != null) {
            Toast.makeText(this, "已存到 " + shownPath + "\n点分享可直接发出去", Toast.LENGTH_LONG).show();
            line("公共目录 → " + shownPath);
        } else {
            Toast.makeText(this, "已导出到 App 私有目录，需用 adb 拉取", Toast.LENGTH_LONG).show();
        }

        // 3) 自动弹分享面板
        if (shared != null) {
            shareLog(shared);
        }
    }

    private void shareLog(android.net.Uri uri) {
        try {
            android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.putExtra(android.content.Intent.EXTRA_SUBJECT, "极享 · 车机投屏日志");
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(android.content.Intent.createChooser(send, "发送日志"));
        } catch (Exception e) {
            line("分享失败: " + e.getMessage());
        }
    }

    // ---------------- 日志 ----------------

    /** 每 5 秒把当前日志落一份到 files/last-session.txt，进程被杀也留得下证据。 */
    private void maybeSnapshot() {
        long now = System.currentTimeMillis();
        if (snapshotBusy || now - lastSnapshot < 5000) return;
        lastSnapshot = now;
        snapshotBusy = true;
        final String data = logBuffer.toString();
        new Thread(new Runnable() {
            @Override public void run() {
                try { writeSession(data); } catch (Throwable ignored) { }
                snapshotBusy = false;
            }
        }, "log-snap").start();
    }

    private void writeSession(String data) throws java.io.IOException {
        java.io.File f = new java.io.File(getFilesDir(), "last-session.txt");
        java.io.FileOutputStream o = new java.io.FileOutputStream(f);
        try { o.write(data.getBytes(java.nio.charset.StandardCharsets.UTF_8)); } finally { try { o.close(); } catch (Throwable ignored) { } }
    }

    /** 启动时把上次残留（含崩溃栈）并进本次日志，免得闪退之后什么都拿不到。 */
    private void restoreLastSession() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "last-session.txt");
            if (!f.exists()) return;
            byte[] d = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try { int off = 0, n; while ((n = in.read(d, off, d.length - off)) > 0) off += n; } finally { in.close(); }
            String txt = new String(d, java.nio.charset.StandardCharsets.UTF_8);
            String tail = txt.length() > 8000 ? txt.substring(txt.length() - 8000) : txt;
            logBuffer.append("========== 上次会话残留（进程被杀/闪退前的最后一段） ==========\n");
            logBuffer.append(tail).append("\n");
            logBuffer.append("========== 残留结束，以下是本次 ==========\n");
            f.delete();
        } catch (Throwable ignored) { }
    }

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler def = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread th, Throwable ex) {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    ex.printStackTrace(new java.io.PrintWriter(sw));
                    String head = "\n!!! 崩溃 " + th.getName() + " → " + ex + "\n" + sw.toString() + "\n";
                    String all = logBuffer + head;
                    writeSession(all);
                } catch (Throwable ignored) { }
                if (def != null) def.uncaughtException(th, ex);
            }
        });
    }

    private static final SimpleDateFormat STAMP = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private long lastSnapshot;
    private volatile boolean snapshotBusy;

    /** 每次日志同步落盘（flush），进程被系统直接杀掉时磁盘上仍然有最后一行，用来抓"无栈崩溃"。 */
    private java.io.Writer traceW;
    private void trace(String stamped) {
        try {
            if (traceW == null) {
                traceW = new java.io.OutputStreamWriter(
                        new java.io.FileOutputStream(new java.io.File(getFilesDir(), "trace.txt"), true),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
            traceW.write(stamped);
            traceW.flush();
        } catch (Throwable ignored) { }
    }

    /** 8.136：上一条日志的时刻（用 elapsedRealtime，不受对时/改时间影响） */
    private static long lastLineElapsed = 0;

    /**
     * 8.136：冻结取证。12-02 22:46:46 → 22:47:54 之间有 67 秒一行日志都没有，最后被当成"取流死了"全量重连，
     * 之后车机连风暴、屏幕一闪而过。真相是主进程被系统冻住了，不是仪表也不是协议。
     * 这里只要相邻两行日志的间隔 ≥5 秒就往日志里插一行，把这件事直接摆在脸上。
     */
    @Override
    public void line(final String s) {
        long nowEl = android.os.SystemClock.elapsedRealtime();
        long prevEl = lastLineElapsed;
        lastLineElapsed = nowEl;
        if (prevEl > 0 && nowEl - prevEl >= 5000) {
            emit("⏱ 距上一条日志跳了 " + ((nowEl - prevEl) / 1000)
                    + " 秒 —— 这段时间本进程被系统冻结/掐了调度（不是仪表断线，别按仪表问题排查）");
        }
        emit(s);
    }

    private void emit(final String s) {
        try { android.util.Log.i("CarbitProbe", s); } catch (Throwable ignored) { }
        try {
            String st;
            synchronized (STAMP) { st = STAMP.format(new Date()) + "  " + s + "\n"; }
            trace(st);
        } catch (Throwable ignored) { }
        ui.post(new Runnable() {
            @Override public void run() {
                String stamped;
                synchronized (STAMP) { stamped = STAMP.format(new Date()) + "  " + s + "\n"; }
                logBuffer.append(stamped);
                if (logBuffer.length() > MAX_LOG_CHARS) {
                    logBuffer.delete(0, logBuffer.length() - MAX_LOG_CHARS / 2);
                }
                // 日志分级显示：最新一行最大，越旧越小，一屏能塞更多行
                logLines.add(stamped.trim());
                while (logLines.size() > 60) logLines.remove(0);
                redrawLog();
                maybeSnapshot();
                scrollLogToBottom();
            }
        });
    }

    /** 起独立进程的死亡取证器（:watch），并在主进程每 2 秒写一次心跳，它靠心跳判断我们是不是被杀了。 */
    private void startCrashWatch() {
        try { startService(new android.content.Intent(this, CrashWatchService.class)); } catch (Throwable ignored) { }
        // 专职崩溃抓取进程：把本进程 pid 告诉它，它去探 /proc 并实时扒 logcat
        try {
            android.content.Intent i = new android.content.Intent(this, CrashCatcherService.class);
            i.putExtra("pid", android.os.Process.myPid());
            startService(i);
        } catch (Throwable ignored) { }
        ui.post(new Runnable() { @Override public void run() { heartbeatTick(); } });
    }

    private long hbSeq = 0;
    private void heartbeatTick() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("t=").append(System.currentTimeMillis())
              .append(" pid=").append(android.os.Process.myPid())
              .append(" seq=").append(++hbSeq).append("\n");
            sb.append("state=").append(lastRun == null ? "-" : lastRun).append("\n");
            sb.append("rvArmed=").append(Rig.rvArmedFlag())
              .append(" p2pReady=").append(p2pReady)
              .append(" fakeHu=").append(fakeHu != null && fakeHu.isRunning()).append("\n");
            Runtime rt = Runtime.getRuntime();
            sb.append("heap used=").append((rt.totalMemory() - rt.freeMemory()) / 1024)
              .append("KB of max=").append(rt.maxMemory() / 1024).append("KB")
              .append(" threads=").append(Thread.activeCount()).append("\n");
            int n = logLines.size();
            for (int i = Math.max(0, n - 24); i < n; i++) sb.append("  |").append(logLines.get(i)).append("\n");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(new java.io.File(getFilesDir(), "hb.txt"));
            fos.write(sb.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) { }
        ui.postDelayed(new Runnable() { @Override public void run() { heartbeatTick(); } }, 2000);
    }

    /** 上次进程被直接带走时，看门狗已经留了现场：这里读出来，进日志、进上传包，然后把标记清掉。 */
    private void pickUpWatchdog() {
        try {
            java.io.File dir = getFilesDir();
            String[] names = dir.list();
            if (names == null) return;
            java.util.Arrays.sort(names);
            for (String n : names) {
                if (!n.startsWith("watchdog-") || !n.endsWith(".txt")) continue;
                StringBuilder b = new StringBuilder();
                b.append(new String(readAll(new java.io.File(dir, n)), java.nio.charset.StandardCharsets.UTF_8));
                line("");
                line("=== 上次崩溃现场（看门狗 " + n + "） ===");
                for (String ln : b.toString().split("\n")) {
                    if (ln.trim().length() == 0) continue;
                    line(ln);
                }
                watchdogFiles.add(n);
            }
            // 清掉标记，让这一次再死还能被抓到
            new java.io.File(dir, "watchdog.flag").delete();
            // hb 先顶一下时间戳，避免启动瞬间被判死
            new java.io.File(dir, "hb.txt").setLastModified(System.currentTimeMillis());
            // 弹不弹窗只看系统给的真实退出原因：划掉/更新/正常退出都不弹，只有真崩溃才弹
            final String digest = realExitDigest();
            if (digest != null) {
                final String digName = digest;
                ui.postDelayed(new Runnable() {
                    @Override public void run() { showCrashDialog(digName); }
                }, 800);
            }
        } catch (Throwable t) { line("读崩溃现场失败: " + t); }
    }


    /** 用 ApplicationExitInfo 判"上次是不是真崩了"。
     *  心跳断供只能说明进程没了 —— 用户划掉、覆盖安装、系统省电清理都会让心跳断供，
     *  以前这些全被当成崩溃弹窗，纯属误报。系统这边其实给了准确的 reason。 */
    private String realExitDigest() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("rig", MODE_PRIVATE);
            long seen = sp.getLong("seenExitTs", 0L);
            long now = System.currentTimeMillis();
            sp.edit().putLong("seenExitTs", now).apply();

            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            java.util.List<android.app.ApplicationExitInfo> list =
                    am.getHistoricalProcessExitReasons(getPackageName(), 0, 10);
            if (list == null || list.isEmpty()) { line("· 系统没给上次退出记录（首次安装或记录被清）"); return null; }
            StringBuilder all = new StringBuilder();
            android.app.ApplicationExitInfo hit = null;
            for (android.app.ApplicationExitInfo in : list) {
                // 只认"刚刚那次"：10 分钟内的记录，旧崩溃不翻出来
                if (in.getTimestamp() <= seen || in.getTimestamp() >= now) continue;
                if (now - in.getTimestamp() > 10 * 60 * 1000L) continue;
                String pn = in.getProcessName();
                int r = in.getReason();
                String rs = reasonText(r);
                all.append("· 上次退出：").append(pn).append(" ").append(rs)
                   .append(" 于 ").append(ts(in.getTimestamp())).append("\n");
                if (pn != null && pn.equals(getPackageName()) && isCrashReason(r)) {
                    if (hit == null || in.getTimestamp() > hit.getTimestamp()) hit = in;
                }
            }
            if (all.length() > 0) {
                line("=== 系统退出记录（ApplicationExitInfo） ===");
                for (String ln : all.toString().split("\n")) if (ln.trim().length() > 0) line(ln);
            }
            if (hit == null) { line("· 上次不是崩溃退出（划掉/更新/正常结束都不算），不弹崩溃窗"); return null; }
            return writeExitDigest(hit);
        } catch (Throwable t) {
            line("读退出记录失败（不影响使用）: " + t);
            return null;
        }
    }

    private static boolean isCrashReason(int r) {
        return r == android.app.ApplicationExitInfo.REASON_CRASH
            || r == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE
            || r == android.app.ApplicationExitInfo.REASON_ANR
            || r == android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
            || r == android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE;
    }

    private static String reasonText(int r) {
        switch (r) {
            case android.app.ApplicationExitInfo.REASON_CRASH: return "Java 崩溃(REASON_CRASH)";
            case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE: return "native 崩溃(REASON_CRASH_NATIVE)";
            case android.app.ApplicationExitInfo.REASON_ANR: return "ANR 无响应(REASON_ANR)";
            case android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "初始化失败";
            case android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "资源超限被系统杀";
            case android.app.ApplicationExitInfo.REASON_USER_REQUESTED: return "用户手动划掉(不算崩溃)";
            case android.app.ApplicationExitInfo.REASON_LOW_MEMORY: return "内存不足被系统杀(不算崩溃)";
            case android.app.ApplicationExitInfo.REASON_SIGNALED: return "被信号杀死";
            case android.app.ApplicationExitInfo.REASON_EXIT_SELF: return "自己正常退出";
            case android.app.ApplicationExitInfo.REASON_OTHER: return "其他原因(含覆盖安装/系统清理)";
            case android.app.ApplicationExitInfo.REASON_FREEZER: return "被系统冻结";
            case 20: return "应用状态变化(覆盖安装/降级)";
            default: return "reason=" + r;
        }
    }

    private static String ts(long ms) {
        return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date(ms));
    }

    private String writeExitDigest(android.app.ApplicationExitInfo in) {
        String name = "watchdog-exit-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        StringBuilder sb = new StringBuilder();
        sb.append("# 真正的崩溃（系统 ApplicationExitInfo 认定）\n");
        sb.append("进程: ").append(in.getProcessName()).append("\n");
        sb.append("原因: ").append(reasonText(in.getReason())).append("\n");
        sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(in.getTimestamp()))).append("\n");
        sb.append("意义: ").append(safe(in.getDescription())).append("\n");
        sb.append("状态码: ").append(in.getStatus()).append("  重要性: ").append(in.getImportance()).append("\n\n");
        sb.append("===== 系统给的 trace（有就给） =====\n");
        try (java.io.InputStream is = in.getTraceInputStream()) {
            if (is != null) {
                byte[] b = new byte[200000];
                int n = is.read(b);
                if (n > 0) sb.append(new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) { }
        try {
            java.io.File f = new java.io.File(getFilesDir(), name);
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(sb.toString().getBytes("UTF-8")); fo.close();
            watchdogFiles.add(name);
            return name;
        } catch (Throwable t) { return null; }
    }

    private static String safe(Object o) { return o == null ? "(无)" : String.valueOf(o); }

    private final java.util.ArrayList<String> watchdogFiles = new java.util.ArrayList<>();

    /** 自测用：造一份假的崩溃现场并弹窗，验证弹窗与上传链路（不进 crash 报告统计）。 */
    private void writeFakeWatchdog() {
        String name = "watchdog-selftest-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        StringBuilder sb = new StringBuilder();
        sb.append("# 看门狗：主进程心跳停摆 18 秒，判定被系统直接带走（这是自测样本）\n");
        sb.append("t=").append(System.currentTimeMillis()).append(" pid=12345 seq=9\n");
        sb.append("state==== 开始投屏（自测） ===\n");
        sb.append("rvArmed=true p2pReady=true fakeHu=true\n");
        sb.append("heap used=48000KB of max=268435KB threads=31\n");
        sb.append("MemTotal: 11534336 kB\nMemAvailable: 1820000 kB\n");
        sb.append("some avg10=3.10 avg60=1.40 avg300=0.80 total=123456\n");
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(new java.io.File(getFilesDir(), name));
            fos.write(sb.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) { }
        if (!watchdogFiles.contains(name)) watchdogFiles.add(name);
        showCrashDialog(name);
    }

    /** 上次是被系统直接带走的：弹窗说清楚发生了啥、怎么判出来的、要不要立刻把现场推上去。 */
    private void showCrashDialog(final String watchdogName) {
        String d = "（现场文件读不出来）";
        try {
            java.io.File f = new java.io.File(getFilesDir(), watchdogName);
            d = new String(readAll(f), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) { d = "（现场文件读不出来: " + t + "）"; }
        final String detail = d;

        // 摘要：取看门狗正文里最有用的前几段（判定原因 + 最后状态 + 内存）
        boolean live = watchdogName != null && watchdogName.startsWith("watchdog-live-");
        StringBuilder brief = new StringBuilder();
        brief.append(live
                ? "检测到上次主进程消失（:collie 抓取进程判定的）。\n\n"
                : "检测到上次运行是被系统直接带走的（没有 Java 崩溃栈）。\n\n");
        brief.append(live
                ? "判定方式：独立进程 :collie 常驻两条 logcat 流（crash 缓冲 + 只含本应用 pid 的 main 缓冲）实时落盘，"
                  + "并每 600ms 检查 /proc/<pid> 是否还在；主进程一消失立即收尾。\n\n"
                : "判定方式：主进程每 2 秒写一次心跳，独立进程的看门狗发现心跳断供超过 15 秒，"
                  + "说明进程已经不在了，且不是正常退出、也不是 Java 异常。\n\n");
        brief.append(live
                ? "已抓到：死前 crash 缓冲（tombstone/signal）+ 本应用 main 缓冲（含 AMS 的 kill 原因）+ 内存压力。\n"
                : "已抓到：内存压力 / logcat 各缓冲区 / 内核日志 / 掉帧现场。\n");
        String[] lines = detail.split("\n");
        int picked = 0;
        for (String ln : lines) {
            String t = ln.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("t=") || t.startsWith("state=") || t.startsWith("heap used=")
                    || t.startsWith("MemTotal") || t.startsWith("MemAvailable")
                    || t.startsWith("# 看门狗") || t.startsWith("some avg") || t.startsWith("full avg")) {
                brief.append("  ").append(t).append("\n");
                if (++picked >= 8) break;
            }
        }
        brief.append("\n详细现场已写进 ").append(watchdogName).append("，可直接推到 NAS。");

        new android.app.AlertDialog.Builder(this)
                .setTitle(live ? "⚠ 上次主进程消失：现场已实时录下" : "⚠ 上次崩溃：进程被系统带走")
                .setMessage(brief.toString())
                .setPositiveButton("推到 NAS", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { uploadCrashReport(watchdogName); }
                })
                .setNeutralButton("看完整日志", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        line("");
                        line("=== 崩溃现场全文（" + watchdogName + "） ===");
                        for (String ln : detail.split("\n")) if (!ln.trim().isEmpty()) line(ln);
                    }
                })
                .setNegativeButton("知道了", null)
                .show();
    }

    /** 崩溃包单独一套格式：文件名 crash-时间.txt，头部有醒目的崩溃横幅，和普通 carbit-*.txt 区分开。 */
    private void uploadCrashReport(final String watchdogName) {
        final String[] cfg = nasCfg();
        final String base = trimSlash(cfg[0]);
        final String lan = trimSlash(cfg[1]);
        if (base.isEmpty() && lan.isEmpty()) {
            Toast.makeText(this, "先点“NAS”填服务地址", Toast.LENGTH_LONG).show();
            nasSettings();
            return;
        }
        final String name = "crash-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        StringBuilder b = new StringBuilder();
        b.append("########################################################\n");
        b.append("#  CARBIT 崩溃报告（与普通日志不同：这是进程被系统带走的现场取证）\n");
        b.append("########################################################\n");
        try {
            vn = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) { }
        int vcode = 0;
        try { vcode = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Throwable ignored) { }
        b.append("app           : 极享 · 车机投屏 v").append(vn)
         .append(" (code ").append(vcode).append(", ").append(BuildChannel.label()).append(")\n");
        b.append("device        : ").append(android.os.Build.MANUFACTURER).append(" ").append(android.os.Build.MODEL)
         .append(" / Android ").append(android.os.Build.VERSION.RELEASE).append("\n");
        b.append("report time   : ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append("\n");
        b.append("watchdog file : ").append(watchdogName).append("\n");
        b.append("判定          : 心跳断供 + 无 Java 栈 → native 崩溃或被系统回收\n");
        b.append("########################################################\n\n");
        b.append("===== 崩溃现场（看门狗） =====\n");
        try {
            java.io.File f = new java.io.File(getFilesDir(), watchdogName);
            b.append(new String(readAll(f), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) { b.append("(读不到看门狗文件: ").append(t).append(")\n"); }

        b.append("\n===== 本机日志缓冲（本次启动后） =====\n").append(logBuffer.toString());
        try {
            java.io.File tf = new java.io.File(getFilesDir(), "trace.txt");
            if (tf.exists()) {
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tf, "r");
                long len = raf.length();
                long from = Math.max(0, len - 200000);
                raf.seek(from);
                byte[] raw = new byte[(int) (len - from)];
                raf.readFully(raw); raf.close();
                b.append("\n===== 秒级落盘 trace 尾部 =====\n")
                 .append(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) { }

        final byte[] data = b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        line("");
        line("=== 推送崩溃报告 ===");
        line("文件 " + name + "  " + data.length + "B（格式：CRASH 报告）");
        saveToDownloads(name, data);
        setRun("● 上传崩溃报告中…", C_RUN);
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = !base.isEmpty() && doUpload(base, name, data, cfg[2]);
                if (!ok && !lan.isEmpty() && !lan.equals(base)) ok = doUpload(lan, name, data, cfg[2]);
                final boolean f = ok;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (f) {
                            line("✓ 崩溃报告已上传 " + name);
                            setRun("✓ 崩溃报告已上传 " + name, C_OK);
                            Toast.makeText(MainActivity.this, "崩溃报告已推送到 NAS：" + name, Toast.LENGTH_LONG).show();
                        } else {
                            line("✗ 崩溃报告没推上去，本地留了一份：下载/CarbitProbe/" + name);
                            setRun("上传失败 · 已存本地 " + name, C_BAD);
                        }
                    }
                });
            }
        }, "crash-upload").start();
    }


    /** 主屏日志：按行龄给字号，最新 12sp，逐行递减到 7sp，屏幕上能同时看到更多条。 */
    /** 日志滚到底：先等一次布局，再直接滚到内容末尾，避免和重排打架造成"乱跳"。 */
    private void scrollLogToBottom() {
        final ScrollView parent = (logView == null) ? null : (ScrollView) logView.getParent();
        if (parent == null) return;
        parent.post(new Runnable() {
            @Override public void run() {
                int bottom = Math.max(0, logView.getHeight() - parent.getHeight());
                parent.scrollTo(0, bottom);
            }
        });
    }

    private void redrawLog() {
        if (logView == null) return;
        int n = logLines.size();
        StringBuilder sb = new StringBuilder(n * 48);
        for (int i = 0; i < n; i++) sb.append(logLines.get(i)).append("\n");
        // 字号统一（原来是"越旧越小"，每来一行全部行高都变，整块文字忽高忽低，看起来就在乱跳）
        logView.setTextSize(10.5f);
        logView.setLineSpacing(0f, 1.0f);
        logView.setText(sb);
    }

    /** 正常退出会写这一行；下次启动看到没有它，就说明上次是进程被系统带走（无 Java 栈的崩溃）。 */
    private void markCleanExit() {
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    new java.io.File(getFilesDir(), "clean-exit.flag"));
            fos.write("ok".getBytes());
            fos.close();
        } catch (Throwable ignored) { }
    }

    private boolean hadCleanExit() {
        return new java.io.File(getFilesDir(), "clean-exit.flag").exists();
    }

    /** 8.109：前后台探针。别的 App 真的盖到前台时，本 Activity 一定会收到 onPause；
     *  没收到就说明 startActivity 被系统静默拦了（后台弹界面限制），日志里「已拉起」是假成功。 */
    public static volatile long lastPauseAt;
    public static volatile long lastResumeAt;

    @Override
    protected void onPause() {
        lastPauseAt = System.currentTimeMillis();
        super.onPause();
    }

    @Override
    protected void onResume() {
        lastResumeAt = System.currentTimeMillis();
        super.onResume();
    }

    @Override
    protected void onDestroy() {
        try { if (FakeHu.curActivity == this) FakeHu.curActivity = null; } catch (Throwable ignored) { }
        try { if (screenRx != null) unregisterReceiver(screenRx); } catch (Throwable ignored) { }
        screenRx = null;
        releaseScreenLock();
        markCleanExit();
        super.onDestroy();
        stopListen();
    }

    /** 假车机：单机自证——本机连 CarLife 的 6 条 socket，走版本握手 + 视频初始化，把 H264 收回本地 */
    /** 8.34：熄屏观测循环，只在屏灭时每 5 秒打一行。 */
    private void startScreenObsLoop() {
        if (screenObsH != null) return;
        screenObsH = new android.os.Handler(android.os.Looper.getMainLooper());
        screenObsH.postDelayed(new Runnable() {
            @Override public void run() {
                if (screenOffFlag) obsTick();
                if (screenObsH != null) screenObsH.postDelayed(this, 5000);
            }
        }, 5000);
    }

    /** 打一行全链路数字：CarWith 还在不在出帧、我们还在不在推、网络和白名单什么状态。只读。 */
    private void obsTick() {
        String src;
        FakeHu fh = fakeHu;
        if (fh == null) src = "假车机未启动";
        else if (!fh.isRunning()) src = "假车机已停（取流 " + fh.getVideoBytes() + "B/" + fh.getVideoFrames() + "帧）";
        else src = fh.getVideoBytes() + "B/" + fh.getVideoFrames() + "帧";
        String net;
        try {
            java.util.List<String> ips = Net.localIpv4();
            net = Net.wlanName() + " " + (ips.isEmpty() ? "无 IPv4" : String.join(",", ips));
        } catch (Throwable t) { net = "网络状态读取失败"; }
        String doze;
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            doze = pm.isIgnoringBatteryOptimizations(getPackageName()) ? "省电白名单" : "未加白名单";
        } catch (Throwable t) { doze = "白名单未知"; }
        line("· 熄屏观测 " + (screenOffFlag ? "（屏灭）" : "（屏亮）")
                + "｜CarWith 取流 " + src
                + "｜" + Rig.statsLine()
                + "｜" + net + "｜" + doze);
    }

    /** 8.137：荣耀的后台冻结优先级比前台服务还高。12-02 23:00 那轮实测进程被冻了 12 秒、31 秒各一次，
     *  仪表侧会话全被拖死、RV 通道一次都没开。这里开投屏时顺手申请一次「忽略电池优化」，
     *  用户点一下「允许」就再也不冻；被拒也只记一行，不影响投屏。 */
    private void ensureBatteryWhitelist() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            boolean ok = pm.isIgnoringBatteryOptimizations(getPackageName());
            line("· 省电白名单：" + (ok ? "已在白名单" : "未加白名单 → 拉起系统授权页，请点「允许」"));
            if (ok) return;
            android.content.Intent i = new android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            line("· 省电白名单：申请失败（" + t + "），请手动到 设置→应用→极享→耗电管理 允许后台活动");
        }
    }

    private void startKeepAlive() {
        try { startForegroundService(new android.content.Intent(this, KeepAliveService.class)); }
        catch (Throwable t) { startService(new android.content.Intent(this, KeepAliveService.class)); }
        line("· 前台保活服务：已拉起（WakeLock + 通知）。被冻住时唯一解法是把它加进「省电白名单 / 应用启动管理→手动管理」");
    }

    private void stopKeepAlive() {
        try { stopService(new android.content.Intent(this, KeepAliveService.class)); } catch (Throwable t) { }
    }

    private void doRig() {
        if (rig != null && rig.isRunning()) { line("投屏已在跑：" + rig.statusText()); return; }
        stopListen();   // 被动监听占着 10922/10710/10711，必须先放开，否则 Rig 绑不上
        final String host = target();
        line("");
        line("=== 投给仪表 " + host + " ===");
        line("前提：手机已连上仪表的热点(VOGE-XXXX)或 Wi-Fi Direct 组网");
        setRun("● 已开端口，等仪表连入(0台)", C_RUN);
        final Rig r = new Rig();
        r.bindLog(MainActivity.this);
        rig = r;
        Rig.onArmed = new Runnable() {
            @Override public void run() {
                // 以前不管开关都释放预览，导致"投屏一开始预览就黑"；现在只有用户关掉预览才释放
                if (fakeHu != null && !previewOn) {
                    fakeHu.releasePreview();
                    line("· 已释放本地预览解码器（预览开关是关的）");
                }
            }
        };
        final String identity = Proto.IDENTITIES.length > 0 ? Proto.IDENTITIES[0] : "net.easyconn.easyride.wws";
        new Thread(new Runnable() { @Override public void run() {
            r.start(MainActivity.this, host, identity, MainActivity.this);
        } }, "rig-start").start();
        if (fakeHu != null) fakeHu.setRig(r);
        line("提示：先点「假车机(单机取流)」拿到 CarWith 画面，帧才会往仪表灌；顺序反过来也行");
        line("注意：光开端口不等于投屏成功，日志出现「仪表连入 / 已供 N 帧」才算通");
    }

    private void stopRig() {
        if (rig == null) { line("投屏没在跑"); return; }
        rig.stop();
        rig = null;
        if (fakeHu != null) fakeHu.setRig(null);
        setRun("空闲", C_IDLE);
    }

    /** 按当前开关把预览解码器准备好；返回 null 表示这次不要预览。 */
    private H264Preview ensurePreview() {
        // 8.69：SPS 尺寸的日志出口（没开预览时也要能报出 CarWith 真实出流尺寸）
        if (H264Preview.sink2 == null) {
            H264Preview.sink2 = new H264Preview.Sink() {
                @Override public void log(final String s) { ui.post(new Runnable() { @Override public void run() { line(s); } }); }
            };
        }
        if (!previewOn) return null;
        if (preview != null && !preview.isRunning()) { try { preview.stop(); } catch (Throwable ignored) { } preview = null; }
        if (preview == null) {
            preview = new H264Preview(new H264Preview.Sink() {
                @Override public void log(final String s) { ui.post(new Runnable() { @Override public void run() { line(s); } }); }
            });
            preview.attach(previewTexture);
            preview.start();
        }
        preview.setStallHandler(new Runnable() { @Override public void run() {
            if (fakeHu != null) fakeHu.requestRestart();
        } });
        // 投屏已在跑时，CarWith 不会重发 SPS/PPS：用推流缓存里的参数集直接把解码器配起来，否则预览永远黑屏
        if (rig != null) {
            byte[] ps = Rig.lastPs();
            if (ps != null) preview.setCsd(ps);
            byte[] key = Rig.lastKey();
            if (ps != null && key != null) {
                byte[] comb = new byte[ps.length + key.length];
                System.arraycopy(ps, 0, comb, 0, ps.length);
                System.arraycopy(key, 0, comb, ps.length, key.length);
                preview.seed(comb);
            }
        }
        if (previewTexture != null) { previewTexture.setVisibility(View.VISIBLE); }
        if (previewView != null) previewView.setImageDrawable(null);
        if (previewOffTip != null) previewOffTip.setVisibility(View.GONE);
        return preview;
    }

    /** 「预览」按钮：开/关本机预览。关的那一刻就把 MediaCodec 放掉，再开自动重建。 */

    /** 真正把预览解码器拆掉（投屏连同锁屏都调这一步）。 */
    private void stopPreviewNow(String why) {
        previewOn = false;
        if (previewBtn != null) { previewBtn.setActive(false); }
        if (fakeHu != null) { fakeHu.setPreview(null); fakeHu.releasePreview(); }
        if (preview != null) { try { preview.stop(); } catch (Throwable ignored) { } preview = null; }
        if (previewTexture != null) previewTexture.setVisibility(View.GONE);
        if (previewOffTip != null) previewOffTip.setVisibility(View.VISIBLE);
        if (why != null) line("· " + why);
    }

    private void togglePreview() {
        previewOn = !previewOn;
        previewPref = previewOn;   // 记住这次选择，下次开始投屏按它来
        if (previewBtn != null) { previewBtn.setActive(previewOn); previewBtn.ping(); }
        if (!previewOn) {
            stopPreviewNow("预览已关闭（本机不再解码；投屏照常）");
        } else {
            H264Preview p = ensurePreview();
            if (fakeHu != null) fakeHu.setPreview(p);
            line("· 预览已打开" + (p == null ? "（但这次没建成）" : ""));
            Toast.makeText(this, "预览已打开", Toast.LENGTH_SHORT).show();
        }
    }

    /** 本机打字 → 直接推给 CarWith 的输入框（走协议 C2P_INPUT_TEXT_CHANGE，不依赖无障碍/注入）。 */
    private void openTypeDialog() {
        if (fakeHu == null || !fakeHu.isRunning()) { Toast.makeText(this, "先开始投屏，再来打字", Toast.LENGTH_SHORT).show(); return; }
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setTextSize(17);
        et.setHint("想输入的内容（推给车机当前输入框）");
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("打字")
                .setView(et)
                .setNegativeButton("关闭", null)
                .setNeutralButton("搜索", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (fakeHu != null) { fakeHu.sendInputAction(3); line("⌨ 已发送 搜索 动作"); }
                    }
                })
                .setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (fakeHu != null) { fakeHu.sendInputAction(6); line("⌨ 已发送 确定(DONE) 动作"); }
                    }
                })
                .create();
        dlg.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override public void onShow(android.content.DialogInterface d) {
                et.requestFocus();
                android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                        getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(et, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        });
        et.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s2, int st, int c, int a) { }
            @Override public void onTextChanged(CharSequence s2, int st, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable e) {
                if (fakeHu == null) return;
                String t = e == null ? "" : e.toString();
                if (System.currentTimeMillis() - lastTypeSentAt < 120 && t.length() > 0) return;  // 粗节流，别每个字符刷一次
                lastTypeSentAt = System.currentTimeMillis();
                fakeHu.sendTextInput(t);
                if (System.currentTimeMillis() - lastTypeLogAt > 2500) {
                    lastTypeLogAt = System.currentTimeMillis();
                    line("⌨ 文本已推给 CarWith：" + (t.length() > 18 ? t.substring(0, 18) + "…" : t));
                }
            }
        });
        dlg.show();
        // 主界面是 adjustNothing：键盘弹出时底部按钮纹丝不动；只有弹窗自己让位，输入框不会被键盘顶出屏幕
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                            | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
    }

    private long lastTypeSentAt, lastTypeLogAt;

    /**
     * 8.86：把极享自己提回前台。
     * 实测（ZTE 7552N + 百度 CarLife 8.9.5）：CarLife 顶前台后极享退后台，CarLife 照样出流
     * （回跳前 600 帧 → 回跳后 900 帧），所以回跳不会断流；不回来用户就只能看着 CarLife 自己的桌面。
     */
    private void bringSelfToFront(String why) {
        // 8.88：先走 startActivity(REORDER_TO_FRONT)。8.87 实测 moveTaskToFront 会"报告成功"但
        // 前台依旧是 CarLife（Android 的后台启动限制把它吞了），而 adb 用同样的 am start 却能生效。
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(i);
            line("· 已把极享提回前台（" + why + "，REORDER_TO_FRONT）");
        } catch (Throwable t2) { line("· 回跳 startActivity 失败：" + t2); }
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) am.moveTaskToFront(getTaskId(), 0);
        } catch (Throwable ignored) { }
    }

    /** 自动识别本机已装车联组件，逐级兜底拉起；过程逐口写日志。 */
    private void autoLaunchVendors() {
        line("");
        line("=== 自动识别本机车联组件 ===");
        new Thread(new Runnable() {
            @Override public void run() {
                final java.util.List<VendorBootstrap.Vendor> list;
                try {
                    list = VendorBootstrap.scan(MainActivity.this);
                } catch (final Throwable t) {
                    ui.post(new Runnable() { @Override public void run() {
                        line("扫描失败：" + t.getClass().getSimpleName() + ": " + t.getMessage());
                    } });
                    return;
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        int ok = 0;
                        for (VendorBootstrap.Vendor v : list) {
                            line("");
                            line("· " + v.label + "（" + v.hostPkg + "）"
                                    + (v.installed ? " 已装 v" + v.versionName : " 未安装")
                                    + (v.pluginPkg.isEmpty() ? ""
                                        : (v.pluginInstalled ? "，插件在" : "，插件缺")));
                            for (String t : v.trace) line("    " + t);
                            VendorBootstrap.Code code = VendorBootstrap.guide(MainActivity.this, v);
                            line("  → " + code + "：" + VendorBootstrap.explain(code)
                                    + (v.detail == null || v.detail.isEmpty() ? "" : "（" + v.detail + "）"));
                            for (String t : v.trace) line("    " + t);
                            if (code == VendorBootstrap.Code.OK) ok++;
                        }
                        line("");
                        line("=== 识别拉起结束：成功 " + ok + " / " + list.size() + " 家 ===");
                        setRun(ok > 0 ? "✓ 已拉起 " + ok + " 家" : "× 没有可拉起的车联组件",
                                ok > 0 ? C_OK : C_BAD);
                    }
                });
            }
        }, "vendor-auto").start();
    }

    private void doFakeHu() {
        if (fakeHu != null && fakeHu.isRunning()) { line("假车机已在跑"); return; }
        line("=== 假车机启动（本机回环，无需第二台设备） ===");
        // 8.69：确保出流尺寸日志有出口（不管开不开预览，都要把 CarWith 真实画面尺寸写进日志）
        if (H264Preview.sink2 == null) {
            H264Preview.sink2 = new H264Preview.Sink() {
                @Override public void log(final String s) { ui.post(new Runnable() { @Override public void run() { line(s); } }); }
            };
        }
        H264Preview p = ensurePreview();
        if (p == null) line("· 本次不开本机预览（预览按钮处于关闭状态）");
        startKeepAlive();   // 锁屏后继续推流：前台服务 + WakeLock
        ensureBatteryWhitelist();   // 8.137：没进省电白名单就拉一次授权页
        final FakeHu fh = new FakeHu();
        fh.setPreview(previewOn ? preview : null);
        if (rig != null && rig.isRunning()) fh.setRig(rig);
        fakeHu = fh;
        // 8.86：CarLife 手机端被拉起后会把自己顶到最前，出首帧后自动把极享要回前台。
        // 8.87：单次回跳会被 CarLife 自己的 CarlifeExpandActivity 再盖一次（实测 23:24:17 跳回、32 秒
        //      前台又变回 CarLife），所以首帧后 20 秒内每 2 秒补跳一次，之后就不再打扰。
        // 8.98：回跳要"晚一点"。小米 CarWith 是靠自己的 CastingActivity 建虚拟屏出流的，
        // 首帧刚出就把极享顶回前台，CarWith 的 CastingActivity 被盖掉 → 它的 CastController
        // 立刻报 CAST_FAILURE → 3 秒后自己 disconnect（实测 00:20:26：79 帧、Connection reset）。
        // 所以首帧只弹通知（不抢焦点），真正回跳推迟到 300 帧（≈15 秒，流稳了）再做一次。
        fh.onFirstFrame = new Runnable() {
            @Override public void run() {
                KeepAliveService.postBackHint(MainActivity.this);
            }
        };
        fh.onStreamStable = new Runnable() {
            @Override public void run() {
                bringSelfToFront("已收 300 帧，流已稳定");
            }
        };
        fh.start(this, new FakeHu.Sink() {
            @Override public void log(final String s) { ui.post(new Runnable() { @Override public void run() { line(s); } }); }
        });
    }
}
