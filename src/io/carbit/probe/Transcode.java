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
 * 走的是零拷贝的 GPU 通路：decoder.setOutputSurface(encoder.createInputSurface())，
 * 中间不经过 CPU 像素缓冲，功耗比“解码到 ImageReader 再喂编码器”低得多。
 *
 * 任何一步失败都返回 false，让 Rig 自动退回透传，绝不因为这条路把投屏搞死。
 */
public final class Transcode {

    private static MediaCodec dec, enc;
    private static Surface encSurface;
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

    public static boolean isOn() { return ok; }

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
            byte[] csd = csdPs;
            if (csd != null && csd.length > 0) {
                try { dff.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd)); } catch (Throwable ignored) { }
            }
            dec = MediaCodec.createDecoderByType("video/avc");
            dec.configure(dff, encSurface, null, 0);
            dec.start();

            fedFrames = 0; outFrames = 0; dropIn = 0; decOut = 0; csdHead = null;
            startedAt = System.currentTimeMillis(); sawFormat = false;
            statFed = 0; statOut = 0; statDec = 0; statDrop = 0; lastStatAt = System.currentTimeMillis();
            lastIdrAt = 0;
            ok = true; running = true;
            drainThread = new Thread(new Runnable() { @Override public void run() { drainLoop(); } }, "tx-drain");
            drainThread.start();
            if (log != null) log.line("· 转码解码器按源 " + dwDec + "x" + dhDec + " 建（SPS 解析值），编码器 " + width + "x" + height);
            if (log != null) log.line("· 推流模式=转码：已起解码器 + 编码器（" + width + "x" + height
                    + " @" + fps + "，" + (bitrate / 1024) + "kbps CBR，Baseline，2 秒一个 IDR），零拷贝 Surface 通路");
            return true;
        } catch (Throwable t) {
            if (log != null) log.line("× 转码通路起不来（" + t.getClass().getSimpleName() + ":" + t.getMessage()
                    + "）→ 本轮退回透传，画面不受影响");
            stop();
            return false;
        }
    }

    public static synchronized void stop() {
        running = false; ok = false;
        Thread d = drainThread; drainThread = null;
        try { if (d != null && d != Thread.currentThread()) d.join(300); } catch (Throwable ignored) { }
        // 8.70：stop 抛异常时 release 一定要跑，否则一路泄漏一个 MediaCodec，
        // 重开几次之后新编码器就再也吐不出帧（表现：解出 N / 编出 0）。
        if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } try { dec.release(); } catch (Throwable ignored) { } }
        dec = null;
        if (enc != null) { try { enc.stop(); } catch (Throwable ignored) { } try { enc.release(); } catch (Throwable ignored) { } }
        enc = null;
        try { if (encSurface != null) encSurface.release(); } catch (Throwable ignored) { }
        encSurface = null;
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
            long pts = fedFrames * (1000000L / fps);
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

    private static void drainDecoder() {
        try {
            while (true) {
                int i = dec.dequeueOutputBuffer(info, 0);
                if (i >= 0) {
                    decOut++;
                    dec.releaseOutputBuffer(i, true);   // true = 直接送到编码器那块 Surface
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

    private static void drainLoop() {
        while (running) {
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
                    log.line("   ⇄ 转码：5s 内 喂 " + dFed + " / 解出 " + dDec + " / 编出 " + dOut
                            + " / 入口丢 " + dDrop + "（累计 " + fedFrames + "→" + outFrames + "）");
                    statFed = fedFrames; statOut = outFrames; statDec = decOut; statDrop = dropIn;
                    lastStatAt = now;
                }
                int i = enc.dequeueOutputBuffer(info, 2000);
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
                if (running && log != null) {
                    log.line("× 转码出帧出错（" + t.getClass().getSimpleName() + "）→ 退回透传");
                }
                if (running) { ok = false; running = false; }
            }
        }
    }
}
