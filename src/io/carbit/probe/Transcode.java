package io.carbit.probe;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 8.53：CarWithin 那种“全解析推流”。
 *
 * 和现在的透传模式的差别：
 *   透传 = 把 CarWith 编好的 H.264 原样转发给仪表。GOP、参考链、帧率全是 CarWith 说了算，
 *          源 29fps 比仪表拉的 26~27fps 快，多出来的帧只能硬丢，一丢就断参考链。
 *   转码 = 把 CarWith 的帧解到 Surface 上，再自己重编一路。参考链由我们闭合，
 *          每秒强制一个 IDR，帧率、码率、GOP 全在手里，丢帧不再花屏。
 *
 * 8.114：缩放不再交给解码器（video-scaling-mode 很多 SoC 不认，源≠目标时就是整屏斜条纹花屏），
 * 改成 decoder → SurfaceTexture → GlScaler 铺满目标尺寸 → encoder 输入 Surface。
 * 全程 GPU，不落 CPU 像素缓冲；点对点时根本不进这条路（Rig 尺寸一致就走透传）。
 *
 * 任何一步失败都返回 false，让 Rig 自动退回透传，绝不因为这条路把投屏搞死。
 */
public final class Transcode {

    private static MediaCodec dec, enc;
    private static Surface encSurface;
    private static GlScaler gl;      // 8.114：解码 → GPU 强制缩放 → 编码
    private static volatile boolean ok = false, running = false;
    private static Thread drainThread;
    private static int width = 1024, height = 608, fps = 28, bitrate = 2621440;
    private static long fedFrames, outFrames, dropIn, lastIdrAt, decOut, lastStatAt;
    private static long statFed, statOut, statDec, statDrop;
    private static long startedAt;      // 8.70：这一路 Transcode 起来的时刻，给“编出 0”自愈用
    private static int restarts;        // 8.70：因尺寸不一致重开的次数，最多 2 次
    private static boolean sawFormat;
    private static byte[] csdHead;
    private static Net.Log log;
    private static final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    /** 8.121：码率自动挡。curKbps 是当前真正在用的码率，autoLo/autoHi 是这轮允许自动调的上下限。 */
    private static volatile int curKbps = 2621;
    private static volatile int autoLo = 1500, autoHi = 6000;
    /** 8.121：Rig 每 5 秒把待推队列深度递进来，自动挡靠它判断"链路还吃不吃得下"。 */
    private static volatile int linkQ = -1;
    /** 8.158：跳帧目标深度与跳帧计数（见 shouldEncode）。 */
    private static volatile int skipTarget = 12;
    private static int skipN = 0;
    private static long decSkip = 0;
    private static volatile int brUp = 0, brDown = 0;   // 累计升/降次数，给日志和排查用
    private static long statBytes, outBytes;
    /** 8.103：每一路转码的代号。旧 drain 线程拿旧代号回来时报错，不许再把新一路打死。 */
    private static int gen;
    /** 8.103：这一路起来的时刻（纳秒），给解码器 PTS 用真实时间，不再用 帧号/fps 推算。 */
    private static long startNs;

    public static boolean isOn() { return ok; }

    /** 8.121：当前编码码率（kbps）。 */
    public static int curKbps() { return curKbps; }

    /** 8.121：透传给自动挡看的链路状态——待推队列里还有几帧没被仪表拉走。 */
    public static void linkStat(int queueDepth) { linkQ = queueDepth; }

    public static int curW() { return width; }

    public static int curH() { return height; }

    /** 8.71：CarWith 的 SPS/PPS。解码器必须靠它配置，否则进来的第一帧若是 P 帧就一直等参数集，
     *  表现就是日志里的「解出 0 / 参数集没出」——8.70 在 16:56 那轮正是这样被自愈判死的。 */
    private static volatile byte[] csdPs;
    public static void setCsd(byte[] ps) { if (ps != null && ps.length > 0) csdPs = ps; }

    /** 8.72：源流真实尺寸（SPS 实测）。编码器按仪表尺寸建，解码器按这个尺寸建，由解码器缩到 Surface。 */
    public static volatile int srcW, srcH;
    public static void setSrcSize(int w, int h) { if (w > 0 && h > 0) { srcW = w; srcH = h; } }

    /** 8.70：发现真实出流尺寸和编解码器尺寸不一致时，按真实尺寸重开一路（有次数上限，防抖）。 */
    public static synchronized void restartForSize(int w, int h, int br, Net.Log lg) {
        if (restarts >= 2) return;
        if (System.currentTimeMillis() - startedAt < 1500) return;
        restarts++;
        if (lg != null) lg.line("· 转码尺寸对齐：按 CarWith 实际 " + w + "x" + h + " 重开编解码器（第 "
                + restarts + " 次）");
        start(w, h, br, lg);
    }

    private static String safeGet(MediaFormat f, String k) {
        try { if (f.containsKey(k)) return String.valueOf(f.getInteger(k)); } catch (Throwable ignored) { }
        return "?";
    }

    public static String statusText() {
        if (!ok) return "转码未启动";
        return "转码中 " + width + "x" + height + "@" + fps + "，源 " + fedFrames
                + " 帧 → 出 " + outFrames + " 帧，入口丢 " + dropIn;
    }

    public static synchronized boolean start(int w, int h, int br, Net.Log lg) {
        stop();
        log = lg;
        if (w > 0 && h > 0) { width = w; height = h; }
        if (br > 0) bitrate = br;
        try {
            MediaFormat of = MediaFormat.createVideoFormat("video/avc", width, height);
            of.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            of.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            of.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            of.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            // 8.54：第一版没指定 profile，编码器自己挑了个 High，仪表那边很可能掉进软件解码，
            // 表现出来就是"我们队列一直满、它只肯拉 18~19fps"。官方包里是 Baseline，这里照抄。
            try { of.setInteger(MediaFormat.KEY_PROFILE,
                    android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline); } catch (Throwable ignored) { }
            try { of.setInteger(MediaFormat.KEY_LEVEL,
                    android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel4); } catch (Throwable ignored) { }
            try { of.setInteger("max-b-frames", 0); } catch (Throwable ignored) { }
            try {
                of.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            } catch (Throwable ignored) { }
            enc = MediaCodec.createEncoderByType("video/avc");
            enc.configure(of, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encSurface = enc.createInputSurface();
            enc.start();

            int dwDec = srcW > 0 ? srcW : width, dhDec = srcH > 0 ? srcH : height;
            MediaFormat dff = MediaFormat.createVideoFormat("video/avc", dwDec, dhDec);
            // 8.103：csd 拆开塞。extractPs 给的是一段 SPS+PPS 拼接，个别厂商解码器只认
            // csd-0=SPS、csd-1=PPS，塞一起会当成坏参数集，首帧就报错。
            byte[][] splitted = splitCsd(csdPs);
            if (splitted != null) {
                try { dff.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(splitted[0])); } catch (Throwable ignored) { }
                if (splitted.length > 1 && splitted[1] != null) {
                    try { dff.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(splitted[1])); } catch (Throwable ignored) { }
                }
            } else if (csdPs != null && csdPs.length > 0) {
                try { dff.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csdPs)); } catch (Throwable ignored) { }
            }
            // 8.114：解码器输出到 GL 纹理，再由 GlScaler 铺满目标尺寸写进编码器 Surface。
            // 这样缩放由我们保证，不再赌厂商解码器认不认 video-scaling-mode。
            gl = GlScaler.create(encSurface, dwDec, dhDec, width, height);
            Surface decOutSurface = gl.surface();
            dec = MediaCodec.createDecoderByType("video/avc");
            dec.configure(dff, decOutSurface, null, 0);
            dec.start();

            curKbps = bitrate / 1000;
            // 自动挡范围：下不低过仪表要求的一半（再低就真糊了），上不超过 1.5 倍且封顶 8000kbps。
            // 仪表一般报 4194304，落下来就是 2098~6291kbps 的可用区间。
            autoLo = Math.max(1000, curKbps * 6 / 10);
            autoHi = Math.min(8000, Math.max(curKbps * 3 / 2, curKbps + 800));
            brUp = 0; brDown = 0;
            fedFrames = 0; outFrames = 0; dropIn = 0; decOut = 0; csdHead = null;
            startedAt = System.currentTimeMillis(); sawFormat = false;
            startNs = System.nanoTime();
            statFed = 0; statOut = 0; statDec = 0; statDrop = 0; lastStatAt = System.currentTimeMillis();
            lastIdrAt = 0;
            final int g = gen = gen + 1;
            ok = true; running = true;
            drainThread = new Thread(new Runnable() { @Override public void run() { drainLoop(g); } }, "tx-drain");
            drainThread.start();
            if (log != null) log.line("· 转码解码器按源 " + dwDec + "x" + dhDec + " 建（SPS 解析值），编码器 " + width + "x" + height
                    + "（源≠目标，GPU 强制缩放铺满，不信解码器）");
            if (log != null) log.line("· 推流模式=转码：已起解码器 + GPU 缩放 + 编码器（" + width + "x" + height
                    + " @" + fps + "，" + (bitrate / 1024) + "kbps CBR，Baseline，2 秒一个 IDR）");
            return true;
        } catch (Throwable t) {
            if (log != null) {
                log.line("× 转码通路起不来（" + t.getClass().getSimpleName() + ":" + t.getMessage()
                        + "）→ 本轮退回透传，画面会花屏");
                log.line("   ↳ " + stackHead(t, 4));
            }
            stop();
            return false;
        }
    }

    /** 8.103：异常只打类名等于没打。取前几帧栈，定位到底是 configure / start / 渲染哪一步。 */
    private static String stackHead(Throwable t, int n) {
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = t.getStackTrace();
        for (int i = 0; i < st.length && i < n; i++) {
            if (i > 0) sb.append(" ← ");
            sb.append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
        }
        return sb.toString();
    }

    /** 8.103：把 SPS+PPS 拼在一起的参数集拆成 [[SPS],[PPS]]；拆不出来返回 null，由调用方整段塞 csd-0。 */
    private static byte[][] splitCsd(byte[] ps) {
        if (ps == null || ps.length < 8) return null;
        byte[] sps = null, pps = null;
        int n = ps.length, i = 0;
        while (i + 3 < n) {
            int sc = 0;
            if (ps[i] == 0 && ps[i + 1] == 0 && ps[i + 2] == 1) sc = 3;
            else if (ps[i] == 0 && ps[i + 1] == 0 && ps[i + 2] == 0 && ps[i + 3] == 1) sc = 4;
            if (sc == 0) { i++; continue; }
            int t = ps[i + sc] & 0x1f;
            int end = n;
            for (int j = i + sc + 1; j + 2 < n; j++) {
                if (ps[j] == 0 && ps[j + 1] == 0 && (ps[j + 2] == 1 || (ps[j + 2] == 0 && j + 3 < n && ps[j + 3] == 1))) {
                    end = j; break;
                }
            }
            if (t == 7 && sps == null) { sps = java.util.Arrays.copyOfRange(ps, i, end); }
            else if (t == 8 && pps == null) { pps = java.util.Arrays.copyOfRange(ps, i, end); }
            i = end;
        }
        if (sps == null) return null;
        return pps == null ? new byte[][]{sps} : new byte[][]{sps, pps};
    }

    public static synchronized void stop() {
        running = false; ok = false;
        Thread d = drainThread; drainThread = null;
        // 8.103：原来只 join 300ms，而 drain 线程阻塞在 dequeueOutputBuffer(2000) 里，join 必然超时
        // → 下面把 dec/enc release 掉，旧线程还在用，就抛 ISE；旧线程又把 ok 打成 false，
        // 顺手把刚起的新一路打死（日志里「起转码 → 13 毫秒后 转码出帧出错」就是这个）。
        try { if (d != null && d != Thread.currentThread()) d.join(1500); } catch (Throwable ignored) { }
        // 8.70：stop 抛异常时 release 一定要跑，否则一路泄漏一个 MediaCodec，
        // 重开几次之后新编码器就再也吐不出帧（表现：解出 N / 编出 0）。
        if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } try { dec.release(); } catch (Throwable ignored) { } }
        dec = null;
        if (enc != null) { try { enc.stop(); } catch (Throwable ignored) { } try { enc.release(); } catch (Throwable ignored) { } }
        enc = null;
        try { if (encSurface != null) encSurface.release(); } catch (Throwable ignored) { }
        encSurface = null;
        if (gl != null) { try { gl.release(); } catch (Throwable ignored) { } }
        gl = null;
        csdHead = null;
    }

    /** 把 CarWith 的一帧塞进解码器。返回 false 表示这条路不可用，调用方应该走透传。 */
    public static boolean feed(byte[] p) {
        if (!ok || dec == null) return false;
        try {
            int idx = dec.dequeueInputBuffer(0);
            if (idx < 0) { dropIn++; drainDecoder(); return true; }   // 解码器排满了，丢这一帧，不阻塞取流线程
            ByteBuffer buf = dec.getInputBuffer(idx);
            if (buf == null) { dropIn++; return true; }
            buf.clear();
            buf.put(p);
            // 8.103：PTS 用真实时间。之前按 帧号/28fps 推，源实际只出 11fps，
            // 编码器的时间轴比真实时间快 2.5 倍，按 2 秒一个 IDR 就变成 0.8 秒一个，
            // 码率被 IDR 挤爆，仪表那边看着就像码流乱跳。
            long pts = Math.max(0, (System.nanoTime() - startNs) / 1000L);
            dec.queueInputBuffer(idx, 0, p.length, pts, 0);
            fedFrames++;
            drainDecoder();
            return true;
        } catch (Throwable t) {
            if (log != null) log.line("× 转码喂帧出错（" + t.getClass().getSimpleName() + "）→ 退回透传");
            ok = false;
            return false;
        }
    }

    /** 8.158：按待推队列深度决定这一帧要不要送进编码器。
     *  队列不深就全送；深了按比例跳（先 5 跳 1，再 3 跳 1，很堵就 2 跳 1），把产量压回仪表的拉取速度。 */
    private static boolean shouldEncode() {
        int q = linkQ;
        if (q < 0) return true;                    // 还没喂过队列深度，照常全送
        if (q <= skipTarget + 2) { skipN = 0; return true; }
        int every = q >= skipTarget + 8 ? 2 : (q >= skipTarget + 4 ? 3 : 5);
        if (++skipN >= every) { skipN = 0; return false; }
        return true;
    }

    /** 8.158：跳帧目标深度——由 Rig 每轮告诉转码"现在希望队列稳在几帧"。 */
    public static void setSkipTarget(int frames) { skipTarget = frames; }

    private static void drainDecoder() {
        try {
            while (true) {
                int i = dec.dequeueOutputBuffer(info, 0);
                if (i >= 0) {
                    decOut++;
                    // 8.158：链路消化不动时，在这里"跳过"整帧，而不是到 10920 出口去丢已经编好的 P 帧。
                    // 关键区别：解码出来的每一帧都是完整图像，编码器只参考"自己上一帧编码结果"，
                    // 所以这里少喂一帧，编出来的码流参考链依然是连的；而在出口丢 P 帧，
                    // 后面那些 P 帧全都参考着一个永远到不了的帧 → 仪表上就是一片一片的方块花屏。
                    boolean toEnc = shouldEncode();
                    if (toEnc) dec.releaseOutputBuffer(i, true);    // true = 直接送到编码器那块 Surface
                    else { decSkip++; dec.releaseOutputBuffer(i, false); }
                } else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // 8.76：解码器报出来的真实源尺寸，拿它纠正触控空间（SPS 解析可能读错）
                    try {
                        MediaFormat f = dec.getOutputFormat();
                        int w = f.getInteger(MediaFormat.KEY_WIDTH);
                        int h = f.getInteger(MediaFormat.KEY_HEIGHT);
                        H264Preview.forceSize(w, h, "解码器实测源尺寸");
                    } catch (Throwable ignored) { }
                } else {
                    break;
                }
            }
        } catch (Throwable ignored) { }
    }

    /** 8.121：热改编码码率。setParameters 在 8.x 各厂商编码器上都支持，失败就把码率打回去，绝不抛。 */
    private static boolean applyBitrate(int kbps) {
        if (enc == null) return false;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaFormat.KEY_BIT_RATE, kbps * 1000);
            enc.setParameters(b);
            curKbps = kbps;
            return true;
        } catch (Throwable t) {
            if (log != null) log.line("   × 码率自动挡改不动（" + t.getClass().getSimpleName() + "）→ 保持 " + curKbps + "kbps");
            autoLo = curKbps; autoHi = curKbps;   // 这台机子改不了就别每 5 秒撞一次
            return false;
        }
    }

    private static void drainLoop(int g) {
        while (running && g == gen) {
            try {
                long now = System.currentTimeMillis();
                // 8.70：自愈——解码器在吃帧、编码器 4 秒一帧不吐，就认定这一路废了，
                // 主动退回透传。以前这种情况会一直卡在「编出 0」，仪表拿不到画面就一直重连。
                if (outFrames == 0 && fedFrames > 40 && now - startedAt > 4000) {
                    if (log != null) log.line("× 转码 4 秒编出 0 帧（解出 " + decOut + "，参数集"
                            + (sawFormat ? "已出" : "没出") + "，" + width + "x" + height
                            + "）→ 自动退回透传，画面继续，只是不再重编码");
                    ok = false; running = false;
                    final Net.Log lg2 = log;
                    new Thread(new Runnable() { @Override public void run() { stop(); } }, "tx-fallback").start();
                    return;
                }
                if (now - lastIdrAt > 1000) {
                    lastIdrAt = now;
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    try { enc.setParameters(b); } catch (Throwable ignored) { }
                }
                if (log != null && now - lastStatAt >= 5000) {
                    long dFed = fedFrames - statFed, dOut = outFrames - statOut,
                            dDec = decOut - statDec, dDrop = dropIn - statDrop;
                    // 8.140：自动挡整个拿掉。码率只按车机请求固定，全程不升降——
                    // 8.121 的降档在 12-03 08:14 那轮里每降一次仪表就掉一次拉帧，代价远大于收益。
                    // 下面只把实测码率打出来做对照（看编码器有没有撒谎），不再动参数。
                    long dBytes = outBytes - statBytes;
                    int realKbps = (int) (dBytes * 8 / 5 / 1000);
                    int q = linkQ;
                    log.line("   ⇄ 转码：5s 内 喂 " + dFed + " / 解出 " + dDec + " / 编出 " + dOut
                            + " / GPU缩放 " + (gl == null ? 0 : gl.frameCount()) + " 帧"
                            + " / 入口丢 " + dDrop + " / 链路跳帧 " + decSkip
                            + "（累计 " + fedFrames + "→" + outFrames + "，"
                            + curKbps + "kbps 固定 实测 " + realKbps + "kbps / 队列 "
                            + (q < 0 ? "?" : String.valueOf(q)) + " / 跳帧目标 " + skipTarget + "）");
                    statFed = fedFrames; statOut = outFrames; statDec = decOut; statDrop = dropIn;
                    statBytes = outBytes;
                    lastStatAt = now;
                }
                int i = enc.dequeueOutputBuffer(info, 300);   // 8.103：2000ms 太长，stop 的 join 永远等不到它退出
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = enc.getOutputFormat();
                    ByteBuffer a = f.getByteBuffer("csd-0");
                    ByteBuffer b = f.getByteBuffer("csd-1");
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    if (a != null) { byte[] t = new byte[a.remaining()]; a.get(t); bo.write(t, 0, t.length); }
                    if (b != null) { byte[] t = new byte[b.remaining()]; b.get(t); bo.write(t, 0, t.length); }
                    csdHead = bo.size() > 0 ? bo.toByteArray() : null;
                    sawFormat = true;
                    if (log != null) log.line("· 转码输出参数集 " + (csdHead == null ? "无" : csdHead.length + "B")
                            + " profile=" + safeGet(f, MediaFormat.KEY_PROFILE)
                            + " level=" + safeGet(f, MediaFormat.KEY_LEVEL)
                            // 8.131：只加取证，不改任何编码参数——糊的时候要先看编码器到底认没认 4096kbps/CBR
                            + " bitrate=" + safeGet(f, MediaFormat.KEY_BIT_RATE)
                            + " brmode=" + safeGet(f, "bitrate-mode")
                            + " fps=" + safeGet(f, MediaFormat.KEY_FRAME_RATE)
                            + " " + safeGet(f, MediaFormat.KEY_WIDTH) + "x" + safeGet(f, MediaFormat.KEY_HEIGHT)
                            + "（关键帧前会自带，供仪表解码器初始化）");
                    lastStatAt = System.currentTimeMillis();
                    continue;
                }
                if (i < 0) continue;
                ByteBuffer ob = enc.getOutputBuffer(i);
                if (ob == null || info.size <= 0) { enc.releaseOutputBuffer(i, false); continue; }
                ob.position(info.offset);
                byte[] d = new byte[info.size];
                ob.get(d);
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                enc.releaseOutputBuffer(i, false);
                outFrames++;
                outBytes += info.size;
                // 8.114：还没拿到编码器自己的参数集时，关键帧一律不发。
                // 否则 Rig 会按“关键帧没带 SPS”去补 CarWith 那份源尺寸 SPS，仪表解码器又会被拽回源尺寸。
                if (key && csdHead == null) continue;
                byte[] payload;
                if (key && csdHead != null) {
                    payload = new byte[csdHead.length + d.length];
                    System.arraycopy(csdHead, 0, payload, 0, csdHead.length);
                    System.arraycopy(d, 0, payload, csdHead.length, d.length);
                } else {
                    payload = d;
                }
                Rig.onTxFrame(payload, key);
            } catch (Throwable t) {
                // 8.103：代号不是当前这一路（旧线程被 stop 掐醒），只退自己，不许碰新的 ok/running，
                // 更不能往日志里写"转码出帧出错"骗人。
                if (g != gen) return;
                if (running && log != null) {
                    log.line("× 转码出帧出错（" + t.getClass().getSimpleName() + ":" + t.getMessage()
                            + "，喂 " + fedFrames + " / 解 " + decOut + " / 编 " + outFrames
                            + "，源 " + srcW + "x" + srcH + " → " + width + "x" + height + "）");
                    log.line("   ↳ " + stackHead(t, 4));
                }
                if (running) { ok = false; running = false; }
            }
        }
    }
}
