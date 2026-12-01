package io.carbit.probe;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;

/**
 * 车机侧音频播放：CarLife 把音乐以 12 字节包头 + PCM 发给车机，
 * 这里直接在本机用 AudioTrack 播出来（音频不经过仪表，从手机扬声器/蓝牙耳机出）。
 *
 * 路由策略（8.17 重做）：
 *  - 只在"选定设备变了"时才重绑，插拔事件 500ms 去抖，避免 CarWith 反复开关采集流
 *    导致 remote-submix 不断增删 → 我们每秒重绑十几次 → 声音被打断/写线程被锁饿死。
 *  - 三档手动：自动（有线/USB/蓝牙 → 扬声器）/ 本机扬声器 / 蓝牙。
 *  - writePcm 不加锁，避免被 getDevices / setPreferredDevice 阻塞。
 */
public class MediaAudio {
    private static AudioManager am;
    private static volatile AudioTrack track;
    private static int curRate = 44100, curCh = 2, curBits = 16;
    private static MediaAudio.Sink sink;
    private static android.media.AudioDeviceCallback deviceCb;
    private static int boundDevId = -1;
    /** 8.82：当前选定的输出设备（导航音轨也要跟它走） */
    private static volatile AudioDeviceInfo lastDev;
    /** 诊断用：写入峰值 / 被丢弃的包数（非阻塞写没写进去的） */
    private static volatile int peak = 0;
    private static volatile int dropPkts = 0;
    private static volatile int dropped = 0;

    /** 0 自动、1 本机扬声器、2 蓝牙耳机 */
    private static int routePref = 0;
    private static final String[] PREF_NAMES = {"自动", "本机扬声器", "蓝牙"};

    public interface Sink { void log(String s); }

    public static void setSink(Sink s) { sink = s; }

    public static String prefName() { return PREF_NAMES[routePref]; }

    public static synchronized String cyclePref() {
        routePref = (routePref + 1) % PREF_NAMES.length;
        boundDevId = -1;
        applyRoute("手动切换输出");
        return PREF_NAMES[routePref];
    }

    public static synchronized String status() {
        if (track == null) return "轨未创建";
        try {
            AudioDeviceInfo d = track.getRoutedDevice();
            String dev = d == null ? "未知" : ("type=" + d.getType() + " 名=" + d.getProductName());
            int vol = am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : -1;
            int max = am != null ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : -1;
            return "state=" + track.getPlayState() + " 写入样本=" + track.getPlaybackHeadPosition()
                    + " 欠载=" + track.getUnderrunCount() + " 实际路由=[" + dev + "] 音量=" + vol + "/" + max
                    + " 静音=" + (am != null && am.isStreamMute(AudioManager.STREAM_MUSIC));
        } catch (Throwable t) { return "查询失败 " + t; }
    }

    private static void log(String s) {
        android.util.Log.i("CarbitProbe", "[音频] " + s);
        try { if (sink != null) sink.log(s); } catch (Throwable ignored) { }
    }

    public static synchronized void ensure(int rate, int channels, int bits) {
        if (track != null && rate == curRate && channels == curCh && bits == curBits) return;
        release();
        curRate = rate; curCh = channels; curBits = bits;
        int chMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int enc = bits == 8 ? AudioFormat.ENCODING_PCM_8BIT : AudioFormat.ENCODING_PCM_16BIT;
        int minBuf = AudioTrack.getMinBufferSize(rate, chMask, enc);
        // 原来 buf = max(minBuf*4, rate*4)：44.1k/立体声/16bit 下 rate*4 正好等于 1 秒的数据量，
        // 等于给蓝牙又加了一秒缓冲，延迟主要来自这里。改成「约 150ms 或 2 倍最小缓冲」，
        // 宁可偶发欠载也不要堆延迟（欠载由上层丢旧帧兜底）。
        int framePerMs = Math.max(1, rate * (bits == 8 ? 1 : 2) * channels / 1000);
        // 12-01：蓝牙首播卡顿的根因之一 —— A2DP 链路刚建起来时代码要在编码器里缓 100~300ms 才开始稳定出流，
        // 150ms 的缓冲一上来就顶满，WRITE_NON_BLOCKING 直接丢包（之后再也不会，所以只有"第一次"卡）。
        // 蓝牙通路单独给 400ms 缓冲并预灌静音，扬声器通路仍保持 150ms 的低延迟。
        if (am == null) am = (AudioManager) MainActivity.appCtx.getSystemService(Context.AUDIO_SERVICE);
        boolean btOut = willUseBluetooth();
        // 8.80：扬声器通路也从 150ms 抬到 350ms。CarWith 的 PCM 是"一阵一阵"到的
        // （20:12 那轮 20 秒才 119 包），150ms 缓冲每碰到包间隙就欠载一次，听感就是"断断续续"。
        // 350ms 换取连续播放，代价只有 0.2 秒左右延迟，比断续好得多。
        int buf = btOut ? Math.max(minBuf * 4, framePerMs * 400)
                        : Math.max(minBuf * 2, framePerMs * 350);
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        // 关键：不允许被采集。否则 CarLife 开播放采集(remote-submix)时
                        // 我们自己的输出也会被塞进采集通道 → 声音进了"假车机"里出不来，还自激回环。
                        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(enc).setSampleRate(rate).setChannelMask(chMask).build())
                .setBufferSizeInBytes(buf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        track = t;
        try {
            watchDevices();
            boundDevId = -1;
            // 12-01：先选路再 play。原来是 play() 后才 setPreferredDevice，首帧一定先出声到扬声器、
            // 半秒后再跳到蓝牙，听感就是"开头一顿"。
            applyRoute("创建音轨");
            if (btOut) prefillSilence(t, buf / 2);
            t.play();
        } catch (Throwable e) { log("AudioTrack play 失败 " + e); }
        try {
            int vol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (vol * 3 < max) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(max, Math.max(vol, max / 2)), 0);
                log("媒体音量偏低(" + vol + "/" + max + ")，已抬到 " + am.getStreamVolume(AudioManager.STREAM_MUSIC));
            }
            // 不申请 AUDIOFOCUS_GAIN：会 pause 掉正被 CarLife 采集的音乐 = 自己掐音源
        } catch (Throwable e) { log("音量处理异常 " + e); }
        log("本机音频输出就绪 " + rate + "Hz / " + channels + "ch / " + bits + "bit"
                + " 缓冲=" + (buf / Math.max(1, framePerMs)) + "ms" + (btOut ? "（蓝牙通路）" : ""));
    }

    /** 当前档位/自动策略下，最终会选到蓝牙输出吗（决定要不要用大缓冲）。 */
    private static boolean willUseBluetooth() {
        if (am == null) return false;
        try {
            AudioDeviceInfo[] outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            boolean hasBt = false, hasWired = false;
            for (AudioDeviceInfo di : outs) {
                int t = di.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLE_SPEAKER || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) hasBt = true;
                if (t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) hasWired = true;
            }
            if (routePref == 2) return hasBt;
            if (routePref == 1) return false;
            // 自动档：有线/蓝牙优先于扬声器，有线优先级更高
            return hasBt && !hasWired;
        } catch (Throwable t) { return false; }
    }

    /** 首播预灌静音：让 A2DP 编码器先攒够一屏数据，避免头几十毫秒连续欠载（听感是"咔咔"）。 */
    private static void prefillSilence(AudioTrack t, int bytes) {
        try {
            int n = Math.max(1024, bytes & ~3);
            byte[] z = new byte[n];
            int w = t.write(z, 0, n, AudioTrack.WRITE_BLOCKING);
            log("蓝牙首播预灌静音 " + n + "B（写入 " + w + "）");
        } catch (Throwable e) { log("预灌静音失败 " + e); }
    }

    private static Handler routeHandler;

    private static void watchDevices() {
        if (deviceCb != null || am == null) return;
        try {
            if (routeHandler == null) routeHandler = new Handler(Looper.getMainLooper());
            deviceCb = new AudioDeviceCallback() {
                @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { scheduleRoute("插上了设备"); }
                @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { scheduleRoute("拔掉了设备"); }
            };
            am.registerAudioDeviceCallback(deviceCb, routeHandler);
        } catch (Throwable t) { log("设备监听挂不上 " + t); }
    }

    /** 500ms 去抖：CarWith 开关采集流会让 remote-submix 连增连删十几次，不能每次都真去重绑。 */
    private static void scheduleRoute(final String why) {
        if (routeHandler == null) routeHandler = new Handler(Looper.getMainLooper());
        routeHandler.removeCallbacksAndMessages(null);
        routeHandler.postDelayed(new Runnable() {
            @Override public void run() { applyRoute(why); }
        }, 500);
    }

    private static String deviceName(AudioDeviceInfo di) {
        String p = di.getProductName() == null ? "" : di.getProductName().toString();
        int t = di.getType();
        String kind = t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ? "内置扬声器"
                : t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ? "蓝牙耳机"
                : t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ? "蓝牙(通话)"
                : t == AudioDeviceInfo.TYPE_BLE_HEADSET ? "蓝牙(LE)耳机"
                : t == AudioDeviceInfo.TYPE_BLE_SPEAKER ? "蓝牙(LE)音箱"
                : t == AudioDeviceInfo.TYPE_HEARING_AID ? "助听器"
                : t == AudioDeviceInfo.TYPE_USB_HEADSET ? "USB 耳机"
                : (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) ? "有线耳机"
                : "设备";
        return kind + (p.length() > 0 ? "（" + p + "）" : "");
    }

    /** 只有"选定设备真的变了"才 setPreferredDevice；绝不选 remote-submix(type=25)。 */
    private static synchronized void applyRoute(String why) {
        if (am == null) return;
        try {
            AudioDeviceInfo[] outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            AudioDeviceInfo chosen = null;
            int[] auto = {
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            };
            int[] spk = {AudioDeviceInfo.TYPE_BUILTIN_SPEAKER};
            int[] bt = {
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            };
            int[] order = routePref == 1 ? spk : (routePref == 2 ? bt : auto);
            for (int want : order) {
                for (AudioDeviceInfo di : outs) {
                    if (di.getType() == want) { chosen = di; break; }
                }
                if (chosen != null) break;
            }
            StringBuilder all = new StringBuilder();
            for (AudioDeviceInfo di : outs) {
                if (all.length() > 0) all.append(" / ");
                all.append(di.getType());
            }
            AudioTrack t = track;
            if (chosen == null) {
                log("输出设备清单 type=[" + all + "] → 档位" + prefName() + " 没有匹配设备（" + why + "）");
                return;
            }
            if (t == null) {
                log("输出设备清单 type=[" + all + "] → 选定 " + deviceName(chosen) + "（" + why + "，音轨未建）");
                return;
            }
            if (chosen.getId() == boundDevId) return;   // 已经绑着它，不折腾
            int prevType = lastDev == null ? -1 : lastDev.getType();
            boundDevId = chosen.getId();
            lastDev = chosen;
            boolean ok = t.setPreferredDevice(chosen);
            // 8.82：导航音轨原来是"谁都不管"，插上蓝牙后它一直绑在内置扬声器上 —— 导航声就闷在手机里。
            AudioTrack nt = navTrack;
            boolean navOk = false;
            if (nt != null) { try { navOk = nt.setPreferredDevice(chosen); } catch (Throwable ignored) { } }
            log("音频输出 → " + deviceName(chosen) + " type=" + chosen.getType()
                    + "（档位" + prefName() + "，" + why + "）" + (ok ? "" : " 绑定未生效")
                    + (nt != null ? "；导航音轨" + (navOk ? "已跟随" : "跟随失败") : ""));
            // 8.82：插/拔耳机时把音量按新设备再抬一次。媒体音量是"按设备"存的，
            // 从扬声器切到蓝牙后那条链路的音量可能是 0，听感就是"蓝牙接了但没声音"。
            boostVolume(deviceName(chosen));
            // 8.82：切到蓝牙后重建一次音轨。原来是从"扬声器时代"的音轨 setPreferredDevice 过去，
            // 有的机型（小米这台就是）会出现"路由显示蓝牙、实际不出声"；重建后从 A2DP 干净起步。
            boolean nowBt = isBtType(chosen.getType());
            boolean wasBt = isBtType(prevType);
            if (nowBt && !wasBt) {
                log("· 切到蓝牙，重建音乐音轨（避免新旧路由混着）");
                rebuildMusicTrack();
            }
        } catch (Throwable e) { log("音频路由异常 " + e); }
    }

    /** 8.82：判断是不是蓝牙类输出。 */
    private static boolean isBtType(int type) {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER;
    }

    /** 8.82：按当前设备重新抬一次媒体音量，并打印出来（蓝牙那条链路音量常是独立的）。 */
    private static void boostVolume(String who) {
        try {
            if (am == null) return;
            int vol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (vol * 3 < max) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(max, Math.max(vol, max / 2)), 0);
                log("媒体音量偏低(" + vol + "/" + max + ") → 抬到 " + am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        + "（" + who + "）");
            } else {
                log("媒体音量 " + vol + "/" + max + "（" + who + "）");
            }
        } catch (Throwable e) { log("音量处理异常 " + e); }
    }

    /** 8.82：把音乐音轨拆了按当前格式重建，让它从新设备上干净起步。 */
    private static synchronized void rebuildMusicTrack() {
        try {
            int r = curRate, c = curCh, b = curBits;
            try { if (track != null) { track.stop(); track.release(); } } catch (Throwable ignored) { }
            track = null;
            boundDevId = -1;
            ensure(r, c, b);
        } catch (Throwable e) { log("重建音轨失败 " + e); }
    }

    /** 本机试听：1.5 秒 440Hz 正弦，确认当前路由通路本身能出声（与 CarLife 无关）。 */
    public static synchronized void playTestTone(int ms) {
        try {
            if (track == null) ensure(48000, 2, 16);
            AudioTrack t = track;
            if (t == null) { log("试听失败：音轨为空"); return; }
            int rate = curRate;
            int frames = rate * ms / 1000;
            byte[] pcm = new byte[frames * 4];
            for (int i = 0; i < frames; i++) {
                short v = (short) (Short.MAX_VALUE * 0.25 * Math.sin(2 * Math.PI * 440 * i / (double) rate));
                pcm[i * 4] = (byte) (v & 0xff);
                pcm[i * 4 + 1] = (byte) ((v >> 8) & 0xff);
                pcm[i * 4 + 2] = pcm[i * 4];
                pcm[i * 4 + 3] = pcm[i * 4 + 1];
            }
            t.write(pcm, 0, pcm.length);
            log("试听 440Hz " + ms + "ms 已写入，路由=" + routedNow());
        } catch (Throwable e) { log("试听失败 " + e); }
    }

    public static synchronized String routedNow() {
        AudioTrack t = track;
        if (t == null) return "无 AudioTrack";
        try {
            AudioDeviceInfo di = t.getRoutedDevice();
            return di == null ? "未路由" : (deviceName(di) + " type=" + di.getType());
        } catch (Throwable e) { return "查不到(" + e + ")"; }
    }

    /** 取一段 PCM 的峰值绝对值，给"导航到底有没有声音"做证据。 */
    private static int absPeak(byte[] pcm) {
        int m = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            short v = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            int a = v < 0 ? -v : v;
            if (a > m) m = a;
        }
        return m;
    }

    /** 20 秒汇总用：返回「峰值 / 丢包数」，并把统计清零。 */
    public static synchronized String peakAndReset() {
        String r = peak + "/" + dropPkts + (dropped > 0 ? "/异常" + dropped : "");
        peak = 0; dropPkts = 0; dropped = 0;
        return r;
    }

    /** 热路径：不加锁、不算设备，纯写。 */
    public static void writePcm(byte[] pcm) {
        AudioTrack t = track;
        if (t == null || pcm == null || pcm.length == 0) {
            // 12-01：兜底也按 CarLife 常见的 48k 建，别用 44.1k 猜一个再被真实参数重建（那一下就是首播的"咯噔"）
            if (t == null) ensure(48000, 2, 16);
            return;
        }
        try {
            // 非阻塞写：底层缓冲满了就把这一包丢掉，绝不排队 —— 排队=延迟累积。
            int r = t.write(pcm, 0, pcm.length, AudioTrack.WRITE_NON_BLOCKING);
            peak = Math.max(peak, absPeak(pcm));
            if (r < pcm.length) dropPkts++;
        } catch (Throwable e) {
            try { dropped++; } catch (Throwable ignored) { }
        }
    }

    // ───────── 8.80 导航音频（9241 通道，type=262147 的 PCM） ─────────

    /**
     * 导航播报走的是另一条流：9241 上 262145 参数包给 {rate, ch, bits}，262147 给 PCM。
     * 实测是 16000Hz / 单声道 / 16bit，跟音乐的 44.1k 立体声不是一个格式，
     * 塞进同一个 AudioTrack 会被反复重建（每次重建就是一声咔），所以单开一条音轨。
     */
    private static volatile AudioTrack navTrack;
    private static int navRate = 16000, navCh = 1, navBits = 16;
    private static volatile int navPeak = 0;
    private static volatile int navPkts = 0;
    private static volatile long navBytesTotal = 0;

    public static String navStatus() {
        AudioTrack t = navTrack;
        if (t == null) return "导航音轨未创建";
        try {
            AudioDeviceInfo di = t.getRoutedDevice();
            return "导航 " + navRate + "Hz/" + navCh + "ch 包=" + navPkts + " 字节=" + navBytesTotal
                    + " 欠载=" + t.getUnderrunCount() + " 路由=" + (di == null ? "未知" : deviceName(di));
        } catch (Throwable e) { return "导航音轨查询失败 " + e; }
    }

    public static synchronized void ensureNav(int rate, int channels, int bits) {
        if (navTrack != null && rate == navRate && channels == navCh && bits == navBits) return;
        try { if (navTrack != null) { navTrack.stop(); navTrack.release(); } } catch (Throwable ignored) { }
        navTrack = null;
        navRate = rate > 0 ? rate : 16000;
        navCh = channels > 0 ? channels : 1;
        navBits = bits == 8 ? 8 : 16;
        try {
            int chMask = navCh == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int enc = navBits == 8 ? AudioFormat.ENCODING_PCM_8BIT : AudioFormat.ENCODING_PCM_16BIT;
            int framePerMs = Math.max(1, navRate * (navBits == 8 ? 1 : 2) * navCh / 1000);
            int minBuf = AudioTrack.getMinBufferSize(navRate, chMask, enc);
            int buf = Math.max(minBuf * 2, framePerMs * 400);   // 导航不怕延迟，给足 400ms，绝不吞字
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(enc).setSampleRate(navRate).setChannelMask(chMask).build())
                    .setBufferSizeInBytes(buf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            navTrack = t;
            if (am == null) am = (AudioManager) MainActivity.appCtx.getSystemService(Context.AUDIO_SERVICE);
            AudioDeviceInfo dev = lastDev;
            if (dev != null) { try { t.setPreferredDevice(dev); } catch (Throwable ignored) { } }
            applyRoute("导航音轨");
            t.play();
            log("导航音频输出就绪 " + navRate + "Hz / " + navCh + "ch / " + navBits + "bit"
                    + " 缓冲=" + (buf / framePerMs) + "ms 路由=" + routedNow());
        } catch (Throwable e) { log("导航音轨创建失败 " + e); }
    }

    /** 热路径：导航 PCM，直接写本机音轨（从手机扬声器/耳机出）。 */
    public static void writeNavPcm(byte[] pcm) {
        AudioTrack t = navTrack;
        if (pcm == null || pcm.length == 0) return;
        if (t == null) { ensureNav(16000, 1, 16); t = navTrack; }
        if (t == null) return;
        try {
            int p = absPeak(pcm);
            if (p > navPeak) navPeak = p;
            navPkts++;
            navBytesTotal += pcm.length;
            t.write(pcm, 0, pcm.length, AudioTrack.WRITE_BLOCKING);   // 导航宁可慢一点也不丢字
        } catch (Throwable ignored) { }
    }

    public static String navPeakAndReset() {
        String r = "峰值=" + navPeak + " 包=" + navPkts + " 字节=" + navBytesTotal;
        navPeak = 0;
        return r;
    }

    public static synchronized void release() {
        try { if (deviceCb != null && am != null) am.unregisterAudioDeviceCallback(deviceCb); } catch (Throwable ignored) { }
        deviceCb = null;
        boundDevId = -1;
        try { if (track != null) { track.stop(); track.release(); } } catch (Throwable t) { }
        track = null;
        try { if (navTrack != null) { navTrack.stop(); navTrack.release(); } } catch (Throwable t2) { }
        navTrack = null;
    }
}
