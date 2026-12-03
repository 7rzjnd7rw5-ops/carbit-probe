package io.carbit.probe;

import android.content.Context;
import android.content.Intent;
import android.content.ComponentName;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * 假车机（CarLife HU 端）——单机路径验证核心。
 * CarWith 通过 CARLIFE_USB_ADB 拉起百度 CarLife 手机端后，手机端在本机 0.0.0.0 监听：
 *   Cmd 7240 / Video 8240 / Media 9240 / TTS 9241 / VR 9242 / Touch 9340 / Data 9440
 * 6 条 socket 连满即被判定为"车机已连接"，随后由车机侧驱动：
 *   1. 车机发 HU_PROTOCOL_VERSION(98305) {1:major,2:minor}
 *   2. 手机回 PROTOCOL_VERSION_MATCH_STATUS(65538) {1:matchStatus}
 *   3. 车机发 VIDEO_ENCODER_INIT(98311) {1:width,2:height,3:framerate,8:?,9:?}
 *   4. 手机回 VIDEO_ENCODER_INIT_DONE(65544) {1:encW,2:encH,3:fps}
 *   5. 车机发 VIDEO_ENCODER_START(98313)
 *   6. Video socket 持续吐 H264（12 字节头: len(4 BE) + 4 保留 + type(4 BE)=0x20001）
 * 头部字节序为大端。
 */
public class FakeHu {

    public interface Sink { void log(String s); }

    public static final int P_CMD = 7240, P_VIDEO = 8240, P_MEDIA = 9240,
            P_TTS = 9241, P_VR = 9242, P_TOUCH = 9340, P_DATA = 9440;

    private static final int HU_PROTOCOL_VERSION = 98305;
    /**
     * 8.85：渠道号认证。
     * 反编译 CarLife 8.9.5 得到的事实：手机端在 MSG_CMD_STATISTIC_INFO(98343) 里取 channel，
     * 走 VehicleChannelUtils.checkChannel(String)：必须是 "2\d{7}" 且等于
     * 后装市场 20000000 或 前装市场 20000001，否则调用 showIllegalChannelDialog()，
     * 弹「车机版本未经 CarLife 授权，即将断开连接」并断开。
     * 我们不car发这条，它就停在默认 NORMAL(20011100) —— 22:58 那轮就是这么被踢的。
     */
    private static final int MSG_CMD_STATISTIC_INFO = 98343;
    /** 后装市场渠道号（CarLife 内部 VEHICLE_CHANNEL_AFTERMARKET = "20000000"） */
    private static final String HU_CHANNEL_AFTERMARKET = "20000000";
    /** 车机端 CarLife SDK 版本：消息里 versionName/versionCode 两个字段 */
    private static final String HU_SDK_VERSION = "8.0.0.0";
    private static final int HU_SDK_VERSION_CODE = 80000;
    private static final String HU_CUID = "JIXIANG-VOGE-0001";
    private static final int MD_VERSION_MATCH = 65538;
    /** 向 CarWith 要的画面尺寸，直接对齐无极仪表的 RV_CONFIG_CAPTURE(1024x608)，省掉中间重编码 */
    public static final int VIDEO_W = 1024, VIDEO_H = 608;
    /**
     * 向 CarWith 要的帧率：实测仪表按 0x0072 一帧一帧拉，速度只有 ~10fps（236 帧/24 秒）。
     * 之前要 30fps，必然丢帧 → P 帧引用断链 → 仪表花屏。这里直接对齐拉取速度，从源头不丢帧。
     */
    public static volatile int VIDEO_FPS = 10;
    /**
     * 8.45：仪表通过 RV_CONFIG_CAPTURE(0x0071) 报上来的实际画面尺寸。
     * 默认就是 1024x608（无极 DS625X 一档）；换到别的仪表、别的分辨率时由 onDashSize 切过来，
     * 否则固定 1024x608 在 25 款仪表上会有一半机型拉伸/裁边。
     * 真正取值统一走 targetW / targetH，VIDEO_W / VIDEO_H 只当默认值和 SPS 兜底。
     */
    public static volatile int targetW = VIDEO_W, targetH = VIDEO_H;
    /** 当前在跑的实例：尺寸变了要它重建编码器 */
    private static volatile FakeHu current;

    /** 8.115：拿当前在跑的那个实例（Rig 要回头向厂商补要尺寸）。 */
    public static FakeHu active() { return current; }
    /** 尺寸容差：和默认值差 32px 以内算同一档，避免 1022x608 这种小抖动反复重启 */
    private static final int SIZE_TOL = 32;

    /** 是否把 CarWith 的原始 H264 落盘（排查用，日常必须关，见 videoRead 里的说明） */
    public static final boolean DUMP_H264 = false;
    private static final int VIDEO_ENCODER_INIT = 98311;
    private static final int VIDEO_ENCODER_START = 98313;
    private static final int VIDEO_ENCODER_INIT_DONE = 65544;
    public static final int TOUCH_DOWN = 425986;
    public static final int TOUCH_UP = 425987;
    public static final int TOUCH_MOVE = 425988;
    public static final int MD_FEATURE_CONFIG_REQUEST = 65617;
    public static final int CMD_INPUT_TEXT_CHANGE = 66800;   // 0x104F0 车机→手机：文本变化
    public static final int CMD_INPUT_TEXT_ACTION = 66816;   // 0x104C0 车机→手机：IME 动作
    public static final int HU_FEATURE_CONFIG_RESPONSE = 98386;
    /** 让 CarLife 把音乐/导航声留在手机本地播放（耳机/蓝牙），不再走车机音频通道 */
    public static final String KEY_AUDIO_TRANSMISSION_MODE = "AUDIO_TRANSMISSION_MODE";

    private volatile boolean running = false;
    private final List<Socket> socks = java.util.Collections.synchronizedList(new ArrayList<Socket>());
    private Sink sink;
    private Context ctx;
    private long videoBytes = 0;
    private int videoFrames = 0;
    /** 8.110：视频通道上的空载荷控制帧（len=0，type=0x20001 这类），以前被误判成断流 */
    private volatile int videoCtrl = 0;
    // 8.94：断流看门狗。8.92/8.93 的现象是"跑 60 秒左右帧数就不涨了，日志一片安静"——
    // videoRead 里 readFully 吞掉异常直接 break，外面没人管，只能干等系统把进程 OOM 掉。
    private volatile long lastFrameAt = 0;
    private volatile int videoGen = 0;
    private volatile boolean reconnecting = false;
    private volatile boolean wdStarted = false;
    private volatile String readError = "";
    private volatile int retryCount = 0;
    /**
     * 8.86：首帧到达回调。
     * CarLife 手机端被拉起后会把自己的界面顶到最前（com.baidu.carlife/.home.page.CarlifeExpandActivity），
     * 用户就看不到极享自己的画面了。实测：CarLife 退到后台仍照常出流（820 帧→900 帧照样涨），
     * 所以出流之后把自己（极享）提回前台，投屏不会断。
     */
    public Runnable onFirstFrame;
    /** 8.98：收够 300 帧（约 15 秒）说明流稳了，这时候才允许把极享顶回前台，免得盖掉 CarWith 的 CastingActivity。 */
    public Runnable onStreamStable;
    private volatile boolean firstFrameFired = false;
    private volatile boolean stableFired = false;
    /**
     * 8.91：CarLife 2.0 完整车机身份认证 + 内容加密（移植自 CarWithin / CarNine 的 CarLifeLink）。
     * 手机不发 65540 就自动跳过 —— 8.85 那条「渠道号」老链路（ZTE + 百度 8.9.5）行为不变。
     */
    private final HuAuth auth = new HuAuth(new HuAuth.Sink() {
        @Override public void log(String s) { FakeHu.this.log(s); }
    });
    private Socket cmd, video, touch, media, tts;
    private long mediaBytes;
    /** 导航播报（TTS 通道 9241）统计：8.37 起真正读这条通道，之前只连不读所以导航没声 */
    private long ttsBytes;
    private int ttsPackets;
    /** 8.80：9241 导航 PCM 计数（类型 262147） */
    private int navPackets;
    private long navBytes;
    private volatile boolean readingTts;
    /** 音频模式：0=PCM 走 Media 通道（我们用 AudioTrack 在本机放）；1=CarLife 自己留本机。 */
    /**
     * 0=通道模式（PCM 走 Media 通道，手机自己静音）
     * 1=本地/蓝牙模式（CarLife 不发通道包，音乐+导航 TTS+VR 全部在手机本机播）
     *
     * 8.24 曾默认改成 1。理由：通道模式下车机端只能拿到 USAGE_MEDIA 的采集，
     * 导航播报走 USAGE_ASSISTANCE_NAVIGATION_GUIDANCE，播放采集 API 不允许采，
     * 于是导航声音被 CarWith 静音掉、又不会进通道 —— 哪边都听不到。
     *
     * 8.35 改回 0。实测（2026-11-28 19:06 那轮，K80）在 1 下是"完全没声音"：
     * CarLife 一个通道包都不发，本机也不出声，`ensure()` 从未被调用，
     * 所以 MediaAudio 的路由（自动档）连音轨都没得绑，整条音频链是空转的。
     * 而 0 模式下 11-26 19:22 那轮实测正常：119 包 / 825568 B，AudioTrack 播 117 包。
     * 代价是导航播报可能没声（见上），需要导航时长按「输出:xxx」临时切回 1。
     */
    /**
     * 音频模式。8.79 定案：默认 0（走通道 + 本机 AudioTrack 放到手机扬声器/耳机）。
     *
     * 8.78 曾把默认改成 1（"CarLife 自己留本机播"），依据是"仪表没喇叭就该留在本机"。
     * 但 20:06 的两份真机日志（v8.78, AUDIO_TRANSMISSION_MODE=1）证明这是一条死路：
     *   9240 Media 通道：包 0 个 / 0 字节
     *   9241 TTS 通道：只连上，之后一个包都不来
     * 也就是 CarWith 收到 mode=1 之后既不往通道发、也不在手机本机播 —— 音乐和导航一起哑掉。
     * 而 mode=0 是有实测的：19:22 那轮 119 包 / 825568 字节，AudioTrack 播了 117 包，手机扬声器有声。
     *
     * 所以：音乐 = 通道 PCM → 本机 AudioTrack → 手机扬声器/有线/蓝牙耳机；
     *       导航 = 9241 的文本播报 → 手机 TTS 念出来（都在本机，都在手机扬声器/耳机）。
     * 声音从头到尾不经过仪表，仪表没喇叭也不影响。
     */
    public static volatile int AUDIO_MODE = 0;

    /** 8.79：从本地配置读音频模式（MainActivity 启动时调用一次）。 */
    public static void loadAudioMode(android.content.Context c) {
        try {
            android.content.SharedPreferences sp = c.getSharedPreferences("rig", 0);
            // 8.78 那个错误的默认值(1) 已经写进过配置，这里做一次性迁移，强制回 0
            if (!sp.getBoolean("audioFix79", false)) {
                sp.edit().putInt("audioMode", 0).putBoolean("audioFix79", true).apply();
            }
            AUDIO_MODE = sp.getInt("audioMode", 0);
        } catch (Throwable ignored) { }
    }

    /** 8.78：给界面/日志用的一句话说明。 */
    public static String audioModeDesc() {
        return AUDIO_MODE == 0 ? "手机播放（音乐走通道→本机放，导航文本→本机念）"
                               : "交给车机（这台车没喇叭，实测会全哑）";
    }

    public static void saveAudioMode(android.content.Context c, int m) {
        AUDIO_MODE = m;
        try { c.getSharedPreferences("rig", 0).edit().putInt("audioMode", m).apply(); } catch (Throwable ignored) { }
    }
    private boolean audioInitDone;
    private boolean previewPausedLogged;
    private int audioPackets;
    private long lastMediaLog;
    private java.io.FileOutputStream capOut;
    private long capStart;
    private Rig rig;

    public void setRig(Rig r) { this.rig = r; }

    /** 解码端卡住时调用：重发编码器 INIT + START，逼手机端重建编码器、立刻吐一个新 IDR */
    public void requestRestart() {
        // 8.66：命令通道没通就别试了（以前会在 sendCmd 里 NPE），连上后自然按新尺寸 INIT
        if (cmdOut == null) {
            log("· 命令通道还没连上，先不重建编码器；等 CarWith 连进来会按 " + targetW + "x" + targetH + " 初始化");
            return;
        }
        new Thread(new Runnable() { @Override public void run() {
            try {
                ByteArrayOutputStream q = new ByteArrayOutputStream();
                q.write(pbInt(1, targetW)); q.write(pbInt(2, targetH)); q.write(pbInt(3, VIDEO_FPS));
                sendCmd(VIDEO_ENCODER_INIT, q.toByteArray());
                markSizeRequest(targetW, targetH);
                Thread.sleep(120);
                sendCmd(VIDEO_ENCODER_START, new byte[0]);
                log("→ 重建编码器（INIT+START）以强制新关键帧");
            } catch (Throwable t) { log("× 重建编码器失败 " + t); }
        } }, "fakehu-restart").start();
    }
    private volatile OutputStream touchOut;
    private volatile Socket touchSocket;
    private static int touchSentCount;
    private long touchLostLogAt;

    private boolean touchClosed() {
        Socket ts = touchSocket;
        return ts == null || ts.isClosed() || !ts.isConnected();
    }

    private static String touchTypeName(int t) {
        return t == TOUCH_DOWN ? "按下" : t == TOUCH_UP ? "抬起" : t == TOUCH_MOVE ? "移动" : ("type" + t);
    }

    private void touchLostLog(String why) {
        long now = System.currentTimeMillis();
        if (now - touchLostLogAt < 1500) return;
        touchLostLogAt = now;
        log("⚠ " + why + " —— 这一次点击没送到 CarWith（所以没有震动，也没反应）");
    }

    /** 9340 触控通道断了就重连：以前只在开局连一次，中途断了之后所有点击都静默丢失。 */
    private void reconnectTouch() {
        if (reconnectingTouch) return;
        reconnectingTouch = true;
        new Thread(new Runnable() { @Override public void run() {
            try {
                for (int i = 0; i < 3; i++) {
                    Socket s = connectQuiet(P_TOUCH);
                    if (s != null) {
                        touchSocket = s;
                        touchOut = new BufferedOutputStream(s.getOutputStream(), 8192);
                        log("√ 触控通道 9340 已重连（第 " + (i + 1) + " 次）");
                        reconnectingTouch = false;
                        return;
                    }
                    try { Thread.sleep(600); } catch (Exception ignored) { }
                }
                log("× 触控通道 9340 重连失败（CarWith 那边没再监听）");
            } catch (Exception e) {
                log("× 触控通道重连异常 " + e);
            } finally { reconnectingTouch = false; }
        } }, "touch-reconnect").start();
    }
    private static boolean reconnectingTouch;
    private OutputStream cmdOut;
    private long cmdNullLogAt;
    private H264Preview preview;
    private File dumpFile;
    private FileOutputStream dumpOut;
    private long dumpBytes;

    private void log(String s) { if (sink != null) sink.log(s); }

    /**
     * 8.45：仪表自己报了 RV 尺寸（Rig 收到 0x0071 后调这里）。
     * 规则：
     *   1) 非法的宽高直接忽略；
     *   2) 和默认 1024x608 差 32px 以内 → 当成同一块屏，不动（防止反复重启）；
     *   3) 尺寸真的变了 → 记下新的 targetW/targetH，让在跑的实例重建编码器，
     *      后面再发 VIDEO_ENCODER_INIT 就用新尺寸向 CarWith 要流。
     */
    /** 8.74：这个尺寸是不是仪表自己声明过的（RV_CONFIG_CAPTURE）。没声明过就只是我们的默认值，
     *  不能当成"仪表要求"，否则会把 1024x576 的正常码流误判成尺寸不符、白跑一趟转码。 */
    public static volatile boolean dashDeclared = false;

    /** 8.102：最近一次"向 CarWith 请求的出流尺寸"及其时刻。
     *  转码判定必须等这个请求兑现（或超时），否则 CarWith 还没重建编码器，拿到的必然是旧尺寸，
     *  一帧就把"透传尺寸不符"判死 → 白起一次转码（17:51 那份日志就是这么来的）。 */
    public static volatile long sizeReqAt;
    public static volatile int sizeReqW, sizeReqH;

    public static void markSizeRequest(int w, int h) {
        if (w <= 0 || h <= 0) return;
        sizeReqW = w; sizeReqH = h; sizeReqAt = System.currentTimeMillis();
    }

    /** 8.115：厂商在 VIDEO_ENCODER_INIT_DONE 里回的“我实际按多大出流”（解出来的 1/2 字段）。
     *  以前只把这包十六进制打出来，人得自己算；现在解出来记着，Rig 判“要不要转码”时一并看。 */
    public static volatile int vendorW, vendorH;

    /** 8.115：向厂商（CarLife/CarWith）再要一次指定尺寸。
     *  仪表和厂商给的尺寸对不上时用：厂商要是真听了，就能回点对点透传，省掉一次重编码。 */
    public void requestVideoSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (cmdOut == null) { log("· 命令通道(7240)还没通，先不重发尺寸请求"); return; }
        try {
            ByteArrayOutputStream q = new ByteArrayOutputStream();
            q.write(pbInt(1, w)); q.write(pbInt(2, h)); q.write(pbInt(3, VIDEO_FPS));
            sendCmd(VIDEO_ENCODER_INIT, q.toByteArray());
            markSizeRequest(w, h);
            log("→ 再发 VIDEO_ENCODER_INIT " + w + "x" + h + "@" + VIDEO_FPS
                    + "（仪表要 " + targetW + "x" + targetH + "，再向厂商要一次）");
        } catch (Throwable t) { log("× 重发尺寸请求失败 " + t); }
    }

    /** 8.115：解 VIDEO_ENCODER_INIT_DONE 里的 {1:宽, 2:高, 3:fps}。解析失败返回 null。 */
    static int[] pbWH(byte[] b) {
        try {
            int[] out = new int[3];
            int i = 0, n = b.length;
            while (i < n) {
                int key = b[i++] & 0xff;
                int field = key >>> 3, wt = key & 7;
                if (wt != 0) return null;
                int shift = 0, val = 0;
                while (i < n) {
                    int c = b[i++] & 0xff;
                    val |= (c & 0x7f) << shift;
                    if ((c & 0x80) == 0) break;
                    shift += 7;
                }
                if (field >= 1 && field <= 3) out[field - 1] = val;
            }
            if (out[0] <= 0 || out[1] <= 0) return null;
            return out;
        } catch (Throwable t) { return null; }
    }

    /** 距上次请求尺寸过了多久；从没请求过返回 -1。 */
    public static long msSinceSizeRequest() {
        return sizeReqAt > 0 ? System.currentTimeMillis() - sizeReqAt : -1;
    }

    /** 8.83：等仪表把它要的尺寸报上来（RV_CONFIG_CAPTURE → onDashSize）。 */
    public static boolean awaitDash(long ms) {
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < ms) {
            if (dashDeclared) return true;
            try { Thread.sleep(50); } catch (Throwable ignored) { }
        }
        return dashDeclared;
    }

    public static void onDashSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (w < 320 || h < 240 || w > 4096 || h > 4096) return;
        dashDeclared = true;
        if (Math.abs(w - VIDEO_W) <= SIZE_TOL && Math.abs(h - VIDEO_H) <= SIZE_TOL) return;
        if (targetW == w && targetH == h) return;
        int ow = targetW, oh = targetH;
        targetW = w; targetH = h;
        FakeHu c = current;
        if (c != null) {
            c.log("· 仪表尺寸 " + ow + "x" + oh + " → " + w + "x" + h + "，重建编码器");
            c.requestRestart();
        }
    }

    public void setPreview(H264Preview p) { preview = p; }

    /** 投屏开始后彻底停掉本地预览解码：release 掉 MediaCodec，而不是仅仅不喂帧。 */
    public void releasePreview() {
        try {
            H264Preview p = preview;
            preview = null;
            if (p != null) {
                p.stop();
                log("· 本地预览解码器已 release（省掉一路 MediaCodec）");
            }
        } catch (Throwable t) {
            log("· 释放预览解码器失败: " + t);
        }
    }

    public boolean isRunning() { return running; }
    public long getVideoBytes() { return videoBytes; }
    public int getVideoFrames() { return videoFrames; }

    public void start(final Context c, Sink s) {
        if (running) { log("诱骗已在运行"); return; }
        ctx = c; sink = s; current = this; running = true;
        MediaAudio.setSink(new MediaAudio.Sink() { @Override public void log(String x) { s.log(x); } });
        new Thread(new Runnable() { @Override public void run() { loop(); } }, "fakehu").start();
    }

    private void loop() {
        try {
            // 8.143：措辞按当前目标走，不再一律写 CarWith；也不再说"先拉起再干别的"——
            // 仪表那侧的 Rig 握手是独立线程，这边没拉起来也不影响它。
            log("== 诱骗车机连接：目标 " + sourceName(SOURCE) + "，正在拉起它（它不出来就没有帧，仪表那边照常握手） ==");
            pullUp();
            Thread.sleep(800);

            log("等待 Cmd 7240 监听（" + sourceName(SOURCE) + " 起来后会自己连过来）…");
            // 8.101：按 CarMode 的做法，没连上就"边重试边重拉"——OPPO/vivo 的 Car+ 常常是
            // 被我方拉起后自己退到后台，只有反复把它带回前台才会去连 7240。6 秒节流在 pullUp 里。
            // 8.143：以前 4 轮（约 27 秒）等不到就 running=false 整段收摊，之后你手动把车联点开
            // 也没人再接，看着就像"握手中断了"。现在改成：一直等（1.2 秒一拍、重拉有 6 秒节流），
            // 满 1 分钟只换提示词让你查"假车机到底有没有被拉起来"，满 5 分钟才真收。
            cmd = null;
            long tWait0 = System.currentTimeMillis();
            int round = 0;
            boolean hinted60 = false;
            long nextPullAt = tWait0 + 12000;   // 上面已经拉过一次，下一次重拉至少 12 秒后（别刷日志）
            while (running && cmd == null) {
                if (System.currentTimeMillis() >= nextPullAt) {
                    round++;
                    log("· 还在等 7240（已 " + ((System.currentTimeMillis() - tWait0) / 1000) + " 秒），正在拉起 "
                            + sourceName(SOURCE) + " 再试（第 " + (round + 1) + " 次）");
                    pullUp();
                    nextPullAt = System.currentTimeMillis() + 12000;
                    Thread.sleep(600);
                }
                cmd = connectWithRetry(P_CMD, 45, 150);
                if (cmd != null) break;
                long el = System.currentTimeMillis() - tWait0;
                if (el >= 60000 && !hinted60) {
                    hinted60 = true;
                    log("⚠ 已等 " + (el / 1000) + " 秒还是没等到 7240：" + sourceName(SOURCE) + " 没被拉起来。");
                    log("  仪表这边不受影响：PXC 会话与 10920/10921 已就绪，握手照走，只是没有帧可推。");
                    log("  现在检查「假车机是否被拉起」：");
                    log("  1) 手机上 " + sourceName(SOURCE) + " 有没有真的弹到前台（没弹 = startActivity 被系统后台启动限制拦了）");
                    log("  2) 极享加进「省电白名单 / 自启动」，回来再看这一行；");
                    log("  3) 手动点开一次 " + sourceName(SOURCE) + "，它起来后会自己回连 7240。");
                    log("  · 这边会一直等到 5 分钟，不再自己放弃。");
                }
                if (el >= 300000) {
                    log("× 已等 5 分钟仍没有 7240：" + sourceName(SOURCE) + " 一直没起来，本轮诱骗收工"
                            + "（仪表握手不受影响；手动开一次车联再点「开始投屏」）");
                    running = false; return;
                }
                Thread.sleep(1200);
            }
            log("√ 7240 已连上，继续连满 6 条");
            video = connectQuiet(P_VIDEO);
            media = connectQuiet(P_MEDIA); tts = connectQuiet(P_TTS);
            touch = connectQuiet(P_TOUCH);
            connectQuiet(P_VR);
            // Data 9440 不计入 6 条，可选
            int n = socks.size();
            log("已连 socket 数：" + n + (n >= 6 ? "（≥6，手机应判为车机已连接）" : "（不足 6，可能不触发）"));

            cmdOut = new BufferedOutputStream(cmd.getOutputStream(), 32768);
            if (touch != null) { touchSocket = touch; touchOut = new BufferedOutputStream(touch.getOutputStream(), 8192); }

            // 1) 先发车机协议版本
            ByteArrayOutputStream v = new ByteArrayOutputStream();
            v.write(pbInt(1, 2)); v.write(pbInt(2, 0));
            sendCmd(HU_PROTOCOL_VERSION, v.toByteArray());
            log("→ HU_PROTOCOL_VERSION 2.0");
            // 8.85：紧接着报渠道号，否则 CarLife 认为车机未授权（22:58 的弹窗就是这条没发）
            sendStatisticInfo();

            // Cmd 读线程
            new Thread(new Runnable() { @Override public void run() { cmdRead(); } }, "fakehu-cmd").start();
            // Video 读线程
            final int gen = ++videoGen;
            if (video != null) new Thread(new Runnable() { @Override public void run() { videoRead(gen); } }, "fakehu-video").start();
            if (media != null) new Thread(new Runnable() { @Override public void run() { mediaRead(); } }, "fakehu-media").start();
            // 8.37：TTS(9241) 也读起来。以前这条 socket 只连不读，导航播报全丢在这里
            if (tts != null) new Thread(new Runnable() { @Override public void run() { ttsRead(); } }, "fakehu-tts").start();

            if (!wdStarted) {
                wdStarted = true;
                new Thread(new Runnable() { @Override public void run() { watchdog(); } }, "fakehu-wd").start();
            }

            // 3) 2 秒后请求视频编码初始化
            Thread.sleep(2000);
            // 8.83：先跟车型协商。仪表没报 RV_CONFIG_CAPTURE 之前绝不向 CarWith 要流 ——
            // 22:11 那轮就是抢在仪表前面按 1024x608 开了编码器，仪表随后说要 800x480，整轮都在错尺寸上跑。
            if (running && !dashDeclared) {
                // 8.99：单机/台架没有仪表时不能白等 8 秒。小米 CarWith 一起链就挂
                // MSG_CASTCONTROLLER_CAST_FAILURE delayMillis:10000 的看门狗（00:22:55 起链 → 00:23:05 断），
                // 10 秒内等不到我们的 VIDEO_ENCODER_INIT 就自己 disconnect。没仪表只等 1.5 秒，立刻要流。
                log("· 等仪表报尺寸（RV_CONFIG_CAPTURE），没仪表就只等 1.5 秒");
                long t0w = System.currentTimeMillis();
                boolean ok = awaitDash(1500);
                log((ok ? "√ 仪表已报尺寸 " : "⚠ 1.5 秒无仪表尺寸，按默认尺寸继续 ")
                        + targetW + "x" + targetH + "（等了 " + (System.currentTimeMillis() - t0w) + "ms）");
            }
            if (running) {
                ByteArrayOutputStream q = new ByteArrayOutputStream();
                q.write(pbInt(1, targetW)); q.write(pbInt(2, targetH)); q.write(pbInt(3, VIDEO_FPS));
                sendCmd(VIDEO_ENCODER_INIT, q.toByteArray());
                markSizeRequest(targetW, targetH);
                log("→ VIDEO_ENCODER_INIT " + targetW + "x" + targetH + "@" + VIDEO_FPS
                        + "（按仪表要的尺寸向 CarWith 取流；实测 CarWith 仍按 30fps 出流，这一项它不一定听）");
            }
            Thread.sleep(1500);
            if (running) sendFeatureConfig();
            // 7.6：不再发 LAUNCH_MODE_MUSIC(98336)——这条会让 CarLife/CarWith 自动切到音乐模式并把播放器拉起来
            if (running) log("· 已跳过 LAUNCH_MODE_MUSIC（不发 98336，避免自动开音乐）");
        } catch (Throwable t) {
            // 8.97：CarWith 会 Connection reset（18:18 那次 36 帧就断）。以前这里直接 running=false，
            // 诱骗就整段停了，用户体感"一下就没"。现在带退避重试，连不上 8 次才真停。
            log("× 建链/握手异常: " + t + "（第 " + (retryCount + 1) + " 次）");
            if (running) {
                retryCount++;
                if (retryCount > 8) {
                    log("× 连续 8 次没建立稳定会话，停下；先确认 " + sourceName(SOURCE) + " 自身是不是正常连得上车机");
                    running = false;
                } else {
                    try { Thread.sleep(Math.min(1500L * retryCount, 6000L)); } catch (Throwable ignored) { }
                    if (running) restartLink("建链异常重试 " + retryCount + "：" + t);
                }
            }
        }
    }

    /**
     * 8.84：拉起手机端的 CarLife 客户端。原来是写死小米的 MIUI CarLink 入口，
     * 换到 vivo/ZTE 这类没有小米车联的机器上就直接 ActivityNotFound。
     * 22:55 在 ZTE 7552N 上实测：百度 CarLife 8.9.5 会监听 7240/8240/9240/9241/9242/9340/9440
     * 全部落在 0.0.0.0，本机回环就能连，跟 CarWith 的位置一模一样 —— 所以只要能把它拉起来就成。
     * 这里按优先级挨个试，第一个能起来就用。
     */
    /**
     * 8.93：诱骗目标 = 用户选的那一家手机端车机。
     * 以前只有一张"小米优先"的候选表，不管你手机上装的是谁的，一律先试 CarWith，
     * 选错了就得靠 ActivityNotFound 一个个撞。现在按目标直接取对应那家的入口，不再乱试。
     */
    public static final int SRC_AUTO = 0, SRC_MI = 1, SRC_BAIDU = 2, SRC_VIVO = 3, SRC_OPPO = 4, SRC_HONOR = 5;
    /** 8.101：chip 循环上界，避免每加一家都要改两处。 */
    public static final int SRC_LAST = SRC_HONOR;
    public static volatile int SOURCE = SRC_AUTO;

    public static String sourceName(int s) {
        switch (s) {
            case SRC_MI: return "小米 CarWith";
            case SRC_BAIDU: return "百度 CarLife+";
            case SRC_VIVO: return "vivo 智能车载";
            case SRC_OPPO: return "OPPO Car+";
            case SRC_HONOR: return "荣耀车联";
            default: return "自动（装载哪个诱骗哪个）";
        }
    }

    /** 每家手机端车机的入口组件（包名/Activity），按优先级排。 */
    /**
     * 8.101：按 CarMode 1.0.5 反编译出来的真实入口重排。
     *  - OPPO：com.oplus.ocar / com.oplus.ocar.CarlifeActivity（不是 ocs.carlink）
     *  - vivo：插件包 com.baidu.carlife.vivo 直起（from_type=3、mix_manual=true），失败再走原厂 WLAN 向导
     *  - 荣耀：com.hihonor.auto / settings.ManagerActivity 或 SupportCarListActivity（不是 carlifeplus.*）
     */
    private static final String[][][] SOURCE_CANDIDATES = {
            // 0 自动：全都试（顺序 = 小米 → 百度 → vivo → OPPO → 荣耀）
            {
                    {"com.miui.carlink", "com.miui.carlink.castfwk.usb.CarlifeAdbActivity"},
                    {"com.baidu.carlife", "com.baidu.carlife.CarlifeActivity"},
                    {"com.baidu.carlife", "com.baidu.che.codriver.ui.MainActivity"},
                    {"com.baidu.carlife.vivo", "com.baidu.carlife.CarlifeActivity"},
                    {"com.vivo.carlink", ""},
                    {"com.vivo.carlauncher", "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity"},
                    {"com.vivo.car.networking", "com.vivo.car.networking.ui.MainActivity"},
                    {"com.oplus.ocar", "com.oplus.ocar.CarlifeActivity"},
                    {"com.baidu.carlife.oppo", "com.baidu.carlife.CarlifeActivity"},
                    {"com.oplus.ocs.carlink", ""},
                    {"com.coloros.ocs.carlink", ""},
                    {"com.heytap.carlink", ""},
                    {"com.hihonor.auto", "com.hihonor.auto.settings.ManagerActivity"},
                    {"com.hihonor.auto", "com.hihonor.auto.SupportCarListActivity"},
                    {"com.baidu.carlife.honor", "com.baidu.carlife.CarlifeActivity"},
            },
            // 1 小米 CarWith
            {
                    {"com.miui.carlink", "com.miui.carlink.castfwk.usb.CarlifeAdbActivity"},
                    {"com.miui.carlink", ""},
            },
            // 2 百度 CarLife+
            {
                    {"com.baidu.carlife", "com.baidu.carlife.CarlifeActivity"},
                    {"com.baidu.carlife", "com.baidu.che.codriver.ui.MainActivity"},
                    {"com.baidu.carlife", ""},
            },
            // 3 vivo 智能车载：先直起插件，再退回原厂 WLAN 向导/旧包
            {
                    {"com.baidu.carlife.vivo", "com.baidu.carlife.CarlifeActivity"},
                    {"com.vivo.carlink", ""},
                    {"com.vivo.carlauncher", "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity"},
                    {"com.vivo.car.networking", "com.vivo.car.networking.ui.MainActivity"},
                    {"com.vivo.carlauncher", ""},
                    {"com.vivo.car.networking", ""},
            },
            // 4 OPPO Car+
            {
                    {"com.oplus.ocar", "com.oplus.ocar.CarlifeActivity"},
                    {"com.baidu.carlife.oppo", "com.baidu.carlife.CarlifeActivity"},
                    {"com.oplus.ocs.carlink", ""},
                    {"com.coloros.ocs.carlink", ""},
                    {"com.heytap.carlink", ""},
                    {"com.oplus.ocar", ""},
                    {"com.baidu.carlife.oppo", ""},
            },
            // 5 荣耀车联
            {
                    {"com.hihonor.auto", "com.hihonor.auto.settings.ManagerActivity"},
                    {"com.hihonor.auto", "com.hihonor.auto.SupportCarListActivity"},
                    {"com.baidu.carlife.honor", "com.baidu.carlife.CarlifeActivity"},
                    {"com.hihonor.auto", ""},
            },
    };

    /** 本机能识别到的手机端车机（包名 / 显示名）。用来在设置页直接告诉用户"这台手机装了什么"。 */
    public static final String[][] CLIENT_PKGS = {
            {"com.miui.carlink", "小米 CarWith"},
            {"com.baidu.carlife", "百度 CarLife+"},
            {"com.baidu.carlife.vivo", "vivo CarLife 插件"},
            {"com.baidu.carlife.oppo", "OPPO CarLife 插件"},
            {"com.baidu.carlife.honor", "荣耀 CarLife 插件"},
            {"com.vivo.car.networking", "vivo 智能车载"},
            {"com.vivo.carlauncher", "vivo 车联向导"},
            {"com.vivo.carlink", "vivo 车载(旧版)"},
            {"com.oplus.ocar", "OPPO Car+"},
            {"com.oplus.ocs.carlink", "OPPO 车联(旧版)"},
            {"com.coloros.ocs.carlink", "ColorOS 车联(旧版)"},
            {"com.heytap.carlink", "OPPO 车联(heytap)"},
            {"com.hihonor.auto", "荣耀车联"},
    };

    public static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) { return false; }
    }

    /** 返回"本机已装的手机端车机"，一个都没装返回空串。 */
    public static String detectClients(Context c) {
        StringBuilder sb = new StringBuilder();
        for (String[] p : CLIENT_PKGS) {
            if (installed(c, p[0])) {
                if (sb.length() > 0) sb.append(" / ");
                sb.append(p[1]);
            }
        }
        return sb.toString();
    }

    private static String[][] candidates() {
        int idx = SOURCE;
        if (idx < 0 || idx >= SOURCE_CANDIDATES.length) idx = SRC_AUTO;
        return SOURCE_CANDIDATES[idx];
    }

    public static int loadSource(Context c) {
        try {
            return c.getSharedPreferences("carbit", 0).getInt("hu_source", SRC_AUTO);
        } catch (Throwable t) { return SRC_AUTO; }
    }

    public static void saveSource(Context c, int v) {
        SOURCE = v;
        try { c.getSharedPreferences("carbit", 0).edit().putInt("hu_source", v).apply(); } catch (Throwable ignored) { }
    }

    private long lastPullAt;
    private String lastPullPkg = "";
    /** 8.104：前台 Activity。CarMode 的 NativeLaunch.open(Activity) 就是用 Activity 上下文 startActivity，
     *  在 OriginOS/ColorOS 上比"app context + NEW_TASK"更不容易被后台启动限制拦掉。 */
    public static volatile android.app.Activity curActivity;

    private int pullTimes;   // 8.143：反复重拉时只第一次打完整清单，后面别刷屏
    private void pullUp() {
        String[][] list = candidates();
        String have = detectClients(ctx);
        pullTimes++;
        if (pullTimes == 1) {
            log("诱骗目标：" + sourceName(SOURCE) + "（本机已装：" + (have.isEmpty() ? "无" : have) + "）");
        }
        // 8.95：先看这台手机到底装没装，别拿 ActivityNotFound 一条条撞
        boolean anyInstalled = false;
        for (String[] c : list) {
            if (installed(ctx, c[0])) anyInstalled = true;
            else if (pullTimes == 1) log("· 未安装：" + c[0]);
        }
        if (!anyInstalled) {
            if (pullTimes > 1) return;   // 已经报过一次，别每 12 秒重复
            log("× 这台手机没装 " + sourceName(SOURCE) + "（目标对应的包一个都没有）——先装一个："
                    + "百度 CarLife+ / 小米 CarWith / vivo 智能车载 / OPPO Car+");
            return;
        }
        // 8.101：进程在也可能没连 7240（Car+ 起完自己退后台），所以不 return，仍旧把它带回前台
        for (String[] c : list) {
            if (isRunningPkg(c[0])) {
                if (pullTimes == 1) log("· 手机端 " + c[0] + " 已在运行，仍把它带回前台再等它连 7240");
                break;
            }
        }
        for (String[] c : list) {
            if (!installed(ctx, c[0])) continue;
            if (c[1] == null || c[1].isEmpty()) continue;
            // 8.101：6 秒节流，同一家短时间不重复拉（对应 CarMode 第 2/8/25/60 次重试才重拉）
            // 8.104：原来是 return —— 第一次 startActivity 若被后台启动限制挡掉，后面几轮全被吞，
            // 表现就是"完全拉不起"。改成只跳过这一家，继续试后面的候选。
            if (c[0].equals(lastPullPkg) && System.currentTimeMillis() - lastPullAt < 6000) {
                log("· 6 秒内刚拉过 " + c[0] + "，跳过这一条候选（继续试下一家）");
                continue;
            }
            try {
                Intent it = new Intent();
                it.setComponent(new ComponentName(c[0], c[1]));
                // vivo：插件包直起要带上这两个 extra + ACTION_MAIN，否则进的是普通首页而不是车机连接流程
                // （CarMode VivoBootstrap.java:479 原样：Intent("android.intent.action.MAIN").setComponent(...)
                //   .putExtra("from_type",3).putExtra("mix_manual",true)）
                if ("com.baidu.carlife.vivo".equals(c[0])) {
                    it.setAction("android.intent.action.MAIN");
                    it.putExtra("from_type", 3);
                    it.putExtra("mix_manual", true);
                }
                // vivo 原厂 WLAN 向导要求显式 action
                if ("com.vivo.carlauncher".equals(c[0])) {
                    it.setAction("vivo.carlauncher.intent.action.CARLIFE_WLAN");
                }
                lastPullPkg = c[0];
                lastPullAt = System.currentTimeMillis();
                long t0 = lastPullAt;
                logPermHint(c[0]);
                android.app.Activity act = curActivity;
                if (act != null && !act.isFinishing()) {
                    act.startActivity(it);
                    log("√ 已拉起 " + c[0] + "/" + c[1] + "（Activity 上下文）");
                } else {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(it);
                    log("√ 已拉起 " + c[0] + "/" + c[1]);
                }
                checkSurvived(c[0], c[1], t0);
                return;
            } catch (Throwable t) {
                log("· " + c[0] + "/" + c[1] + " 起不来：" + t.getClass().getSimpleName());
            }
        }
        // 组件名都不对，就按包名要启动页
        for (String[] c : list) {
            if (!installed(ctx, c[0])) continue;
            try {
                Intent li = ctx.getPackageManager().getLaunchIntentForPackage(c[0]);
                if (li == null) continue;
                long t0 = System.currentTimeMillis();
                logPermHint(c[0]);
                android.app.Activity act2 = curActivity;
                if (act2 != null && !act2.isFinishing()) {
                    act2.startActivity(li);
                } else {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(li);
                }
                log("√ 已用启动页拉起 " + c[0] + "（" + li.getComponent().getClassName() + "）");
                checkSurvived(c[0], li.getComponent().getClassName(), t0);
                return;
            } catch (Throwable ignored) { }
        }
        log("× 没找到可拉起的手机端车机：" + sourceName(SOURCE) + "（包名在，但入口 Activity 都对不上）");
    }

    /** 8.109：把"能不能弹界面"相关的权限状态提前打出来。
     *  Android 10 起，后台/非前台进程 startActivity 会被 BAL 限制静默拦掉，
     *  表现就是"日志说已拉起，屏幕上什么都没有"。 */
    private void logPermHint(String pkg) {
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            boolean overlay = pm.checkPermission(android.Manifest.permission.SYSTEM_ALERT_WINDOW, pkg)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean notif = pm.checkPermission("android.permission.POST_NOTIFICATIONS", pkg)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            log("· " + pkg + " 权限：悬浮窗/后台弹界面=" + (overlay ? "有" : "没有")
                    + "，通知=" + (notif ? "有" : "没有"));
        } catch (Throwable t) { }
    }

    /**
     * 8.97：判断"拉起之后它还在不在"，一律不碰 7240 —— 控制口只允许车机连一条，
     * 我们额外去连一下再关掉，CarWith 有可能把它当成"车机断开"（8.96 的 18:18 那次
     * 36 帧就 Connection reset，就是在那之后）。改成读 /proc/net/tcp* 看 7240 有没有 LISTEN。
     * 8.109：再加一条更硬的判据——别的 App 真的盖到前台，本 Activity 必然收到 onPause；
     * 800ms 内没收到就说明 startActivity 被系统拦了，"已拉起"是假成功。
     */
    private void checkSurvived(final String pkg, final String act, final long t0) {
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(900); } catch (Throwable ignored) { }
                if (!running) return;
                boolean covered = MainActivity.lastPauseAt > t0
                        || MainActivity.lastPauseAt > MainActivity.lastResumeAt;
                if (covered) log("√ " + pkg + " 真的盖到前台了（本界面收到 onPause，界面确实起来了）");
                else {
                    log("× " + pkg + " 界面没盖上来（900ms 内本界面没收到 onPause）—— startActivity 被系统静默拦了，"
                            + "不是包名问题：去 设置 → 应用 → 极享 → 打开「后台弹出界面/显示在其他应用上层/自启动」再试");
                    // 8.109：再补一次，带 NEW_TASK + RESET_TASK_IF_NEEDED，独立任务栈更容易被放行
                    try {
                        Intent retry = new Intent();
                        retry.setComponent(new ComponentName(pkg, act));
                        retry.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                        ctx.startActivity(retry);
                        log("· 已补跳一次 " + pkg + "/" + act + "（NEW_TASK + RESET_TASK）");
                    } catch (Throwable t2) { log("· 补跳失败 " + t2.getClass().getSimpleName()); }
                }
                try { Thread.sleep(1500); } catch (Throwable ignored) { }
                if (!running) return;
                int st = listenState(P_CMD);   // 1=在监听 0=不在 -1=读不到
                if (st == 1) log("· " + pkg + " 拉起后本机 7240 已监听（它认了这台「车机」）");
                else if (st == 0) log("⚠ " + pkg + " 拉起后 1.5 秒 7240 还没监听——多半是它检测到没有真正的车机/USB 授权就自己退了");
                else log("· " + pkg + " 已拉起（本机读不到 /proc/net/tcp，跳过监听检查）");
            }
        }, "pullup-check").start();
    }

    /** 看某个本地端口有没有 LISTEN：返回 1/0/-1（读不到）。 */
    private static int listenState(int port) {
        String hexPort = String.format("%04X", port);
        boolean readable = false;
        for (String f : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
            java.io.BufferedReader br = null;
            try {
                br = new java.io.BufferedReader(new java.io.FileReader(f));
                String line;
                while ((line = br.readLine()) != null) {
                    readable = true;
                    String[] p = line.trim().split("\\s+");
                    if (p.length < 4) continue;
                    String[] local = p[1].split(":");
                    if (local.length != 2) continue;
                    if (hexPort.equalsIgnoreCase(local[1]) && "0A".equalsIgnoreCase(p[3])) return 1;
                }
            } catch (Throwable ignored) {
            } finally { try { if (br != null) br.close(); } catch (Throwable ignored) { } }
        }
        return readable ? 0 : -1;
    }

    /** 粗判某个包是不是正在跑（拿不到 ActivityManager 就按进程名猜）。 */
    private static boolean isRunningPkg(String pkg) {
        try {
            java.io.File d = new java.io.File("/proc");
            String[] ps = d.list();
            if (ps == null) return false;
            for (String pid : ps) {
                if (pid.isEmpty() || pid.charAt(0) < '0' || pid.charAt(0) > '9') continue;
                try {
                    byte[] b = new byte[256];
                    java.io.FileInputStream in = new java.io.FileInputStream("/proc/" + pid + "/cmdline");
                    int n = in.read(b); in.close();
                    if (n > 0) {
                        String s = new String(b, 0, n).trim();
                        if (s.equals(pkg) || s.startsWith(pkg + ":")) return true;
                    }
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private Socket connectWithRetry(int port, int times, int gapMs) {
        for (int i = 0; i < times && running; i++) {
            Socket s = connectQuiet(port);
            if (s != null) return s;
            try { Thread.sleep(gapMs); } catch (Exception e) { }
        }
        return null;
    }

    private Socket connectQuiet(int port) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", port), 400);
            s.setTcpNoDelay(true);
            s.setReceiveBufferSize(327680);
            socks.add(s);
            return s;
        } catch (Throwable t) {
            try { if (s != null) s.close(); } catch (Exception e) { }
            return null;
        }
    }

    /** 车机侧触控：坐标以 1280x720 编码画面为基准 */
    private java.util.concurrent.ExecutorService touchExec;
    private int pvTick;
    static volatile Boolean previewAlt;   // 由 Rig 置：true = 车机正在拉帧，预览降频

    /** 拖动中的 MOVE：字段 1/2 = 当前点，3/4 = 起点（跟零长度 MOVE 区分开，车机才会真的拖) */
    public void sendDragMove(final int fromX, final int fromY, final int x, final int y) {
        if (touchExec == null) touchExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        touchExec.execute(new Runnable() { @Override public void run() {
            if (touchOut == null) { touchLostLog("触控通道为空（9340 没连上）"); reconnectTouch(); return; }
            try {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                o.write(pbInt(1, x));
                o.write(pbInt(2, y));
                o.write(pbInt(3, fromX));
                o.write(pbInt(4, fromY));
                byte[] pl2 = o.toByteArray();
                byte[] h = new byte[8];
                h[0] = (byte) (pl2.length >> 8); h[1] = (byte) pl2.length;
                h[4] = (byte) (TOUCH_MOVE >> 24); h[5] = (byte) (TOUCH_MOVE >> 16);
                h[6] = (byte) (TOUCH_MOVE >> 8); h[7] = (byte) TOUCH_MOVE;
                touchOut.write(h); touchOut.write(pl2); touchOut.flush();
                touchSentCount++;
            } catch (Throwable t) {
                touchOut = null;
                log("✗ 拖动发送失败（9340 通道已断，马上重连）：" + t);
                reconnectTouch();
            }
        } });
    }

    public void sendTouch(final int type, final int x, final int y) {
        if (touchExec == null) touchExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        touchExec.execute(new Runnable() { @Override public void run() { sendTouchSync(type, x, y); } });
    }

    private void sendTouchSync(int type, int x, int y) {
        if (touchOut == null) {
            touchLostLog("触控通道为空（9340 没连上）");
            reconnectTouch();
            return;
        }
        try {
            byte[] pl = pbInt(1, x);
            byte[] pl2;
            if (type == TOUCH_MOVE) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                o.write(pl); o.write(pbInt(2, y)); o.write(pbInt(3, x)); o.write(pbInt(4, y));
                pl2 = o.toByteArray();
            } else {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                o.write(pl); o.write(pbInt(2, y));
                pl2 = o.toByteArray();
            }
            if (auth.isEncryptionOn()) {
                try { pl2 = auth.encrypt(pl2); } catch (Throwable t) { log("× 触控加密失败：" + t); }
            }
            byte[] h = new byte[8];
            h[0] = (byte) (pl2.length >> 8); h[1] = (byte) pl2.length;
            h[4] = (byte) (type >> 24); h[5] = (byte) (type >> 16);
            h[6] = (byte) (type >> 8); h[7] = (byte) type;
            touchOut.write(h); touchOut.write(pl2); touchOut.flush();
            touchSentCount++;
            if (touchSentCount <= 40 || touchSentCount % 20 == 0) {
                log("· 触控已送出 #" + touchSentCount + " " + touchTypeName(type) + " (" + x + "," + y
                        + ") 包长=" + (8 + pl2.length) + " 通道=" + (touchClosed() ? "已断" : "正常"));
            }
        } catch (Throwable t) {
            touchOut = null;
            log("✗ 触控发送失败（9340 通道已断，马上重连）：" + t);
            reconnectTouch();
        }
    }

    /**
     * 把预览框里的触摸点映射到编码画面坐标。
     * 预览是 16:9 letterbox 居中，需先扣掉留边再按缩放比换算。
     */
    public static int[] mapToVideo(float tx, float ty, int viewW, int viewH, int videoW, int videoH) {
        if (viewW <= 0 || viewH <= 0) return new int[]{0, 0};
        float scale = Math.min((float) viewW / videoW, (float) viewH / videoH);
        float dispW = videoW * scale, dispH = videoH * scale;
        float offX = (viewW - dispW) / 2f, offY = (viewH - dispH) / 2f;
        int x = (int) ((tx - offX) / scale);
        int y = (int) ((ty - offY) / scale);
        if (x < 0) x = 0; if (x > videoW - 1) x = videoW - 1;
        if (y < 0) y = 0; if (y > videoH - 1) y = videoH - 1;
        return new int[]{x, y};
    }

    /** 车机→手机：把文本塞进 CarWith 当前聚焦的输入框（PXC C2P_INPUT_TEXT_CHANGE）。不用无障碍，也不用点键盘。 */
    public void sendTextInput(final String text) {
        exec().execute(new Runnable() { @Override public void run() {
            try {
                String esc = text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"");
                byte[] body = ("{\"text\":\"" + esc + "\"}").getBytes("UTF-8");
                // 实测：走 PXC 发 0x104F0，CarWith 直接回 0x80000010（拒绝）还会掐会话，
                // 反而影响投屏。这里不再走 PXC，只留旧 Cmd 通道的记录性尝试。
                sendCmd(CMD_INPUT_TEXT_CHANGE, body);
            } catch (Throwable t) { log("× 文本注入失败 " + t); }
        } });
    }

    /** 车机→手机：输入法动作（6=DONE / 2=GO / 3=SEARCH），相当于按键盘上的「确定/搜索」。 */
    public void sendInputAction(final int actionId) {
        exec().execute(new Runnable() { @Override public void run() {
            try {
                byte[] body = ("{\"actionId\":" + actionId + ",\"keyCode\":0}").getBytes("UTF-8");
                sendCmd(CMD_INPUT_TEXT_ACTION, body);
            } catch (Throwable t) { log("× 输入动作失败 " + t); }
        } });
    }

    private java.util.concurrent.ExecutorService cmdExec;
    private java.util.concurrent.ExecutorService exec() {
        if (cmdExec == null) cmdExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        return cmdExec;
    }

    private synchronized void sendCmd(int type, byte[] payload) throws Exception {
        // 8.66：7240 命令通道还没连上时 cmdOut 是 null，以前这里直接 NPE（日志里
        // 「× 重建编码器失败 … OutputStream.write on null」就是它）。现在只记一次，丢掉。
        if (cmdOut == null) {
            if (cmdNullLogAt == 0 || System.currentTimeMillis() - cmdNullLogAt > 10000) {
                cmdNullLogAt = System.currentTimeMillis();
                log("· 命令通道(7240)还没连上，本次 cmd=0x" + Integer.toHexString(type) + " 丢弃");
            }
            return;
        }
        if (auth.isEncryptionOn()) {
            try { payload = auth.encrypt(payload); }
            catch (Throwable t) { log("× 命令加密失败（按明文发）：" + t); }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int len = payload == null ? 0 : payload.length;
        out.write(new byte[]{(byte) (len >> 8), (byte) len, 0, 0,
                (byte) (type >> 24), (byte) (type >> 16), (byte) (type >> 8), (byte) type});
        if (len > 0) out.write(payload);
        cmdOut.write(out.toByteArray());
        cmdOut.flush();
    }

    /** 把认证层攒下的命令按顺序发出去。 */
    private void flushAuth() {
        Object[] m;
        while ((m = auth.poll()) != null) {
            try { sendCmd((Integer) m[0], (byte[]) m[1]); }
            catch (Throwable t) { log("× 认证命令发送失败：" + t); }
        }
    }

    private void cmdRead() {
        try {
            InputStream in = new BufferedInputStream(cmd.getInputStream(), 32768);
            byte[] head = new byte[8];
            while (running) {
                if (!readFully(in, head, 8)) break;
                int len = ((head[0] & 0xff) << 8) | (head[1] & 0xff);
                int type = ((head[4] & 0xff) << 24) | ((head[5] & 0xff) << 16)
                        | ((head[6] & 0xff) << 8) | (head[7] & 0xff);
                byte[] pl = new byte[len];
                if (len > 0 && !readFully(in, pl, len)) break;
                // 8.91：先让认证层消化（手机信息/证明/资格/加密协商），它要发的东西在这里统一发出
                try {
                    if (auth.handle(type, pl)) { flushAuth(); continue; }
                } catch (Throwable t) { log("× 认证处理异常：" + t); }
                if (type == MD_VERSION_MATCH) {
                    int st = len > 0 ? (pl[len - 1] & 0xff) : -1;
                    log("← 版本匹配 matchStatus=" + st + (st == 1 ? "  √ 通过" : "  × 不匹配"));
                    try { auth.onVersionMatchStatus(st); flushAuth(); } catch (Throwable t) { }
                } else if (type == VIDEO_ENCODER_INIT_DONE) {
                    int[] wh = pbWH(pl);
                    if (wh != null) { vendorW = wh[0]; vendorH = wh[1]; }
                    log("← VIDEO_ENCODER_INIT_DONE " + hex(pl) + "（编码器已就绪"
                            + (wh == null ? "，尺寸没解出来" : "：厂商按 " + wh[0] + "x" + wh[1] + "@" + wh[2] + "fps 出流")
                            + (wh != null && targetW > 0 && (wh[0] != targetW || wh[1] != targetH)
                                ? "，和仪表要的 " + targetW + "x" + targetH + " 不一致 → 走强制缩放" : "")
                            + "）");
                    try { sendCmd(VIDEO_ENCODER_START, new byte[0]); log("→ VIDEO_ENCODER_START"); }
                    catch (Exception e) { log("× START 发送失败 " + e); }
                    // 8.110：START 之后 4 秒还没有一个数据帧，就把"控制帧收到几个"写清楚，
                    // 免得又只看到一句"停在 0 帧"猜不出来。
                    new Thread(new Runnable() { @Override public void run() {
                        try { Thread.sleep(4000); } catch (Throwable ignored) { }
                        if (running && videoFrames == 0)
                            log("· START 后 4 秒仍是 0 数据帧（视频通道控制帧 " + videoCtrl + " 个）——"
                                    + "手机端没有真出流，不是我们读的问题");
                        // 8.117：15:18 那轮仪表连进来、占位帧一直在推，但 CarWith 从头到尾 0 帧。
                        // 我们一直按仪表要的 1024x608 要流，厂商回的却是 832x480：很可能它按这个尺寸
                        // 建不出编码器，就干脆不吐帧。这里按“厂商自己报的尺寸”再要一次（最多 2 次）。
                        for (int i = 1; i <= 2 && running && videoFrames == 0; i++) {
                            try { Thread.sleep(2000); } catch (Throwable ignored) { }
                            if (!running || videoFrames > 0) return;
                            int w = vendorW > 0 ? vendorW : targetW, h = vendorH > 0 ? vendorH : targetH;
                            log("· 6 秒仍 0 数据帧 → 按厂商自报的 " + w + "x" + h + " 再来一次 INIT+START（第 "
                                    + i + "/2 次）；仪表要 " + targetW + "x" + targetH + "，差多少由 GPU 缩放补");
                            try {
                                ByteArrayOutputStream q = new ByteArrayOutputStream();
                                q.write(pbInt(1, w)); q.write(pbInt(2, h)); q.write(pbInt(3, VIDEO_FPS));
                                sendCmd(VIDEO_ENCODER_INIT, q.toByteArray());
                                markSizeRequest(w, h);
                                Thread.sleep(150);
                                sendCmd(VIDEO_ENCODER_START, new byte[0]);
                            } catch (Throwable t) { log("× 重建编码器失败 " + t); }
                        }
                    } }, "fakehu-vid0").start();
                } else if (type == 65574) {
                    // 8.109：CarLife 每次连上 1.2 秒后固定发这一条（44 字节），以前只当未知命令记个长度。
                    // 先原样打出来，确认它到底是不是"车机屏幕/编码参数"，再决定要不要拿它当 INIT 尺寸。
                    log("← CarLife 65574 车机显示参数 len=" + len + "：" + hex(pl));
                } else if (type == MD_FEATURE_CONFIG_REQUEST) {
                    log("← 车机配置请求 65617，回：音频走手机本地");
                    sendFeatureConfig();
                } else {
                    log("← Cmd type=" + type + " len=" + len + (len > 0 && len < 40 ? " " + hex(pl) : ""));
                }
            }
        } catch (Throwable t) { log("Cmd 读结束: " + t); }
    }

    /** 只统计音频通道字节：为 0 说明音频没发给车机（留在手机本地播放） */
    private void mediaRead() {
        try {
            InputStream in = new BufferedInputStream(media.getInputStream(), 65536);
            byte[] head = new byte[12];
            int n = 0;
            log("Media 通道(9240) 已连上，开始等音频包");
            while (running) {
                if (System.currentTimeMillis() - lastMediaLog > 20000) {
                    log("… Media 通道 20 秒汇总：包 " + n + " 个 / " + mediaBytes
                            + " 字节，本机 AudioTrack 播放包 " + audioPackets
                            + "，音频峰值/丢弃包=" + MediaAudio.peakAndReset()
                            + "，导航TTS " + ttsPackets + " 包/" + ttsBytes + "B"
                            + (n == 0 ? "（0 包属正常：AUDIO_MODE=" + AUDIO_MODE + "，PCM 不经这条通道）" : ""));
                    lastMediaLog = System.currentTimeMillis();
                }
                if (!readFully(in, head, 12)) break;
                int len = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16)
                        | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
                int type = ((head[8] & 0xff) << 24) | ((head[9] & 0xff) << 16)
                        | ((head[10] & 0xff) << 8) | (head[11] & 0xff);
                if (len > 1024 * 1024 || len < 0) { log("× Media 长度异常 " + len); break; }
                if (len == 0) { continue; }
                byte[] pl = new byte[len];
                if (!readFully(in, pl, len)) break;
                mediaBytes += len;
                n++;
                if (n <= 3) log("← Media type=" + type + " len=" + len + " 头 " + hex(pl, 24));
                handleAudio(type, pl);
            }
        } catch (Throwable t) { log("Media 读结束: " + t); }
    }

    /**
     * 导航播报通道（9241）。CarLife 把 TTS/导航播报单独发在这条 socket 上，帧格式与 Media 一致：
     * 12 字节头 {len(4 BE) + 4 保留 + type(4 BE)} + 载荷。以前只 connect 不 read，包全堆在 socket 缓冲区里
     * （几十 KB 后对端写阻塞），所以导航一直是哑的；音乐走 9240 反而正常。
     */
    private void ttsRead() {
        try {
            InputStream in = new BufferedInputStream(tts.getInputStream(), 65536);
            byte[] head = new byte[12];
            int n = 0;
            log("TTS 通道(9241) 已连上，开始等导航播报");
            while (running) {
                if (!readFully(in, head, 12)) break;
                int len = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16)
                        | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
                int type = ((head[8] & 0xff) << 24) | ((head[9] & 0xff) << 16)
                        | ((head[10] & 0xff) << 8) | (head[11] & 0xff);
                if (len == 0) {
                    // 8.80：实测 9241 的真正帧序列（20:12:05 那轮）：
                    //   头 000000000000000000040002  type=262146 len=0    ← 控制帧，没有载荷
                    //   头 000000070000000000040001 + 08807d10011810  type=262145 len=7 ← 参数包
                    //       解析：field1=16000(采样率) field2=1(单声道) field3=16(位深)
                    //   头 ...00040003 type=262147 len=2560 ← 导航 PCM（16000Hz/mono/16bit，80ms 一块）
                    // 所以 len=0 就是"空载荷控制帧"，照头往前读就行，绝不能再去 readAvailable 吞后面的字节。
                    if (n < 6) log("← TTS 控制帧 type=" + type + "（len=0，无载荷）");
                    n++;
                    continue;
                }
                if (len < 0 || len > 1024 * 1024) {
                    // 8.77：这条通道的包长字段实测恒为 0（type 固定在 [8..11]），照 12 字节头去读长度永远读不出来。
                    // 改成"有多少读多少"，一边打 hex 一边试着当文本解：导航播报很可能就是把一段文本丢给我们，
                    // 由车机侧念（真车机有自己的 TTS 引擎）。解出文本就用手机 TTS 念出来，先让车上有声音。
                    byte[] buf = readAvailable(in, 2048, 350);
                    if (buf == null || buf.length == 0) {
                        log("× TTS 连接没数据了（len=0 type=" + type + "）");
                        break;
                    }
                    ttsBytes += buf.length;
                    n++;
                    String txt = printable(buf);
                    if (n <= 8 || txt != null) {
                        log("← TTS type=" + type + " 无长度帧 " + buf.length + "B 头 " + hex(buf, 32)
                                + (txt == null ? "" : "  文本=\"" + txt + "\""));
                    }
                    if (txt != null && AUDIO_MODE == 0) speak(txt);
                    else if (txt != null) log("· 本机播模式，播报交给 CarLife 自己念，这里不重复出声");
                    continue;
                }
                byte[] pl = new byte[len];
                if (!readFully(in, pl, len)) break;
                ttsBytes += len;
                n++;
                if (n <= 3) log("← TTS type=" + type + " len=" + len + " 头 " + hex(pl, 24));
                // 8.80：9241 自己的音频类型（不是 Media 那套 1966xx）
                if (type == 262145) {                       // 0x40001 导航音频参数 {rate, ch, bits}
                    int rate = 0, ch = 1, bits = 16;
                    int[] v = new int[3];
                    if (pbRead3(pl, v)) { rate = v[0]; ch = v[1]; bits = v[2]; }
                    if (rate <= 0) rate = 16000;
                    MediaAudio.ensureNav(rate, ch, bits);
                    log("· 导航音频参数 " + rate + "Hz/" + ch + "ch/" + bits + "bit（9241，本机播放）");
                    n++;
                    continue;
                }
                if (type == 262147) {                       // 0x40003 导航 PCM
                    MediaAudio.writeNavPcm(pl);
                    navPackets++;
                    navBytes += pl.length;
                    if (navPackets <= 3) log("▶ 导航音频 PCM " + pl.length + "B 已送本机播放");
                    n++;
                    continue;
                }
                if (type == 262146) {                       // 0x40002 控制帧（带长度版本）
                    if (n < 6) log("· 导航音频控制帧 type=262146 len=" + len);
                    n++;
                    continue;
                }
                int before = audioPackets;
                readingTts = true;
                try { handleAudio(type, pl); } finally { readingTts = false; }
                if (audioPackets > before) ttsPackets++;
                else if (n <= 3) log("· TTS 包 type=" + type + " 未识别（不是 196609/196610~196616），先丢；把日志发我加映射");
            }
        } catch (Throwable t) { log("TTS 读结束: " + t); }
    }

    /** 8.80：读 3 个 protobuf varint 字段（field1/2/3），用于 9241 的音频参数包。 */
    private static boolean pbRead3(byte[] b, int[] out) {
        if (b == null) return false;
        int i = 0, got = 0;
        while (i < b.length && got < 3) {
            int key = b[i++] & 0xff;
            int field = key >>> 3, wire = key & 7;
            if (wire != 0) break;                       // 只处理 varint
            long v = 0; int shift = 0;
            while (i < b.length) {
                int x = b[i++] & 0xff;
                v |= (long) (x & 0x7f) << shift;
                if ((x & 0x80) == 0) break;
                shift += 7;
            }
            if (field >= 1 && field <= 3) { out[field - 1] = (int) v; got++; }
        }
        return got > 0;
    }

    /** 8.77：把当前 socket 里已经到达的字节读出来（最多 max 个，等到 timeout 为止）。 */
    private static byte[] readAvailable(InputStream in, int max, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try {
            while (System.currentTimeMillis() < end && bo.size() < max) {
                int av = in.available();
                if (av > 0) {
                    byte[] t = new byte[Math.min(av, max - bo.size())];
                    int r = in.read(t);
                    if (r <= 0) break;
                    bo.write(t, 0, r);
                } else {
                    if (bo.size() > 0) break;      // 已经读到一段，就先交出去
                    Thread.sleep(20);
                }
            }
        } catch (Throwable ignored) { }
        return bo.size() == 0 ? null : bo.toByteArray();
    }

    /** 8.77：判一段字节是不是"可读文本"（UTF-8）。导航播报词就是这种包。 */
    private static String printable(byte[] b) {
        if (b == null || b.length < 4) return null;
        String s;
        try { s = new String(b, "UTF-8"); } catch (Throwable t) { return null; }
        int good = 0, total = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            total++;
            if ((c >= 0x20 && c < 0x7f) || (c >= 0x4e00 && c <= 0x9fff) || c == '，' || c == '。'
                    || c == '、' || c == '：' || c == '！' || c == '？' || c == '\n' || c == ' ') good++;
        }
        if (total == 0 || good < total * 0.9) return null;
        String t = s.trim();
        if (t.length() < 4) return null;
        return t.length() > 120 ? t.substring(0, 120) : t;
    }

    /** 8.77：手机自己念导航播报（车机侧只拿到文本，真车机也是这么做的）。 */
    private static android.speech.tts.TextToSpeech ttsEngine;
    private static boolean ttsReady;

    private void speak(final String txt) {
        try {
            if (ttsEngine == null) {
                ttsEngine = new android.speech.tts.TextToSpeech(ctx, new android.speech.tts.TextToSpeech.OnInitListener() {
                    @Override public void onInit(int status) {
                        if (status != android.speech.tts.TextToSpeech.SUCCESS) { log("× 手机 TTS 初始化失败 status=" + status); return; }
                        try {
                            ttsEngine.setLanguage(java.util.Locale.CHINA);
                            ttsReady = true;
                            log("· 手机 TTS 就绪，导航播报改由本机念");
                        } catch (Throwable t) { log("× 手机 TTS 设语言失败 " + t); }
                    }
                });
                log("· 收到导航播报文本，正在初始化手机 TTS：\"" + txt + "\"");
                return;   // 初始化是异步的，这一包先不念
            }
            if (!ttsReady) return;
            ttsEngine.speak(txt, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "nav" + System.currentTimeMillis());
            log("▶ 播报：" + txt);
        } catch (Throwable t) { log("× 播报失败 " + t); }
    }

    /** 196609=参数包{CarlifeMusicInit}，196610=音频数据包{12B 包头+PCM} */
    private void handleAudio(int type, byte[] pl) {
        if (type == 196609) {
            int i = 0, sr = 0, chCfg = 0, fmt = 0;
            try {
                while (i < pl.length) {
                    int tag = pl[i++] & 0xff;
                    int field = tag >> 3, wt = tag & 7;
                    if (wt != 0) break;
                    int v = 0, sh = 0, b;
                    do { b = pl[i++] & 0xff; v |= (b & 0x7f) << sh; sh += 7; } while ((b & 0x80) != 0 && i < pl.length);
                    if (field == 1) sr = v; else if (field == 2) chCfg = v; else if (field == 3) fmt = v;
                }
            } catch (Throwable t) { }
            // 2=立体声，1=单声道；16=16bit
            int channels = chCfg == 1 ? 1 : 2;
            int bits = fmt <= 8 ? 8 : 16;
            if (sr >= 8000 && sr <= 192000) {
                MediaAudio.ensure(sr, channels, bits);
                audioInitDone = true;
                log("音频参数：采样率 " + sr + " 声道配置 " + chCfg + " 采样格式 " + fmt);
            }
            return;
        }
        // 实测（5.0，CarLife 8.8.5）：真正在通道上跑的是 196614，不是 196610；
        // 196614 的载荷直接就是 PCM（没有 12 字节头），之前只认 196610 所以一包都没播。
        if (type < 196610 || type > 196616) return;
        if (!audioInitDone) { MediaAudio.ensure(48000, 2, 16); audioInitDone = true; }
        int off = 0;
        // CarLife 的 PCMPackageHead（见 PCMPackageHead.java）固定 12 字节：
        //   [0..3]=数据长度(BE) [4..7]=时间戳(BE) [8..11]=type(BE, 196614)
        // 判定用第 8..11 字节的 type 最稳（长度字段实测常是 0）。
        if (pl.length > 16) {
            int hLen = ((pl[0] & 0xff) << 24) | ((pl[1] & 0xff) << 16) | ((pl[2] & 0xff) << 8) | (pl[3] & 0xff);
            int hType = ((pl[8] & 0xff) << 24) | ((pl[9] & 0xff) << 16) | ((pl[10] & 0xff) << 8) | (pl[11] & 0xff);
            if (hLen == pl.length - 12 || hType == type) off = 12;
        }
        if (pl.length <= off) return;
        if (AUDIO_MODE == 1 && audioPackets < 1) {
            log("· 注意：AUDIO_MODE=1 仍在收通道包 —— 手机端没按配置走，我们照播（双保险）");
        }
        if (audioPackets < 5) {
            double rms = 0; int cnt = 0;
            for (int i = off + 1; i + 1 < pl.length; i += 2) { int v = pl[i]; rms += v * v; cnt++; }
            log("音频包#" + (audioPackets + 1) + " len=" + pl.length + " off=" + off
                    + " 前12B=" + hex(pl, 12) + " RMS=" + (cnt > 0 ? (int) Math.sqrt(rms / cnt) : 0));
        }
        byte[] pcm = new byte[pl.length - off];
        System.arraycopy(pl, off, pcm, 0, pcm.length);
        MediaAudio.writePcm(pcm);
        audioPackets++;
        if (audioPackets == 1 || audioPackets == 30 || audioPackets % 300 == 0) {
            log("… 音频实际输出 → " + MediaAudio.routedNow());
            log("… 本机已播放音频包 " + audioPackets + " 个（type=" + type + "，通道累计 " + mediaBytes + " 字节）");
        }
    }

    private void videoRead(int gen) {
        try {
            InputStream in = new BufferedInputStream(video.getInputStream(), 65536);
            byte[] head = new byte[12];
            // 8.25：默认不再把每一帧写进手机存储。30fps × 35KB ≈ 1MB/s 的持续 IO 会拖住这条读线程，
            // 造成推给仪表的帧忽快忽慢（体感就是延迟和卡顿）。要抓流排查时把 DUMP_H264 改成 true。
            if (DUMP_H264) {
                try { dumpFile = new File(ctx.getExternalFilesDir(null), "fakehu.h264"); dumpOut = new FileOutputStream(dumpFile); } catch (Throwable t) { }
            }
            while (running && gen == videoGen) {
                if (!readFully(in, head, 12)) break;
                int len = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16)
                        | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
                int type = ((head[8] & 0xff) << 24) | ((head[9] & 0xff) << 16)
                        | ((head[10] & 0xff) << 8) | (head[11] & 0xff);
                if (len == 0) {
                    // 8.110：13:29 的 8.109 日志证明这不是"停流"，而是视频通道上的空载荷控制帧：
                    //   头 00000000 6b0faccf 00020001  → len=0，type=0x00020001
                    // 以前一律当"长度异常"直接 break，整条会话被判死、5.5 秒重来一轮，永远 0 帧。
                    // 现在当控制帧跳过，继续等后面的真数据帧。
                    videoCtrl++;
                    if (videoCtrl <= 3) log("· 视频通道控制帧 type=0x" + Integer.toHexString(type)
                            + " len=0（第 " + videoCtrl + " 个，跳过继续读）");
                    continue;
                }
                if (len < 0 || len > 4 * 1024 * 1024) {
                    log("× Video 长度异常 " + len + " 头 " + hex(head) + " type=" + type);
                    break;
                }
                byte[] pl = new byte[len];
                if (!readFully(in, pl, len)) break;
                // 8.91：协商了内容加密后，视频 body 是 AES/ECB/PKCS5 密文
                if (auth.isEncryptionOn()) {
                    byte[] dec = auth.decrypt(pl);
                    if (dec != null && dec.length > 0) pl = dec;
                }
                videoFrames++;
                videoBytes += len;
                lastFrameAt = System.currentTimeMillis();
                if (videoFrames % 300 == 0 && retryCount != 0) retryCount = 0;
                // 8.98：满 300 帧才算流稳，这时候回跳极享
                if (videoFrames == 300 && !stableFired) {
                    stableFired = true;
                    final Runnable cb = onStreamStable;
                    if (cb != null) {
                        new Thread(new Runnable() {
                            @Override public void run() {
                                try { cb.run(); } catch (Throwable t) { log("回跳极享失败：" + t); }
                            }
                        }, "back-to-self2").start();
                    }
                }
                if (videoFrames == 1 && !firstFrameFired) {
                    firstFrameFired = true;
                    final Runnable cb = onFirstFrame;
                    if (cb != null) {
                        new Thread(new Runnable() {
                            @Override public void run() {
                                try { cb.run(); } catch (Throwable t) { log("回跳极享失败：" + t); }
                            }
                        }, "back-to-self").start();
                    }
                }
                try {
                    // 原来每帧都往磁盘写，长时间跑会一直长；加个 120MB 上限，超了就停写（现场留前面这段够分析）
                    if (dumpOut != null) {
                        if (dumpBytes > 120L * 1024 * 1024) dumpOut = null;
                        else { dumpOut.write(pl); dumpBytes += pl.length; }
                    }
                } catch (Throwable t) { }
                // 预览默认一直推（开关由界面上的「预览」按钮控制：关的时候这里 preview 就是 null）
                // 投屏中（车机已在拉帧）时预览降频到 ~5fps：解码器不再和推流抢 CPU，
                // 车机那边的延迟和抖动会小一圈；没投屏时预览照常 30fps。
                if (preview != null) {
                    pvTick++;
                    if (true) {
                        byte[] feed = pl;
                        // 预览中途打开时手上没有参数集，关键帧前缀一份（只对预览有效，不影响推给仪表的原始帧）
                        if (!preview.hasCsd() && rig != null) {
                            byte[] ps = Rig.lastPs();
                            if (ps != null) {
                                feed = new byte[ps.length + pl.length];
                                System.arraycopy(ps, 0, feed, 0, ps.length);
                                System.arraycopy(pl, 0, feed, ps.length, pl.length);
                            }
                        }
                        preview.push(feed);
                    }
                }
                if (rig != null) rig.pushFrame(pl);
                Rig.noteCarFrame(pl);
                // 8.69：不靠预览也把 CarWith 真实出流尺寸摸出来——触控坐标必须按它换算，否则落点整体偏移
                H264Preview.noteSps(pl);
                if (videoFrames <= 3) log("← Video type=" + type + " len=" + len + " 头 " + hex(pl, 16));
                if (videoFrames % 300 == 0) log("… 已收 " + videoFrames + " 帧 / " + videoBytes + " 字节");
            }
        } catch (Throwable t) { readError = "异常 " + t; }
        if (running && gen == videoGen) {
            log("× 视频流断开：" + (readError.isEmpty() ? "未知原因" : readError) + "，停在 " + videoFrames + " 帧");
            final String why = readError.isEmpty() ? "视频流结束" : readError;
            new Thread(new Runnable() { @Override public void run() { restartLink("视频读线程退出（" + why + "）"); } }, "fakehu-relink-trigger").start();
        }
    }

    private boolean readFully(InputStream in, byte[] b, int n) {
        int off = 0;
        try {
            while (off < n) {
                int r = in.read(b, off, n - off);
                if (r < 0) { readError = "对端关闭(EOF)"; return false; }
                off += r;
            }
            return true;
        } catch (Exception e) {
            readError = e.getClass().getSimpleName() + (e.getMessage() != null ? ":" + e.getMessage() : "");
            return false;
        }
    }

    /** 8.94：视频流断了（EOF/异常/卡住不动）→ 关掉全部 socket，重走一遍握手。 */
    private synchronized boolean restartLink(String reason) {
        if (reconnecting || !running) return false;
        reconnecting = true;
        log("== 重连：" + reason + "（已收 " + videoFrames + " 帧，最后报错 " + (readError.isEmpty() ? "无" : readError) + "）");
        try {
            videoGen++;                       // 让旧的读线程自然退出
            try { if (cmdOut != null) cmdOut.close(); } catch (Throwable ignored) { }
            try { if (touchOut != null) touchOut.close(); } catch (Throwable ignored) { }
            synchronized (socks) {
                for (Socket s : socks) { try { s.close(); } catch (Throwable ignored) { } }
                socks.clear();
            }
            cmd = null; video = null; media = null; tts = null; touch = null;
            cmdOut = null; touchOut = null; touchSocket = null;
            lastFrameAt = 0; readError = "";
            try { if (auth != null) auth.reset(); } catch (Throwable ignored) { }
            Thread.sleep(1500);
            if (!running) { reconnecting = false; return false; }
            new Thread(new Runnable() { @Override public void run() { loop(); } }, "fakehu-relink").start();
        } catch (Throwable t) {
            log("× 重连异常：" + t);
        }
        reconnecting = false;
        return true;
    }

    /** 8.94：12 秒没有新帧就算断流（CarLife 正常 20~30fps，12 秒是 300 帧的量级）。 */
    private void watchdog() {
        while (running) {
            try { Thread.sleep(2000); } catch (Throwable t) { return; }
            if (!running || reconnecting) continue;
            long t0 = lastFrameAt;
            if (t0 == 0) continue;                       // 还没出过帧，交给正常的连接重试
            long idle = System.currentTimeMillis() - t0;
            if (idle > 12000) {
                log("⚠ 已 " + (idle / 1000) + " 秒没有新帧（停在 " + videoFrames + " 帧）");
                if (restartLink((idle / 1000) + " 秒无新帧")) return;
            }
        }
    }

    public void stop() {
        running = false;
        touchOut = null;
        synchronized (socks) {
            for (Socket s : socks) { try { s.close(); } catch (Exception e) { } }
            socks.clear();
        }
        if (touchExec != null) { touchExec.shutdownNow(); touchExec = null; touchOut = null; }
        try { if (dumpOut != null) dumpOut.close(); } catch (Exception e) { }
        MediaAudio.release();
        log("诱骗结束（" + sourceName(SOURCE) + "），共收 " + videoFrames + " 帧 / " + videoBytes + " 字节"
                + (dumpFile != null ? "，落盘 " + dumpFile.getAbsolutePath() : ""));
    }

    // ---- protobuf / hex 小工具 ----
    /**
     * 车机特性配置。AUDIO_TRANSMISSION_MODE 的语义在 CarLife 里已经反编译确认
     * （com.baidu.carlife.core.audio.AudioUtil.isUSingBTForAudio()）：
     *   0 = 通道模式：CarLife 把 PCM 塞进 Media 通道推给车机，手机自己静音；
     *   1 = 本地/蓝牙模式：MediaChannelSend.writeAudioData() 直接 return -1 不发送，
     *       音乐、导航 TTS、VR 音频全部留在手机本地播（NaviAudioManager/VRAudioManager
     *       在 isUSingBTForAudio() 为真时同样跳过通道）。这就是我们要的“音频留本机”。
     * 4.8 起改成 1。日志里之前一条音频包都没收到，就是因为一直是 0 却没人往通道里发。
     */
    public void resendFeatureConfig() { sendFeatureConfig(); }

    private void sendFeatureConfig() {
        try {
            byte[] item = concat(pbStr(1, KEY_AUDIO_TRANSMISSION_MODE), pbInt(2, AUDIO_MODE));
            // 列表结构：1=cnt，2=repeated CarlifeFeatureConfig
            byte[] list = concat(pbInt(1, 1), pbStr(2, item));
            sendCmd(HU_FEATURE_CONFIG_RESPONSE, list);
            log("→ HU_FEATURE_CONFIG_RESPONSE AUDIO_TRANSMISSION_MODE=" + AUDIO_MODE
                    + (AUDIO_MODE == 0
                        ? "（走通道 → 本机 AudioTrack → 手机扬声器/有线/蓝牙耳机；导航走 9241 文本在本机念）"
                        : "（交给车机：实测 CarWith 既不发送也不本机播，音乐导航全哑）"));
        } catch (Throwable t) { log("× 配置发送失败 " + t); }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    /** 8.85：报统计/渠道信息，把 channel 声明成"后装市场"，通过 CarLife 的车机授权校验。 */
    private void sendStatisticInfo() {
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(pbStr(1, HU_CUID));
            b.write(pbStr(2, HU_SDK_VERSION));
            b.write(pbInt(3, HU_SDK_VERSION_CODE));
            b.write(pbStr(4, HU_CHANNEL_AFTERMARKET));
            sendCmd(MSG_CMD_STATISTIC_INFO, b.toByteArray());
            log("→ STATISTIC_INFO 渠道号 " + HU_CHANNEL_AFTERMARKET + "（后装）SDK "
                    + HU_SDK_VERSION + "/" + HU_SDK_VERSION_CODE + " cuid " + HU_CUID);
        } catch (Throwable t) { log("× STATISTIC_INFO 发送失败 " + t); }
    }

    private static byte[] pbStr(int field, String v) {
        try { return pbStr(field, v.getBytes("UTF-8")); } catch (Exception e) { return new byte[0]; }
    }

    private static byte[] pbStr(int field, byte[] v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(((field << 3) | 2) & 0xff);
        writeVarint(o, v.length);
        o.write(v, 0, v.length);
        return o.toByteArray();
    }

    private static byte[] pbInt(int field, int value) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(((field << 3) | 0) & 0xff);
        writeVarint(o, value);
        return o.toByteArray();
    }

    private static void writeVarint(ByteArrayOutputStream o, int v) {
        while (true) {
            int b = v & 0x7f;
            v >>>= 7;
            if (v != 0) o.write(b | 0x80); else { o.write(b); return; }
        }
    }

    private static String hex(byte[] b) { return hex(b, b.length); }

    private static String hex(byte[] b, int max) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(max, b.length);
        for (int i = 0; i < n; i++) sb.append(String.format("%02x", b[i]));
        return sb.toString();
    }
}
