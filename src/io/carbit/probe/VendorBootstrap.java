package io.carbit.probe;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 厂商车联拉起引导（测试版）。
 *
 * 数据驱动：每家一份候选入口序列，逐级兜底；每个候选口都写进 Vendor.trace，
 * 失败按原因分级，便于在日志里看清卡在哪一步。
 *
 * 本版本定位为"拉起能力测试"：只负责把本机车联组件叫醒并记录结果，不做投屏推流。
 * 小米 CarWith（com.miui.carlink）作为已验证可拉起的厂商，纳入探测与兜底序列。
 */
public final class VendorBootstrap {
    private VendorBootstrap() { }

    public enum Brand { XIAOMI, VIVO, HONOR, OPPO }

    public enum Code {
        OK, MISSING, DISABLED, NOT_EXPORTED, NO_PERM, NEED_CONSENT, BUSY,
        SECURITY, BG_LAUNCH_BLOCKED, CLASS_NOT_FOUND, LAUNCH_FAILED, UNKNOWN
    }

    // ── 候选入口类型 ──────────────────────────────────────────────────────
    private static final int KIND_COMPONENT = 0; // 显式 ComponentName
    private static final int KIND_LAUNCHER   = 1; // 启动器入口 getLaunchIntentForPackage
    private static final int KIND_BROADCAST = 2; // 厂商专属广播
    private static final int KIND_MARKET    = 3; // 缺插件 → 跳市场补装

    private static final class Entry {
        final int kind;
        final String pkg;
        final String cls;
        final String action;
        final Map<String, Object> extras;
        final String role;

        Entry(int kind, String pkg, String cls, String action,
              Map<String, Object> extras, String role) {
            this.kind = kind;
            this.pkg = pkg;
            this.cls = cls;
            this.action = action;
            this.extras = extras;
            this.role = role;
        }
    }

    public static final class Vendor {
        public Brand brand;
        public String label = "";
        public String hostPkg = "";      // 宿主包
        public String pluginPkg = "";    // CarLife 插件包（补装/探测用）
        public boolean pluginInstalled;  // 插件是否已装
        public String component = "";
        public boolean installed;
        public boolean enabled = true;
        public long versionCode;
        public String versionName = "";
        public String sha1 = "";
        public Code code = Code.UNKNOWN;
        public String status = "";
        public String detail = "";
        public boolean connected;
        public boolean agreed;
        public final List<String> trace = new ArrayList<String>();

        public void log(String s) { trace.add(s); }
    }

    // ── 包名常量（对照历史反编译实证） ────────────────────────────────────
    // 小米 CarWith（系统内置，无独立 CarLife 插件包）
    private static final String PKG_MI = "com.miui.carlink";
    private static final String CLS_MI = "com.miui.carlink.castfwk.usb.CarlifeAdbActivity";

    // vivo
    private static final String PKG_VIVO_NETWORK = "com.vivo.car.networking";      // 宿主
    private static final String PKG_VIVO_LAUNCHER = "com.vivo.carlauncher";        // 启动器
    private static final String PKG_VIVO_PLUGIN = "com.baidu.carlife.vivo";       // 插件（激活主口）
    private static final String CLS_VIVO_PLUGIN = "com.baidu.carlife.CarlifeActivity";
    private static final String CLS_VIVO_CONNECT =
            "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity";
    private static final String ACTION_VIVO_WLAN = "vivo.carlauncher.intent.action.CARLIFE_WLAN";
    private static final String URI_VIVO_STATUS =
            "content://com.vivo.car.networking.screen/car_connect_status";
    private static final String URI_VIVO_CONSENT =
            "content://com.vivo.car.networking.screen/is_display_agreed";

    // 荣耀
    private static final String PKG_HONOR_AUTO = "com.hihonor.auto";
    private static final String CLS_HONOR_MANAGER = "com.hihonor.auto.settings.ManagerActivity";
    private static final String CLS_HONOR_LIST = "com.hihonor.auto.SupportCarListActivity";
    private static final String PKG_HONOR_PLUGIN = "com.baidu.carlife.honor";

    // OPPO
    private static final String PKG_OPLUS_OCAR = "com.oplus.ocar";
    private static final String CLS_OPLUS_CARLIFE = "com.oplus.ocar.CarlifeActivity";
    private static final String PKG_OPLUS_PLUGIN = "com.baidu.carlife.oppo";

    // ── 扫描：只看宿主是否在装，插件单独探测是否缺失 ──────────────────────
    public static List<Vendor> scan(Context ctx) {
        List<Vendor> out = new ArrayList<Vendor>();
        PackageManager pm = ctx.getPackageManager();

        out.add(build(pm, Brand.XIAOMI, "小米 CarWith", PKG_MI, ""));
        out.add(build(pm, Brand.VIVO, "vivo Jovi InCar",
                PKG_VIVO_NETWORK, PKG_VIVO_PLUGIN));
        out.add(build(pm, Brand.HONOR, "荣耀车联",
                PKG_HONOR_AUTO, PKG_HONOR_PLUGIN));
        out.add(build(pm, Brand.OPPO, "OPPO 车机",
                PKG_OPLUS_OCAR, PKG_OPLUS_PLUGIN));

        for (Vendor v : out) {
            if (!v.installed) { v.code = Code.MISSING; v.status = "未安装"; continue; }
            v.pluginInstalled = installed(pm, v.pluginPkg);
            v.log("宿主已装 " + v.hostPkg + " v" + v.versionName
                    + "｜插件 " + v.pluginPkg + (v.pluginInstalled ? " 已装" : " 缺失"));
        }
        return out;
    }

    private static Vendor build(PackageManager pm, Brand brand, String label,
                                String hostPkg, String pluginPkg) {
        Vendor v = new Vendor();
        v.brand = brand;
        v.label = label;
        v.hostPkg = hostPkg;
        v.pluginPkg = pluginPkg;
        PackageInfo pi = packageInfo(pm, hostPkg);
        if (pi != null) {
            v.installed = true;
            v.enabled = pi.applicationInfo.enabled;
            v.versionCode = pi.versionCode;
            v.versionName = pi.versionName == null ? "?" : pi.versionName;
            v.sha1 = firstSha1(pm, hostPkg);
        } else {
            v.installed = false;
            v.enabled = false;
        }
        return v;
    }

    private static boolean installed(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        return packageInfo(pm, pkg) != null;
    }

    private static PackageInfo packageInfo(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        try {
            return pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String firstSha1(PackageManager pm, String pkg) {
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
            MessageDigest md = MessageDigest.getInstance("SHA1");
            byte[] sig = null;
            if (pi.signingInfo != null) {
                if (pi.signingInfo.hasMultipleSigners()) {
                    sig = pi.signingInfo.getApkContentsSigners()[0].toByteArray();
                } else {
                    sig = pi.signingInfo.getSigningCertificateHistory()[0].toByteArray();
                }
            }
            if (sig == null) return "";
            byte[] d = md.digest(sig);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02X:", b));
            if (sb.length() > 0) sb.setLength(sb.length() - 1);
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ── 每家候选入口序列 ──────────────────────────────────────────────────
    private static List<Entry> entries(Brand brand) {
        List<Entry> e = new ArrayList<Entry>();
        Map<String, Object> vivoExtras = new HashMap<String, Object>();
        vivoExtras.put("from_type", 3);
        vivoExtras.put("mix_manual", true);

        switch (brand) {
            case XIAOMI:
                // 主口：CarWith 的 USB/ADB 模式入口（历史实证类名）
                e.add(new Entry(KIND_COMPONENT, PKG_MI, CLS_MI,
                        null, null, "CarWith Adb 入口"));
                // 兜底：系统内置启动器入口
                e.add(new Entry(KIND_LAUNCHER, PKG_MI, null, null, null, "启动器"));
                break;

            case VIVO:
                // 启动器包：WLAN 连接引导 Activity（历史实证归属 carlauncher，不要错挂到 networking）
                e.add(new Entry(KIND_COMPONENT, PKG_VIVO_LAUNCHER, CLS_VIVO_CONNECT,
                        null, null, "启动器引导"));
                // 插件激活主口：带 from_type=3 / mix_manual=true
                e.add(new Entry(KIND_COMPONENT, PKG_VIVO_PLUGIN, CLS_VIVO_PLUGIN,
                        null, vivoExtras, "插件激活"));
                // 宿主启动器入口兜底
                e.add(new Entry(KIND_LAUNCHER, PKG_VIVO_NETWORK, null, null, null, "宿主启动器"));
                // 专属广播兜底
                e.add(new Entry(KIND_BROADCAST, PKG_VIVO_LAUNCHER, null, ACTION_VIVO_WLAN,
                        null, "WLAN 广播"));
                break;

            case HONOR:
                e.add(new Entry(KIND_COMPONENT, PKG_HONOR_AUTO, CLS_HONOR_MANAGER,
                        null, null, "管理器"));
                e.add(new Entry(KIND_COMPONENT, PKG_HONOR_AUTO, CLS_HONOR_LIST,
                        null, null, "车联列表"));
                e.add(new Entry(KIND_LAUNCHER, PKG_HONOR_AUTO, null, null, null, "启动器"));
                break;

            case OPPO:
                e.add(new Entry(KIND_COMPONENT, PKG_OPLUS_OCAR, CLS_OPLUS_CARLIFE,
                        null, null, "CarlifeActivity"));
                e.add(new Entry(KIND_LAUNCHER, PKG_OPLUS_OCAR, null, null, null, "启动器"));
                break;
        }
        return e;
    }

    /** 逐级兜底拉起；过程写 v.trace，返回最终结果码。 */
    public static Code guide(Context ctx, Vendor v) {
        if (!v.installed) { v.code = Code.MISSING; v.status = "未安装"; return v.code; }

        // 拉起前先读厂商侧状态/同意态（能读到就记一笔）
        if (v.brand == Brand.VIVO) readVivoState(ctx, v);

        List<Entry> entries = entries(v.brand);
        Code last = Code.UNKNOWN;

        for (Entry en : entries) {
            Code c = launchEntry(ctx, v, en);
            last = c;
            if (c == Code.OK) {
                v.code = Code.OK;
                v.connected = true;
                v.status = "已拉起";
                v.detail = en.role + " 成功";
                return v.code;
            }
        }

        // 前面都没起来：缺插件则尝试市场补装跳转
        if (!v.pluginInstalled && v.pluginPkg != null && !v.pluginPkg.isEmpty()) {
            v.log("插件缺失，尝试市场补装 " + v.pluginPkg);
            Code m = launchMarket(ctx, v);
            if (m == Code.OK) {
                v.code = Code.MISSING;
                v.status = "缺插件，已跳市场";
                v.detail = "请到市场安装 " + v.pluginPkg;
                return v.code;
            }
        }

        v.code = last == Code.UNKNOWN ? Code.LAUNCH_FAILED : last;
        v.status = explain(v.code);
        v.detail = "候选口全部失败，见 trace";
        return v.code;
    }

    private static Code launchEntry(Context ctx, Vendor v, Entry en) {
        String tag = "[" + en.role + "] " + en.pkg
                + (en.cls != null && !en.cls.isEmpty() ? "/" + en.cls : "");
        try {
            switch (en.kind) {
                case KIND_COMPONENT: {
                    Code chk = checkComponent(ctx, en.pkg, en.cls);
                    if (chk != Code.OK) { v.log(tag + " 校验未过：" + chk); return chk; }
                    Intent i = new Intent();
                    i.setComponent(new ComponentName(en.pkg, en.cls));
                    if (en.extras != null) putExtras(i, en.extras);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    v.log(tag + " 已拉起");
                    return Code.OK;
                }
                case KIND_LAUNCHER: {
                    Intent i = ctx.getPackageManager().getLaunchIntentForPackage(en.pkg);
                    if (i == null) { v.log(tag + " 无启动器入口"); return Code.CLASS_NOT_FOUND; }
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    v.log(tag + " 启动器入口已拉起");
                    return Code.OK;
                }
                case KIND_BROADCAST: {
                    Intent i = new Intent(en.action);
                    i.setPackage(en.pkg);
                    ctx.sendBroadcast(i);
                    v.log(tag + " 广播已发送");
                    return Code.OK;
                }
                default:
                    return Code.LAUNCH_FAILED;
            }
        } catch (SecurityException se) {
            v.log(tag + " 安全拒绝：" + se.getMessage());
            return Code.SECURITY;
        } catch (Throwable t) {
            String n = t.getClass().getSimpleName();
            v.log(tag + " 异常 " + n + ": " + t.getMessage());
            if ("IllegalStateException".equals(n)) return Code.BG_LAUNCH_BLOCKED;
            return Code.LAUNCH_FAILED;
        }
    }

    /** 校验组件存在、enabled、exported。 */
    private static Code checkComponent(Context ctx, String pkg, String cls) {
        PackageManager pm = ctx.getPackageManager();
        PackageInfo pi = packageInfo(pm, pkg);
        if (pi == null) return Code.MISSING;
        if (pi.activities == null) return Code.CLASS_NOT_FOUND;
        for (ActivityInfo a : pi.activities) {
            if (a == null || !cls.equals(a.name)) continue;
            if (!a.enabled || !pi.applicationInfo.enabled) return Code.DISABLED;
            if (!a.exported) return Code.NOT_EXPORTED;
            return Code.OK;
        }
        return Code.CLASS_NOT_FOUND;
    }

    private static Code launchMarket(Context ctx, Vendor v) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=" + v.pluginPkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            v.log("市场补装已跳转 " + v.pluginPkg);
            return Code.OK;
        } catch (Throwable t) {
            v.log("无市场应用可跳转：" + t.getClass().getSimpleName());
            return Code.LAUNCH_FAILED;
        }
    }

    private static void putExtras(Intent i, Map<String, Object> ex) {
        for (Map.Entry<String, Object> e : ex.entrySet()) {
            Object val = e.getValue();
            if (val instanceof Integer) i.putExtra(e.getKey(), (Integer) val);
            else if (val instanceof Boolean) i.putExtra(e.getKey(), (Boolean) val);
            else if (val != null) i.putExtra(e.getKey(), String.valueOf(val));
        }
    }

    // ── vivo 状态/同意态读取 ──────────────────────────────────────────────
    private static void readVivoState(Context ctx, Vendor v) {
        String status = queryFirst(ctx, URI_VIVO_STATUS, "result");
        if (status != null) v.log("vivo 连接状态 result=" + status);

        // 同意态：三位授权位全 1 才算同意；读不到则保守不判同意
        String[] keys = {"RESULT", "USER_CAR_SERVICE_AUTH", "USER_CAR_CARLIFE_SERVICE_AUTH"};
        int granted = 0, seen = 0;
        for (String k : keys) {
            String s = queryFirst(ctx, URI_VIVO_CONSENT, k);
            if (s == null) continue;
            seen++;
            if ("1".equals(s) || "true".equalsIgnoreCase(s)) granted++;
        }
        if (seen > 0) {
            v.agreed = granted == keys.length;
            v.log("vivo 同意态 " + granted + "/" + keys.length + " 位授权");
        } else {
            v.agreed = false;
            v.log("vivo 同意态 Provider 读不到");
        }
    }

    private static String queryFirst(Context ctx, String uri, String col) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Uri.parse(uri), null, null, null, null);
            if (c == null || !c.moveToFirst()) return null;
            int idx = c.getColumnIndex(col);
            if (idx < 0) idx = c.getColumnIndex(col.toLowerCase());
            return idx >= 0 ? c.getString(idx) : null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) { }
        }
    }

    public static String explain(Code c) {
        if (c == null) return "?";
        switch (c) {
            case OK: return "已拉起";
            case MISSING: return "未安装 / 缺插件";
            case DISABLED: return "组件被禁用";
            case NOT_EXPORTED: return "组件未导出，外部不可拉起";
            case NO_PERM: return "缺权限";
            case NEED_CONSENT: return "未在系统互联里同意";
            case BUSY: return "服务忙";
            case SECURITY: return "系统安全拒绝";
            case BG_LAUNCH_BLOCKED: return "后台启动被拦截";
            case CLASS_NOT_FOUND: return "入口类不存在";
            case LAUNCH_FAILED: return "拉起失败";
            default: return "未知";
        }
    }

    /** 本轮扫描结果摘要（日志用）。 */
    public static String report(Context ctx) {
        StringBuilder sb = new StringBuilder();
        for (Vendor v : scan(ctx)) {
            sb.append(v.label).append('：')
              .append(v.installed ? "已装" : "未安装")
              .append(v.pluginPkg.isEmpty() ? "" : (v.pluginInstalled ? "，插件在" : "，插件缺"))
              .append('\n');
        }
        return sb.toString();
    }
}
