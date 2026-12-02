package io.carbit.probe;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.view.Surface;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * CarLife Video 通道（Annex-B H264）→ MediaCodec 硬解 → TextureView 预览。
 * 帧内为 Annex-B（00 00 00 01 起始码），首帧带 SPS/PPS，作为 csd-0/csd-1 交给解码器。
 */
public class H264Preview {

    public interface Sink { void log(String s); }

    private static final int MAX_QUEUE = 120;

    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(MAX_QUEUE);
    private final Sink sink;
    private TextureView textureView;
    private Surface surface;
    private MediaCodec codec;
    private volatile boolean running;
    private Thread worker;

    private byte[] sps, pps;
    // 默认值就是 CarWith 实际出流尺寸（VIDEO_W/H = 1024x608）：SPS 解析失败也不会拿错尺寸去 configure
    private int width = 1024, height = 608;
    private long framesIn, framesOut;
    private long ptsUs = 0;
    private boolean warnedSurface = false;
    private volatile boolean staleCodec;
    /** 8.136：codec 的所有 native 调用都过这把锁。
     *  12-02 22:47 重连时出现「IllegalStateException: Invalid to call at Uninitialized state」——
     *  stop() 的 join 只等 1.5 秒，解码线程还在 dequeueInputBuffer 里时 releaseCodec 就把 codec 拆了，
     *  之后的 queueInputBuffer/dequeueOutputBuffer 全落在已释放对象上。加锁后这个竞态消失。 */
    private final Object codecLock = new Object();

    public H264Preview(Sink s) { this.sink = s; }

    public void attach(TextureView tv) {
        textureView = tv;
        if (tv.isAvailable() && tv.getSurfaceTexture() != null) {
            surface = new Surface(tv.getSurfaceTexture());
            log("预览 Surface 直接就绪");
        }
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                surface = new Surface(st);
                applyAspect();
                log("预览 Surface 就绪 " + w + "x" + h);
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { applyAspect(); }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                try { if (surface != null) surface.release(); } catch (Throwable t) { }
                surface = null;
                // 关键：surface 没了必须把解码器一起丢掉，否则回来时还在往死 surface 上画 -> 黑屏
                staleCodec = true;
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
    }

    /** 16:9 画面按比例居中，避免拉伸变形 */
    private void applyAspect() {
        if (textureView == null) return;
        final int vw = textureView.getWidth(), vh = textureView.getHeight();
        if (vw <= 0 || vh <= 0) return;
        final float videoAspect = (float) width / (float) height;
        final float viewAspect = (float) vw / (float) vh;
        final float sx, sy;
        if (viewAspect > videoAspect) { sx = videoAspect / viewAspect; sy = 1f; }
        else { sx = 1f; sy = viewAspect / videoAspect; }
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setScale(sx, sy, vw / 2f, vh / 2f);
        textureView.setTransform(m);
    }

    /** 还在解码中（主界面判断要不要重建预览实例）。 */
    public boolean isRunning() { return running; }

    public void start() {
        if (running) return;
        running = true;
        worker = new Thread(new Runnable() { @Override public void run() { loop(); } }, "h264dec");
        worker.start();
    }

    public void stop() {
        running = false;
        Thread w = worker;
        worker = null;
        if (w != null) {
            w.interrupt();
            try { w.join(1500); } catch (InterruptedException ignored) { }
        }
        // 线程停了才允许释放：否则 release 与 dequeueOutputBuffer 并发会把 codec 的 native 对象释放成野指针
        releaseCodec();
        queue.clear();
    }

    private volatile long lastRxMs, lastOutMs;
    private int inSinceOut;
    private Runnable stallHandler;
    private int stallRecoveries;
    private int decoderStateErrLogged;

    public void setStallHandler(Runnable r) { stallHandler = r; }

    /** 关键帧（IDR=5 / SPS=7）不允许被挤掉，这是概率性黑屏的根因 */
    private boolean isKey(byte[] p) {
        int i = 0;
        while (i + 4 < p.length) {
            if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 0 && p[i + 3] == 1) {
                int t = p[i + 4] & 0x1f;
                if (t == 5 || t == 7) return true;
                i += 4;
            } else i++;
        }
        return false;
    }

    /** 中途开预览时，CarWith 不会再发 SPS/PPS —— 用推流缓存里的参数集把解码器先配起来。 */
    public void setCsd(byte[] ps) {
        if (ps == null || ps.length == 0) return;
        if (sps != null && pps != null) return;
        if (!scanCsd(ps)) return;
        log("从推流缓存补 SPS/PPS（" + ps.length + "B），预览可以配置了");
        if (codec == null && surface != null && surface.isValid()) config();
    }

    public boolean hasCsd() { return sps != null && pps != null; }

    /** 开预览时先用缓存里的关键帧把首图打出来（配合已配好的参数集，第一帧就是完整 IDR）。 */
    public void seed(byte[] buf) {
        if (buf == null || buf.length == 0) return;
        if (!hasCsd()) { if (!scanCsd(buf)) return; if (codec == null && surface != null && surface.isValid()) config(); }
        if (codec == null) return;
        queue.clear();
        if (queue.offer(buf)) log("已用缓存的关键帧打首图（预览立刻出画）");
    }

    public void push(byte[] packet) {
        if (!running || packet == null || packet.length == 0) return;
        lastRxMs = SystemClock.elapsedRealtime();
        boolean key = isKey(packet);
        // 以前这里限到 ~1.2fps 并丢 P 帧，结果参考链断裂 —— 预览看着糊成一片、字看不清。
        // 现在解码器是软解（不抢 CarWith 的硬编解码块），可以吃满 30fps，画面才清晰连贯。
        long now = SystemClock.elapsedRealtime();
        lastPushMs = now;
        if (!queue.offer(packet)) {
            if (key) {                 // 关键帧来了：清空积压，保住它
                queue.clear();
                queue.offer(packet);
            }                      // 非关键帧且队列满：直接丢这一帧，别动队头的老 IDR
        }
    }

    private void loop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                if (staleCodec) {
                    staleCodec = false;
                    releaseCodec();
                    queue.clear();
                    framesIn = 0; framesOut = 0;
                    log("Surface 变了，解码器已重建待命");
                }
                byte[] pkt = queue.poll(30, TimeUnit.MILLISECONDS);
                if (pkt != null) {
                    if (codec == null) {
                        if (!scanCsd(pkt)) {
                            // 手上没有 SPS/PPS：请求手机端重发编码器初始化，逼出新 IDR
                            if (!csdWarned) { csdWarned = true; log("⚠ 预览手里没有 SPS/PPS（多半是投屏中途才开的预览），等参数集补齐"); }
                            maybeRecover();
                            continue;
                        }
                        if (!config()) { maybeRecover(); continue; }
                    }
                    if (codec != null) queuePacket(pkt);
                }
                drain(info);
                maybeRecover();
            } catch (InterruptedException e) { break; }
            catch (Throwable t) {
                // 8.136：这种 IllegalStateException 基本都是上面那个竞态的残留，自愈一次就够，别每帧刷一行
                if (t instanceof IllegalStateException) {
                    releaseCodec();
                    sps = null; pps = null;
                    queue.clear();
                    if (decoderStateErrLogged++ < 3) log("解码器状态异常（已重建）: " + t.getMessage());
                } else {
                    log("解码异常: " + t);
                }
                try { Thread.sleep(50); } catch (Exception e2) { }
            }
        }
    }

    /** 从包里扫出 SPS(7)/PPS(8)，返回是否已两者齐备 */
    private boolean scanCsd(byte[] pkt) {
        int i = 0;
        while (i + 3 < pkt.length) {
            int sc = startCodeLen(pkt, i);
            if (sc > 0) {
                int start = i;
                int nalType = pkt[i + sc] & 0x1f;
                int next = findStart(pkt, i + sc);
                int end = next < 0 ? pkt.length : next;
                if (nalType == 7 && sps == null) {
                    sps = new byte[end - start];
                    System.arraycopy(pkt, start, sps, 0, sps.length);
                } else if (nalType == 8 && pps == null) {
                    pps = new byte[end - start];
                    System.arraycopy(pkt, start, pps, 0, pps.length);
                }
                i = end;
            } else i++;
        }
        if (sps != null && pps != null) {
            int[] wh = parseSps(sps);
            // 8.68：以前只认「离 1024x608 不超过 96px」的尺寸，换成 800x480 的 250GT 直接被判
            // 「与 CarWith 出流不符」，于是预览和触控都按错的尺寸算——点哪都不准。现在只要尺寸合理就采信。
            if (wh != null && wh[0] >= 320 && wh[1] >= 240 && wh[0] <= 4096 && wh[1] <= 4096) {
                width = wh[0]; height = wh[1];
                LAST_W = width; LAST_H = height;
                if (!csdLogged) {
                    csdLogged = true;
                    log("SPS 解析 " + width + "x" + height + "（预览/触控按此尺寸算）");
                    // 8.83：尺寸裁决 —— CarWith 实际出的尺寸 vs 仪表要的尺寸，一次说清楚。
                    int tw = FakeHu.targetW, th = FakeHu.targetH;
                    if (!FakeHu.dashDeclared) {
                        log("· 尺寸裁决：仪表还没声明尺寸，暂以 CarWith 出流 " + width + "x" + height + " 为准");
                    } else if (Math.abs(width - tw) <= 8 && Math.abs(height - th) <= 8) {
                        log("√ 尺寸裁决：CarWith 出流 " + width + "x" + height + " = 仪表要的 " + tw + "x" + th + "，透传");
                    } else {
                        log("✗ 尺寸裁决：CarWith 出流 " + width + "x" + height + " ≠ 仪表要的 " + tw + "x" + th
                                + "（差 " + (width - tw) + "x" + (height - th) + "）—— 这一路只能转码，透传会花屏/错位");
                    }
                }
            } else if (!csdLogged) {
                csdLogged = true;
                log("⚠ SPS 解析失败 → 按 " + width + "x" + height + " 配置（触控可能偏，日志会写实际值）");
            }
            return true;
        }
        return false;
    }

    /** 8.68：CarWith 实际出流的尺寸（SPS 解出来的）。触控坐标必须按它换算，不能按仪表要的尺寸。 */
    public static volatile int LAST_W = 0, LAST_H = 0;

    public static int videoW(int fallback) { return LAST_W > 0 ? LAST_W : fallback; }

    /** 8.76：解码器自己报出来的尺寸才是唯一真相（SPS 解析有可能被我们读错）。
     *  转码通道一拿到 OUTPUT_FORMAT，就把它当准，并且只在真变了的时候纠正一次。 */
    public static void forceSize(int w, int h, String who) {
        if (w <= 0 || h <= 0) return;
        if (w == LAST_W && h == LAST_H) return;
        int ow = LAST_W, oh = LAST_H;
        LAST_W = w; LAST_H = h;
        if (sink2 != null) sink2.log("· " + who + " " + w + "x" + h
                + (ow > 0 ? ("（原来按 " + ow + "x" + oh + " 算，已改）") : "") + " —— 触控按这个换算");
    }

    public static int videoH(int fallback) { return LAST_H > 0 ? LAST_H : fallback; }

    /**
     * 8.69：从任意一帧里扫 SPS(NAL 7) 取出真实画面尺寸（含裁剪，得到 800x480 这种精确值）。
     * 以前只有开了预览才解析，没开预览时触控一直在用「仪表要的尺寸」当坐标空间，落点整体偏。
     */
    public static void noteSps(byte[] pkt) {
        if (pkt == null) return;
        // 8.114：以前是 LAST_W>0 就整段跳过，CarWith 中途换分辨率（比如它真听了 800x480）永远发现不了，
        // 转码就一直按老的源尺寸建解码器。现在只在“这一帧首包是 SPS”时才重新核一次，尺寸真变了才更新。
        if (LAST_W > 0 && !startsWithSps(pkt)) return;
        try {
            int[] sz = scanSpsSize(pkt);
            if (sz == null) return;
            if (sz[0] >= 320 && sz[1] >= 240 && sz[0] <= 4096 && sz[1] <= 4096) {
                if (LAST_W == sz[0] && LAST_H == sz[1]) return;
                boolean first = LAST_W == 0;
                LAST_W = sz[0]; LAST_H = sz[1];
                if (sink2 != null) {
                    sink2.log((first ? "· CarWith 出流尺寸 " : "· CarWith 出流尺寸变了 → ") + sz[0] + "x" + sz[1]
                            + "（触控坐标按此空间换算，SPS 原始 " + hexHead(pkt, 24) + "）");
                }
            }
        } catch (Throwable ignored) { }
    }

    /** 8.114：这一帧开头是不是 SPS(NAL 7)。只扫前 40 字节，P 帧立刻返回。 */
    private static boolean startsWithSps(byte[] p) {
        int n = Math.min(p.length, 40);
        for (int i = 0; i + 3 < n; i++) {
            if (p[i] == 0 && p[i + 1] == 0 && (p[i + 2] == 1 || (p[i + 2] == 0 && p[i + 3] == 1))) {
                int off = (p[i + 2] == 1) ? i + 3 : i + 4;
                return off < p.length && (p[off] & 0x1f) == 7;
            }
        }
        return false;
    }

    /** 8.76：把 SPS 头几个字节打出来，方便核对我们对 SPS 的解析对不对。 */
    private static String hexHead(byte[] b, int n) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, b.length); i++) sb.append(String.format("%02x", b[i] & 0xff));
        return sb.toString();
    }

    /** 由 MainActivity 注入一次性日志出口，避免这里依赖别的类 */
    public static volatile Sink sink2;

    /** 在 Annex-B 帧里找 NAL 7，回到 SPS 负载并解析宽高（已扣裁剪） */
    public static int[] scanSpsSize(byte[] b) {
        int i = 0;
        while (i + 3 < b.length) {
            int sc = (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) ? 3
                    : ((i + 3 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) ? 4 : 0);
            if (sc == 0) { i++; continue; }
            int n = i + sc;
            if (n < b.length && (b[n] & 0x1f) == 7) {
                int end = n + 1;
                while (end + 2 < b.length) {
                    if (b[end] == 0 && b[end + 1] == 0 && (b[end + 2] == 1 || (b[end + 2] == 0 && end + 3 < b.length && b[end + 3] == 1))) break;
                    end++;
                }
                byte[] rbsp = new byte[Math.max(0, end - n - 1)];
                int zeros = 0, k = 0;
                for (int p = n + 1; p < end; p++) {
                    int v = b[p] & 0xff;
                    if (zeros >= 2 && v == 3) { zeros = 0; continue; }
                    rbsp[k++] = (byte) v;
                    zeros = (v == 0) ? zeros + 1 : 0;
                }
                if (k != rbsp.length) { byte[] t = new byte[k]; System.arraycopy(rbsp, 0, t, 0, k); rbsp = t; }
                return spsSizeFromRbsp(rbsp);
            }
            i = n + 1;
        }
        return null;
    }

    private static int[] spsSizeFromRbsp(byte[] r) {
        Bitr bs = new Bitr(r);
        int prof = bs.u(8);
        bs.u(8);                 // constraint flags
        bs.u(8);                 // level_idc
        bs.ue();                 // seq_parameter_set_id
        int chroma = 1;
        if (prof == 100 || prof == 110 || prof == 122 || prof == 244 || prof == 44
                || prof == 83 || prof == 86 || prof == 118 || prof == 128 || prof == 138) {
            chroma = bs.ue();
            if (chroma == 3) bs.u(1);
            bs.ue(); bs.ue(); bs.u(1);
            if (bs.u(1) == 1) {
                int n = chroma != 3 ? 8 : 12;
                for (int j = 0; j < n; j++) if (bs.u(1) == 1) skipScalingList(bs, j < 6 ? 16 : 64);
            }
        }
        bs.ue();                 // log2_max_frame_num_minus4
        int poc = bs.ue();
        if (poc == 0) bs.ue();
        else if (poc == 1) { bs.u(1); bs.se(); bs.se(); int n = bs.ue(); for (int j = 0; j < n; j++) bs.se(); }
        bs.ue();                 // max_num_ref_frames
        bs.u(1);                 // gaps_in_frame_num
        int wMbs = bs.ue() + 1;
        int hMap = bs.ue() + 1;
        int frameMbsOnly = bs.u(1);
        if (frameMbsOnly == 0) bs.u(1);
        bs.u(1);                 // direct_8x8_inference
        int cl = 0, cr = 0, ct = 0, cb = 0;
        if (bs.u(1) == 1) { cl = bs.ue(); cr = bs.ue(); ct = bs.ue(); cb = bs.ue(); }
        int cw = chroma == 1 || chroma == 2 ? 2 : 1;
        int ch = chroma == 1 ? 2 : 1;
        int w = wMbs * 16 - (cl + cr) * cw;
        int h = (2 - frameMbsOnly) * hMap * 16 - (ct + cb) * ch * (2 - frameMbsOnly);
        if (w <= 0 || h <= 0) return null;
        return new int[]{w, h};
    }

    private static void skipScalingList(Bitr bs, int size) {
        int last = 8, next = 8;
        for (int j = 0; j < size; j++) {
            if (next != 0) next = (last + bs.se() + 256) % 256;
            last = next == 0 ? last : next;
        }
    }

    /** 极简位读取器（Exp-Golomb） */
    private static final class Bitr {
        private final byte[] d;
        private int bit;
        Bitr(byte[] d) { this.d = d; }
        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++, bit++) {
                int by = (bit >> 3) < d.length ? d[bit >> 3] & 0xff : 0;
                v = (v << 1) | ((by >> (7 - (bit & 7))) & 1);
            }
            return v;
        }
        int ue() {
            int zeros = 0;
            while (u(1) == 0) { zeros++; if (zeros > 31) return 0; }
            return (1 << zeros) - 1 + u(zeros);
        }
        int se() { int v = ue(); return (v & 1) == 1 ? (v + 1) / 2 : -(v / 2); }
    }


    private int findStart(byte[] b, int from) {
        for (int i = from; i + 2 < b.length; i++) if (startCodeLen(b, i) > 0) return i;
        return -1;
    }

    /** 起始码长度：00 00 01 → 3；00 00 00 01 → 4；不是起始码 → 0。 */
    private int startCodeLen(byte[] b, int i) {
        if (i + 2 >= b.length) return 0;
        if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) return 3;
        if (i + 3 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) return 4;
        return 0;
    }

    /** 极简 SPS 解析：只取 width/height（用于预览比例，失败就退回 1280x720） */
    private int[] parseSps(byte[] spsWithStart) {
        try {
            int off = 4;
            // RBSP 反转义：00 00 03 里的 03 是防竞争字节，必须剔除，否则后面全部错位
            java.io.ByteArrayOutputStream un = new java.io.ByteArrayOutputStream();
            int zeros = 0;
            for (int i = off; i < spsWithStart.length; i++) {
                byte b = spsWithStart[i];
                if (zeros >= 2 && b == 3) { zeros = 0; continue; }
                un.write(b);
                zeros = b == 0 ? zeros + 1 : 0;
            }
            byte[] rbsp = un.toByteArray();
            int[] buf = new int[rbsp.length * 8];
            int n = 0;
            for (int i = 0; i < rbsp.length; i++)
                for (int b = 7; b >= 0; b--) buf[n++] = (rbsp[i] >> b) & 1;
            int pos = 0;
            pos += 8; // profile
            pos += 8; // constraint
            pos += 8; // level
            int ue = readUe(buf, pos); pos = ue >>> 16;
            if (ue == -1) return null;
            int ue2 = readUe(buf, pos); pos = ue2 >>> 16;
            if (ue2 == -1) return null;
            pos += 1;
            // pic_order_cnt_type
            int ue3 = readUe(buf, pos); pos = ue3 >>> 16;
            if (ue3 == -1) return null;
            if ((ue3 & 0xffff) == 0) pos += 1; else pos += 2;
            // max_num_ref_frames + gaps_in_frame_num_allowed_flag
            int ue4 = readUe(buf, pos); pos = ue4 >>> 16;
            if (ue4 == -1) return null;
            pos += 1;
            // pic_width_in_mbs_minus1 / pic_height_in_map_units_minus1
            int ue5 = readUe(buf, pos); pos = ue5 >>> 16;
            if (ue5 == -1) return null;
            int ue6 = readUe(buf, pos); pos = ue6 >>> 16;
            if (ue6 == -1) return null;
            int frameMbsOnly = (pos < buf.length) ? buf[pos] : 1;
            pos += 1;
            if (frameMbsOnly == 0) pos += 1;       // mb_adaptive_frame_field_flag
            // 宽高直接用 mbs 数 ×16（裁剪先不扣：宁可差 8 像素，也不能像上一版那样算成 10x4044）
            int w = ((ue5 & 0xffff) + 1) * 16;
            int h = ((ue6 & 0xffff) + 1) * 16 * (2 - frameMbsOnly);
            if (w >= 320 && w <= 2560 && h >= 240 && h <= 1600) return new int[]{w, h};
        } catch (Throwable t) { }
        return null;
    }

    /** 读 ue(v)，返回 (下一个位置 << 16) | 值 */
    private int readUe(int[] bits, int pos) {
        int zeros = 0;
        while (pos < bits.length && bits[pos] == 0) { zeros++; pos++; }
        if (pos >= bits.length) return -1;
        pos++;
        int v = 0;
        for (int i = 0; i < zeros; i++) {
            if (pos >= bits.length) return -1;
            v = (v << 1) | bits[pos++];
        }
        v += (1 << zeros) - 1;
        return (pos << 16) | (v & 0xffff);
    }

    private long lastPushMs;

    /** 软解（OMX.google.h264.decoder）：1fps 下 CPU 开销很小，但不会和 CarWith 抢硬件编解码器。 */
    private static MediaCodec createSoftDecoder() {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder() && info.getName().toLowerCase().contains("google.h264.decoder")) {
                    return MediaCodec.createByCodecName(info.getName());
                }
            }
        } catch (Throwable ignored) { }
        try { return MediaCodec.createDecoderByType("video/avc"); } catch (Throwable t) { return null; }
    }

    private boolean csdWarned;
    private long configFailAt;
    private boolean csdLogged;
    private boolean configWarned;

    private boolean config() {
        if (System.currentTimeMillis() - configFailAt < 3000) return false;   // 失败退避，避免每帧重试刷屏
        try {
            if (surface == null || !surface.isValid()) {
                if (!warnedSurface) { warnedSurface = true; log("Surface 未就绪，等一会再试"); }
                return false;
            }
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
            f.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            f.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
            synchronized (codecLock) {
                if (!running) return false;
                MediaCodec mc = createSoftDecoder();
                if (mc == null) throw new IllegalStateException("软解不可用");
                mc.configure(f, surface, null, 0);
                mc.start();
                codec = mc;
            }
            log("解码器就绪 " + width + "x" + height);
            applyAspect();
            return true;
        } catch (Throwable t) {
            configFailAt = System.currentTimeMillis();
            if (!configWarned) { configWarned = true; log("解码器创建失败: " + t + "（3 秒内不再重试，避免刷屏）"); }
            codec = null;
            return false;
        }
    }

    private void queuePacket(byte[] pkt) throws Exception {
        synchronized (codecLock) {
            if (codec == null) return;
            queuePacketLocked(pkt);
        }
    }

    private void queuePacketLocked(byte[] pkt) throws Exception {
        int idx = codec.dequeueInputBuffer(8000);
        if (idx < 0) return;
        ByteBuffer in = codec.getInputBuffer(idx);
        if (in == null) return;
        in.clear();
        if (pkt.length > in.capacity()) return;
        in.put(pkt);
        codec.queueInputBuffer(idx, 0, pkt.length, ptsUs, 0);
        ptsUs += 33333;
        framesIn++;
    }

    private void drain(MediaCodec.BufferInfo info) {
        synchronized (codecLock) {
            if (codec == null) return;
            int idx = codec.dequeueOutputBuffer(info, 0);
            int guard = 0;
            while (idx >= 0 && guard++ < 12) {
                codec.releaseOutputBuffer(idx, true);
                framesOut++;
                idx = codec.dequeueOutputBuffer(info, 0);
            }
        }
    }

    /**
     * 卡死看门狗：有输入、却长时间没有任何输出，说明解码链断了（通常是丢了 IDR）。
     * 处理：丢解码器、清队列、清 SPS/PPS，并通知上层重新 INIT/START 逼出新关键帧。
     */
    private void maybeRecover() {
        long now = SystemClock.elapsedRealtime();
        if (codec == null) { lastFramesIn = framesIn; lastFramesOut = framesOut; lastOutMs = now; return; }
        if (framesOut != lastFramesOut) { lastFramesOut = framesOut; lastOutMs = now; inSinceOut = 0; return; }
        if (framesIn != lastFramesIn) { lastFramesIn = framesIn; inSinceOut++; }
        if (codec == null || now - lastOutMs < 1200) return;
        if (inSinceOut < 20) return;   // 数据本身还没进来，不算解码卡死
        /*** 真卡死 ***/
        stallRecoveries++;
        log("解码卡住（" + (now - lastOutMs) + "ms 无输出），重置解码器并请求新关键帧 #" + stallRecoveries);
        releaseCodec();
        sps = null; pps = null;
        queue.clear();
        framesIn = 0; framesOut = 0; inSinceOut = 0;
        lastFramesIn = 0; lastFramesOut = 0;
        lastOutMs = now;
        if (stallHandler != null) { try { stallHandler.run(); } catch (Throwable t) { } }
    }

    private long lastFramesOut = -1, lastFramesIn = -1;

    private void releaseCodec() {
        synchronized (codecLock) {
            MediaCodec mc = codec;
            codec = null;             // 先摘引用，后面任何线程都拿不到它
            if (mc != null) { try { mc.stop(); } catch (Throwable ignored) { } try { mc.release(); } catch (Throwable ignored) { } }
        }
    }

    private void log(String s) { if (sink != null) sink.log(s); }

    public long getFramesOut() { return framesOut; }
}
