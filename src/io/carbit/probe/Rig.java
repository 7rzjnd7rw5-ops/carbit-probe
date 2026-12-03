package io.carbit.probe;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 把 CarWith 那一路 H264 投给无极 DS625X 真仪表。
 *
 * 协议来源：CarWith 内置的 net.easyconn.carman 实现（MediaProjectService +
 * MediaProjectServerCtrlExecuteThread + TestMediaProjectService 这个“车机侧”参考客户端）。
 *
 * 角色：手机是 RV 服务端，仪表连进来。
 *   控制口 10711：8 字节小端头 cmdType(2)+cmdLen(2)+token(4)，其余全按小端。
 *     ＜- 16 REQ_RV_CONFIG_CAPTURE（32B：w,h short；fps int；encoder int；...；displayId）
 *     -＞ 17 RLY_RV_CONFIG_CAPTURE（int encoder + short w + short h，尺寸按 16 对齐）
 *     ＜- 48 REQ_GET_VERSION  -＞ 49 RLY_GET_VERSION（int 5002 + int 1）
 *     ＜- 64 REQ_HEARTBEAT    -＞ 65 RLY_HEARTBEAT（空体）
 *     ＜- 112 REQ_RV_DATA_START -＞ 113 RLY_RV_DATA_START（空体），此后开始供帧
 *   数据口 10710：仪表**拉**模式。
 *     ＜- 114 REQ_RV_DATA_NEXT（1 字节 displayId）
 *     -＞ int（小端，帧长）+ 该帧 Annex-B 数据；没有新帧时回长度 0，让仪表继续拉。
 */
public final class Rig {
    public static final int RV_CTRL_PORT = 10711;
    public static final int RV_DATA_PORT = 10710;
    /** 仪表反连进来的 PXC 主控口（CarWith: PXCService ServerSocket(10922)） */
    public static final int PXC_REVERSE_PORT = 10922;

    private static final short REQ_RV_CONFIG_CAPTURE = 16;
    private static final short RLY_RV_CONFIG_CAPTURE = 17;
    private static final short REQ_SCREEN_EVENT = 32;
    private static final short REQ_GET_VERSION = 48;
    private static final short RLY_GET_VERSION = 49;
    private static final short REQ_HEARTBEAT = 64;
    private static final short RLY_HEARTBEAT = 65;
    private static final short REQ_EXTEND = 96;
    private static final short REQ_RV_DATA_START = 112;
    private static final short RLY_RV_DATA_START = 113;
    private static final short REQ_RV_DATA_NEXT = 114;
    private static final short REQ_EXECUTE_SHELL = 272;
    private static final short RLY_UN_SUPPORT = 32514;

    private final ArrayBlockingQueue<byte[]> frames = new ArrayBlockingQueue<byte[]>(8);

    private ServerSocket ctrlSs, dataSs, pxcRvsSs;
    private volatile Socket pxcRvsSock;
    /** 10922 上当前所有活着的会话，dropRound 要一次全掐掉（一条会话卡住时 pxcRvsSock 会指空）。 */
    private final java.util.List<Socket> rvsSocks =
            java.util.Collections.synchronizedList(new java.util.ArrayList<Socket>());

    /** 一次上车多跑几轮用的实验变体（0..VARIANT_COUNT-1），由界面按钮切换。 */
    public static volatile int variant = 0;
    /** 打开后每轮换下一个变体（不主动断开，等仪表自己重连）。 */
    // 10920 推流（RV 投屏）状态
    private static volatile H264Encoder rvEnc;
    private static volatile boolean rvArmed;

    /** 仪表已开流（供 FakeHu 决定是否暂停本地预览解码）。 */
    public static boolean rvArmedFlag() { return rvArmed; }
    private static int rvW = 1024, rvH = 608, rvBitrate = 4194304;
    private static int rvFrame, rvSent, rvNull, rvReqCount;

    /** 8.122：主界面标题旁边那一行"车机请求的分辨率/码率"，进车机对照调的时候直接看它。 */
    public static String dashSpecText() {
        String br = String.format(java.util.Locale.US, "%.1f", rvBitrate / 1000000f);
        return "车机 " + (FakeHu.dashDeclared ? "" : "默认 ") + FakeHu.targetW + "x" + FakeHu.targetH
                + " · " + br + "M";
    }

    /** 8.122：点胶囊时复制到剪贴板的完整一行，把"仪表要的 / 我们实际出的 / 走哪条路"都写清楚。 */
    public static String dashSpecDetail() {
        int sw = H264Preview.videoW(0), sh = H264Preview.videoH(0);
        return "仪表请求 " + FakeHu.targetW + "x" + FakeHu.targetH
                + (FakeHu.dashDeclared ? "（仪表已声明）" : "（仪表还没声明，这是我们的默认值）")
                + " · 码率 " + String.format(java.util.Locale.US, "%.2f", rvBitrate / 1000000f) + "Mbps"
                + " · 我们实际出流 " + sw + "x" + sh
                + " · 推流方式 " + (txMode ? "转码" : "透传");
    }
    private static long rvBytes;

    // CarWith 来的真帧：直接转给仪表（不再自己编码）
    private static volatile CarDecoder carDec;   // 保留字段占位，已不使用
    private static volatile byte[] rvCarFrame;
    private static volatile long rvCarMs;
    /** 待推队列：仪表按 0x0072 一帧一帧拉。8.33 起容量 90（约 3 秒），够吃掉仪表几百毫秒的停顿；
     *  20 帧只有 0.67 秒，18:11 那次就是被 715ms 的停拉顶爆，然后一路恶性循环。 */
    /** 8.50：6 格（≈200ms）撑不住仪表那种"停拉 230ms 再连珠炮补帧"的节奏——
     *  16:21 那轮就是队列贴顶、一次被打掉 57 帧。放到 15 格（≈500ms），
     *  稳态队列照样回 0，只有仪表顿挫时才临时吃缓冲。 */
    private static final ArrayBlockingQueue<byte[]> rvQ = new ArrayBlockingQueue<byte[]>(90);   // 8.55：回到 8.42 的 90 格
    /** 队列峰值：仪表拉得比 CarWith 出得慢时，这个数就是"凭空多出来的延迟帧数" */
    private static volatile int rvQPeak = 0;
    /** 8.56：缓冲深度可调。只影响"能扛多长的顿挫"，越深越稳、延迟越大。 */
    public static volatile int rvDepth = 15;
    /** 8.57：自动深度——平时压到 10 帧（≈330ms），仪表一停顿就按停顿长度临时加垫，5 秒没再停就慢慢收回。 */
    public static volatile boolean rvDepthAuto = true;
    private static volatile int rvDepthAutoV = 10;
    /** 8.157：仪表批拉节奏的停顿上限。≤这个值算"正常批拉"，不据此加深缓冲。 */
    private static final long RV_STALL_NORMAL_MS = 800;
    private static volatile long rvStallMaxMs = 0;

    /** 当前生效的缓冲深度（自动模式返回自适应值）。 */
    static int depthNow() { return rvDepthAuto ? rvDepthAutoV : rvDepth; }
    /** 最近一个完整关键帧：仪表拉取时队列恰好空掉，就把这个 IDR 再发一次，避免"什么都不发→仪表停在 logo" */
    private static volatile byte[] rvLastKey;
    /** 预编好的黑场关键帧：仪表一问就回它，保证 10920 会话不被判超时 */
    private static volatile byte[] rvIdle;
    private static int rvIdleSent;
    private static long rvLastKeyAt;
    /** 上次真正回帧的时刻：用来判断"空队列"是真的断流，还是只是仪表拉得快。 */
    private static volatile long rvLastReplyMs;
    private static volatile long rvPulls;
    private static long rvRateAt;
    /** 8.48：照官方 repeat-previous-frame-after=100000µs → 没新帧最多等 100ms 就重复上一帧（10fps 地板）。 */
    static final long RV_REPEAT_AFTER_MS = 20L;   // 8.55：8.48 的 100ms 地板是回帧率掉到 26 的元凶，退回 20ms
    private static long rvWaitMsSum, rvWaitN, rvFreshReplies, rvPaceAt, rvStartAt;
    /** 8.49：为压延迟主动修剪掉的旧帧数（不等于"推得跟不上"的丢弃）。 */
    private static int rvTrim;
    /** 8.158：转码模式下"整段丢到最近关键帧"累计丢掉的帧数。 */
    private static int rvGopDrop;
    private static int rvDropped, rvKey, rvGaps, rvKeyDropped;   // 丢弃帧数 / 关键帧数 / 断流重同步次数 / 被丢掉的关键帧数
    /** 8.50：仪表已经不要帧了（TCP 还挂着）那段时间里 CarWith 继续灌、被入队丢掉的帧。
     *  这些不该算进"推得跟不上"，否则每次断连结算都会虚高（16:15 那轮虚报了 160 帧）。 */
    private static int rvDroppedIdle;
    /** 8.50：最后一次收到 10921 心跳(0x0040)的时刻，用于判断"心跳和拉帧是不是一起停的"。 */
    private static volatile long rvLastHbMs;
    private static long rvLastKeyMs, rvLastSize, rvStaticRun;
    private static volatile byte[] rvSpsPps;
    private static int rvCarCount, rvCarUsed;
    /** 8.100：最后一次收到 CarWith 真实帧的时刻（判断"是我方卡了还是仪表撒手了"）。 */
    private static volatile long rvLastCarMs;

    /** 8.34：熄屏观测。只读计数，不动任何状态。 */
    public static String statsLine() {
        ArrayBlockingQueue<byte[]> q = rvQ;
        int qs = q == null ? -1 : q.size();
        return "仪表 队列 " + qs + "｜已推 " + rvSent + "｜拉帧 " + rvReqCount
                + "｜CarWith 原帧 " + rvCarCount + "｜丢 " + rvDropped
                + (rvGaps > 0 ? "｜重同步 " + rvGaps : "");
    }

    /** FakeHu 每收到一帧 CarWith 画面就登记一次（顺带记住 SPS/PPS）。 */
    /** 开流时通知外壳完全释放本地预览解码器（投屏期间不跑任何 MediaCodec）。 */
    public static volatile Runnable onArmed;
    /** 真帧断流时是否用测试画布兜底：会让编码器再起一路 codec，默认关闭。 */
    public static volatile boolean allowTestCanvas = false;
    private static volatile Net.Log slog;
    static Net.Log logSink() { return slog; }
    private static long lastBeatMs;
    private static void beat() {
        long now = System.currentTimeMillis();
        if (now - lastBeatMs < 1000) return;
        lastBeatMs = now;
        Net.Log lg = slog;
        if (lg == null) return;
        lg.line("▣ 阶段 CarWith帧=" + rvCarCount + " 推给仪表=" + rvSent
                + " rvArmed=" + rvArmed + " 预览降频=" + (rvArmed ? "是" : "否")
                + " 线程=" + Thread.currentThread().getName());
    }

    private static int spsLogged;
    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(b.length, 96);
        for (int i = 0; i < n; i++) sb.append(String.format("%02x", b[i] & 0xff));
        return sb.toString() + (b.length > n ? "…(" + b.length + "B)" : "");
    }

    private static long rvLastPullMs;
    private static byte[] rvLastOut;      // 上一次真正写给仪表的完整负载（含补的 SPS），空队列时原样重发保活

    static void noteCarFrame(byte[] p) {
        if (!rvArmed) FakeHu.previewAlt = Boolean.FALSE;
        if (p == null || p.length < 5) return;
        boolean key = isKeyFrame(p);
        if (hasSps(p)) {
            byte[] ps = extractPs(p);
            if (ps != null) {
                rvSpsPps = ps;
                if (spsLogged < 3) { spsLogged++; Net.Log lg = slog; if (lg != null) lg.line("   SPS原始: " + hex(ps)); }
            }
        }
        rvCarFrame = p;
        rvCarMs = System.currentTimeMillis();
        int srcW = H264Preview.videoW(0), srcH = H264Preview.videoH(0);
        int dw = FakeHu.targetW, dh = FakeHu.targetH;   // 仪表在 RV_CONFIG_CAPTURE 里要的尺寸
        boolean sizeKnown = srcW > 0 && srcH > 0;
        boolean sizeMismatch = sizeKnown && dw > 0 && dh > 0 && (srcW != dw || srcH != dh);
        // 8.102：先请求、再判定。CarWith 收到 VIDEO_ENCODER_INIT 之后要重建编码器才会换尺寸，
        // 判据必须等"这个尺寸真的请求过、且等够了窗口"，否则第一帧就判"不符"，白起一次转码。
        long sinceReq = FakeHu.msSinceSizeRequest();
        boolean reqSettled = FakeHu.dashDeclared && sinceReq >= REQ_GRACE_MS
                && FakeHu.sizeReqW == dw && FakeHu.sizeReqH == dh;
        if (FakeHu.dashDeclared && !sizeKnown && sizeUnknownLogged < 1) {
            sizeUnknownLogged++;
            if (slog != null) slog.line("· CarWith 流里没解析出源尺寸（SPS 未出），尺寸核对暂时用不了；"
                    + "仪表要 " + dw + "x" + dh + "，只能按直传先跑");
        }
        if (sizeMismatch && FakeHu.dashDeclared && !reqSettled && !txWaitLogged) {
            txWaitLogged = true;
            if (slog != null) slog.line("· 已向 CarWith 请求 " + dw + "x" + dh + "，先等它切（最多 "
                    + (REQ_GRACE_MS / 1000f) + " 秒）再核对尺寸，期间不切转码");
        }
        // 8.72：透传直送 CarWith 原始流。如果源尺寸和仪表要的不一致（1024x576 → 800x480），
        // 仪表解码器按 800x480 分帧缓冲去解 1024x576 的码流，就是 17:18 那份 RR500S 日志里的"花屏"。
        // 遇到这种情况自动改用转码，把画面缩到仪表要的尺寸，不再硬直传。
        // 8.74：只有仪表真的声明过尺寸（RV_CONFIG_CAPTURE）才判定"尺寸不符"。没声明时
        // targetW/H 只是我们的默认 1024x608，拿它当标准会把 1024x576 误判成不符，
        // 17:51 那份日志就是这样白起了一次转码（而且转码 4 秒编出 0 帧）。
        // 8.115：厂商（CarWith）要是后来真按仪表尺寸出流了，把转码关掉回点对点透传 ——
        // 少一次解码+重编，画质也是原样，功耗低一截。这是“能点对点就透传”的反向兑现。
        if (txMode && sizeKnown && !sizeMismatch && !brForceTx) {
            txMode = false;
            Transcode.stop();
            if (slog != null) slog.line("· 厂商已按 " + dw + "x" + dh + " 出流 → 关掉转码，回到点对点透传");
        }
        if (!txMode && sizeMismatch && reqSettled && txAutoTry < TX_MAX_TRY) {
            txAutoTry++;
            if (slog != null) slog.line("· 请求过 " + dw + "x" + dh + "，等了 "
                    + (sinceReq / 1000f) + " 秒 CarWith 仍出 " + srcW + "x" + srcH
                    + "（第 " + txAutoTry + "/" + TX_MAX_TRY + " 次）→ 转码（直传会花屏）");
            // 8.115：先不谈技术手段，尽可能再从厂商那边要一次仪表尺寸。
            // 它要真听了（源变成 800x480），下一帧就会被上面那条判回透传，转码白起也不要紧。
            if (!vendorReReq) {
                vendorReReq = true;
                FakeHu fh = FakeHu.active();
                if (fh != null) fh.requestVideoSize(dw, dh);
            }
            Transcode.setCsd(rvSpsPps);
            Transcode.setSrcSize(srcW, srcH);
            if (Transcode.start(dw, dh, rvBitrate > 0 ? rvBitrate : 4194304, slog)) {
                txMode = true;
            } else if (slog != null) {
                slog.line("× 转码没起来，本轮只能把 " + srcW + "x" + srcH + " 直传给 " + dw + "x" + dh
                        + " 的仪表 —— 画面可能花屏/错位");
            }
        }
        if (txMode) {
            // 8.72：编码器固定按"仪表要的尺寸"建，解码器带 csd（真实出流尺寸），由解码器缩到 Surface。
            // 8.70 是把编解码器对齐到源尺寸（1024x576），结果送给 800x480 的仪表还是错尺寸。
            if (dw > 0 && dh > 0 && Transcode.isOn()
                    && (Transcode.curW() != dw || Transcode.curH() != dh)) {
                Transcode.setCsd(rvSpsPps);
                Transcode.setSrcSize(srcW, srcH);
                Transcode.restartForSize(dw, dh, rvBitrate > 0 ? rvBitrate : 4194304, slog);
            }
            // 转码模式：源帧交给解码器，出来的新帧由 onTxFrame 回灌队列。
            // feed 返回 false（通路没起来/中途炸了）就落回下面的透传。
            if (Transcode.feed(p)) { beat(); return; }
            // 8.102：通路已经炸了，把 txMode 一起关掉，别每帧白试一次 feed 再混尺寸发出去
            if (!Transcode.isOn()) {
                txMode = false;
                if (slog != null) slog.line("× 转码通路已断，回落直传（" + srcW + "x" + srcH + " → 仪表 "
                        + dw + "x" + dh + "），尺寸不再匹配，画面可能花屏");
            }
        }
        rvCarCount++;
        rvLastCarMs = rvCarMs;
        // 8.114：尺寸不符（源≠仪表）却因为转码反复起不来只能直传 —— 直传必花屏，宁可不推，
        // 让 10920 去重复上一帧（画面静止但不花），等下一轮转码重试。
        if (sizeMismatch && reqSettled && !txMode) {
            if (!txNoPushLogged) {
                txNoPushLogged = true;
                if (slog != null) slog.line("× 尺寸不符（" + srcW + "x" + srcH + " → 仪表 " + dw + "x" + dh
                        + "）且转码没起来：不再直传错尺寸（必花屏），先保持上一帧");
            }
            beat();
            return;
        }
        if (key) { rvKey++; rvLastKeyMs = rvCarMs; rvLastKey = p; rvLastKeyAt = rvCarMs; }
        enqueue(p, key);
        beat();
        // 注意：这里曾经再起一路 MediaCodec（CarDecoder 1280x480）去解码 CarWith 帧，
        // 而 CarWith 现在按仪表要求出的是 1024x608，尺寸对不上，MediaCodec 直接在 native 里崩，
        // 表现为"投出去第 1 帧后闪退且没有 Java 栈"。真帧直传不需要解码，已彻底移除。
    }

    /** 从一整帧里只抽出 SPS(7)/PPS(8) 两个 NAL（带起始码）。
     *  以前把整帧（SPS+PPS+IDR）都存成"参数集"，关键帧前又整段补一次 —— 等于把旧 IDR 也塞进去，
     *  仪表解码器收到两个 IDR 容易直接停摆。 */
    private static byte[] extractPs(byte[] p) {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        int n = p.length, i = 0;
        while (i + 3 < n) {
            int sc = startCodeLenAt(p, i);
            if (sc == 0) { i++; continue; }
            int t = p[i + sc] & 0x1f;
            int end = n;
            for (int j = i + sc + 1; j + 2 < n; j++) if (startCodeLenAt(p, j) > 0) { end = j; break; }
            if (t == 7 || t == 8) {
                for (int j = i; j < end; j++) bo.write(p[j]);
            }
            i = end;
        }
        return bo.size() > 0 ? bo.toByteArray() : null;
    }

    /** 最近一次从 CarWith 流里抽到的 SPS/PPS（中途开预览时用它补 csd，否则解码器永远配置不起来 → 黑屏） */
    public static byte[] lastPs() { return rvSpsPps; }

    /** 最近一帧关键帧（不带参数集）：中途开预览时先喂它，第一眼就是清晰画面，不会先糊几秒 */
    public static byte[] lastKey() { return rvLastKey; }

    private static int startCodeLenAt(byte[] b, int i) {
        if (i + 3 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) return 3;
        if (i + 4 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) return 4;
        return 0;
    }

    /** 8.53：推流模式。false=透传（CarWith 编好的帧原样转发，默认），true=转码（解到 Surface 再重编）。 */
    public static volatile boolean txMode = false;
    /** 8.102：本轮自动切转码的次数（8.114：上限提到 5 次，别一次 GL 起不来就整场只能花屏直传）。 */
    private static volatile int txAutoTry = 0;
    private static final int TX_MAX_TRY = 5;
    /** 8.102：向 CarWith 请求新尺寸后，给它切编码器的时间窗；窗内到达的帧不参与"尺寸不符"判定。 */
    private static final long REQ_GRACE_MS = 2500;
    private static int sizeUnknownLogged;
    private static boolean txWaitLogged;
    /** 8.114：尺寸不符又起不了转码时，宁可停帧也不直传错尺寸（直传必花），这条只打一次。 */
    private static boolean txNoPushLogged;
    /** 8.115：尺寸不符时是否已经补要过厂商尺寸（只补一次，别把厂商那边刷保守）。 */
    private static boolean vendorReReq;
    /** 8.121：码率自动挡。透传时码率由 CarWith 定，我们改不了，只能量；量出来明显不够就主动转码自己编。 */
    private static long rvBytesAt, rvBrAt, brLowMs;
    private static int brAutoTried, brLastKbps;
    /** 8.121：为了让码率上去才起的转码，尺寸即使点对点也不许被"回透传"那条判据关掉。 */
    private static volatile boolean brForceTx;
    private static long rvTxFrames;

    /** 转码通路出来的帧回灌到同一条待取队列，仪表那边完全感知不到模式差别。 */
    static void onTxFrame(byte[] p, boolean key) {
        if (p == null || p.length == 0) return;
        rvTxFrames++;
        rvCarCount++;
        rvLastCarMs = System.currentTimeMillis();
        if (key) { rvKey++; rvLastKeyMs = System.currentTimeMillis(); }
        enqueue(p, key);
        beat();
    }

    /** 关键帧（IDR/SPS）判定，只扫前 200 字节，够用且便宜。 */
    private static boolean isKeyFrame(byte[] p) {
        int n = Math.min(p.length, 300);
        for (int i = 0; i + 4 < n; i++) {
            if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1) {
                int t = p[i + 3] & 0x1f;
                if (t == 5 || t == 7) return true;
                i += 2;
            } else if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 0 && p[i + 3] == 1 && i + 4 < n) {
                int t = p[i + 4] & 0x1f;
                if (t == 5 || t == 7) return true;
                i += 3;
            }
        }
        return false;
    }

    /**
     * 队列管理：仪表拉得慢时，绝不能从 GOP 中间抽帧（P 帧引用断了就是花屏）。
     * 满了就整段丢掉，等下一个关键帧重新开始，并在日志里记一次。
     */
    static void enqueue(byte[] p, boolean key) {
        // 8.38：仪表还没来拉帧之前（重连后要等 12~19 秒它才连入），CarWith 照样 10fps 往里灌，
        // 队列 90 格几秒就满，接着就是每轮记 400+ 帧"滑出"。这段空窗只留最新一个关键帧。
        if (rvSent == 0 && rvPulls == 0) {
            rvQ.clear();
            if (key) rvQ.offer(p);
            return;
        }
        if (rvGaps > 0) {                 // 正在等关键帧：非关键帧一律丢
            if (!key) { rvDropped++; return; }
            rvGaps = 0;
            rvQ.clear();
            rvQ.offer(p);
            rvQPeak = Math.max(rvQPeak, rvQ.size());
            Net.Log lg = slog;
            if (lg != null) lg.line("   → 已对齐到新的关键帧，重新开始连续推流");
            return;
        }
        rvQPeak = Math.max(rvQPeak, rvQ.size());
        // 8.50：仪表已经撒手（1.5 秒没来要帧）之后 CarWith 还在灌，这时候丢的帧跟"推不推得动"无关，
        // 单独记账，不再污染"推得跟不上"这个指标。
        boolean idleDrop = (rvLastPullMs == 0 || System.currentTimeMillis() - rvLastPullMs > 1500);
        if (rvQ.size() >= depthNow() || !rvQ.offer(p)) {
            // 8.46：队列满时只丢 P 帧，绝不丢关键帧（I/SPS）。
            // 以前是"按最旧滑出"，把 IDR 一起扔掉 —— 仪表解码器一断参考链就停在最后一帧，
            // 表现为每 80 秒左右"仪表静默 5 秒 → 全量重连"（11-30 13:29/13:31/13:32/13:34 四轮）。
            // 现在从队头找第一个 P 帧扔掉，IDR 原地保留；坏掉的只是 GOP 中间某几帧，
            // 最多花屏到下个 IDR（约 2 秒）就自己恢复，不会再整段断流。
            boolean droppedP = false;
            java.util.Iterator<byte[]> it = rvQ.iterator();
            int scan = 0;
            while (it.hasNext() && scan < 16) {
                byte[] cand = it.next();
                scan++;
                if (!isKeyFrame(cand)) {
                    try { it.remove(); } catch (Throwable ignored) { }
                    if (idleDrop) rvDroppedIdle++; else rvDropped++;
                    droppedP = true;
                    break;
                }
            }
            if (!droppedP) {
                // 极端情况：队里全是关键帧，退化成丢最旧一帧，并记账
                byte[] oldest = rvQ.poll();
                if (oldest != null) { if (idleDrop) rvDroppedIdle++; else { rvDropped++; rvKeyDropped++; } }
            }
            if (rvQ.size() >= depthNow() || !rvQ.offer(p)) { if (idleDrop) rvDroppedIdle++; else rvDropped++; }
            if (rvDropped > 0 && (rvDropped == 1 || rvDropped % 300 == 0)) {
                Net.Log lg = slog;
                if (lg != null) lg.line("   × 推得跟不上：按最旧 P 帧滑出（保护关键帧，累计丢 " + rvDropped
                        + " 帧，其中被迫丢关键帧 " + rvKeyDropped + " 次）");
            }
        }
        // 等关键帧超时检测：CarWith 可能只在开局发一次 IDR，之后全是 P 帧
        if (rvGaps > 0 && rvGaps % 60 == 1) {
            Net.Log lg = slog;
            if (lg != null) lg.line("   ！丢了整段后已经 " + rvGaps + " 帧没等到关键帧 —— CarWith 大概只在开局发过一次 IDR，需要它重发");
        }
        // 画面静止检测：很久没有关键帧且每帧大小几乎一样 → CarWith 那边大概停在 logo 页
        if (rvCarCount > 60 && rvStaticRun == 0 && System.currentTimeMillis() - rvLastKeyMs > 5000) {
            rvStaticRun = 1;
            Net.Log lg = slog;
            if (lg != null) lg.line("   ！5 秒内没有关键帧、画面尺寸几乎不变 —— CarWith 可能停在 logo/CarLife 页，没在投真实界面");
        }
        if (key) rvStaticRun = 0;
    }

    private static boolean hasSps(byte[] p) {
        for (int i = 0; i + 4 < p.length && i < 200; i++) {
            if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1 && p[i + 3] == 0x67) return true;
            if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 0 && p[i + 3] == 1 && i + 4 < p.length && p[i + 4] == 0x67) return true;
        }
        return false;
    }

    /** 只为"别空回"预编一张 1024x608 的纯黑关键帧，编一次缓存，之后只重复发送。 */
    private synchronized byte[] buildIdle() {
        byte[] cur = rvIdle;
        if (cur != null) return cur;
        try {
            if (allowTestCanvas) {
                H264Encoder enc = new H264Encoder(rvW, rvH, rvBitrate, 5);
                android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(rvW, rvH, android.graphics.Bitmap.Config.ARGB_8888);
                drawWaiting(bmp);
                byte[] b = enc.encode(bmp);
                enc.release();
                if (b != null && b.length > 0) {
                    rvIdle = b;
                    if (log != null) log.line("   [10920] 「投屏准备中」占位帧已就绪 " + b.length + "B（" + rvW + "x" + rvH + "）");
                    return b;
                }
            }
        } catch (Throwable t) {
            if (log != null) log.line("   [10920] 占位帧生成失败 " + t);
        }
        return null;
    }

    /** 断流时给仪表看的占位画面：深底 + "投屏准备中…" + 转圈 + 小字说明，替代纯黑，让人一眼看出会话是活的。 */
    private static void drawWaiting(android.graphics.Bitmap bmp) {
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        int w = bmp.getWidth(), h = bmp.getHeight();
        c.drawColor(0xFF0B0F14);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        // 顶部一条极淡的渐变，避免纯黑看起来像"没信号"
        android.graphics.LinearGradient g = new android.graphics.LinearGradient(0, 0, 0, h,
                new int[]{0xFF16222E, 0xFF0B0F14}, null, android.graphics.Shader.TileMode.CLAMP);
        p.setShader(g); c.drawRect(0, 0, w, h, p); p.setShader(null);

        // 转圈（静态画一段弧，看着像在加载）
        p.setColor(0xFF2FA8FF); p.setStyle(android.graphics.Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(3f, h / 90f));
        float cx = w / 2f, cy = h / 2f - h * 0.10f, r = h * 0.13f;
        c.drawArc(new android.graphics.RectF(cx - r, cy - r, cx + r, cy + r), -90, 260, false, p);
        p.setColor(0x66FFFFFF);
        c.drawArc(new android.graphics.RectF(cx - r, cy - r, cx + r, cy + r), 170, 100, false, p);
        p.setStyle(android.graphics.Paint.Style.FILL);

        // 主标题
        p.setColor(0xFFF2F6FA); p.setTextAlign(android.graphics.Paint.Align.CENTER);
        p.setFakeBoldText(true);
        p.setTextSize(h / 12f);
        c.drawText("投屏准备中…", cx, cy + h * 0.26f, p);

        // 副标题
        p.setFakeBoldText(false);
        p.setColor(0xFF8FA3B3);
        p.setTextSize(h / 22f);
        c.drawText("正在等 CarWith 出画面，稍等一下", cx, cy + h * 0.36f, p);
    }

    /** 车机要一帧：编一张画布推过去（4B 长度 + H264，官方 10920 数据口格式）。 */
    void serveRvFrame(java.io.OutputStream out) throws java.io.IOException {
        byte[] car = null;
        // 8.55：回滚 8.47~8.50 在出帧这一层叠的三层节流，回到 8.42 的简单版本。
        // 依据：8.42（11-29 11:29:53→11:40:03）连续跑 10 分 10 秒没断——
        //   源 18106 帧 / 610 秒 = 29.7fps，推给仪表 17962 帧 = 29.4fps，全程只丢 174 帧，队列稳定在 70~90。
        // 之后 8.47 加 15fps 节流、8.48 把等新帧的地板抬到 100ms、8.49 队列砍到 6、8.50 改成 15 并加修剪，
        // 回帧率就再没上过 27（最近两轮都是 26~27，源 29）——每空一次队列就把仪表晾 100ms，它自己的
        // 请求循环被我们越拖越慢，最后干脆不拉了。
        // 现在只保留"队列真堆到 90 格（约 3 秒）才修剪"这一条，作为兜底。
        int dCur = depthNow();
        // 8.158：转码模式下把目标深度递给转码，让它在解码后按需跳帧——产量降下来，队列自然不涨，
        // 就不用在这里丢已经编好的 P 帧了（丢 P 帧 = 仪表上一片片方块花屏）。
        if (txMode) { Transcode.setSkipTarget(dCur); Transcode.linkStat(rvQ.size()); }
        if (txMode) {
            // 兜底：真积压到目标 +10 帧以上，整段丢到最近一个关键帧为止，再让仪表从这里继续解。
            if (rvQ.size() > dCur + 10) {
                int dropped = 0;
                while (rvQ.size() > 1) {
                    byte[] head = rvQ.peek();
                    if (head != null && isKeyFrame(head)) break;
                    if (rvQ.poll() != null) dropped++;
                }
                rvGopDrop += dropped;
                Net.Log lg0 = slog;
                if (lg0 != null) lg0.line("   [10920] 积压到 " + (rvQ.size() + dropped) + " 帧（目标 " + dCur
                        + "）→ 整段丢到最近关键帧，丢 " + dropped + " 帧（累计整段丢 " + rvGopDrop + "）");
            }
        } else if (rvQ.size() > dCur) {
            java.util.Iterator<byte[]> it = rvQ.iterator();
            while (rvQ.size() > Math.max(2, dCur) && it.hasNext()) {
                byte[] cand = it.next();
                if (!isKeyFrame(cand)) { try { it.remove(); rvTrim++; } catch (Throwable ignored) { } }
            }
            if (rvTrim == 1 || rvTrim % 300 == 0) {
                Net.Log lg = slog;
                if (lg != null) lg.line("   [10920] 积压修剪：队列>" + dCur + " 帧，主动丢旧 P 帧收回到 " + Math.max(2, dCur) + " 帧（累计修 " + rvTrim + " 帧）");
            }
        }
        long waitStart = System.currentTimeMillis();
        // 8.57：自适应缓冲。180ms 以内的抖动不管；超过就按"每秒 30 帧"折成需要的帧数再加 8 帧余量。
        // 变大立刻生效（宁可慢一点也别断），变小交给 5 秒节奏块慢慢退，避免来回抖。
        // 8.58：只在本会话已经真发过帧、且不是刚进 10920 头几帧时才测停顿。
        // 8.57 的坑：19:08:44 仪表刚连上，rvLastReplyMs 还停在上一次会话的 19:08:21，
        // 一算 26744ms 假停顿，直接把自动缓冲顶到 90 帧，整轮 3 秒延迟。
        // 8.157：这台仪表是"批拉"节奏——拉一批就停 300~660ms 再拉下一批（18:10 那一轮里
        // 339/384/411/446/463/531/565/659ms 全是这种），不是真卡顿。以前 180ms 就算停顿、
        // 一律加垫，145 秒里垫高 27 次、一次没回落，缓冲从 10 帧爬到 27 帧（≈1.7 秒延迟），
        // 队列贴着 16~27，最后靠丢 594 帧收场。现在把 800ms 以内的批拉停顿视为正常，
        // 只对超过 800ms 的真顿挫加垫，且封顶 20 帧。
        if (rvDepthAuto && rvSent > 0 && rvLastReplyMs > 0) {
            long gap = System.currentTimeMillis() - rvLastReplyMs;
            if (gap > rvStallMaxMs) rvStallMaxMs = gap;
            if (gap > RV_STALL_NORMAL_MS) {
                int need = (int) Math.min(16, gap * 30 / 1000 + 8);
                if (need > rvDepthAutoV) {
                    rvDepthAutoV = need;
                    Net.Log lg2 = slog;
                    if (lg2 != null) lg2.line("   [10920] 自动缓冲：仪表停顿 " + gap + "ms → 垫到 " + need
                            + " 帧（约 " + (need * 1000 / 30) + "ms）");
                }
            }
        }
        try { car = rvQ.poll(RV_REPEAT_AFTER_MS, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Throwable ignored) { }
        rvWaitMsSum += System.currentTimeMillis() - waitStart; rvWaitN++;
        // 仪表几乎是"问一帧给一帧"的节奏，和 CarWith 的 30fps 打平，队列经常一瞬间是空的。
        // 先短等 20ms 让新帧进来，能明显减少"重复上一帧"的比例（重复帧多了仪表解码器容易停摆）。
        boolean resend = false;
        long nowMs = System.currentTimeMillis();
        if (car == null) {
            // 队列空（刚丢了整段 / 仪表拉得比 CarWith 出得慢）：这里以前每空一次就重发旧关键帧，
            // 结果仪表上"旧画面"和"新 P 帧"交替出现 → 一直闪。改成只有真断流 1.2 秒以上才补一帧旧 IDR 保活。
            byte[] k = rvLastKey;
            if (k != null && nowMs - rvLastReplyMs > 1200 && nowMs - rvLastKeyAt < 4000) { car = k; resend = true; }
        }
        long now2 = System.currentTimeMillis();
        if (rvRateAt == 0) rvRateAt = now2;
        if (now2 - rvRateAt >= 1000) {
            if (log != null) log.line("   [10920] 仪表拉帧 " + rvPulls + " 次 / 已推 " + rvSent
                    + " 帧（CarWith " + rvCarCount + " 帧 / 队列 " + rvQ.size() + "）");
            rvRateAt = now2;
        }
        // 8.48 节奏体检：每 5 秒打一行，直接看"源帧率 / 回帧率 / 重复占比 / 平均等待"。
        if (rvPaceAt == 0) rvPaceAt = now2;
        if (now2 - rvPaceAt >= 5000 && rvWaitN > 0) {
            long dWait = rvWaitMsSum, dN = rvWaitN, dFresh = rvFreshReplies;
            long dt = Math.max(1, now2 - rvPaceAt);
            int dShow = depthNow();
            if (rvDepthAuto) {
                // 8.157：批拉停顿（≤800ms）不算账，只有真顿挫才维持加垫；其余窗口慢慢退回 10 帧
                if (rvStallMaxMs <= RV_STALL_NORMAL_MS && rvDepthAutoV > 10) rvDepthAutoV = Math.max(10, rvDepthAutoV - 3);
                rvStallMaxMs = 0;
            }
            if (log != null) log.line("   [10920] ⇄ 节奏：源帧 " + (rvCarCount * 1000 / Math.max(1, now2 - rvStartAt)) + "fps / 回帧 "
                    + (rvSent * 1000 / Math.max(1, now2 - rvStartAt)) + "fps ｜ 近 5s 等新帧 "
                    + (dWait / dN) + "ms 均值，等到 " + dFresh + " 次，重复 " + (dN - dFresh) + " 次 ｜ 等新帧上限="
                    + RV_REPEAT_AFTER_MS + "ms ｜ 缓冲 " + dShow + " 帧" + (rvDepthAuto ? "（自动）" : "（手动）"));
            // 8.121 码率体检：转码时把队列深度递给自动挡；透传时只能量（CarWith 的码率我们改不了）。
            int wantKbps = rvBitrate / 1000;
            long dBytes = rvBytes - rvBytesAt;
            int realKbps = (int) (dBytes * 8 / dt);
            rvBytesAt = rvBytes;
            brLastKbps = realKbps;
            if (txMode) {
                Transcode.linkStat(rvQ.size());
            } else {
                if (log != null) log.line("   [码率] 透传实测 " + realKbps + "kbps（CarWith 决定，仪表要 "
                        + wantKbps + "kbps ｜ 队列 " + rvQ.size() + "）");
                if (wantKbps > 0 && realKbps > 0 && realKbps < wantKbps * 7 / 10 && rvSent > 150) brLowMs += dt;
                else brLowMs = 0;
                // 连续 12 秒都不到仪表要求的七成 → 起一次转码自己按仪表码率重编（每轮只一次，失败就回落透传）
                if (brLowMs >= 12000 && brAutoTried < 1) {
                    brAutoTried++;
                    final int sw = H264Preview.videoW(0), sh = H264Preview.videoH(0);
                    final int tw = FakeHu.targetW, th = FakeHu.targetH;
                    final Net.Log lg3 = log;
                    if (lg3 != null) lg3.line("   · 码率自动挡：透传只有 " + realKbps + "kbps，不到仪表要的 "
                            + wantKbps + "kbps → 切转码，按仪表码率重编（不行会自动退回透传）");
                    if (sw > 0 && sh > 0 && tw > 0 && th > 0) {
                        new Thread(new Runnable() { @Override public void run() {
                            Transcode.setCsd(lastPs());
                            Transcode.setSrcSize(sw, sh);
                            if (Transcode.start(tw, th, rvBitrate > 0 ? rvBitrate : 4194304, lg3)) {
                                brForceTx = true;
                                txMode = true;
                                if (lg3 != null) lg3.line("   · 码率自动挡已接管：转码 " + tw + "x" + th + " @"
                                        + (rvBitrate / 1000) + "kbps 起，之后每 5 秒按队列自动升/降");
                            } else if (lg3 != null) {
                                lg3.line("   × 码率自动挡起不来 → 保持透传，画面照旧（只是仍偏软）");
                            }
                        } }, "br-auto-tx").start();
                    }
                }
            }
            rvWaitMsSum = 0; rvWaitN = 0; rvFreshReplies = 0; rvPaceAt = now2;
        }
        if (car == null && rvLastOut != null) {
            // 仪表对 0x0072 是"问一次必须给一帧"：空回它会停拉、2 秒后整会话重连（13:09 那次 89 帧后静默）。
            // 所以队列空时把上一次真正发出去的字节原样再发一遍（P 帧重复顶多重复一帧画面，不断链、不插占位）。
            byte[] hdr = new byte[4];
            le32(hdr, 0, rvLastOut.length);
            out.write(hdr); out.write(rvLastOut); out.flush();
            rvSent++; rvIdleSent++; rvLastReplyMs = System.currentTimeMillis();
            if (rvIdleSent == 1 || rvIdleSent % 100 == 0)
                log.line("   [10920] 已推 " + rvSent + " 帧（重复上一帧保活 " + rvIdleSent + " 次 / " + rvLastOut.length
                        + "B / 队列 " + rvQ.size() + " / 累计丢 " + rvDropped + "）");
            return;
        }
        long age = System.currentTimeMillis() - rvCarMs;
        if (car != null) {
            boolean key = isKeyFrame(car);
            byte[] payload = car;
            byte[] sps = rvSpsPps;
            // 只有关键帧前面才补 SPS/PPS；普通 P 帧带上 SPS 反而会让仪表解码器重新初始化
            if (key && sps != null && sps != car && !hasSps(car)) {
                payload = new byte[sps.length + car.length];
                System.arraycopy(sps, 0, payload, 0, sps.length);
                System.arraycopy(car, 0, payload, sps.length, car.length);
            }
            byte[] hdr = new byte[4];
            le32(hdr, 0, payload.length);
            out.write(hdr); out.write(payload); out.flush();
            rvLastOut = payload;
            rvSent++; if (!resend) { rvCarUsed++; rvFreshReplies++; } rvBytes += payload.length;
            rvLastReplyMs = nowMs;
            if (rvSent == 1 || rvSent % 200 == 0) {
                log.line("   [10920] 已推 " + rvSent + " 帧（" + (resend ? "重发关键帧" : "原帧 " + rvCarUsed) + " / 本次 " + payload.length
                        + "B / " + (key ? "关键帧" : "P帧") + " / 帧龄 " + age + "ms / 队列 " + rvQ.size()
                        + " / 累计丢 " + rvDropped + " / 关键帧数 " + rvKey + " / 队列峰值 " + rvQPeak + "）");
            }
            return;
        }
        // 真帧断流：仪表对 0x0072 是"问一次要一帧"，空回它就 2 秒后整会话断开（日志里会话#3..#18 每 2s 一条）。
        // 所以这里必须发东西：把一张黑场关键帧预先编好、缓存起来反复发，成本只有一次编码。
        if (!allowTestCanvas) {
            rvNull++;
            if (rvSent == 0 && rvReqCount <= 1) log.line("   [10920] 还没有 CarWith 帧可推，先不回（避免另起 MediaCodec）");
            return;
        }
        byte[] idle = rvIdle;
        if (idle == null) idle = buildIdle();
        if (idle != null) {
            byte[] hdr = new byte[4];
            le32(hdr, 0, idle.length);
            out.write(hdr); out.write(idle); out.flush();
            rvSent++; rvIdleSent++; rvLastReplyMs = System.currentTimeMillis();
            if (rvIdleSent == 1 || rvIdleSent % 50 == 0)
                log.line("   [10920] 已推 " + rvSent + " 帧（「投屏准备中」占位 " + rvIdleSent + " 次 / " + idle.length
                        + "B / 还没有 CarWith 帧 / 队列 " + rvQ.size() + "）");
            return;
        }
        H264Encoder enc = rvEnc;
        if (enc == null) {
            try {
                enc = new H264Encoder(rvW, rvH, rvBitrate, 25);
                rvEnc = enc;
                log.line("   [10920] 测试画布编码器起来 " + rvW + "x" + rvH);
            } catch (Throwable t) { log.line("   [10920] 编码器失败 " + t); rvNull++; return; }
        }
        rvFrame++;
        byte[] f = enc.encode(H264Encoder.testCanvas(rvW, rvH, rvFrame, System.currentTimeMillis()));
        if (f == null) { rvNull++; return; }
        byte[] hdr = new byte[4];
        le32(hdr, 0, f.length);
        out.write(hdr); out.write(f); out.flush();
        rvSent++;
        if (rvSent == 1 || rvSent % 50 == 0) {
            log.line("   [10920] 已推 " + rvSent + " 帧（测试画布，CarWith 已断帧 " + age + "ms）");
        }
    }



    public static volatile boolean autoRotate = false;
    public static final int VARIANT_COUNT = 7;

    public static String variantName(int v) {
        // 8.135：modelid=37603（钱江智行/552X）用自己那套身份假设，别拿咕咕行的名字误导判断
        if ("37603".equals(Proto.DASH_MODEL_ID)) {
            switch (v) {
                case 0: return "0 钱江包名+V6.9.3(872)+qj-release 指纹";
                case 1: return "1 钱江包名+V6.9.3(872)+无指纹";
                case 2: return "2 钱江包名+vcode 7803+无指纹";
                case 3: return "3 钱江包名+vcode 7803+V6.9.2(7803) 指纹";
                case 4: return "4 钱江包名+V6.9.3(872)-release 指纹";
                case 5: return "5 钱江包名+V6.9.3(872)-qianjiang-release 指纹";
                case 6: return "6 钱江包名+supportFunction=0";
                default: return String.valueOf(v);
            }
        }
        switch (v) {
            case 0: return "0 咕咕行包名+全字段(gugu/50/token0/指纹)";
            case 1: return "1 咕咕行包名+无指纹";
            case 2: return "2 咕咕行包名+versionCode=1";
            case 3: return "3 咕咕行包名+supportFunction=0";
            case 4: return "4 官方 voge 包名+全字段";
            case 5: return "5 voge 包名+token/versionCode 字符串";
            case 6: return "6 voge 包名+pubkey/encHUID 空";
            default: return String.valueOf(v);
        }
    }

    /**
     * 8.51：半重连——只卸掉和仪表之间的所有会话（10930 主控 + 10922/10921/10920 反连），
     * CarWith 取流、编码器、预览全部不动。
     * 依据：18:12 观测窗口里仪表连了三次，每次都是 CONNECT → 拿到 0x10011 就没了下文；
     * 而 18:10:48 那次能走完 0x20000/0x10450/0x103E0，区别就在于 10930 是刚连的新连接。
     * 所以把旧连接全掐了、让 10930 重连一次，仪表就会把整套握手重走一遍。
     */
    public void rearmSession() {
        int n = 0;
        synchronized (rvsSocks) {
            for (Socket s : rvsSocks) { try { s.close(); n++; } catch (Throwable ignored) { } }
            rvsSocks.clear();
        }
        try { if (ctrlSock != null) { ctrlSock.close(); n++; } } catch (Throwable ignored) { }
        try { if (dataSock != null) { dataSock.close(); n++; } } catch (Throwable ignored) { }
        try { if (pxcSock != null) { pxcSock.close(); n++; } } catch (Throwable ignored) { }
        ctrlSock = null; dataSock = null; pxcSock = null; pxcUp = false;
        rvArmed = false; rvSent = 0; rvPulls = 0; rvLastPullMs = 0; rvLastHbMs = 0; rvLastReplyMs = 0;
        rvStartAt = System.currentTimeMillis(); rvPaceAt = 0; rvWaitMsSum = 0; rvWaitN = 0; rvFreshReplies = 0;
        rvQPeak = 0; rvQ.clear(); rvGaps = 0;
        if (log != null) log.line("· 半重连：已卸掉 " + n + " 条仪表会话（CarWith 取流不动），10930 会重新连一次");
    }

    /** 只掐当前这一轮 PXC 会话，逼仪表重连，用下一轮的变体再试。 */
    public void dropRound() {
        int n = 0;
        synchronized (rvsSocks) {
            for (Socket s : rvsSocks) { try { s.close(); n++; } catch (Throwable ignored) { } }
            rvsSocks.clear();
        }
        if (n == 0) { log.line("[PXC反连] 当前没有会话可断"); return; }
        log.line("[PXC反连] 已掐断 " + n + " 条会话，等仪表重连（下一轮变体 " + variantName(nextVariant()) + "）");
    }

    private int nextVariant() { return (variant + 1) % VARIANT_COUNT; }
    private volatile String carHuid = "", carChannel = "", carFlavor = "";
    private volatile long carSupportFunction = 0;
    private volatile int authFailCount = 0;

    // ---- 给界面用的"本轮体检"状态：什么时候可以换下一个变体 ----
    public static volatile long roundStartAt = 0;      // 当前这轮开始的毫秒时间
    public static volatile int roundNo = 0;            // 第几次会话
    public static volatile int roundAuthFails = 0;     // 本轮收到的 AUTH_FAIL 次数
    public static volatile boolean roundSuccess = false; // 本轮是否出现成功迹象
    public static volatile int roundSessions = 0;      // 本轮已重连几次（仪表 2 秒静默断会一直刷这个）
    private volatile int rvsSessionNo = 0;
    private long lastAcceptAt = 0, lastStormLogAt = 0;
    private int rapidSessions = 0;
    private volatile boolean p2cSession = false;
    /** 8.83：0x20020 报给 CarWith 的画面尺寸不再写死 1280x720。
     *  原来这里是固定 1280x720，而 VIDEO_ENCODER_INIT 用的是仪表尺寸，两处打架 ——
     *  日志里 CarWith 出 848x480（≈1280x720/1.5 再 16 对齐）就是按这一处来的。 */
    private static String appStatusJson() {
        int w = FakeHu.targetW, h = FakeHu.targetH;
        return "{\"displayRotation\":1,\"width\":" + w + ",\"height\":" + h
                + ",\"enableAccessibility\":false,\"enableAOAHid\":false,\"mode\":1}";
    }
    private Socket ctrlSock, dataSock;
    private Net.Log log;
    void bindLog(Net.Log l) { log = l; slog = l; }
    private volatile boolean running;
    private volatile boolean streaming;
    private volatile int ctrlClients, dataClients;
    private volatile long framesPushed, bytesPushed;
    private volatile int cfgW = 0, cfgH = 0, cfgFps = 0, cfgEncoder = 2;
    private volatile Socket pxcSock;
    private volatile boolean pxcUp;
    private volatile int rvsFrames;

    public boolean isRunning() { return running; }
    public static int carFrames() { return rvCarCount; }
    public static int keyFrames() { return rvKey; }
    /** 断流后一直等不到关键帧（锁屏/熄屏后 CarWith 常不再发 IDR）：仪表画面会就此卡死 */
    public static boolean starved() {
        return rvGaps > 0 && System.currentTimeMillis() - rvLastKeyMs > 2000;
    }

    public int ctrlClients() { return ctrlClients; }
    public int dataClients() { return dataClients; }
    /** 统一设置推流尺寸：尺寸一变，之前按旧尺寸编好的占位帧就不能再发了（解码器会尺寸不符）。 */
    private static synchronized void setSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (w != rvW || h != rvH) {
            rvW = w; rvH = h;
            rvIdle = null;
            // 8.45：仪表报了它自己的 RV 尺寸 → 让假车机按这个尺寸去要流（25 款仪表适配）
            FakeHu.onDashSize(w, h);
        }
    }

    public int width() { return cfgW; }
    public int height() { return cfgH; }
    public long pushedFrames() { return framesPushed; }

    /** 给界面/日志用的一句话实况：绝不在仪表没连进来时报“成功”。 */
    public String statusText() {
        if (!running) return "投屏没在跑";
        if (ctrlClients == 0 && dataClients == 0)
            return "已开端口，等仪表连入（0 台）" + (pxcRvsSock != null ? "｜仪表 PXC 已连" : "｜等 PXC 反连");
        if (dataClients == 0) return "控制口已接入(" + ctrlClients + " 台)，等数据口连入";
        if (!streaming) return "仪表已接数据口，等它发 112 开始取流";
        // 下面这行不会执行到（streaming 时直接返回），保留结构清晰
        return "仪表取流中：" + framesPushed + " 帧";
    }

    /** 距上一次仪表来要帧过了多少毫秒；从没拉过返回 -1。 */
    public static long msSincePull() {
        long t = rvLastPullMs;
        return t == 0 ? -1 : System.currentTimeMillis() - t;
    }

    /** 8.100：距上一次 CarWith 真实帧过了多少毫秒；从没收到过返回 -1。 */
    public static long msSinceCarFrame() {
        long t = rvLastCarMs;
        return t == 0 ? -1 : System.currentTimeMillis() - t;
    }

    /** 8.50：距上一次 10921 心跳过了多少毫秒；从没收到过返回 -1。 */
    public static long msSinceHb() {
        long t = rvLastHbMs;
        return t == 0 ? -1 : System.currentTimeMillis() - t;
    }

    /** 8.36：仪表"静默撒手"判定——已经推过帧，但超过 ms 毫秒没收到任何 0x0072。 */
    public static boolean pullSilent(long ms) {
        if (rvSent <= 0) return false;
        long t = rvLastPullMs;
        if (t == 0) return false;
        return System.currentTimeMillis() - t >= ms;
    }

    public void start(final android.content.Context ctx, final String dashIp, String identity, Net.Log lg) {
        if (running) { lg.line("投屏已在跑：" + statusText()); return; }
        running = true;
        log = lg;
        appCtx = ctx;
        frames.clear();
        framesPushed = 0; bytesPushed = 0; streaming = false;
        rvSent = 0; rvBytes = 0; rvCarCount = 0; rvCarUsed = 0; rvLastPullMs = 0; rvLastCarMs = 0;
        rvLastReplyMs = 0; rvIdleSent = 0;
        rvStartAt = System.currentTimeMillis(); rvWaitMsSum = 0; rvWaitN = 0; rvFreshReplies = 0; rvPaceAt = 0; rvTrim = 0;
        rvDropped = 0; rvDroppedIdle = 0; rvKey = 0; rvGaps = 0; rvQ.clear();
        rvDepthAutoV = 10; rvStallMaxMs = 0;
        lg.line("· 缓冲深度 " + (rvDepthAuto ? ("自动（起始 " + rvDepthAutoV + " 帧）") : (rvDepth + " 帧"))
                + "，推流方式=" + (txMode ? "转码" : "透传"));
        rvLastHbMs = 0;
        rvLastKeyMs = System.currentTimeMillis(); rvStaticRun = 0;
        cfgW = 0; cfgH = 0; cfgFps = 0;

        final String idn = identity;
        new Thread(new Runnable() { @Override public void run() { pxcLoop(dashIp, idn); } }, "rig-pxc").start();

        new Thread(new Runnable() { @Override public void run() { acceptLoop(true); } }, "rig-ctrl").start();
        new Thread(new Runnable() { @Override public void run() { acceptLoop(false); } }, "rig-data").start();
        new Thread(new Runnable() { @Override public void run() { acceptPxcReverse(); } }, "rig-pxcrvs").start();
        // 10920/10921 也一起开：实车日志显示仪表会在 CHECK_SN 通过后 2 秒主动连 10921 并吐一坨
        // （08:05:54 那次没解析下来）。只在“被动监听”里开这两个口的话，单点“投给仪表”就抓不到它。
        for (int p : new int[]{10920, 10921}) {
            final int pp = p;
            new Thread(new Runnable() { @Override public void run() { acceptPxcLegacy(pp); } }, "rig-pxc" + pp).start();
        }
        new Thread(new Runnable() { @Override public void run() { statusLoop(); } }, "rig-status").start();

        // 8.53：转码模式在这时候把编解码器拉起来，尺寸先用仪表要求的 1024x608
        rvTxFrames = 0;
        txAutoTry = 0; txWaitLogged = false; sizeUnknownLogged = 0; txNoPushLogged = false; vendorReReq = false;
        rvBytesAt = 0; rvBrAt = 0; brLowMs = 0; brAutoTried = 0; brLastKbps = 0; brForceTx = false;
        if (txMode) {
            // 8.72：尺寸优先用仪表在 RV_CONFIG_CAPTURE 里要的，没有才退回配置/默认值
            int w = FakeHu.targetW > 0 ? FakeHu.targetW : (cfgW > 0 ? cfgW : 1024);
            int h = FakeHu.targetH > 0 ? FakeHu.targetH : (cfgH > 0 ? cfgH : 608);
            Transcode.setCsd(rvSpsPps);
            Transcode.setSrcSize(H264Preview.videoW(0), H264Preview.videoH(0));
            if (!Transcode.start(w, h, rvBitrate > 0 ? rvBitrate : 4194304, lg)) txMode = false;
        }
    }

    /**
     * PXC 长连：真实 CarWith 连上 10930 后是一直挂着的（心跳 cmd=0x70000000 每 2 秒左右）。
     * 之前我们发完一句就关 socket，仪表那边看到的就是“来了又走”，不会当成配对完成。
     */
    private void pxcLoop(String host, String identity) {
        int fails = 0, ups = 0;
        while (running) {
            Socket s = new Socket();
            try {
                s.connect(new java.net.InetSocketAddress(host, Proto.WAKE_PORT), 3000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(1500);
                java.io.OutputStream out = s.getOutputStream();
                byte[] frame = Proto.wakeFrame(identity);
                out.write(frame);
                out.flush();
                pxcSock = s; pxcUp = true;
                ups++;
                if (ups <= 2 || ups % 10 == 0)
                    log.line("== PXC 已连 " + host + ":10930（第 " + ups + " 次；仪表回完探针就关 socket，属正常）");
                java.io.InputStream in = s.getInputStream();
                byte[] h = new byte[16];
                long lastBeat = 0;
                while (running) {
                    long now = System.currentTimeMillis();
                    if (now - lastBeat > 2500) {
                        byte[] beat = new byte[16];
                        le32(beat, 0, 0x70000000);
                        le32(beat, 4, 16);
                        le32(beat, 8, 0x70000000 ^ 16);
                        out.write(beat); out.flush();
                        lastBeat = now;
                    }
                    try {
                        if (!readFully(in, h, 16)) break;
                    } catch (java.net.SocketTimeoutException to) { continue; }
                    int cmd = le32(h, 0);
                    int total = le32(h, 4);
                    int magic = le32(h, 8);
                    if ((cmd ^ total) != magic || total < 16 || total > 65536) {
                        log.line("[PXC] 头异常 " + cmd + "/" + total);
                        continue;
                    }
                    byte[] body = new byte[total - 16];
                    if (body.length > 0 && !readFully(in, body, body.length)) break;
                    if (cmd == 0x70000000) continue;                       // 心跳
                    if (cmd == 0x70000011) {                               // 探针应答
                        if (ups <= 2 || ups % 10 == 0) {
                            log.line("== 10930 探针应答 0x70000011："
                                    + new String(body, java.nio.charset.StandardCharsets.UTF_8));
                        }
                        continue;
                    }
                    if (cmd == 0x00030020) {                               // R2A_MIRROR_START：仪表要开投屏了
                        int w = body.length >= 4 ? le32(body, 0) : 0;
                        int ctl = body.length >= 8 ? le32(body, 4) : 0;
                        log.line("★★ [PXC] 仪表发来 MIRROR_START  width=" + w + " controlType=" + ctl
                                + " —— 它要开投屏了，接下来等 10711 连入");
                    } else {
                        log.line("[PXC] cmd=0x" + Integer.toHexString(cmd) + " len=" + body.length
                                + (body.length > 0 && body.length <= 200 ? " body=" + new String(body, java.nio.charset.StandardCharsets.UTF_8) : ""));
                    }
                }
            } catch (Throwable t) {
                if (running) {
                    fails++;
                    if (fails <= 2 || fails % 10 == 0) {
                        log.line("× PXC 主动连 " + host + ":10930 失败 " + t.getClass().getSimpleName()
                                + "（第 " + fails + " 次；10930 不通说明这个地址不是仪表）");
                    }
                }
            } finally {
                pxcUp = false;
                pxcSock = null;
                try { s.close(); } catch (Throwable t) { }
            }
            if (running) { try { Thread.sleep(3000); } catch (Throwable t) { break; } }
        }
    }

    /**
     * 仪表反连 10922（CarWith 里 PXCService 就在这个口上 accept）。
     * 实车已抓到：仪表连入 → CONNECT(0x10000) → 我们回 CONNECT_ACK(0x10001)
     * → 仪表发 0x10010 一坨 JSON（HUID/channel/flavor/mirrorMode/supportScreenTouch…）。
     * 之后必须常挂 + 心跳，仪表才会把“已连接”状态做实、才会发 MIRROR_START。
     */
    /** 8.73：绑监听口。17:34 那份日志里 10920/10921/10922 一开始就全是 EADDRINUSE，
     *  仪表根本连不进来（推给仪表恒 0、rvArmed=false），但界面还显示"已开端口等仪表连入"。
     *  这里开 SO_REUSEADDR 并重试 12 次（约 3 秒），给上一次会话留出释放时间；
     *  真绑不上就把原因写清楚，别再让人以为是仪表没连。 */
    private static ServerSocket bindHard(int port, Net.Log lg) throws Exception {
        return bindHard(port, lg, 12);
    }

    private static ServerSocket bindHard(int port, Net.Log lg, int tries) throws Exception {
        Exception last = null;
        for (int i = 0; i < tries; i++) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new java.net.InetSocketAddress(port));
                if (i > 0 && lg != null) lg.line("· 端口 " + port + " 第 " + (i + 1) + " 次重试绑上了");
                return ss;
            } catch (Exception e) {
                last = e;
                try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
                try { Thread.sleep(250); } catch (Throwable ignored) { }
            }
        }
        if (lg != null) lg.line("× 端口 " + port + " 绑不上（" + (last == null ? "?" : last.toString())
                + "）—— 大概率是上一次的极享进程还活着占着这个口，"
                + "到「设置 → 应用 → 极享 → 强行停止」再重开投屏"
                + "（这个口也可能是 CarWith / CarLife 自己占着，那就必须让极享先开投屏" );
        if (last != null) throw last;
        throw new java.net.BindException("port " + port);
    }

    /** 8.116：这几个口不能“抢不到就本轮报废”。
     *  14:54 那份日志里 10920/10921/10922 三个口全程 EADDRINUSE —— 大概率是 CarLife / vivo 智能车载
     *  自己就占着这几个口（CarWith 的 PXCService 本来就在 10922 上 accept），它们从上一轮起来后
     *  一直活着，极享再怎么重试也抢不到，结果仪表一次都没连进来、推给仪表恒 0 帧。
     *  现在改成：抢不到就一直每 3 秒抢一次，直到绑上或本轮结束（CarLife 一退出能自愈）。 */
    private ServerSocket bindPersist(int port, Net.Log lg) {
        int tries = 0;
        while (running) {
            try {
                ServerSocket ss = bindHard(port, lg, 1);
                if (tries > 0 && lg != null) lg.line("· 端口 " + port + " 抢回来了（等了约 " + (tries * 3) + " 秒）");
                return ss;
            } catch (Exception e) {
                tries++;
                if (tries == 1 && lg != null) lg.line("× 端口 " + port + " 一时抢不到（" + e.getMessage()
                        + "）—— 大概率是 CarLife / CarWith 自己占着这几个口；不放弃，每 3 秒再抢一次");
                if (tries % 10 == 0 && lg != null) lg.line("· 端口 " + port + " 还被占（已等 " + (tries * 3)
                        + " 秒）：请强停 CarLife/车机端再重开投屏，或先开极享投屏再拉 CarLife");
                try { Thread.sleep(3000); } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    private void acceptPxcReverse() {
        try {
            ServerSocket ss = bindPersist(PXC_REVERSE_PORT, log);
            if (ss == null) return;
            pxcRvsSs = ss;
            log.line("监听 :" + PXC_REVERSE_PORT + " 已就绪（仪表反连的 PXC 主控口）");
            while (running) {
                final Socket c = ss.accept();
                c.setTcpNoDelay(true);
                c.setKeepAlive(true);
                // 8.60：1.2 秒读超时。否则仪表安静时这个线程死在 read 上，控制面心跳/前台状态发不出去。
                try { c.setSoTimeout(1200); } catch (Throwable ignored) { }
                pxcRvsSock = c;
                rvsSocks.add(c);
                P2p.noteDashAlive();
                // 8.136：连风暴抑制。12-02 22:49 那段是 2 秒 30 多次会话，日志被打爆、CPU 也白转。
                // 只在本口连续快连（间隔 <700ms）达到 3 次后压 1.5 秒，慢下来自动恢复，不改任何握手内容。
                long nowMs = System.currentTimeMillis();
                long sincePrev = nowMs - lastAcceptAt;
                lastAcceptAt = nowMs;
                int no = ++rvsSessionNo;
                boolean fast = sincePrev >= 0 && sincePrev < 700;
                if (fast) rapidSessions++;
                else {
                    if (rapidSessions >= 3) log.line("· 连风暴停了（共 " + rapidSessions + " 次快连，之后恢复正常间隔）");
                    rapidSessions = 0;
                }
                boolean storm = fast && rapidSessions >= 3;
                new Thread(new Runnable() { @Override public void run() { pxcReverseSession(c); } }, "pxcrvs-sess").start();
                if (!storm) {
                    log.line("★★ [PXC反连] 仪表连入 " + c.getInetAddress().getHostAddress()
                            + "（本轮第 " + no + " 次会话）");
                } else {
                    if (nowMs - lastStormLogAt > 5000) {
                        lastStormLogAt = nowMs;
                        log.line("· 连风暴：本口已连续 " + rapidSessions + " 次快连（间隔约 " + sincePrev
                                + "ms），先压 1.5 秒再接；第 " + no + " 次起每 10 次才打一行");
                    }
                    if (no % 10 == 0) {
                        log.line("★★ [PXC反连] 仪表连入（风暴中第 " + no + " 次会话）");
                    }
                    try { Thread.sleep(1500); } catch (Throwable ignored) { }
                }
                new Thread(new Runnable() { @Override public void run() { pxcReverseSession(c); } }, "pxcrvs-sess").start();
            }
        } catch (Throwable t) {
            if (running) log.line("监听 :" + PXC_REVERSE_PORT + " 停了 " + t);
        }
    }

    /**
     * 10920 / 10921：仪表在授权通过后会主动连过来（实车 08:05:54 有一次，被我们逐字节丢掉）。
     * 这里只做“留证据”的事：连入就报、收到什么就把整段 hex 打一行，一个字节都不回，socket 挂着。
     */
    private final java.util.List<ServerSocket> legacySs = java.util.Collections.synchronizedList(new java.util.ArrayList<ServerSocket>());

    private void acceptPxcLegacy(final int port) {
        ServerSocket ss = null;
        try {
            ss = bindPersist(port, log);
            if (ss == null) return;
            legacySs.add(ss);
            log.line("监听 :" + port + " 已就绪（仪表可能会在授权后连这里）");
            while (running) {
                final Socket c = ss.accept();
                c.setTcpNoDelay(true);
                c.setKeepAlive(true);
                rvsSocks.add(c);
                final String from = c.getInetAddress().getHostAddress();
                log.line("★★ [" + port + "] 仪表连入 " + from);
                new Thread(new Runnable() {
                    @Override public void run() {
                        // 8.104：记下这条会话是怎么断的。之前只有一句“连接关闭”，
                        // 荣耀那台在 10921 回完 0x0011 后 2ms 断开，无法分辨是对端关还是我们关。
                        String why = "";
                        int frames = 0;
                        long t0 = System.currentTimeMillis();
                        try {
                            java.io.InputStream in = c.getInputStream();
                            java.io.OutputStream out = c.getOutputStream();
                            byte[] buf = new byte[512];
                            int n;
                            while (running) {
                                // 先按 8 字节 ReqBase（cmdType u16 / cmdLength u16 / token i32，全小端）读
                                byte[] hdr = new byte[8];
                                int got = readFullyN(in, hdr, 8);
                                if (got < 8) { why = "对端关闭（EOF，读了 " + got + "B）"; break; }
                                frames++;
                                int cmd = (hdr[0] & 0xFF) | ((hdr[1] & 0xFF) << 8);
                                int len = (hdr[2] & 0xFF) | ((hdr[3] & 0xFF) << 8);
                                byte[] body = new byte[len];
                                if (len > 0 && readFullyN(in, body, len) < len) {
                                    log.line("   [" + port + "] 只读到部分 body，放弃");
                                    why = "body 读不全（声明 " + len + "B）";
                                    break;
                                }
                                if (cmd == 0x0072) {
                                    rvReqCount++;
                                    P2p.noteDashAlive();   // 8.123：仪表在拉帧 = 组活着，别被超时定时器拆掉
                                    if (rvReqCount == 1 || rvReqCount % 120 == 0) {
                                        log.line("   [" + port + "] cmd=0x0072 拉帧 #" + rvReqCount);
                                    }
                                } else {
                                    // 8.124：len<=64 之外，0x0010 之类的长报文以前整段不落日志，等于瞎猜。
                                    log.line("   [" + port + "] cmd=0x" + String.format("%04X", cmd) + " len=" + len
                                            + (len > 0 && (len <= 64 || cmd == 0x0010 || cmd == 0x10740 || cmd == 0x10630)
                                                ? " body=" + Proto.hex(body) : ""));
                                }
                                if (port == 10921 && cmd == 0x0040) {          // REQ_HEARTBEAT
                                    rvLastHbMs = System.currentTimeMillis();     // 8.50：记下心跳时刻，和拉帧一起比对
                                    byte[] hb = new byte[8];
                                    hb[0] = 0x41; hb[1] = 0x00; hb[2] = 0x00; hb[3] = 0x00;
                                    out.write(hb); out.flush();
                                    continue;
                                }
                                if (port == 10921 && cmd == 0x0070) {          // REQ_RV_DATA_START：车机要开始拉流
                                    byte[] rs = new byte[8];
                                    rs[0] = 0x71; rs[1] = 0x00; rs[2] = 0x00; rs[3] = 0x00;
                                    out.write(rs); out.flush();
                                    rvArmed = true;
                                    FakeHu.previewAlt = Boolean.TRUE;
                                    log.line("   [10921] 已回 RLY_RV_DATA_START(0x0071)，等它连 10920 发 0x0072 拉帧");
                                    Runnable r = onArmed;
                                    if (r != null) { try { r.run(); } catch (Throwable t) { log.line("   armed 钩子异常 " + t); } }
                                    continue;
                                }
                                if (port == 10920 && cmd == 0x0072) {          // REQ_RV_DATA_NEXT：要一帧
                                    rvPulls++;
                                    long gapp = System.currentTimeMillis() - rvLastPullMs;
                                    if (rvLastPullMs != 0 && gapp > 200)
                                        log.line("   [10920] 仪表停拉 " + gapp + "ms 后才又来要帧（上次已推 " + rvSent
                                                + " 帧 / 队列 " + rvQ.size() + "）");
                                    rvLastPullMs = System.currentTimeMillis();
                                    serveRvFrame(out);
                                    continue;
                                }
                                if (cmd == 0x0010 && len >= 32) {   // REQ_RV_CONFIG_CAPTURE：车机来要画面
                                    int w = (short) ((body[0] & 0xFF) | ((body[1] & 0xFF) << 8));
                                    int h = (short) ((body[2] & 0xFF) | ((body[3] & 0xFF) << 8));
                                    int wantFps = le32(body, 4);
                                    int wantEnc = le32(body, 8);
                                    int bitrate = le32(body, 20);
                                    setSize((w & ~15), (h & ~15)); rvBitrate = bitrate > 0 ? bitrate : 4194304;
                                    log.line("   [" + port + "] RV_CONFIG_CAPTURE " + w + "x" + h + " fps=" + wantFps
                                            + " encoder=" + wantEnc + " bitrate=" + bitrate
                                            + " 要我们把 H264 推给它");
                                    // 8.124：这条报文 204 字节，我们只解了前 24 个字节。把全部 int32 字段摊开打出来，
                                    // 好让"在仪表上手动改一次分辨率"前后的报文能逐字段对比，看看存分辨率的字段是哪个。
                                    log.line("   [" + port + "] CONFIG 原文 " + Proto.hex(body));
                                    StringBuilder fb = new StringBuilder("   [" + port + "] CONFIG 全字段(int32 小端)：");
                                    for (int off = 4; off + 4 <= len; off += 4) {
                                        fb.append(off).append('=').append(le32(body, off));
                                        if (off + 4 < len) fb.append(' ');
                                    }
                                    log.line(fb.toString());
                                    // 回 RLY_RV_CONFIG_CAPTURE(0x0011)：8B ReqBase + 8B RlyConfigCapture
                                    //   RlyConfigCapture = encoder(int) captureWidth(short) captureHeight(short)
                                    byte[] ry = new byte[16];
                                    ry[0] = 0x11; ry[1] = 0x00;         // cmdType = 17
                                    ry[2] = 0x08; ry[3] = 0x00;         // length = 8
                                    le32(ry, 4, 0);                     // token 0（官方固定写 0）
                                    le32(ry, 8, 2);                     // encoder 2 = H264 硬编
                                    short cw = (short) (w & ~15);
                                    short ch = (short) (h & ~15);
                                    ry[12] = (byte) (cw & 0xFF); ry[13] = (byte) ((cw >> 8) & 0xFF);
                                    ry[14] = (byte) (ch & 0xFF); ry[15] = (byte) ((ch >> 8) & 0xFF);
                                    out.write(ry); out.flush();
                                    log.line("   [" + port + "] 已回 RLY_RV_CONFIG_CAPTURE(0x0011) encoder=2 "
                                            + cw + "x" + ch + " —— 等它连 10920 要帧");
                                    // 8.104：荣耀 PTP-AN10 那台，10921 收到 CONFIG、我们回完 0x0011 后 2ms 就断开，
                                    // 此后再也没发 0x0070(RV_DATA_START)，10920 一次都没连入 → 仪表黑屏但帧在编。
                                    // 对照 OPPO 成功那次：CONFIG → 0x0040 心跳 → 0x0070 → 10920 拉帧。
                                    // 这里补一刀：CONFIG 之后 3 秒还没开流，就往 PXC 会话补发 0x20020(AppStatus)，
                                    // 按它刚报的尺寸，逼仪表切进投屏页。
                                    new Thread(new Runnable() { @Override public void run() {
                                        try { Thread.sleep(3000); } catch (Throwable ignored) { }
                                        if (!running || rvArmed) return;
                                        Socket px = pxcRvsSock;
                                        if (px == null || px.isClosed()) {
                                            log.line("   [10921] CONFIG 后 3 秒没等到 0x0070，且 PXC 会话已断，没法补 0x20020");
                                            return;
                                        }
                                        try {
                                            sendPxc(px.getOutputStream(), 0x00020020,
                                                    appStatusJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                            log.line("   [10921] CONFIG 后 3 秒没等到 0x0070 → 已往 PXC 补发 0x20020 APPSTATUS("
                                                    + FakeHu.targetW + "x" + FakeHu.targetH + ")，逼仪表进投屏页");
                                        } catch (Throwable t) {
                                            log.line("   [10921] 补发 0x20020 失败 " + t);
                                        }
                                    } }, "rv-nostart").start();
                                }
                            }
                        } catch (Throwable ignored) {
                            if (running) why = "异常 " + ignored.getClass().getSimpleName()
                                    + (ignored.getMessage() == null ? "" : "：" + ignored.getMessage());
                        } finally {
                            rvsSocks.remove(c);
                            try { c.close(); } catch (Throwable ignored) { }
                            log.line("   [" + port + "] 连接关闭（存活 " + (System.currentTimeMillis() - t0)
                                    + "ms / 收到 " + frames + " 帧 / rvArmed=" + rvArmed
                                    + (why.length() > 0 ? " / " + why : (running ? "" : " / 我们主动停")) + "）");
                        }
                    }
                }, "pxc" + port).start();
            }
        } catch (Throwable t) {
            if (running) log.line("监听 :" + port + " 停了 " + t);
        } finally {
            try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
        }
    }

    /** 车机侧的 HUID，用来签 encrypedHUID（RSA 私钥加密、车机用公钥解密比对）。 */
    private static final String DASH_HUID = "CARBIT-EXAMPLE-UUID";
    private static java.security.KeyPair rsa;

    private static final String FAKE_IMEI = "869274050000000"; // Luhn 合法的 15 位，冒充 IMEI

    private static synchronized void ensureRsa() {
        if (rsa != null) return;
        // CarWith 的做法是把密钥对存 SharedPreferences 重复用；车机可能按 HUID 记住了上次的公钥，
        // 我们之前每次进程重启都换新钥匙，等于每轮都是陌生人。
        try {
            if (appCtx != null) {
                android.content.SharedPreferences sp = appCtx.getSharedPreferences("rig_rsa", 0);
                String pv = sp.getString("priv", ""), pb = sp.getString("pub", "");
                if (pv.length() > 0 && pb.length() > 0) {
                    java.security.KeyFactory kf = java.security.KeyFactory.getInstance("RSA");
                    java.security.PrivateKey pri = kf.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(android.util.Base64.decode(pv, 2)));
                    java.security.PublicKey pub = kf.generatePublic(new java.security.spec.X509EncodedKeySpec(android.util.Base64.decode(pb, 2)));
                    rsa = new java.security.KeyPair(pub, pri);
                    return;
                }
            }
        } catch (Throwable ignored) { }
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(1024);
            rsa = g.generateKeyPair();
            if (appCtx != null) {
                appCtx.getSharedPreferences("rig_rsa", 0).edit()
                    .putString("priv", b64(rsa.getPrivate().getEncoded()))
                    .putString("pub", b64(rsa.getPublic().getEncoded()))
                    .apply();
            }
        } catch (Throwable ignored) { }
    }

    private static String b64(byte[] b) {
        return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
    }

    private static String prefixToMask(int plen) {
        int m = plen <= 0 ? 0 : (plen >= 32 ? -1 : (-1 << (32 - plen)));
        return ((m >>> 24) & 255) + "." + ((m >>> 16) & 255) + "." + ((m >>> 8) & 255) + "." + (m & 255);
    }

    /** 照 CarWith EBT_P2C_CLIENT_INFO(0x80010)：P2C 通道建好后把手机自己的网络接口报给车机，
        车机要知道往哪个地址（p2p0 / wlan0）去连 10711/10710，才敢开 RV 投屏通道。 */
    public static android.content.Context appCtx;
    private static String phoneId() {
        // 与 0x10011 里的 phoneUUID 用同一串（CarWith 两处都是 IMEI）
        return FAKE_IMEI;
    }

    private static String p2cClientInfoJson() {
        StringBuilder nets = new StringBuilder("[");
        boolean first = true;
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                String nm = ni.getName() == null ? "" : ni.getName();
                if (ni.isLoopback() || !ni.isUp()) continue;
                if (!(nm.startsWith("p2p") || nm.startsWith("wlan") || nm.startsWith("ap"))) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof java.net.Inet4Address)) continue;
                    byte[] b = ia.getAddress().getAddress();
                    // byte 是有符号的，192 会变成 -64，必须 &0xFF（4.0 就栽在这，车机收到 "-64.-88.13.20"）
                    String addr = (b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + "." + (b[3] & 0xFF);
                    String mask = prefixToMask(ia.getNetworkPrefixLength());
                    if (!first) nets.append(",");
                    first = false;
                    nets.append("{\"name\":\"").append(nm).append("\",\"addr\":\"")
                        .append(addr).append("\",\"mask\":\"").append(mask).append("\"}");
                }
            }
        } catch (Throwable ignored) { }
        nets.append("]");
        return "{\"phoneType\":0,\"phoneID\":\"" + phoneId() + "\""
                + ",\"phoneName\":\"" + android.os.Build.MODEL + "\""
                + ",\"packageName\":\"com.jczy.voge\""
                + ",\"netInterface\":" + nets + "}";
    }

    /** 最近一条活着的 PXC(10922) 输出流：输入指令走这里，不走 CarLife 的 Cmd 通道 */
    static volatile OutputStream pxcOut;

    /** 给别的类用：往当前 PXC 会话发命令；没有活会话返回 false。 */
    static boolean pxcSend(int cmd, byte[] body) {
        OutputStream o = pxcOut;
        if (o == null) return false;
        try { sendPxc(o, cmd, body); return true; } catch (Throwable t) { return false; }
    }

    /** 在已建好的 PXC 连接上发一条 16B 头的小端命令。 */
    private static void sendPxc(OutputStream out, int cmd, byte[] body) throws java.io.IOException {
        int total = 16 + (body == null ? 0 : body.length);
        byte[] b = new byte[total];
        le32(b, 0, cmd); le32(b, 4, total); le32(b, 8, cmd ^ total);
        if (body != null && body.length > 0) System.arraycopy(body, 0, b, 16, body.length);
        out.write(b); out.flush();
    }

    /** 照 CarWith ECP_R2A_AUTH_HUID(0x30010)：车机发来用我们公钥加密的数据，用私钥解。 */
    private static boolean rsaDecryptDump(byte[] body, StringBuilder out) {
        ensureRsa();
        if (rsa == null || body == null || body.length == 0) return false;
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, rsa.getPrivate());
            byte[] p = c.doFinal(body);
            if (out != null) out.append(Proto.hex(p.length > 64 ? java.util.Arrays.copyOf(p, 64) : p));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 照 CarWith RSAUtil：pubkey = Base64(X.509)，encryptedHUID = Base64(私钥加密 HUID)。 */
    private static String rsaPubKey() {
        ensureRsa();
        return rsa == null ? "" : b64(rsa.getPublic().getEncoded());
    }

    private static String rsaEncHuid() {
        ensureRsa();
        if (rsa == null) return "";
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, rsa.getPrivate());
            return b64(c.doFinal(DASH_HUID.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 冒充手机的 0x10011 应答体。字段表照抄官方 SDK ECP_C2P_CLIENT_INFO.reply()
     * （voge10 第 725–791 行）。变体只在“车机到底认哪一套身份”的假设之间切换，
     * 其余字段一律按官方给，免得同时改多个变量看不出因果。
     */
    private String phoneInfoJson() {
        ensureRsa();
        int v;
        if (autoRotate) v = (Math.max(1, rvsSessionNo) - 1) % VARIANT_COUNT;
        else v = variant;
        log.line("[PXC反连] 会话#" + rvsSessionNo + " 变体 = " + variantName(v));
        roundNo = rvsSessionNo;
        roundStartAt = System.currentTimeMillis();
        roundAuthFails = 0;
        roundSuccess = false;
        roundSessions = rvsSessionNo;

        // 8.135：modelid=37603（钱江智行 / 贝纳利 552X）单独一套身份。协议栈同一家 SDK，
        // 变的只有 package / versionCode / 指纹；其余字段与咕咕行一字不差，免得同时改多个变量。
        boolean qj = "37603".equals(Proto.DASH_MODEL_ID);
        String pkg = qj ? "com.qianjiang.ranyoumotorcycle" : "com.caigetuxun.app.gugu";
        // 8.139：872 是当初的猜测值。12-03 从 K80 上拉真机 APK 反编译确认：
        // 钱江智行真身是 versionName=6.9.2 / versionCode=7803；指纹由
        // AppUtil.getAboutVersionInfo 拼成 "V:<ver>(<code>)-<buildHash>-<env>"，
        // buildHash 默认空、env 枚举是 ONLINE，所以真值就是 V:6.9.2(7803)--ONLINE。
        String verCode = qj ? "7803" : "50";
        String token = "0";
        String pub = rsaPubKey();
        String enc = rsaEncHuid();
        String fp = qj ? "\"appVersionFingerPrint\":\"V:6.9.2(7803)--ONLINE\","
                : "\"appVersionFingerPrint\":\"V:1.3.4(50)-voge-release\",";
        String sf = "128";
        if (qj) {
            switch (v) {
                case 1:  fp = ""; break;
                case 2:  verCode = "7803"; fp = ""; break;
                case 3:  verCode = "7803"; fp = "\"appVersionFingerPrint\":\"V:6.9.2(7803)-qj-release\","; break;
                case 4:  fp = "\"appVersionFingerPrint\":\"V:6.9.3(872)-release\","; break;
                case 5:  fp = "\"appVersionFingerPrint\":\"V:6.9.3(872)-qianjiang-release\","; break;
                case 6:  sf = "0"; break;
                default: break;
            }
            log.line("[PXC反连] 身份(钱江) package=" + pkg + " versionCode=" + verCode
                    + " 指纹=" + (fp.length() == 0 ? "无" : "有") + " supportFunction=" + sf);
        } else {
            switch (v) {
                case 1:  fp = ""; break;
                case 2:  verCode = "1"; break;
                case 3:  sf = "0"; break;
                case 4:  pkg = "com.jczy.voge"; break;
                case 5:  pkg = "com.jczy.voge"; verCode = "\"50\""; token = "\"0\""; break;
                case 6:  pkg = "com.jczy.voge"; pub = ""; enc = ""; break;
                default: break;
            }
        }
        return "{"
                + "\"pxcVersion\":\"1.0.2\","
                + "\"phoneUUID\":\"" + FAKE_IMEI + "\","
                + "\"phoneBrand\":\"" + android.os.Build.BRAND + "\","
                + "\"phoneModel\":\"" + android.os.Build.MODEL + "\","
                + "\"phoneOsVersion\":\"" + android.os.Build.VERSION.SDK_INT + "\","
                + "\"phoneOs\":\"Android\","
                + "\"package\":\"" + pkg + "\","
                + "\"versionCode\":" + verCode + ","
                + "\"token\":" + token + ","
                + "\"pubkey\":\"" + pub + "\","
                + "\"encryptedHUID\":\"" + enc + "\","
                + "\"bluetoothName\":\"\","
                + "\"supportH264IFrame\":true,"
                + "\"supportFunction\":" + sf + ","
                + fp
                + "\"haveSysScreenInSetting\":true"
                + "}";
    }

    /** 8.137：读一段没有帧头的 JSON（首 16 字节已在 hdr 里），按 {} 层级配平，最多 8KB。
     *  8.145：车机这段 JSON 是分几次 write 出来的，中间会停 1 秒以上。socket 上那个 1.2 秒读超时
     *  以前会直接从 in.read 抛出去、把整个 PXC 会话结束（12-03 12:22 那台 25 款 DSX 每轮都死在这，
     *  会话活 1.2 秒就断，仪表跟着撤掉 10921，永远是 0 帧）。现在把读超时当"它还没写完"，
     *  总体最多等 6 秒；超过就把已经收到的字节原样交出去（ok[0]=false），流位置不乱。 */
    private static byte[] readHeaderlessJson(java.io.InputStream in, byte[] hdr, boolean[] ok) throws java.io.IOException {
        return readHeaderlessJson(in, hdr, ok, 6000);
    }

    /** 8.148：同上，但可指定总预算。0x103e0 授权校验那 34 字节要快进快出，不能用 6 秒。 */
    private static byte[] readHeaderlessJson(java.io.InputStream in, byte[] hdr, boolean[] ok, long budgetMs) throws java.io.IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        bo.write(hdr, 0, 16);
        int depth = 0;
        boolean inStr = false, esc = false;
        for (byte b : hdr) {
            int ch = b & 0xFF;
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
            } else {
                if (ch == '"') inStr = true;
                else if (ch == '{') depth++;
                else if (ch == '}') { depth--; if (depth == 0) { ok[0] = true; return bo.toByteArray(); } }
            }
        }
        byte[] one = new byte[1];
        long deadline = System.currentTimeMillis() + budgetMs;
        while (bo.size() < 8192) {
            int r;
            try {
                r = in.read(one);
            } catch (java.net.SocketTimeoutException te) {
                if (System.currentTimeMillis() >= deadline) { ok[0] = false; return bo.toByteArray(); }
                continue;
            }
            if (r <= 0) { ok[0] = false; return bo.toByteArray(); }
            bo.write(one[0]);
            int ch = one[0] & 0xFF;
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
            } else {
                if (ch == '"') inStr = true;
                else if (ch == '{') depth++;
                else if (ch == '}') { depth--; if (depth == 0) { ok[0] = true; return bo.toByteArray(); } }
            }
        }
        ok[0] = false;
        return bo.toByteArray();
    }

    private void pxcReverseSession(Socket c) {
        try {
            java.io.InputStream in = c.getInputStream();
            java.io.OutputStream out = c.getOutputStream();
            pxcOut = out;
            byte[] h = new byte[16];
            long lastBeat = System.currentTimeMillis();
            long lastStatus = 0;
            long t0 = lastBeat;
            boolean alive = false;
            boolean headerlessLogged = false;
            boolean usbSpeedReplied = false;
            int kaBeat = 0, kaStat = 0;
            while (running && !c.isClosed()) {
                // 只在拿到能力 JSON 之后才喂心跳；握手前多发一个字节都可能被对端当协议错直接掐
                long now = System.currentTimeMillis();
                if (alive && now - lastBeat > 2500) {
                    byte[] beat = new byte[16];
                    le32(beat, 0, 0x70000000); le32(beat, 4, 16); le32(beat, 8, 0x70000000 ^ 16);
                    out.write(beat); out.flush();
                    lastBeat = now;
                    if (++kaBeat % 20 == 0) {
                        log.line("· 10922 保活：心跳 " + kaBeat + " 次 / 前台状态 " + kaStat
                                + " 次（会话已 " + ((now - t0) / 1000) + " 秒）");
                    }
                }
                // 镜像还活着就每 3 秒重报一次前台状态，车机状态机一般靠这个刷“投屏中”
                if (p2cSession && alive && now - lastStatus > 3000) {
                    sendPxc(out, 0x00020020, appStatusJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    lastStatus = now;
                    kaStat++;
                }
                byte[] hdr = h;
                // 8.60：这里原来是阻塞读 —— 仪表握手完就不说话了，readFully 一直卡住，
                // 上面的心跳/APPSTATUS 计时器根本没机会触发（日志里 0x20020 只在握手时出现一次就是这个原因）。
                // 现在给 socket 加了 1.2 秒读超时：没数据就回到循环顶部喂心跳。
                int got = 0;
                boolean idle = false;
                try {
                    while (got < 16) {
                        int r = in.read(hdr, got, 16 - got);
                        if (r <= 0) { got = -1; break; }
                        got += r;
                    }
                } catch (java.net.SocketTimeoutException te) {
                    if (got == 0) idle = true;
                    else if (!readFullyFrom(in, hdr, got, 16)) break;
                } catch (java.io.IOException ioe) {
                    break;
                }
                if (idle) continue;
                if (got < 16) break;
                int cmd = le32(hdr, 0);
                int total = le32(hdr, 4);
                int magic = le32(hdr, 8);
                byte[] body;
                if ((cmd ^ total) != magic || total < 16 || total > 262144) {
                    // 8.137：车机偶尔把能力 JSON 不带帧头直接吐出来（首字节就是 '{'）。
                    // 12-02 23:00 那 8 个会话全是我们自己在这里 break 掉的：断一次它重连一次，
                    // 越连越密，仪表始终走不到 0x20000，屏幕上自然什么都没有。
                    if ((hdr[0] & 0xFF) == '{') {
                        if (!headerlessLogged) {
                            headerlessLogged = true;
                            log.line("[PXC反连] 无帧头 JSON（首16B " + Proto.hex(hdr) + "）→ 按能力 JSON 收，不断会话");
                        }
                        // 8.147：这台 25 款的 0x10690（链路速率）也是不带帧头直接吐 body 的，
                        // 且只吐了 16 字节就在等我们回话、800ms 不候（12-03 12:34 会话 #4：
                        // 收了 {"usbSpeed" 之后我们还在等它把 JSON 补完，它直接关 socket，0x20000 再没来）。
                        // 所以首 16B 里认出 "usbSpeed" 就先回 0x10691，不再等整段。
                        boolean usbAsk = new String(hdr, java.nio.charset.StandardCharsets.UTF_8).indexOf("usbSpeed") >= 0;
                        if (usbAsk && !usbSpeedReplied) {
                            usbSpeedReplied = true;
                            int link = wifiLinkMbps();
                            String uj = "{\"usbSpeed\":0,\"wifiSpeed\":" + link + "}";
                            sendPxc(out, 0x00010691, uj.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            log.line("★★ [PXC反连] 无帧头 0x10690 链路速率查询 → 已先回 0x10691 " + uj);
                        }
                        boolean[] hlOk = new boolean[1];
                        // 8.148：0x103e0（CHECK_SN 授权校验）这条也是裸 body，不带帧头。
                        // 12-03 13:45:33 首连成功后它吐的前 16B 是 7B 0A 09 22 73 6E 22 3A …，即
                        // `{\n\t"sn":\t"SZ2J9B`——和 13:34 那次带帧头的 34B body 一字不差。
                        // 我们却当成“能力 JSON”在等它配平，1.2 秒没回 0x201C0，仪表立刻撤掉 10920/10921，
                        // 之后 14 次重连再没开过 RV。认出来就用 800ms 收完这段，马上回授权。
                        boolean snAsk = new String(hdr, java.nio.charset.StandardCharsets.UTF_8).indexOf("\"sn\"") >= 0;
                        if (snAsk && !usbAsk) {
                            byte[] sj = readHeaderlessJson(in, hdr, hlOk, 800);
                            String sn = grab(sj, "sn");
                            if (sn == null || sn.length() == 0 || "?".equals(sn)) {
                                sn = Proto.DASH_SN == null ? "" : Proto.DASH_SN;
                            }
                            String rj = "{\"isOk\":true,\"errCode\":0,\"errMsg\":\"\",\"id\":\"" + sn
                                    + "\",\"client_set\":\"\"}";
                            sendPxc(out, 0x000201C0, rj.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            log.line("★★ [PXC反连] 无帧头 0x103e0 CHECK_SN sn=" + sn + " → 已回 0x201C0 授权通过");
                            sendPxc(out, 0x00020480, "{\"page\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            log.line("[PXC反连] 已发 0x20480 JUMP_TO_CAR_PAGE page=1");
                            if (!hlOk[0]) {
                                // 没配平说明后面还有半截留在流里，不吞掉下一轮会被当成帧头读歪，直接断会话。
                                // 这里最多再等 400ms 把这段尾巴读完（见到 } 就停），读不到也认了。
                                long dl = System.currentTimeMillis() + 400;
                                int extra = 0;
                                try {
                                    while (System.currentTimeMillis() < dl && extra < 256) {
                                        int r = in.read();
                                        if (r < 0 || r == '}') break;
                                        extra++;
                                    }
                                } catch (java.io.IOException ignored) { }
                                log.line("[PXC反连] 无帧头 0x103e0 只收到 " + sj.length + "B（未配平，已先按上面回复，尾部再收 " + extra + "B）");
                            }
                            continue;
                        }
                        byte[] js = readHeaderlessJson(in, hdr, hlOk);
                        if (usbAsk) {
                            // 上面已经回过了，这段只是它 JSON 的剩余部分，不要再当能力 JSON 回 0x10011
                            if (!hlOk[0]) log.line("[PXC反连] 无帧头 0x10690 剩余 " + js.length + "B（未配平，会话保留）");
                            continue;
                        }
                        if (!hlOk[0]) {
                            // 8.150：这台 37604（HUID 0420240715000336）重连时能力 JSON 常常只吐半截就停，
                            // 我们的处理是"丢掉继续等下一帧"，结果 0x10011 一个字都没回，仪表就一直 1 秒换一条连接
                            // （15:40–15:44 共 44 次会话，只回出 10 次 0x10011）。能认出是能力 JSON 就照收，
                            // HUID 在前 40 字节里已经够用，其余字段沿用上一次会话的值，先把 0x10011 回出去。
                            String h16 = new String(hdr, java.nio.charset.StandardCharsets.UTF_8);
                            if (h16.indexOf("\"HUID\"") >= 0 || h16.indexOf("sdkVersion") >= 0) {
                                log.line("[PXC反连] 无帧头能力 JSON 只收到 " + js.length
                                        + "B（未配平）→ 不再干等，按已收字段照常回 0x10011");
                            } else {
                                log.line("[PXC反连] 无帧头 JSON 没配平（已收 " + js.length + "B，等满 6 秒）→ 会话保留，继续等下一帧");
                                continue;
                            }
                        }
                        cmd = 0x00010010;
                        body = js;
                        total = js.length + 16;
                    } else {
                        log.line("[PXC反连] 头异常 cmd=" + cmd + " total=" + total + " hex=" + Proto.hex(hdr));
                        break;
                    }
                } else {
                    int need = total - 16;
                    body = new byte[need];
                    if (need > 0) {
                        // 8.157：0x10010（能力 JSON）和 0x103e0（CHECK_SN）这两条，仪表经常只把帧头写完
                        // 就停住不再发 body（18:10:02 要 1069B 收到 0 就断、18:10:11 要 34B 收到 0 就断）。
                        // 以前一律等满 5 秒再 break 掉整条会话，一个字不回，仪表 1 秒换一条连接 →
                        // 表现就是"连不上、要连很多次"。这两条命令要的字段（HUID / sn）都在前 40 字节，
                        // 半截也比没有强：预算压到 1.2 秒，收到多少算多少，照样回 0x10011 / 0x201C0。
                        boolean softBody = (cmd == 0x00010010 || cmd == 0x000103E0);
                        int gotB = readFullyCount(in, body, need, softBody ? 1200 : 5000);
                        if (gotB < need) {
                            if (!softBody) {
                                // 8.149：帧体没读全以前是直接 break（会话按"正常结束"收掉），
                                // 仪表那边看到 PXC 没了就撤 10920/10921。这里至少把原因写清楚。
                                log.line("[PXC反连] 帧体没读全 cmd=0x" + Integer.toHexString(cmd)
                                        + " 要 " + need + "B 没等到 → 结束本会话");
                                break;
                            }
                            byte[] part = new byte[gotB];
                            System.arraycopy(body, 0, part, 0, gotB);
                            body = part;
                            log.line("[PXC反连] 帧体只来半截 cmd=0x" + Integer.toHexString(cmd)
                                    + " 要 " + need + "B 只收到 " + gotB + "B → 按已收字节照常回复（不再丢弃本会话）");
                        }
                    }
                }

                if (++rvsFrames <= 8) {
                    StringBuilder sb = new StringBuilder("[PXC反连] 帧#" + rvsFrames + " cmd=0x")
                            .append(Integer.toHexString(cmd)).append(" total=").append(total);
                    int n = Math.min(total, 48);
                    byte[] all = new byte[n];
                    System.arraycopy(hdr, 0, all, 0, 16);
                    if (n > 16) System.arraycopy(body, 0, all, 16, n - 16);
                    sb.append(" hex=").append(Proto.hex(all));
                    log.line(sb.toString());
                }

                if (cmd == 0x00010000) { // CONNECT
                    byte[] ack = new byte[16];
                    le32(ack, 0, 0x00010001); le32(ack, 4, 16); le32(ack, 8, 0x00010001 ^ 16);
                    out.write(ack); out.flush();
                    log.line("[PXC反连] CONNECT → 已回 CONNECT_ACK");
                    alive = true; lastBeat = System.currentTimeMillis();
                } else if (cmd == 0x00010010) { // 车机能力 JSON
                    alive = true;
                    lastBeat = System.currentTimeMillis();
                    // 8.150：能力 JSON 可能是半截的，grab 取不到会返回 "?"，不要把上一次解析好的值冲掉
                    String fFlavor = grab(body, "flavor"), fHuid = grab(body, "HUID"), fChannel = grab(body, "channel");
                    if (!"?".equals(fFlavor)) carFlavor = fFlavor;
                    if (!"?".equals(fHuid)) carHuid = fHuid;
                    if (!"?".equals(fChannel)) carChannel = fChannel;
                    try { carSupportFunction = Long.parseLong(grab(body, "supportFunction")); } catch (Throwable ignored) { }
                    log.line("[PXC反连] 车机能力 JSON " + body.length + "B：HUID=" + carHuid
                            + " channel=" + carChannel + " flavor=" + carFlavor
                            + " mirrorMode=" + grab(body, "mirrorMode")
                            + " supportScreenMirroring=" + grab(body, "supportScreenMirroring")
                            + " supportRVForAdb=" + grab(body, "supportRVForAdb")
                            + " supportScreenTouch=" + grab(body, "supportScreenTouch"));
                    // 8.132：车机 HUID 里藏着完整 MAC（CARBIT + 12 位 hex），DS625X 这类码里不给 mac 的车，
                    // 只能靠握手这一步把它反推出来，热点兜底才有 BSSID 可锁。
                    {
                        String hm = Proto.macFromHuid(carHuid);
                        if (hm != null) {
                            Proto.dashMacHint = hm;
                            if (Proto.ssidTailMatchesMac(Proto.DASH_SSID, hm)) {
                                log.line("[PXC反连] 握手反推 MAC " + hm + "（HUID " + carHuid + "）→ 与 SSID 末四位 "
                                        + Proto.ssidTail(Proto.DASH_SSID) + " 一致 ✓");
                            } else {
                                log.line("！[PXC反连] 握手反推 MAC " + hm + "（HUID " + carHuid + "）与 SSID 末四位 "
                                        + Proto.ssidTail(Proto.DASH_SSID) + " 不一致 —— 可能连到了另一台车");
                            }
                        } else if (carHuid != null && carHuid.length() > 0) {
                            log.line("·[PXC反连] HUID " + carHuid + " 不是 CARBIT+MAC 格式，反推不出 MAC（这类是咕咕行编号）");
                        }
                    }
                    // 真机 CarWith 收到车机信息后必须回一条 0x10011（CMD+1）+ 手机信息 JSON，
                    // 车机拿到这份“手机能力/身份”才会把“投屏”放出来。之前一直没回，所以它只握手不投。
                    byte[] info = phoneInfoJson().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    byte[] resp = new byte[16 + info.length];
                    le32(resp, 0, 0x00010011);
                    le32(resp, 4, 16 + info.length);
                    le32(resp, 8, 0x00010011 ^ (16 + info.length));
                    System.arraycopy(info, 0, resp, 16, info.length);
                    out.write(resp); out.flush();
                    lastBeat = System.currentTimeMillis();
                    log.line("[PXC反连] 已回 0x10011 手机信息 JSON（" + info.length + "B） pubkey="
                            + rsaPubKey().length() + "B encHUID=" + rsaEncHuid().length() + "B");
                    log.line("[PXC反连] 0x10011 全文: " + new String(info, java.nio.charset.StandardCharsets.UTF_8));
                    log.line("[PXC反连] 连接已建立并保持，等仪表自己开 RV 通道（0x40000 → MIRROR_START 0x30020）");
                    // 8.51：18:12 那三次重连全都止步在 0x10011 —— 仪表没再发 0x20000，我们也就一直没发过 APPSTATUS。
                    // 官方大概率是不等对方、回完手机信息就把前台状态推过去。这里补一刀：800ms 内没等到 0x20000 就主动发。
                    final Socket cs = c;
                    final java.io.OutputStream co = out;
                    new Thread(new Runnable() { @Override public void run() {
                        try { Thread.sleep(800); } catch (Throwable ignored) { }
                        if (cs.isClosed() || !running) return;
                        if (p2cSession) return;                      // 仪表自己开过控制通道了，不用补
                        try {
                            sendPxc(co, 0x00020020, appStatusJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            log.line("[PXC反连] 0x10011 之后 800ms 没等到 0x20000 → 主动补发 0x20020 APPSTATUS");
                        } catch (Throwable t) { }
                    } }, "pxc-appstatus").start();
                } else if (cmd == 0x00030020) { // R2A_MIRROR_START
                    int w = body.length >= 4 ? le32(body, 0) : 0;
                    int ctl = body.length >= 8 ? le32(body, 4) : 0;
                    roundSuccess = true;
                    log.line("★★ [PXC反连] MIRROR_START width=" + w + " controlType=" + ctl
                            + " —— 仪表要投屏了，接下来等它连 10711/10710");
                } else if (cmd == 0x00020000 || cmd == 0x00030000 || cmd == 0x00033000
                        || cmd == 0x00034000 || cmd == 0x00080000) {
                    // 仪表另开一条反向控制连接（P2C/RV 等 channel），它发 CONN_TYPE_xxx，
                    // CarWith 的分支是 cmd+1 原样写回，然后才 onConnect 继续往下。
                    int r = cmd + 1;
                    byte[] ack = new byte[16];
                    le32(ack, 0, r); le32(ack, 4, 16); le32(ack, 8, r ^ 16);
                    out.write(ack); out.flush();
                    alive = true; lastBeat = System.currentTimeMillis();
                    log.line("[PXC反连] 0x" + Integer.toHexString(cmd) + " → 已回 0x" + Integer.toHexString(r)
                            + "（反向控制通道建立）");
                    if (cmd == 0x00020000) {
                        p2cSession = true;
                        // 4.2 的结果已经证明：0x80010 发在 PXC 口上只会被车机判 AUTH_FAIL（那一族是蓝牙 SDP 用的）。
                        // CarWith 真正在“开始投屏”时发的是 ECP_P2C_APPSTATUS_FOREGROUND(0x20020)：
                        // 告诉车机“我这边已经在前台镜像了”，车机据此切到投屏页并开 RV 通道。
                        String st = appStatusJson();
                        sendPxc(out, 0x00020020, st.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        log.line("[PXC反连] 已发 0x20020 APPSTATUS_FOREGROUND（尺寸=" + FakeHu.targetW + "x"
                                + FakeHu.targetH + "，仪表" + (FakeHu.dashDeclared ? "已声明" : "还没声明，先用默认") + "）");
                        // 8.83：仪表还没报尺寸就先按默认发了，等它报上来再补一条真尺寸，别让 CarWith 一直按默认编。
                        if (!FakeHu.dashDeclared) {
                            final java.io.OutputStream co2 = out;
                            final Socket cs2 = c;
                            new Thread(new Runnable() { @Override public void run() {
                                if (!FakeHu.awaitDash(5000)) {
                                    log.line("[PXC反连] 5 秒内仪表没报尺寸，0x20020 保持默认 " + FakeHu.targetW + "x" + FakeHu.targetH);
                                    return;
                                }
                                if (cs2.isClosed() || !running) return;
                                try {
                                    String s2 = appStatusJson();
                                    sendPxc(co2, 0x00020020, s2.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                    log.line("[PXC反连] 仪表报尺寸后补发 0x20020（" + FakeHu.targetW + "x" + FakeHu.targetH + "）");
                                } catch (Throwable t) { }
                            } }, "pxc-appstatus-size").start();
                        }
                        // ECP_P2C_MIRROR_CONTROL(0x20590) 只有车机 supportFunction 带 PHONE_CONTROL_MIRROR
                        // (1073741824) 时 CarWith 才会发；本仪表 supportFunction=128 没这位，别乱发。
                        if ((carSupportFunction & 1073741824L) != 0) {
                            byte[] js = "{\"control\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            byte[] mc = new byte[16 + js.length];
                            le32(mc, 0, 0x00020590);
                            le32(mc, 4, 16 + js.length);
                            le32(mc, 8, 0x00020590 ^ (16 + js.length));
                            System.arraycopy(js, 0, mc, 16, js.length);
                            out.write(mc); out.flush();
                            log.line("[PXC反连] 已发 0x20590 MIRROR_CONTROL control=1（车机支持手机控投屏）");
                        } else {
                            log.line("[PXC反连] 跳过 0x20590（车机 supportFunction=" + carSupportFunction
                                    + " 不含 PHONE_CONTROL_MIRROR）");
                        }
                    }
                } else if (cmd == 0x00010690) {
                    // 8.107：车机问链路速率（body {"usbSpeed":0,"wifiSpeed":0}）。8.104/8.105 都回空包，
                    // 车机就在 CONNECT → 0x10010 → 0x10690 → 关 socket 里死循环，永远不开 0x20000 反向控制。
                    // 这里按真实链路回：USB 没走就给 0，WiFi 给当前链路协商速率（Mbps）。
                    int link = wifiLinkMbps();
                    String js = "{\"usbSpeed\":0,\"wifiSpeed\":" + link + "}";
                    sendPxc(out, 0x00010691, js.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    log.line("★★ [PXC反连] 0x10690 链路速率查询（车机给的是 "
                            + grab(body, "usbSpeed") + "/" + grab(body, "wifiSpeed") + "）→ 已回 0x10691 " + js);
                } else if (cmd == 0x00030010) {
                    // R2A_AUTH_HUID：车机用我们的公钥加密一段数据发过来，我们用私钥解开再回 cmd+1。
                    // 解不开就等于身份不被承认，会直接吃 AUTH_FAIL。
                    StringBuilder d = new StringBuilder();
                    boolean ok = rsaDecryptDump(body, d);
                    int r = cmd + 1;
                    byte[] ack = new byte[16];
                    le32(ack, 0, r); le32(ack, 4, 16); le32(ack, 8, r ^ 16);
                    out.write(ack); out.flush();
                    log.line("[PXC反连] AUTH_HUID 0x30010 " + body.length + "B → 私钥解密"
                            + (ok ? "成功 plain=" + d : "失败（密钥对不上）") + "，已回 0x30011");
                } else if ((cmd & 0xFF000000) == (int) 0x80000000L) {
                    // 0x8xxxxxxx 是车机的错误码族（0x80000010=AUTH_FAIL）。CarWith 对这类是
                    // ResponseExecute.None —— 绝不能回 cmd+1，一回头车机就会当成协议错并发命刷屏。
                    if (cmd == 0x80000010) {
                        roundAuthFails++;
                        if (++authFailCount <= 3) {
                            log.line("★★ [PXC反连] 车机 AUTH_FAIL(0x80000010) 第 " + authFailCount
                                    + " 次：它不认我们这层身份（0x10011 的 pubkey/encryptedHUID 或 token 不合规）");
                        }
                    } else {
                        log.line("[PXC反连] 车机错误码 0x" + Integer.toHexString(cmd) + " len=" + body.length + "（不回，避免刷屏）");
                    }
                } else if (cmd == 0x00040000) {
                    roundSuccess = true;
                    log.line("★★ [PXC反连] 收到 0x40000（仪表开 RV 通道了）len=" + body.length);
                } else if (cmd == 0x70000000 || cmd == 0x70000011) {
                    // 心跳/应答，不刷屏
                } else {
                    // 有几条是“要数据”的，不能回空包——回空包车机就当校验失败，接着回 AUTH_FAIL。
                    if (cmd == 0x00010450) {
                        // ECP_C2P_QUERY_TIME：车机对时。应答体照 CarWith 的 process() 拼。
                        java.util.TimeZone tz = java.util.TimeZone.getDefault();
                        long nowMs = System.currentTimeMillis();
                        // 8.126：完全照官方 net.easyconn.carman ECP_C2P_QUERY_TIME.process()：
                        //   time        = Calendar.getInstance(GMT).getTimeInMillis()  → 原始 epoch（UTC 毫秒）
                        //   currentTime = Calendar.getInstance(本地tz).getTimeInMillis() + tz.getOffset() → epoch+时区偏移
                        //   dateTime    = "dd:MM:yyyy HH:mm:ss:SSS"（官方最终写进去的就是冒号分隔这个格式）
                        long gmtMs = nowMs + tz.getOffset(nowMs);
                        String dt = new java.text.SimpleDateFormat("dd:MM:yyyy HH:mm:ss:SSS").format(new java.util.Date(nowMs));
                        String tj = "{\"time\":" + nowMs + ",\"currentTime\":" + gmtMs
                                + ",\"currentTimeZone\":\"" + tz.getID() + "\",\"dateTime\":\"" + dt + "\"}";
                        sendPxc(out, 0x00010451, tj.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        log.line("[PXC反连] 车机对时 → 已回 0x10451 " + tj);
                    } else if (cmd == 0x00010430) {
                        // ECP_C2P_QUERY_GPS(66608)。官方没有定位时回 {"status":false}，回空包它会每 2 秒再来一次。
                        String gj = "{\"status\":false}";
                        sendPxc(out, 0x00010431, gj.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        log.line("[PXC反连] 0x10430 QUERY_GPS → 已回 0x10431 " + gj);
                    } else if (cmd == 0x000103E0) {
                        // ECP_C2P_CHECK_SN：车机要授权校验，body 带自己的 SN。
                        // 手机要回 ECP_P2C_CHECK_SN_RESULT(0x201C0)，否则它认为这台车没授权。
                        String sn = grab(body, "sn");
                        String cs = grab(body, "client_set");
                        if ("?".equals(cs)) cs = "";
                        // 8.157：body 可能一个字节都没来（8.157 的半截体容忍），这时 sn 取不到，
                        // 用扫码存下的 sn 兜底，别把 "?" 当 id 回给仪表。
                        if (sn == null || sn.length() == 0 || "?".equals(sn)) {
                            sn = (Proto.DASH_SN != null && Proto.DASH_SN.length() > 0) ? Proto.DASH_SN : "EXAMPLE-SN";
                            log.line("[PXC反连] 车机 CHECK_SN body 空 → 用扫码 sn 兜底 " + sn);
                        }
                        String rj = "{\"isOk\":true,\"errCode\":0,\"errMsg\":\"\",\"id\":\"" + sn
                                + "\",\"client_set\":\"" + cs + "\"}";
                        sendPxc(out, 0x000201C0, rj.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        log.line("[PXC反连] 车机 CHECK_SN sn=" + sn + " → 已回 0x201C0 授权通过");
                        // 8.127：拿仪表自报的 sn 跟扫码存下的比一下——地址层面都是猜，这条才是硬证据
                        if (Proto.DASH_SN != null && Proto.DASH_SN.length() > 0 && sn != null
                                && sn.length() > 0 && !sn.equals(Proto.DASH_SN)) {
                            log.line("★ 注意：仪表自报 sn=" + sn + "，扫码记下的是 " + Proto.DASH_SN
                                    + " —— 可能连到了另一台车（投屏能用但身份不符）");
                        }
                        // 官方 ECP_P2C_JUMP_TO_CAR_PAGE(0x20480)：授权通过后手机要主动把车机切到“车机页”，
                        // 不点这一下仪表就干挂着不动（上一轮实车挂住了 3 分钟一帧不发）。
                        sendPxc(out, 0x00020480, "{\"page\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        log.line("[PXC反连] 已发 0x20480 JUMP_TO_CAR_PAGE page=1");
                    } else if (cmd % 2 == 1) {
                        // 车机的 ACK 都是奇数（官方 ServerCtrlExecuteThread 对奇数命令直接丢弃），
                        // 回一条 ACK 等于在协议上多插一帧，车机只会判错。这里一个字都不发。
                        log.line("[PXC反连] 收到 ACK 0x" + Integer.toHexString(cmd) + " len=" + body.length + "（不回）");
                    } else if ((cmd & 0xFF000000) != 0x60000000 && (cmd & 0xFF000000) != 0x70000000) {
                        int r = cmd + 1;
                        byte[] ack = new byte[16];
                        le32(ack, 0, r); le32(ack, 4, 16); le32(ack, 8, r ^ 16);
                        out.write(ack); out.flush();
                        log.line("[PXC反连] 未登记命令 0x" + Integer.toHexString(cmd) + " → 已回 0x"
                                + Integer.toHexString(r) + " 空应答");
                    }
                    log.line("[PXC反连] cmd=0x" + Integer.toHexString(cmd) + " len=" + body.length
                            + (body.length > 0 && body.length <= 300 ? " body=" + new String(body, java.nio.charset.StandardCharsets.UTF_8) : ""));
                }
            }
        } catch (Throwable t) {
            log.line("[PXC反连] 会话结束 " + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : "：" + t.getMessage()));
        } finally {
            if (pxcRvsSock == c) pxcRvsSock = null;
            rvsSocks.remove(c);
            try { c.close(); } catch (Throwable t) { }
        }
    }

    /** 读满 n 个字节，返回实际读到的字节数（对端关闭就提前返回）。 */
    private static int readFullyN(java.io.InputStream in, byte[] buf, int n) throws java.io.IOException {
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r <= 0) break;
            got += r;
        }
        return got;
    }

    /** 当前 WiFi 链路协商速率（Mbps）；拿不到就 0。给车机 0x10691 用。 */
    private static int wifiLinkMbps() {
        try {
            android.app.Activity a = FakeHu.curActivity;
            if (a == null) return 0;
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    a.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm == null) return 0;
            android.net.wifi.WifiInfo wi = wm.getConnectionInfo();
            if (wi == null) return 0;
            return wi.getLinkSpeed();      // Mbps，-1 表示未知
        } catch (Throwable t) { return 0; }
    }

    /** 从 JSON 里粗取一个字符串/数字字段，不做完整解析 */
    private static String grab(byte[] b, String key) {
        String s = new String(b, java.nio.charset.StandardCharsets.UTF_8);
        int i = s.indexOf("\"" + key + "\"");
        if (i < 0) return "?";
        int colon = s.indexOf(':', i);
        if (colon < 0) return "?";
        int j = colon + 1;
        while (j < s.length() && (s.charAt(j) == ' ' || s.charAt(j) == '\t' || s.charAt(j) == '\n')) j++;
        if (j >= s.length()) return "?";
        char q = s.charAt(j);
        if (q == '"') {
            int e = s.indexOf('"', j + 1);
            return e < 0 ? "?" : s.substring(j + 1, e);
        }
        int e = j;
        while (e < s.length() && ",}\n\r \t".indexOf(s.charAt(e)) < 0) e++;
        return s.substring(j, e);
    }

    private void acceptLoop(boolean ctrl) {
        try {
            ServerSocket ss = bindHard(ctrl ? RV_CTRL_PORT : RV_DATA_PORT, log);
            if (ctrl) ctrlSs = ss; else dataSs = ss;
            log.line("监听 :" + (ctrl ? RV_CTRL_PORT : RV_DATA_PORT) + " 已就绪（手机是服务端，等仪表连入）");
            while (running) {
                final Socket c = ss.accept();
                c.setTcpNoDelay(true);
                c.setKeepAlive(true);
                final String tag = ctrl ? "[控制口]" : "[数据口]";
                final boolean isCtrl = ctrl;
                log.line(tag + " 仪表连入 " + c.getInetAddress().getHostAddress());
                if (ctrl) { ctrlSock = c; ctrlClients++; } else { dataSock = c; dataClients++; }
                new Thread(new Runnable() { @Override public void run() {
                    if (isCtrl) ctrlSession(c, tag); else dataSession(c, tag);
                } }, "rig-sess").start();
            }
        } catch (Throwable t) {
            if (running) log.line("监听 :" + (ctrl ? RV_CTRL_PORT : RV_DATA_PORT) + " 停了 " + t);
        }
    }

    // ---------- 控制口 ----------
    private void ctrlSession(Socket c, String tag) {
        try {
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            byte[] h = new byte[8];
            while (running && !c.isClosed()) {
                if (!readFully(in, h, 8)) break;
                int cmd = le16(h, 0);
                int len = le16(h, 2);
                byte[] body = new byte[len];
                if (len > 0 && !readFully(in, body, len)) break;
                log.line(tag + " cmd=0x" + Integer.toHexString(cmd) + " len=" + len);
                switch (cmd) {
                    case REQ_RV_CONFIG_CAPTURE: onConfigCapture(body, out); break;
                    case REQ_GET_VERSION: {
                        byte[] r = new byte[8];
                        le32(r, 0, 5002); le32(r, 4, 1);
                        send(out, RLY_GET_VERSION, r);
                        break;
                    }
                    case REQ_HEARTBEAT: send(out, RLY_HEARTBEAT, null); break;
                    case REQ_RV_DATA_START:
                        streaming = true;
                        send(out, RLY_RV_DATA_START, null);
                        log.line(tag + " → 已回 113，开始供帧（等数据口来拉 114）");
                        break;
                    case REQ_SCREEN_EVENT: break;
                    case REQ_EXTEND: send(out, RLY_UN_SUPPORT, null); break;
                    case REQ_EXECUTE_SHELL: send(out, RLY_UN_SUPPORT, null); break;
                    default:
                        log.line(tag + " 未支持 cmd=0x" + Integer.toHexString(cmd));
                        send(out, RLY_UN_SUPPORT, null);
                        break;
                }
            }
        } catch (Throwable t) {
            log.line(tag + " 断开 " + t.getClass().getSimpleName());
        } finally {
            ctrlClients = Math.max(0, ctrlClients - 1);
            streaming = false;
            try { c.close(); } catch (Throwable t) { }
        }
    }

    private void onConfigCapture(byte[] b, OutputStream out) {
        try {
            int w = le16(b, 0), h = le16(b, 2);
            int fps = b.length >= 8 ? le32(b, 4) : 30;
            int enc = b.length >= 12 ? le32(b, 8) : 2;
            int displayId = b.length >= 16 ? (b[15] & 0xff) : 0;
            log.line("仪表要求 " + w + "x" + h + " @" + fps + "fps encoder=" + enc + " displayId=" + displayId);
            cfgW = (w / 16) * 16; cfgH = (h / 16) * 16; cfgFps = fps;
            setSize(cfgW, cfgH);
            cfgEncoder = 2; // H264
            byte[] r = new byte[8];
            le32(r, 0, cfgEncoder);
            r[4] = (byte) (cfgW & 0xff); r[5] = (byte) ((cfgW >> 8) & 0xff);
            r[6] = (byte) (cfgH & 0xff); r[7] = (byte) ((cfgH >> 8) & 0xff);
            send(out, RLY_RV_CONFIG_CAPTURE, r);
            log.line("→ 已回 17 接受 " + cfgW + "x" + cfgH);
        } catch (Throwable t) { log.line("× 解析 ReqConfigCapture 失败 " + t); }
    }

    // ---------- 数据口（拉模式） ----------
    private void dataSession(Socket c, String tag) {
        try {
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            byte[] h = new byte[8];
            while (running && !c.isClosed()) {
                if (!readFully(in, h, 8)) break;
                int cmd = le16(h, 0);
                int len = le16(h, 2);
                if (len > 0) { byte[] b = new byte[len]; if (!readFully(in, b, len)) break; }
                if (cmd != REQ_RV_DATA_NEXT) {
                    log.line(tag + " 意外 cmd=0x" + Integer.toHexString(cmd));
                    continue;
                }
                byte[] f = frames.poll(2, TimeUnit.SECONDS);
                int n = f == null ? 0 : f.length;
                byte[] pre = new byte[4];
                le32(pre, 0, n);
                out.write(pre);
                if (f != null) out.write(f);
                out.flush();
                if (f != null) {
                    framesPushed++; bytesPushed += n;
                    if (framesPushed == 1 || framesPushed % 60 == 0) {
                        log.line(tag + " 已供 " + framesPushed + " 帧 / " + (bytesPushed / 1024) + "KB"
                                + (framesPushed == 1 ? "（首帧 " + n + "B）" : ""));
                    }
                }
            }
        } catch (Throwable t) {
            log.line(tag + " 断开 " + t.getClass().getSimpleName());
        } finally {
            dataClients = Math.max(0, dataClients - 1);
            try { c.close(); } catch (Throwable t) { }
        }
    }

    /** 把 CarWith 的一帧 H264（Annex-B）放进待取队列 */
    public void pushFrame(byte[] annexB) {
        if (!running || annexB == null || annexB.length == 0) return;
        if (dataClients == 0 || !streaming) return;
        if (!frames.offer(annexB)) { frames.poll(); frames.offer(annexB); }
    }

    private void statusLoop() {
        int tick = 0;
        while (running) {
            try { Thread.sleep(5000); } catch (Throwable t) { break; }
            tick++;
            if (rvSent == 0 && tick % 2 == 0) {
                log.line("… 还没推过帧（控制口 " + ctrlClients + " 台 / RV 已推 " + rvSent + " 帧）");
            }
        }
    }

    public void stop() {
        running = false;
        streaming = false;
        try { Transcode.stop(); } catch (Throwable ignored) { }
        try { if (ctrlSock != null) ctrlSock.close(); } catch (Throwable t) { }
        try { if (dataSock != null) dataSock.close(); } catch (Throwable t) { }
        try { if (ctrlSs != null) ctrlSs.close(); } catch (Throwable t) { }
        try { if (pxcSock != null) pxcSock.close(); } catch (Throwable t) { }
        try { if (pxcRvsSock != null) pxcRvsSock.close(); } catch (Throwable t) { }
        try { if (pxcRvsSs != null) pxcRvsSs.close(); } catch (Throwable t) { }
        try { if (dataSs != null) dataSs.close(); } catch (Throwable t) { }
        synchronized (legacySs) {
            for (ServerSocket l : legacySs) { try { l.close(); } catch (Throwable t) { } }
            legacySs.clear();
        }
        synchronized (rvsSocks) {
            for (Socket c : rvsSocks) { try { c.close(); } catch (Throwable t) { } }
            rvsSocks.clear();
        }
        rvArmed = false;
        ctrlSock = null; dataSock = null; ctrlSs = null; dataSs = null;
        frames.clear();
        if (log != null) log.line("投屏已停止，本次共推给仪表 " + rvSent + " 帧（含重发关键帧）/ " + (rvBytes / 1024) + "KB"
                + "（CarWith 原帧 " + rvCarCount + " / 关键帧 " + rvKey + " / 丢 " + rvDropped
                + (rvDroppedIdle > 0 ? "（另有 " + rvDroppedIdle + " 帧是仪表停拉后空灌丢弃，不算跟不上）" : "")
                + " / 重同步 " + rvGaps + "）");
    }

    // ---------- 小工具 ----------
    private void send(OutputStream out, short cmd, byte[] body) {
        try {
            int len = body == null ? 0 : body.length;
            byte[] h = new byte[8];
            h[0] = (byte) (cmd & 0xff); h[1] = (byte) ((cmd >> 8) & 0xff);
            h[2] = (byte) (len & 0xff); h[3] = (byte) ((len >> 8) & 0xff);
            // token 固定 0（CarWith 自己发的时候也是 0）
            out.write(h);
            if (body != null) out.write(body);
            out.flush();
        } catch (Throwable t) { log.line("× 回复 cmd=0x" + Integer.toHexString(cmd) + " 失败 " + t); }
    }

    /** 8.60：从已经读到第 got 字节的位置继续补满 n 字节（用于读超时后接着读半个头）。 */
    private static boolean readFullyFrom(InputStream in, byte[] b, int got, int n) throws java.io.IOException {
        // 8.149：这个方法是在 catch(SocketTimeout) 里调的，它自己再抛超时就会直接冲出 catch，
        // 会话被 "SocketTimeoutException: Read timed out" 收掉（8 行头只到一半就会这样）。
        long deadline = System.currentTimeMillis() + 5000;
        while (got < n) {
            int r;
            try {
                r = in.read(b, got, n - got);
            } catch (java.net.SocketTimeoutException te) {
                if (System.currentTimeMillis() >= deadline) return false;
                continue;
            }
            if (r <= 0) return false;
            got += r;
        }
        return true;
    }

    private static boolean readFully(InputStream in, byte[] b, int n) throws java.io.IOException {
        // 8.149：1.2 秒读超时不能当成"帧坏了"——8.145 只兜住了无帧头 JSON 那一条路，
        // 普通帧体这里仍会把 SocketTimeoutException 抛出去，整个 PXC 会话被收掉，
        // 仪表随即撤 10920/10921（12-03 15:06:15.649 两条会话同时死于 Read timed out）。
        // 现在把读超时当"它还没写完"，最多陪等 5 秒。
        return readFullyCount(in, b, n, 5000) >= n;
    }

    /** 8.157：返回实际读到的字节数，好让调用点在"帧体只来半截"时还能按已收字节办事。 */
    private static int readFullyCount(InputStream in, byte[] b, int n, long budgetMs) throws java.io.IOException {
        int got = 0;
        long deadline = System.currentTimeMillis() + budgetMs;
        while (got < n) {
            int r;
            try {
                r = in.read(b, got, n - got);
            } catch (java.net.SocketTimeoutException te) {
                if (System.currentTimeMillis() >= deadline) return got;
                continue;
            }
            if (r <= 0) return got;
            got += r;
        }
        return got;
    }

    private static void le32(byte[] b, int off, int v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16); b[off + 3] = (byte) (v >> 24);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static int le16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }
}
