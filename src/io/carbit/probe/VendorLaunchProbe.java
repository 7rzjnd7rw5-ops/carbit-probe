package io.carbit.probe;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * 厂商车联「拉起矩阵」探针（v8.141，实验功能，不接仪表）。
 *
 * 目的不是只拉 CarLife：小米 CarWith、OPPO Car+、vivo 智能车载、荣耀车联、百度 CarLife
 * 都可能自带一套投屏通道（CarLife / 亿连 / ICCOA / 自家协议）。所以这里不预设协议：
 *
 *   1. 逐个厂商按公开入口拉起（显式 Activity → 启动器入口 → 导出 Activity 兜底）；
 *   2. 拉起前后对比本机 LISTEN 端口（能读 /proc/net/tcp 就全量对比，读不到就逐个试已知端口）；
 *   3. 对新开的端口做一次被动指纹采集（连上去、等 700ms，看它主动发什么）；
 *   4. 如果冒出 CarLife 的 7240，就直接跑一遍 CarLife 2.0 握手，看能不能拿到画面。
 *
 * 全程不需要 adb、不需要 root、不需要无障碍。
 */
public final class VendorLaunchProbe {

    public interface Sink { void line(String s); }

    public interface Done { void done(boolean gotPicture, String summary); }

    // ── 厂商入口 ──────────────────────────────────────────────────────────
    static final class Vendor {
        final String label;
        final String pkg;
        final String cls;
        final Bundle extras;

        Vendor(String label, String pkg, String cls) { this(label, pkg, cls, null); }

        Vendor(String label, String pkg, String cls, Bundle extras) {
            this.label = label;
            this.pkg = pkg;
            this.cls = cls;
            this.extras = extras;
        }
    }

    private static Vendor[] vendors() {
        Bundle vivo = new Bundle();
        vivo.putInt("from_type", 3);
        vivo.putBoolean("mix_manual", true);
        return new Vendor[]{
                new Vendor("OPPO Car+", "com.oplus.ocar", "com.oplus.ocar.CarlifeActivity"),
                new Vendor("OPPO CarLife 组件", "com.baidu.carlife.oppo", ""),
                new Vendor("vivo 智能车载", "com.vivo.car.networking", ""),
                new Vendor("vivo 启动器", "com.vivo.carlauncher",
                        "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity"),
                new Vendor("vivo CarLife 插件", "com.baidu.carlife.vivo",
                        "com.baidu.carlife.CarlifeActivity", vivo),
                new Vendor("荣耀车联", "com.hihonor.auto",
                        "com.hihonor.auto.settings.ManagerActivity"),
                new Vendor("百度 CarLife", "com.baidu.carlife", ""),
        };
    }

    // ── 已知端口（只用来给新开端口贴标签） ────────────────────────────────
    static final int[][] KNOWN_PORTS = {
            {7240, 0}, {8240, 0}, {9240, 0}, {9241, 0}, {9242, 0}, {9340, 0}, {9440, 0},
            {10920, 1}, {10921, 1}, {10922, 1}, {10710, 1}, {10711, 1},
            {10113, 2}, {10114, 2},
    };
    static final String[] FAMILY = {"CarLife", "亿连/EasyConn", "ICCOA/ADB"};

    // CarLife 七通道
    static final int CMD = 0;
    static final String[] CH_NAMES = {"CMD", "VIDEO", "MEDIA", "TTS", "VR", "TOUCH", "DATA"};
    static final int[] CH_PORTS = {7240, 8240, 9240, 9241, 9242, 9340, 9440};
    static final int[] CH_HEADS = {8, 12, 12, 12, 12, 8, 8};

    // HU → MD
    static final int MSG_VERSION = 98305, MSG_RECEIVER_INFO = 98307, MSG_VIDEO_INIT = 98311,
            MSG_VIDEO_START = 98313, MSG_RECEIVER_ID = 98343, MSG_CHALLENGE = 98376,
            MSG_VERIFIED = 98378, MSG_FEATURES = 98386, MSG_RSA = 98411, MSG_AES_ACK = 98413;
    // MD → HU
    static final int MSG_MD_VERSION = 65538, MSG_MD_INFO = 65540, MSG_INIT_DONE = 65544,
            MSG_AUTHEN = 65609, MSG_ELIGIBLE = 65611, MSG_START_ENCRYPT = 65642,
            MSG_AES_KEY = 65644, MSG_ENCRYPT_READY = 65646, MSG_VIDEO_FRAME = 131073;

    private final Context ctx;
    private final Sink sink;
    private final Done done;
    private final AtomicBoolean running = new AtomicBoolean(true);

    // CarLife 会话状态
    private final Socket[] huSock = new Socket[7];
    private final Object[] huLock = new Object[7];
    private final AtomicLong frames = new AtomicLong();
    private final AtomicLong bytes = new AtomicLong();
    private volatile boolean encrypted, pushing, gotPicture;
    private volatile byte[] aesKey;
    private volatile KeyPair rsaKeys;
    private volatile String challenge = "";
    private volatile String mdBrand = "", mdModel = "", mdSdk = "";
    private volatile String step = "未开始";
    private volatile int cw = 1280, chh = 720, cfps = 30;
    private long t0;

    private VendorLaunchProbe(Context ctx, Sink sink, Done done) {
        this.ctx = ctx;
        this.sink = sink;
        this.done = done;
        for (int i = 0; i < huLock.length; i++) huLock[i] = new Object();
    }

    public static void run(Context ctx, Sink sink, Done done) {
        final VendorLaunchProbe p = new VendorLaunchProbe(ctx, sink, done);
        Thread t = new Thread(new Runnable() {
            @Override public void run() { p.execute(); }
        }, "vendor-launch-probe");
        t.setDaemon(true);
        t.start();
    }

    private void log(String s) {
        try { sink.line(s); } catch (Throwable ignored) { }
    }

    private void step(String s) {
        step = s;
        log("· " + s);
    }

    // ══════════════════════════════════════════════════════════════════════
    // 主流程
    // ══════════════════════════════════════════════════════════════════════

    private void execute() {
        t0 = android.os.SystemClock.elapsedRealtime();
        log("");
        log("=== 厂商车联拉起矩阵（只在本机跑，不接仪表） ===");
        log("机型 " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " / Android " + android.os.Build.VERSION.RELEASE
                + "（SDK " + android.os.Build.VERSION.SDK_INT + "）");

        try {
            boolean proc = canReadProc();
            log("端口观察方式：" + (proc ? "/proc/net/tcp 全量对比（能看见未知端口）"
                    : "读不到 /proc，只能逐个试已知端口"));

            Set<Integer> baseline = proc ? listenPorts() : knownLivingPorts();
            log("拉起前正在监听：" + describe(baseline, baseline));

            String winner = null;
            Set<Integer> seen = new HashSet<Integer>(baseline);
            List<String> report = new ArrayList<String>();

            PackageManager pm = ctx.getPackageManager();
            for (Vendor v : vendors()) {
                if (!running.get()) break;
                if (!installed(pm, v.pkg)) {
                    log("— " + v.label + "：未安装，跳过");
                    continue;
                }
                log("");
                log("— " + v.label + "（" + v.pkg + "）");
                if (!start(pm, v)) {
                    log("  × 拉不起来（入口不存在，或被系统拦了后台启动）");
                    report.add(v.label + "：拉不起来");
                    continue;
                }
                sleep(1200);
                bringSelfFront();

                Map<Integer, Long> opened = watch(proc, seen, 9000);
                if (opened.isEmpty()) {
                    log("  · 9 秒内没有新端口（界面可能起来了，但服务没监听）");
                    report.add(v.label + "：无新端口");
                    continue;
                }
                log("  ✓ 新开端口：" + describe(opened.keySet(), baseline));
                for (Integer p : opened.keySet()) fingerprint(p);
                seen.addAll(opened.keySet());
                report.add(v.label + "：" + describe(opened.keySet(), baseline));

                if (opened.containsKey(7240) || seen.contains(7240)) {
                    winner = v.label;
                    log("");
                    log("→ " + v.label + " 开了 CarLife 7240，后面的厂商先不试了，直接握手");
                    break;
                }
            }

            if (winner != null && connectHu()) {
                handshake();
            }

            String summary;
            boolean ok = gotPicture;
            if (ok) {
                summary = winner + " 拉起了 CarLife 并收到画面（" + frames.get() + " 帧）";
            } else if (winner != null) {
                summary = winner + " 开了 CarLife 端口，握手停在「" + step + "」";
            } else {
                summary = "没有厂商开 CarLife；矩阵结果见日志";
            }
            finish(ok, summary, report);
        } catch (Throwable t) {
            finish(false, "测试异常：" + t, null);
        }
    }

    private void finish(boolean ok, String summary, List<String> report) {
        if (!running.getAndSet(false)) return;
        closeHu();
        long ms = android.os.SystemClock.elapsedRealtime() - t0;
        log("");
        log("=== 结果（" + (ms / 1000.0) + "s） ===");
        if (report != null && !report.isEmpty()) {
            for (String r : report) log("  · " + r);
        }
        if (ok) log("  CarLife：收到 " + frames.get() + " 帧 / " + bytes.get() + "B");
        log("  " + summary);
        try { done.done(ok, summary); } catch (Throwable ignored) { }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 拉起
    // ══════════════════════════════════════════════════════════════════════

    private boolean start(PackageManager pm, Vendor v) {
        if (v.cls != null && v.cls.length() > 0) {
            try {
                ActivityInfo ai = pm.getActivityInfo(new ComponentName(v.pkg, v.cls), 0);
                if (ai.exported && ai.enabled) {
                    Intent i = new Intent().setComponent(new ComponentName(v.pkg, v.cls));
                    if (v.extras != null) i.putExtras(v.extras);
                    if (launch(i)) {
                        log("  → 显式拉起 " + v.cls.substring(v.cls.lastIndexOf('.') + 1)
                                + (v.extras != null ? "（带 from_type=3）" : ""));
                        return true;
                    }
                } else {
                    log("  · " + v.cls + " 不可用（exported=" + ai.exported + " enabled=" + ai.enabled + "）");
                }
            } catch (Throwable t) {
                log("  · " + v.cls + " 不存在");
            }
        }
        try {
            Intent i = pm.getLaunchIntentForPackage(v.pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (v.extras != null) i.putExtras(v.extras);
                ctx.startActivity(i);
                log("  → 启动器入口拉起");
                return true;
            }
        } catch (Throwable ignored) { }

        try {
            PackageInfo pi = pm.getPackageInfo(v.pkg, PackageManager.GET_ACTIVITIES);
            if (pi.activities == null) return false;
            int n = 0;
            String[] keys = {"carlife", "carlink", "cast", "connect", "main", "launch", "home"};
            for (ActivityInfo ai : pi.activities) {
                if (ai == null || ai.name == null || !ai.exported) continue;
                String low = ai.name.toLowerCase();
                boolean hit = false;
                for (String k : keys) if (low.contains(k)) { hit = true; break; }
                if (!hit) continue;
                if (launch(new Intent().setComponent(new ComponentName(v.pkg, ai.name)))) {
                    log("  → 导出 Activity 兜底拉起 " + ai.name.substring(ai.name.lastIndexOf('.') + 1));
                    return true;
                }
                if (++n >= 3) break;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private boolean launch(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void bringSelfFront() {
        try {
            Intent i = new Intent(ctx, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            ctx.startActivity(i);
        } catch (Throwable ignored) { }
    }

    private static boolean installed(PackageManager pm, String pkg) {
        try { pm.getPackageInfo(pkg, 0); return true; } catch (Throwable t) { return false; }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 端口观察
    // ══════════════════════════════════════════════════════════════════════

    private boolean canReadProc() {
        try {
            BufferedReader r = new BufferedReader(new FileReader("/proc/net/tcp"));
            r.readLine();
            r.close();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 本机所有 LISTEN 的 TCP 端口（>=1024），读不到返回空集合。 */
    private Set<Integer> listenPorts() {
        Set<Integer> out = new HashSet<Integer>();
        readProc("/proc/net/tcp", out);
        readProc("/proc/net/tcp6", out);
        return out;
    }

    private void readProc(String path, Set<Integer> out) {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(path));
            String line = r.readLine();
            while ((line = r.readLine()) != null) {
                String[] f = line.trim().split("\\s+");
                if (f.length < 4) continue;
                if (!"0A".equals(f[3])) continue;          // 0A = LISTEN
                int colon = f[1].lastIndexOf(':');
                if (colon < 0) continue;
                String hexPort = f[1].substring(colon + 1);
                int port = Integer.parseInt(hexPort, 16);
                if (port >= 1024) out.add(port);
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) { }
        }
    }

    private Set<Integer> knownLivingPorts() {
        Set<Integer> out = new HashSet<Integer>();
        for (int[] k : KNOWN_PORTS) {
            if (tryConnect(k[0], 250) != null) out.add(k[0]);
        }
        return out;
    }

    /**
     * 盯新端口：每 300ms 采一次，首次出现就记时间；发现之后再多看 2.5s 收尾。
     */
    private Map<Integer, Long> watch(boolean proc, Set<Integer> known, long totalMs) {
        Map<Integer, Long> first = new LinkedHashMap<Integer, Long>();
        long start = android.os.SystemClock.elapsedRealtime();
        long end = start + totalMs;
        long firstAt = 0;
        while (running.get() && android.os.SystemClock.elapsedRealtime() < end) {
            Set<Integer> now = proc ? listenPorts() : Collections.<Integer>emptySet();
            for (Integer p : now) {
                if (!known.contains(p) && !first.containsKey(p)) {
                    first.put(p, android.os.SystemClock.elapsedRealtime() - start);
                }
            }
            // /proc 看不到时（或系统把监听藏在别的网络命名空间）用已知端口兜底
            for (int[] k : KNOWN_PORTS) {
                int port = k[0];
                if (known.contains(port) || first.containsKey(port)) continue;
                if (tryConnect(port, 200) != null) {
                    first.put(port, android.os.SystemClock.elapsedRealtime() - start);
                }
            }
            if (!first.isEmpty()) {
                if (firstAt == 0) firstAt = android.os.SystemClock.elapsedRealtime();
                else if (android.os.SystemClock.elapsedRealtime() - firstAt > 2500) break;
            }
            sleep(300);
        }
        return first;
    }

    /** 连上去等 700ms，看服务端主动发什么；顺便记录哪些地址能连。 */
    private void fingerprint(int port) {
        String host = null;
        Socket s = null;
        try {
            for (String h : hosts()) {
                Socket x = new Socket();
                try {
                    x.connect(new InetSocketAddress(h, port), 400);
                    host = h;
                    s = x;
                    break;
                } catch (Throwable ignored) {
                    try { x.close(); } catch (Throwable ignored2) { }
                }
            }
            if (s == null) {
                log("      " + port + " 端口表里有，但 loopback/p2p 都连不上（可能只绑在别的网卡）");
                return;
            }
            s.setSoTimeout(700);
            byte[] buf = new byte[24];
            int n;
            try {
                n = s.getInputStream().read(buf);
            } catch (SocketTimeoutException te) {
                n = -1;
            }
            if (n > 0) {
                log("      " + port + " @" + host + " 主动数据 " + n + "B：" + hex(buf, n));
            } else {
                log("      " + port + " @" + host + " 连上但无主动数据（等服务端先发/等握手）");
            }
        } catch (Throwable t) {
            log("      " + port + " 指纹失败：" + t.getClass().getSimpleName());
        } finally {
            try { if (s != null) s.close(); } catch (Throwable ignored) { }
        }
    }

    private static String hex(byte[] b, int n) {
        StringBuilder sb = new StringBuilder();
        StringBuilder ascii = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02X ", b[i] & 0xFF));
            int c = b[i] & 0xFF;
            ascii.append(c >= 32 && c < 127 ? (char) c : '.');
        }
        return sb.toString().trim() + "  |" + ascii + "|";
    }

    /** 能连的地址：loopback + Wi-Fi Direct 网段（CarWith 的 10113 常绑在 192.168.49.x）。 */
    private List<String> hosts() {
        List<String> out = new ArrayList<String>();
        out.add("127.0.0.1");
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (ip != null && ip.startsWith("192.168.49.") && !out.contains(ip)) out.add(ip);
                }
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private String describe(Set<Integer> ports, Set<Integer> baseline) {
        if (ports == null || ports.isEmpty()) return "无";
        StringBuilder sb = new StringBuilder();
        for (Integer p : ports) {
            if (sb.length() > 0) sb.append("、");
            sb.append(p);
            String tag = tagOf(p);
            if (tag != null) sb.append("(").append(tag).append(")");
        }
        return sb.toString();
    }

    private static String tagOf(int port) {
        for (int[] k : KNOWN_PORTS) {
            if (k[0] == port) return FAMILY[k[1]];
        }
        return null;
    }

    // ══════════════════════════════════════════════════════════════════════
    // CarLife 握手（端口出现后才跑）
    // ══════════════════════════════════════════════════════════════════════

    private Socket tryConnect(int port, int timeoutMs) {
        for (String h : hosts()) {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(h, port), timeoutMs);
                s.setTcpNoDelay(true);
                return s;
            } catch (Throwable ignored) {
                try { if (s != null) s.close(); } catch (Throwable ignored2) { }
            }
        }
        return null;
    }

    private boolean connectHu() {
        log("");
        log("=== 以车机身份连本机 CarLife 七通道 ===");
        Socket cmd = tryConnect(CH_PORTS[CMD], 1200);
        if (cmd == null) {
            log("  7240 连不上，放弃握手");
            return false;
        }
        huSock[CMD] = cmd;
        for (int i = 1; i < CH_PORTS.length; i++) {
            Socket s = tryConnect(CH_PORTS[i], 800);
            if (s == null) log("  · " + CH_NAMES[i] + " " + CH_PORTS[i] + " 没连上");
            else {
                huSock[i] = s;
                log("  · " + CH_NAMES[i] + " " + CH_PORTS[i] + " 已连");
            }
        }
        for (int i = 0; i < huSock.length; i++) {
            final int ch = i;
            final Socket s = huSock[i];
            if (s == null) continue;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { readLoop(ch, s); }
            }, "hu-" + CH_NAMES[i]);
            t.setDaemon(true);
            t.start();
        }
        return true;
    }

    private void readLoop(int ch, Socket s) {
        try {
            s.setSoTimeout(15000);
            InputStream in = s.getInputStream();
            while (running.get() && !s.isClosed()) {
                Frame f;
                try {
                    f = readFrame(in, ch);
                } catch (SocketTimeoutException te) {
                    continue;
                }
                if (f == null) break;
                if (ch == CMD) onCmd(f);
                else if (ch == 1) onVideo(f);
            }
        } catch (Throwable t) {
            if (running.get() && ch == CMD) log("  ! CMD 读线程结束：" + t);
        }
    }

    private void handshake() {
        log("=== CarLife 2.0 握手 ===");
        sleep(150);
        try {
            sendCmd(MSG_VERSION, new W().i32(1, 4).i32(2, 0).bytes());
            step("已发版本协商");
        } catch (Throwable t) {
            log("  版本协商发不出去：" + t);
            return;
        }
        long end = System.currentTimeMillis() + 45000;
        while (running.get() && System.currentTimeMillis() < end) {
            if (gotPicture && frames.get() > 30) break;
            sleep(200);
        }
    }

    private void onVideo(Frame f) {
        if (!pushing || f.msg != MSG_VIDEO_FRAME || f.body.length == 0) return;
        byte[] body = f.body;
        if (encrypted) {
            try { body = aes(Cipher.DECRYPT_MODE, body); } catch (Throwable ignored) { }
        }
        if (body.length == 0) return;
        long n = frames.incrementAndGet();
        long total = bytes.addAndGet(body.length);
        if (n == 1) log("  ✓ 第一帧到达：" + body.length + "B，加密=" + encrypted);
        if (n <= 3 || n % 100 == 0) {
            log("    帧#" + n + " " + body.length + "B 累计" + total + "B"
                    + (hasNal(body, 7) ? " [SPS]" : "") + (hasNal(body, 8) ? " [PPS]" : "")
                    + (hasNal(body, 5) ? " [IDR]" : ""));
        }
        if (hasNal(body, 7) || hasNal(body, 8) || hasNal(body, 5)) gotPicture = true;
    }

    private void onCmd(Frame f) throws Exception {
        int id = f.msg;
        byte[] body = f.body;
        if (encrypted && body.length > 0) {
            try { body = aes(Cipher.DECRYPT_MODE, body); } catch (Throwable ignored) { }
        }
        log("  ← 0x" + Integer.toHexString(id) + " (" + name(id) + ") " + body.length + "B");

        switch (id) {
            case MSG_MD_VERSION:
                step("版本协商：" + ((int) R.i32(body, 1) == 1 ? "匹配" : "不匹配"));
                break;
            case MSG_MD_INFO:
                mdBrand = R.str(body, 4);
                mdModel = R.str(body, 14);
                mdSdk = R.str(body, 20);
                step("手机信息 " + mdBrand + "/" + mdModel + "/" + mdSdk);
                if (challenge.length() == 0) sendChallenge();
                break;
            case MSG_AUTHEN: {
                String got = R.str(body, 1);
                boolean ok = proof().equalsIgnoreCase(got == null ? "" : got);
                step("身份证明：" + (ok ? "通过" : "对不上"));
                sendCmd(MSG_VERIFIED, new W().bool(1, ok).bytes());
                if (!ok) { closeHu(); running.set(false); return; }
                sendCmd(MSG_RECEIVER_INFO, new W().str(1, "Android")
                        .str(2, android.os.Build.MANUFACTURER)
                        .str(3, android.os.Build.MODEL)
                        .str(4, String.valueOf(android.os.Build.VERSION.SDK_INT))
                        .str(5, "CarLocal").bytes());
                sendCmd(MSG_RECEIVER_ID, new W().str(1, UUID.randomUUID().toString()).bytes());
                sendCmd(MSG_FEATURES, features());
                break;
            }
            case MSG_ELIGIBLE:
                step("手机资格：" + (R.bool(body, 1) ? "通过" : "被拒绝"));
                break;
            case MSG_START_ENCRYPT: {
                if (rsaKeys == null) {
                    KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
                    kpg.initialize(2048);
                    rsaKeys = kpg.generateKeyPair();
                }
                sendCmd(MSG_RSA, new W().str(1,
                        java.util.Base64.getEncoder().encodeToString(rsaKeys.getPublic().getEncoded())).bytes());
                step("已发 RSA 公钥");
                break;
            }
            case MSG_AES_KEY: {
                String wrapped = R.str(body, 1);
                if (rsaKeys == null || wrapped == null) throw new IOException("缺 RSA 密钥");
                Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                rsa.init(Cipher.DECRYPT_MODE, rsaKeys.getPrivate());
                byte[] key = rsa.doFinal(java.util.Base64.getDecoder().decode(wrapped));
                if (key.length != 16 && key.length != 24 && key.length != 32) {
                    throw new IOException("AES 长度异常 " + key.length);
                }
                aesKey = key;
                encrypted = true;
                sendCmd(MSG_AES_ACK, new byte[0]);
                step("AES-" + (key.length * 8) + " 已协商");
                break;
            }
            case MSG_ENCRYPT_READY:
                sendCmd(MSG_VIDEO_INIT, new W().i32(1, cw).i32(2, chh).i32(3, cfps).bytes());
                step("已请求画布 " + cw + "x" + chh + "@" + cfps);
                break;
            case MSG_INIT_DONE:
                cw = (int) R.i32(body, 1);
                chh = (int) R.i32(body, 2);
                cfps = (int) R.i32(body, 3);
                step("画布 " + cw + "x" + chh + "@" + cfps + "，请求推流");
                if (!pushing) {
                    pushing = true;
                    sendCmd(MSG_VIDEO_START, new byte[0]);
                }
                break;
            default:
                break;
        }
    }

    private void sendChallenge() throws IOException {
        byte[] rnd = new byte[16];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : rnd) sb.append(String.format("%02x", b & 0xFF));
        challenge = sb.toString();
        sendCmd(MSG_CHALLENGE, new W().str(1, "2.0;" + challenge).bytes());
        step("已发身份挑战");
    }

    private String proof() {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            md.update("CARLIFE".getBytes(StandardCharsets.US_ASCII));
            md.update(nullSafe(mdBrand).getBytes(StandardCharsets.UTF_8));
            md.update(nullSafe(mdModel).getBytes(StandardCharsets.UTF_8));
            md.update(nullSafe(mdSdk).getBytes(StandardCharsets.UTF_8));
            md.update(nullSafe(challenge).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String nullSafe(String s) { return s == null ? "" : s; }

    private byte[] features() {
        byte[] f = new W().str(1, "CONTENT_ENCRYPTION").i32(2, 1).bytes();
        return new W().i32(1, 1).msg(2, f).bytes();
    }

    private static String name(int id) {
        switch (id) {
            case MSG_MD_VERSION: return "MD_VERSION";
            case MSG_MD_INFO: return "MD_INFO";
            case MSG_INIT_DONE: return "MD_VIDEO_INIT_DONE";
            case MSG_AUTHEN: return "MD_AUTHEN_RESPONSE";
            case MSG_ELIGIBLE: return "MD_PHONE_ELIGIBLE";
            case MSG_START_ENCRYPT: return "MD_RSA_REQ";
            case MSG_AES_KEY: return "MD_AES_KEY";
            case MSG_ENCRYPT_READY: return "MD_ENCRYPT_READY";
            case MSG_VIDEO_FRAME: return "VIDEO_FRAME";
            case MSG_VERSION: return "HU_VERSION";
            case MSG_RECEIVER_INFO: return "HU_RECEIVER_INFO";
            case MSG_RECEIVER_ID: return "HU_RECEIVER_ID";
            case MSG_CHALLENGE: return "HU_PHONE_CHALLENGE";
            case MSG_VERIFIED: return "HU_VERIFIED_PHONE_RESULT";
            case MSG_FEATURES: return "HU_FEATURES";
            case MSG_RSA: return "HU_RSA_PUBLIC_KEY";
            case MSG_AES_ACK: return "HU_AES_RECEIVED_ACK";
            case MSG_VIDEO_INIT: return "HU_VIDEO_INIT";
            case MSG_VIDEO_START: return "HU_VIDEO_START";
            default: return "?" + id;
        }
    }

    // ── 帧 ──────────────────────────────────────────────────────────────

    static final class Frame {
        int msg;
        byte[] body;
    }

    private Frame readFrame(InputStream in, int ch) throws IOException {
        int head = CH_HEADS[ch];
        byte[] h = new byte[head];
        int first = in.read();
        if (first < 0) return null;
        h[0] = (byte) first;
        readFully(in, h, 1, head - 1);
        int len, msg;
        if (head == 8) {
            len = ((h[0] & 0xFF) << 8) | (h[1] & 0xFF);
            msg = i32(h, 4);
        } else {
            len = i32(h, 0);
            msg = i32(h, 8);
        }
        int limit = head == 8 ? 32767 : 2 * 1024 * 1024;
        if (len < 0 || len > limit) throw new IOException("帧长异常 " + len);
        byte[] body = new byte[len];
        if (len > 0) readFully(in, body, 0, len);
        Frame f = new Frame();
        f.msg = msg;
        f.body = body;
        return f;
    }

    private void sendCmd(int msg, byte[] body) throws IOException {
        Socket s = huSock[CMD];
        if (s == null || s.isClosed()) throw new IOException("CMD 未连接");
        byte[] wire = body;
        if (encrypted) {
            try { wire = aes(Cipher.ENCRYPT_MODE, body); } catch (Throwable t) {
                throw new IOException("AES 加密失败");
            }
        }
        byte[] h = new byte[8];
        h[0] = (byte) ((wire.length >>> 8) & 0xFF);
        h[1] = (byte) (wire.length & 0xFF);
        putI32(h, 4, msg);
        synchronized (huLock[CMD]) {
            OutputStream out = s.getOutputStream();
            out.write(h);
            out.write(wire);
            out.flush();
        }
    }

    private byte[] aes(int mode, byte[] in) throws Exception {
        Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
        c.init(mode, new SecretKeySpec(aesKey, "AES"));
        return c.doFinal(in);
    }

    private void closeHu() {
        for (int i = 0; i < huSock.length; i++) {
            try { if (huSock[i] != null) huSock[i].close(); } catch (Throwable ignored) { }
            huSock[i] = null;
        }
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int r = in.read(buf, off + read, len - read);
            if (r < 0) throw new EOFException("帧被截断");
            read += r;
        }
    }

    private static void putI32(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static int i32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static boolean hasNal(byte[] b, int type) {
        for (int i = 0; i + 4 < b.length; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1 && (b[i + 4] & 0x1F) == type) {
                return true;
            }
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1 && (b[i + 3] & 0x1F) == type) {
                return true;
            }
        }
        return false;
    }

    // ── protobuf ────────────────────────────────────────────────────────

    static final class W {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void varint(long v) {
            while ((v & ~0x7FL) != 0) {
                out.write((int) ((v & 0x7F) | 0x80));
                v >>>= 7;
            }
            out.write((int) v);
        }

        private void tag(int field, int wire) { varint(((long) field << 3) | wire); }

        W i32(int field, int v) { tag(field, 0); varint(v); return this; }

        W bool(int field, boolean v) { tag(field, 0); varint(v ? 1 : 0); return this; }

        W str(int field, String v) {
            byte[] b = (v == null ? "" : v).getBytes(StandardCharsets.UTF_8);
            tag(field, 2);
            varint(b.length);
            out.write(b, 0, b.length);
            return this;
        }

        W msg(int field, byte[] b) {
            tag(field, 2);
            varint(b.length);
            out.write(b, 0, b.length);
            return this;
        }

        byte[] bytes() { return out.toByteArray(); }
    }

    static final class R {
        static Map<Integer, Object> all(byte[] b) {
            Map<Integer, Object> map = new HashMap<Integer, Object>();
            int p = 0;
            while (p < b.length) {
                long t = 0;
                int shift = 0;
                while (p < b.length) {
                    int x = b[p++] & 0xFF;
                    t |= (long) (x & 0x7F) << shift;
                    if ((x & 0x80) == 0) break;
                    shift += 7;
                }
                int field = (int) (t >>> 3);
                int wire = (int) (t & 7);
                Object value = null;
                if (wire == 0) {
                    long v = 0;
                    int sh = 0;
                    while (p < b.length) {
                        int x = b[p++] & 0xFF;
                        v |= (long) (x & 0x7F) << sh;
                        if ((x & 0x80) == 0) break;
                        sh += 7;
                    }
                    value = Long.valueOf(v);
                } else if (wire == 2) {
                    long len = 0;
                    int sh = 0;
                    while (p < b.length) {
                        int x = b[p++] & 0xFF;
                        len |= (long) (x & 0x7F) << sh;
                        if ((x & 0x80) == 0) break;
                        sh += 7;
                    }
                    int n = (int) Math.min(len, b.length - p);
                    byte[] r = new byte[n];
                    System.arraycopy(b, p, r, 0, n);
                    p += n;
                    value = r;
                } else if (wire == 5) {
                    if (p + 4 > b.length) break;
                    p += 4;
                    value = Long.valueOf(0);
                } else {
                    break;
                }
                if (!map.containsKey(field)) map.put(field, value);
            }
            return map;
        }

        static long i32(byte[] b, int field) {
            Object v = all(b).get(field);
            return v instanceof Long ? (Long) v : 0L;
        }

        static boolean bool(byte[] b, int field) { return i32(b, field) != 0; }

        static String str(byte[] b, int field) {
            Object v = all(b).get(field);
            return v instanceof byte[] ? new String((byte[]) v, StandardCharsets.UTF_8) : null;
        }
    }
}
