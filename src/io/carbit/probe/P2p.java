package io.carbit.probe;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Looper;

/**
 * 让本机自己建一个 Wi-Fi Direct 组（默认成为 GO）。
 *
 * 目的：CarWith 的 adb 模式把服务端 socket 绑在 p2p 接口地址上（192.168.49.x:10113），
 * 组一旦解散，那个地址就没了，本机连它必超时。先把组建起来，地址才重新可用，
 * 这样才能在同一台机器上用 loopback 扮演“车机”去连 CarWith 的服务端。
 */
public class P2p {

    public interface Cb {
        void done(boolean ok, String detail);
    }

    public static void createGroup(final Context ctx, final Cb cb) {
        final WifiP2pManager mgr =
                (WifiP2pManager) ctx.getApplicationContext().getSystemService(Context.WIFI_P2P_SERVICE);
        if (mgr == null) {
            cb.done(false, "取不到 WifiP2pManager（系统可能没开 p2p）");
            return;
        }
        final WifiP2pManager.Channel ch =
                mgr.initialize(ctx.getApplicationContext(), Looper.getMainLooper(),
                        new WifiP2pManager.ChannelListener() {
                            @Override public void onChannelDisconnected() { }
                        });

        final BroadcastReceiver rx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (!WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(i.getAction())) return;
                WifiP2pInfo info = i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO);
                if (info == null || !info.groupFormed) return;
                try { c.unregisterReceiver(this); } catch (Throwable ignored) { }
                String go = info.groupOwnerAddress == null
                        ? "null" : info.groupOwnerAddress.getHostAddress();
                cb.done(true, (info.isGroupOwner ? "本机=GO" : "本机=CLIENT") + "，组主地址 " + go);
            }
        };
        try {
            ctx.getApplicationContext().registerReceiver(rx,
                    new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION));
        } catch (Throwable t) {
            cb.done(false, "注册 p2p 广播失败: " + t.getMessage());
            return;
        }

        mgr.createGroup(ch, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { }
            @Override public void onFailure(int reason) {
                try { ctx.getApplicationContext().unregisterReceiver(rx); } catch (Throwable ignored) { }
                cb.done(false, "createGroup 失败 reason=" + reason + "(" + reasonText(reason) + ")");
            }
        });
    }


    // ─────────── 直连仪表：走 Wi-Fi Direct，不占手机 Wi-Fi，不影响流量 ───────────

    /** 二维码里带出来的目标设备名/MAC（官方 QrResult 里就是 name / mac 两个字段） */
    public static volatile String wantName = null;
    public static volatile String wantMac = null;

    /** 8.141：P2P 优先开关（主界面那个「P2P 强制」）。开着时不因空扫认输，一直扫到有结果或上层叫停。 */
    public static volatile boolean forceScan = false;
    private static volatile boolean rediscoverScheduled;

    public interface Cb2 {
        void log(String s);
        void done(boolean ok, String msg);
    }

    /** 扫 P2P 设备 → 匹配仪表 → connect(groupOwnerIntent=-1, WPS=PBC) → 取组主地址。 */
    /** 猜组主地址：本机 p2p0 是 192.168.13.20 时组主就是同网段的 .1；本机自己就是 .1 时直接用自己。 */
    static String goIpGuess() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (ni == null || !ni.getName().startsWith("p2p")) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address) {
                        String ip = a.getHostAddress();
                        String[] q = ip.split("\\.");
                        if (q.length == 4) {
                            if (q[3].equals("1")) return ip;
                            return q[0] + "." + q[1] + "." + q[2] + ".1";
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        return "192.168.13.1";
    }

    private static volatile boolean connectedOnce;
    /** 8.123：仪表最近一次连进来/拉帧的时刻。只要这个还在跳，组就是活的，超时定时器绝不许拆。 */
    private static volatile long lastDashAliveMs;
    public static void noteDashAlive() { lastDashAliveMs = System.currentTimeMillis(); }
    public static boolean dashAliveRecently() { return lastDashAliveMs > 0 && System.currentTimeMillis() - lastDashAliveMs < 8000; }

    // 8.118：connectOnce 挂的「10 秒没回调就拆组」定时器。以前组网成功后没取消，
    // 到点照样 removeGroup，把已经跑起来的投屏一把拆掉（15:39:02 那轮就是这么断的）。
    private static volatile android.os.Handler p2pHandler;
    private static volatile Runnable p2pPendingRetry;

    static boolean groupAlreadyFormed() {
        if (!connectedOnce) return true;              // 还没开始连，别让定时器拆组
        return false;
    }

    /** 组网成功/放弃时调用：把还挂着的超时定时器摘掉，避免误拆已经成立的组。 */
    private static void cancelPendingRetry() {
        android.os.Handler h = p2pHandler;
        Runnable r = p2pPendingRetry;
        if (h != null && r != null) h.removeCallbacks(r);
        p2pPendingRetry = null;
    }

    public static void directConnect(final Context ctx, final Cb2 cb) {
        connectedOnce = false;
        // 一个回调只能生效一次：复用已有组和"连接成功"两条路径可能同时命中，重复 done(true) 会触发两遍开流
        final java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
        final Cb2 cbo = new Cb2() {
            @Override public void log(String msg) { cb.log(msg); }
            @Override public void done(boolean ok, String msg) { if (fired.compareAndSet(false, true)) cb.done(ok, msg); }
        };
        final android.content.Context app = ctx.getApplicationContext();
        final WifiP2pManager mgr = (WifiP2pManager) app.getSystemService(Context.WIFI_P2P_SERVICE);
        if (mgr == null) { cbo.done(false, "系统没有 WifiP2pManager"); return; }
        final WifiP2pManager.Channel ch = mgr.initialize(app, Looper.getMainLooper(),
                new WifiP2pManager.ChannelListener() {
                    @Override public void onChannelDisconnected() { cbo.log("p2p 通道断开"); }
                });

        // 已经有现成组：直接复用，避免 connect reason=2（wifi 正忙）白跑一趟
        try {
            mgr.requestGroupInfo(ch, new WifiP2pManager.GroupInfoListener() {
                @Override public void onGroupInfoAvailable(android.net.wifi.p2p.WifiP2pGroup grp) {
                    if (grp != null && grp.getNetworkName() != null) {
                        // 组主地址不能写死：本机当 GO 时组主就是本机（192.168.49.1 那侧），
                        // 只有 CLIENT 时连的才是对方。这里如实回，别把 192.168.13.1 当成永远对。
                        String go = grp.isGroupOwner() ? "本机(GO)" : "组主(对端)";
                        // 8.111：已有组不等于组是活的。13:33/13:40 就是复用一个残留组，
                        // 组主 192.168.13.1 五个仪表端口全死，还一路走到黑。
                        // 先探一下组主端口，全不通就拆组重连。
                        boolean alive = Net.portOpen(goIpGuess(), 10930, 500)
                                || Net.portOpen(goIpGuess(), 10920, 500)
                                || Net.portOpen(goIpGuess(), 10710, 500);
                        if (!alive) {
                            cbo.log("已有组 " + grp.getNetworkName() + "，但组主 " + goIpGuess()
                                    + " 的 10930/10920/10710 全不通 → 是残留组，拆掉重连");
                            try { mgr.removeGroup(ch, null); } catch (Throwable ignored) { }
                        } else if (!connectedOnce) {
                            connectedOnce = true;
                            cbo.log("检测到已有 P2P 组：" + grp.getNetworkName()
                                    + (grp.isGroupOwner() ? "（本机=GO）" : "（本机=CLIENT）") + "，直接复用，不重新连");
                            // 必须带上"组主地址"：MainActivity 从这句话里取 IP 放进"投给"输入框并置 p2pReady。
                            // 之前只回"本机=CLIENT(已有组)，组主(对端)"，取不到 IP → p2pReady 一直 false
                            // → doStartAll 又去直连 → 死循环，永远开不了流（13:12 那次就是这么卡住的）。
                            cbo.done(true, (grp.isGroupOwner() ? "本机=GO(已有组)" : "本机=CLIENT(已有组)")
                                    + "，组主地址 " + goIpGuess());
                        }
                    }
                }
            });
        } catch (Throwable ignored) { }

        final BroadcastReceiver rx = new BroadcastReceiver() {
            private boolean connecting = false;
            private boolean done = false;
            private boolean noPeerHinted = false;
            private int emptyScans = 0;
            private long scanStartMs = 0;

            @Override public void onReceive(Context c, final Intent i) {
                try { handle(c, i); } catch (Throwable t) { cbo.log("p2p 回调异常: " + t); }
            }

            private void handle(Context c, Intent i) {
                String a = i.getAction();
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a)) {
                    mgr.requestPeers(ch, new WifiP2pManager.PeerListListener() {
                        @Override public void onPeersAvailable(WifiP2pDeviceList peers) {
                            if (done || peers == null) return;
                            WifiP2pDevice pick = null;
                            String names = "";
                            for (WifiP2pDevice d : peers.getDeviceList()) {
                                if (d.deviceName == null || d.deviceName.length() == 0) continue;
                                names = names + d.deviceName + "(" + d.deviceAddress + ") ";
                                // 8.127：码里的 mac 是 WLAN/AP 的 BSSID，P2P 的 deviceAddress 通常是同芯片 +1/+2，
                                // 全等永远不中。改成前 5 字节相同就算同一台。
                                if (wantMac != null && d.deviceAddress != null
                                        && wantMac.trim().length() >= 14 && d.deviceAddress.length() >= 14
                                        && d.deviceAddress.substring(0, 14).equalsIgnoreCase(wantMac.trim().substring(0, 14))) {
                                    pick = d; break;
                                }
                                if (wantName != null && wantName.equalsIgnoreCase(d.deviceName)) { pick = d; break; }
                                String up = d.deviceName.toUpperCase();
                                // 8.135：加钱江/贝纳利（qj-5G-* / QIANJIANG / BENELLI），老前缀不动
                                if (up.contains("VOGE") || up.contains("DS625") || up.contains("EASYCONN")
                                        || up.contains("QJ-5G") || up.contains("QIANJIANG") || up.contains("BENELLI")) pick = d;
                            }
                            if (pick == null && peers.getDeviceList().size() == 1) {
                                pick = peers.getDeviceList().iterator().next();
                            }
                            cbo.log("P2P 设备: " + (names.length() == 0 ? "（空）" : names));
                            if (pick == null) {
                                // 8.129：扫不到目标时别无限等。3 次空扫且已过 8 秒 → 主动认输，
                                // 让上层退到"连仪表热点"这条路（250GT 有些车只广播热点，根本不进 P2P）。
                                if (scanStartMs == 0) scanStartMs = System.currentTimeMillis();
                                emptyScans++;
                                long el = System.currentTimeMillis() - scanStartMs;
                                if (!forceScan && emptyScans >= 3 && el >= 8000) {
                                    cbo.done(false, "连扫 " + emptyScans + " 次没发现仪表（" + (el / 1000)
                                            + "s）—— 这台车可能只广播热点、不在 P2P 里");
                                    return;
                                }
                                if (!noPeerHinted) {
                                    noPeerHinted = true;
                                    cbo.log("没找到像仪表的目标，继续扫…（仪表没在广播 P2P：去仪表上重新进一次投屏/互联页，或熄火重启仪表）"
                                            + (forceScan ? "；P2P 强制模式下不会自己认输" : ""));
                                }
                                return;
                            }
                            if (connecting) return;
                            connecting = true;
                            cbo.log("匹配到 " + pick.deviceName + " / " + pick.deviceAddress + "，正在连接（WPS=PBC，GO 意图=-1）");
                            WifiP2pConfig cfg = new WifiP2pConfig();
                            cfg.deviceAddress = pick.deviceAddress;
                            cfg.groupOwnerIntent = -1;
                            cfg.wps.setup = 0;   // PBC
                            connectWithRetry(mgr, ch, cfg, cbo, new Runnable() {
                                @Override public void run() { connecting = false; }
                            });
                        }
                    });
                    return;
                }
                if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                    WifiP2pInfo info = i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO);
                    if (info == null || !info.groupFormed || done) return;
                    done = true;
                    connectedOnce = true;          // 8.118：组已经成立，10 秒超时定时器必须作废
                    cancelPendingRetry();
                    try { c.unregisterReceiver(this); } catch (Throwable ignored) { }
                    String go = info.groupOwnerAddress == null ? "null" : info.groupOwnerAddress.getHostAddress();
                    cbo.done(true, (info.isGroupOwner ? "本机=GO" : "本机=CLIENT") + "，组主地址 " + go);
                }
            }
        };

        IntentFilter f = new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        try { app.registerReceiver(rx, f); } catch (Throwable t) { cbo.done(false, "注册广播失败: " + t); return; }

        // 8.113：先拆掉可能残留的旧组再搜。之前 13:40 / 13:45 两轮 connect 发出去后
        // 一条回调都没有，最像的就是旧组还占着 p2p 口。
        final Runnable[] startDiscover = new Runnable[1];
        startDiscover[0] = new Runnable() {
            @Override public void run() { reallyDiscover(mgr, ch, cbo, rx, app); }
        };
        try {
            mgr.removeGroup(ch, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    cbo.log("已拆掉残留的旧 P2P 组，1.2 秒后重新搜索");
                    new android.os.Handler(Looper.getMainLooper()).postDelayed(startDiscover[0], 1200);
                }
                @Override public void onFailure(int reason) {
                    cbo.log("拆组：reason=" + reason + "(" + reasonText(reason) + ")（本来没有组时会这样，正常）"
                            + (reason == WifiP2pManager.BUSY
                                ? "；旧组拆不掉 → 到「设置 → WLAN」里把 VOGE-XXXX 断开一次，再回来重试"
                                : ""));
                    new android.os.Handler(Looper.getMainLooper()).postDelayed(startDiscover[0], 300);
                }
            });
        } catch (Throwable t) {
            cbo.log("拆组异常 " + t + "，直接搜");
            startDiscover[0].run();
        }
    }

    /** connect 后 10 秒内没有"组已形成"就拆组重连，最多 3 次。 */
    private static void connectWithRetry(final WifiP2pManager mgr, final WifiP2pManager.Channel ch,
                                        WifiP2pConfig cfg, final Cb2 cbo, final Runnable onGiveUp) {
        final android.os.Handler h = new android.os.Handler(Looper.getMainLooper());
        final int[] tries = {1};
        connectOnce(mgr, ch, cfg, h, tries, cbo, onGiveUp);
    }

    private static void connectOnce(final WifiP2pManager mgr, final WifiP2pManager.Channel ch,
                                    final WifiP2pConfig cfg, final android.os.Handler h,
                                    final int[] tries, final Cb2 cbo, final Runnable onGiveUp) {
        final Runnable[] retry = new Runnable[1];
        retry[0] = new Runnable() {
            @Override public void run() {
                if (connectedOnce) {                 // 8.118：组已经成了，这条定时器不该再动手
                    cbo.log("· 超时定时器到点，但组网已成功 → 不动组");
                    return;
                }
                // 8.123：组网回调可能因为"手机本来就还在旧组里"而永远不来，可仪表已经连进 10920/10921 了。
                // 16:43 那轮就是这么被拆掉的：推了 232 帧好好的，10 秒定时器一到 removeGroup，画面立刻断。
                if (dashAliveRecently()) {
                    cbo.log("· 超时定时器到点，但 8 秒内有仪表连入/拉帧 → 视为组已成立，不动组");
                    connectedOnce = true;
                    return;
                }
                if (tries[0] >= 3) {
                    cbo.log("连了 " + tries[0] + " 次都没有组网回调，放弃");
                    onGiveUp.run();
                    return;
                }
                tries[0]++;
                cbo.log("connect 10 秒没回调，拆组重连第 " + tries[0] + " 次");
                mgr.removeGroup(ch, null);
                h.postDelayed(new Runnable() {
                    @Override public void run() { connectOnce(mgr, ch, cfg, h, tries, cbo, onGiveUp); }
                }, 1000);
            }
        };
        mgr.connect(ch, cfg, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                cbo.log("connect 已发出（第 " + tries[0] + " 次），等组网回调…");
                p2pHandler = h;
                p2pPendingRetry = retry[0];
                h.postDelayed(retry[0], 10000);
            }
            @Override public void onFailure(int reason) {
                cbo.log("connect 失败 reason=" + reason + "(" + reasonText(reason) + ")（第 " + tries[0] + " 次）");
                h.postDelayed(retry[0], 1500);
            }
        });
    }

    private static void reallyDiscover(final WifiP2pManager mgr, final WifiP2pManager.Channel ch,
                                      final Cb2 cbo, final BroadcastReceiver rx, final Context app) {
        mgr.discoverPeers(ch, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                cbo.log("开始搜索 P2P 设备（约 10 秒）…");
                // 8.141：强制模式下最常见的不是"扫到空列表"，而是"连一个 peers 回调都不来"——
                // 12-03 08:14 那份就是这样，搜完一整段日志里一条「P2P 设备」都没有。
                // 等窗口过去就再没机会了，所以每 6 秒 stopDiscovery + discoverPeers 再起一轮，最多补 4 轮。
                if (!forceScan || rediscoverScheduled) return;
                rediscoverScheduled = true;
                final android.os.Handler h = new android.os.Handler(Looper.getMainLooper());
                final int[] n = {0};
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (!forceScan || connectedOnce || n[0] >= 4) { rediscoverScheduled = false; return; }
                        n[0]++;
                        cbo.log("· P2P 强制模式：第 " + n[0] + "/4 轮重扫（还没有 peers 回调）");
                        try { mgr.stopPeerDiscovery(ch, new WifiP2pManager.ActionListener() {
                            @Override public void onSuccess() { }
                            @Override public void onFailure(int reason) { }
                        }); } catch (Throwable ignored) { }
                        try { mgr.discoverPeers(ch, null); } catch (Throwable ignored) { }
                        h.postDelayed(this, 6000);
                    }
                }, 6000);
            }
            @Override public void onFailure(int reason) {
                if (reason == WifiP2pManager.P2P_UNSUPPORTED) {
                    try { app.unregisterReceiver(rx); } catch (Throwable ignored) { }
                    cbo.done(false, "这台手机不支持 Wi-Fi Direct");
                } else {
                    cbo.log("discoverPeers 失败 reason=" + reason + "(" + reasonText(reason) + ")，2 秒后重试");
                    new android.os.Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override public void run() { mgr.discoverPeers(ch, null); }
                    }, 2000);
                }
            }
        });
    }

    /** 只查"此刻有没有现成的 P2P 组"，不建组、不连、不改任何状态：给启动自检轮询用。 */
    public interface CbGroup { void done(boolean ok, String detail); }

    public static void queryGroup(final Context ctx, final CbGroup cb) {
        final android.content.Context app = ctx.getApplicationContext();
        final WifiP2pManager mgr = (WifiP2pManager) app.getSystemService(Context.WIFI_P2P_SERVICE);
        if (mgr == null) { cb.done(false, "系统没有 WifiP2pManager"); return; }
        final WifiP2pManager.Channel ch = mgr.initialize(app, Looper.getMainLooper(), null);
        final java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
        final android.os.Handler h = new android.os.Handler(Looper.getMainLooper());
        try {
            mgr.requestGroupInfo(ch, new WifiP2pManager.GroupInfoListener() {
                @Override public void onGroupInfoAvailable(android.net.wifi.p2p.WifiP2pGroup grp) {
                    if (!fired.compareAndSet(false, true)) return;
                    if (grp != null && grp.getNetworkName() != null) {
                        cb.done(true, "组 " + grp.getNetworkName()
                                + (grp.isGroupOwner() ? "（本机=GO）" : "（本机=CLIENT）")
                                + "，组主地址 " + goIpGuess());
                    } else {
                        cb.done(false, "没有现成的组");
                    }
                }
            });
        } catch (Throwable t) { cb.done(false, "查询异常 " + t); return; }
        // 有些机型 requestGroupInfo 会不回：3 秒兜底当"没有"，免得轮询卡死
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (fired.compareAndSet(false, true)) cb.done(false, "查询超时");
            }
        }, 3000);
    }

    static String reasonText(int r) {
        switch (r) {
            case WifiP2pManager.P2P_UNSUPPORTED: return "设备不支持 p2p";
            case WifiP2pManager.BUSY: return "wifi 正忙";
            case WifiP2pManager.ERROR: return "内部错误";
            default: return "未知";
        }
    }
}
