package io.carbit.probe;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 厂商车联组件编排层（9.0-plus 新增）。
 *
 * 思路来自 CarMode 1.0.5 的拆包结论：不去统一各家投屏协议，也不自己监听端口，
 * 而是按品牌分别「探测组件 → 读状态 → 把用户送到厂商自己的引导页」。
 * 真正的画面转发仍旧交给我们自己的 Rig，这一层只解决“能不能把手机侧拉起来”。
 *
 * 所有入口都是各家组件的公开 Activity / ContentProvider，属于只读探测 + startActivity，
 * 不改系统状态、不碰协议。组件是私有件，随系统更新可能变，失败要能分级告诉用户。
 */
public final class VendorBootstrap {

    private VendorBootstrap() { }

    public enum Brand { XIAOMI, VIVO, HONOR, OPPO }

    /** 失败/状态分级：对应 CarMode 里 VIVO_COMPONENT_MISSING / DISABLED / NOT_ACCESSIBLE 那套。 */
    public enum Code {
        OK,             // 组件在、可用
        MISSING,        // 没装
        DISABLED,       // 装了但被禁用
        NO_PERM,        // 组件拒绝我们的查询（provider 抛 SecurityException）
        NEED_CONSENT,   // 需要用户在系统侧同意互联
        BUSY,           // 组件正忙（另一次会话占着）
        LAUNCH_FAILED,  // 入口打不开（组件改版/未导出）
        UNKNOWN
    }

    public static final class Vendor {
        public Brand brand;
        public String label = "";
        public String pkg = "";
        public String component = "";     // 首选入口（包/类）
        public boolean installed;
        public boolean enabled = true;
        public long versionCode;
        public String versionName = "";
        public String sha1 = "";          // 组件签名指纹，仅展示与比对，不做真伪判定
        public Code code = Code.UNKNOWN;
        public String status = "";
        public String detail = "";
        public boolean connected;         // 仅 vivo 能问到
        public boolean agreed;            // 仅 vivo：用户是否已同意投屏
    }

    // ── 各家入口（从 CarMode 1.0.5 的 dex 里取到的原始类名） ────────────────
    private static final String PKG_MI = "com.miui.carlink";
    private static final String CLS_MI = "com.miui.carlink.castfwk.usb.CarlifeAdbActivity";

    private static final String PKG_VIVO = "com.vivo.car.networking";
    private static final String PKG_VIVO_LAUNCHER = "com.vivo.carlauncher";
    private static final String[] CLS_VIVO = {
            "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity",
            "com.vivo.car.networking.ui.CarLifeWlanConnectActivity",
            "com.vivo.carlauncher.ui.CarLifeWlanConnectActivity"
    };
    private static final String ACTION_VIVO_WLAN = "vivo.carlauncher.intent.action.CARLIFE_WLAN";
    private static final Uri URI_VIVO_STATUS =
            Uri.parse("content://com.vivo.car.networking.screen/car_connect_status");
    private static final Uri URI_VIVO_AGREED =
            Uri.parse("content://com.vivo.car.networking.screen/is_display_agreed");

    private static final String PKG_HONOR = "com.hihonor.auto";
    private static final String[] CLS_HONOR = {
            "com.hihonor.auto.carlifeplus.connect.wlan.WlanGuideActivity",
            "com.hihonor.auto.carlifeplus.settings.CarLifeConnectDescActivity",
            "com.hihonor.auto.SupportCarListActivity"
    };

    private static final String PKG_OPPO = "com.oplus.ocar";

    /** 探四家，返回可直接展示的列表。 */
    public static List<Vendor> scan(Context ctx) {
        List<Vendor> out = new ArrayList<Vendor>();
        out.add(probe(ctx, Brand.XIAOMI, "小米 CarWith", PKG_MI, CLS_MI));
        out.add(probe(ctx, Brand.VIVO, "vivo 智能车载", PKG_VIVO, CLS_VIVO[0]));
        out.add(probe(ctx, Brand.HONOR, "荣耀车联", PKG_HONOR, CLS_HONOR[0]));
        out.add(probe(ctx, Brand.OPPO, "OPPO 车机互联", PKG_OPPO, ""));
        return out;
    }

    private static Vendor probe(Context ctx, Brand brand, String label, String pkg, String cls) {
        Vendor v = new Vendor();
        v.brand = brand;
        v.label = label;
        v.pkg = pkg;
        v.component = cls;
        PackageManager pm = ctx.getPackageManager();
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
            v.installed = true;
            v.versionName = pi.versionName == null ? "" : pi.versionName;
            // API 28 才有 getLongVersionCode，26/27 退回老字段
            v.versionCode = android.os.Build.VERSION.SDK_INT >= 28
                    ? pi.getLongVersionCode() : pi.versionCode;
            v.sha1 = sha1(pi);
            int st = 0;
            try { st = pm.getApplicationEnabledSetting(pkg); } catch (Throwable ignored) { }
            v.enabled = st != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    && st != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    && st != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
            if (!v.enabled) {
                v.code = Code.DISABLED;
                v.status = "已安装，但被系统/用户禁用";
            } else {
                v.code = Code.OK;
                v.status = "已安装 v" + v.versionName;
            }
        } catch (PackageManager.NameNotFoundException e) {
            v.installed = false;
            v.code = Code.MISSING;
            v.status = "未安装";
        } catch (Throwable t) {
            v.code = Code.UNKNOWN;
            v.status = "探测失败：" + t.getClass().getSimpleName();
        }

        if (brand == Brand.VIVO && v.installed) {
            Read r = readVivo(ctx, URI_VIVO_STATUS);
            if (r.code == Code.OK) {
                v.connected = isTruthy(r.value);
                v.status = v.connected ? "已连接（组件自报）" : "组件在，等待连接";
            } else if (r.code == Code.NO_PERM) {
                v.code = Code.NO_PERM;
                v.status = "组件在，但拒绝查询（需系统侧授权）";
            }
            Read a = readVivo(ctx, URI_VIVO_AGREED);
            if (a.code == Code.OK) {
                v.agreed = isTruthy(a.value);
                if (!v.agreed) v.status = v.status + " · 未同意投屏";
            }
        }
        return v;
    }

    private static final class Read {
        Code code = Code.UNKNOWN;
        String value = "";
    }

    /** 读 vivo 的 ContentProvider。只读，不改任何状态。 */
    private static Read readVivo(Context ctx, Uri uri) {
        Read r = new Read();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri, null, null, null, null);
            if (c == null) { r.code = Code.LAUNCH_FAILED; return r; }
            if (!c.moveToFirst()) { r.code = Code.OK; r.value = ""; return r; }
            // 列名未知，取第一个非空值
            String v = "";
            for (int i = 0; i < c.getColumnCount(); i++) {
                String s = c.getString(i);
                if (s != null && s.length() > 0) { v = s; break; }
            }
            r.code = Code.OK;
            r.value = v;
        } catch (SecurityException se) {
            r.code = Code.NO_PERM;
        } catch (Throwable t) {
            r.code = Code.LAUNCH_FAILED;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) { }
        }
        return r;
    }

    private static boolean isTruthy(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase();
        return t.equals("1") || t.equals("true") || t.equals("yes") || t.equals("on");
    }

    /** 打开该品牌的引导页。返回结果码，UI 据此给不同提示。 */
    public static Code guide(Context ctx, Vendor v) {
        if (v == null) return Code.UNKNOWN;
        if (!v.installed) return Code.MISSING;
        if (!v.enabled) return Code.DISABLED;

        // 1) 首选入口（写死的类名）
        if (v.component != null && v.component.length() > 0) {
            if (launch(ctx, v.pkg, v.component)) return Code.OK;
        }
        // 2) 同品牌其它候选类
        String[] candidates;
        if (v.brand == Brand.VIVO) candidates = CLS_VIVO;
        else if (v.brand == Brand.HONOR) candidates = CLS_HONOR;
        else candidates = new String[0];
        for (String cls : candidates) {
            if (cls.equals(v.component)) continue;
            if (launch(ctx, v.pkg, cls)) return Code.OK;
        }
        // 3) vivo 的无线触发广播兜底
        if (v.brand == Brand.VIVO) {
            try {
                Intent b = new Intent(ACTION_VIVO_WLAN);
                b.setPackage(PKG_VIVO_LAUNCHER);
                ctx.sendBroadcast(b);
            } catch (Throwable ignored) { }
        }
        // 4) 退到启动器入口
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(v.pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return Code.OK;
            }
        } catch (Throwable ignored) { }
        return Code.LAUNCH_FAILED;
    }

    private static boolean launch(Context ctx, String pkg, String cls) {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(pkg, cls));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 给用户看的错误说明：不说“失败”，说清该去做什么。 */
    public static String explain(Code c) {
        switch (c) {
            case OK: return "已拉起，按手机上的提示操作";
            case MISSING: return "这台手机上没有该组件，换一家或不使用厂商通道";
            case DISABLED: return "组件被禁用了，去 设置→应用→找到它→启用";
            case NO_PERM: return "组件拒绝查询，需要在系统互联设置里先允许一次";
            case NEED_CONSENT: return "系统还没同意投屏，去 设置→连接与共享 里打开";
            case BUSY: return "组件正被另一次连接占用，先断开再试";
            case LAUNCH_FAILED: return "组件入口打不开（可能改版了），改用启动器手动进入";
            default: return "未知状态";
        }
    }

    /** 面板用的完整报告文本。 */
    public static String report(Context ctx) {
        StringBuilder sb = new StringBuilder();
        for (Vendor v : scan(ctx)) {
            sb.append(v.label).append("  ").append(v.status).append('\n');
            sb.append("  ").append(v.pkg);
            if (v.installed) sb.append("  v").append(v.versionName);
            sb.append('\n');
            if (v.installed && v.sha1.length() > 0) {
                sb.append("  签名 ").append(v.sha1).append('\n');
            }
            if (v.component.length() > 0 && v.installed) {
                sb.append("  入口 ").append(v.component).append('\n');
            }
            if (v.code != Code.OK) sb.append("  → ").append(explain(v.code)).append('\n');
            sb.append('\n');
        }
        sb.append("说明：本页只做探测与跳转，不改系统设置、不碰投屏端口。");
        return sb.toString();
    }

    private static String sha1(PackageInfo pi) {
        try {
            if (pi.signatures == null || pi.signatures.length == 0) return "";
            byte[] d = MessageDigest.getInstance("SHA-1").digest(pi.signatures[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < d.length; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02X", d[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
