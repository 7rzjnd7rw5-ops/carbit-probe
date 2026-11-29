package io.carbit.probe;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;

/**
 * 8.38 过渡版：推日志的目标地址/token 不再写死在代码里，改成读本地 json。
 *
 * 找这几个位置（先找到先用）：
 *   /sdcard/Download/CarbitProbe/logpush.json
 *   /sdcard/CarbitProbe/logpush.json
 *   <外部私有目录>/logpush.json
 *   应用内部 files/logpush.json
 *
 * 文件内容：
 * {
 *   "enabled": true,
 *   "url":     "http://<host>:8088/carbit",
 *   "lan":     "http://192.168.1.10:8088/carbit",
 *   "token":   "<token>"
 * }
 *
 * 没有这个文件（或 enabled=false）就等于没有推日志能力：不报错、不弹窗，只是不推。
 * 正式发布版可以直接删掉本类和调用点。
 */
public final class LogPush {

    public static final class Cfg {
        public boolean enabled;
        public String url = "";
        public String lan = "";
        public String token = "";
        public String src = "";

        public String describe() {
            return (url.isEmpty() ? "(无外网)" : url)
                    + (lan.isEmpty() ? "" : " / " + lan)
                    + "  来源 " + src;
        }
    }

    private static volatile Cfg cached;
    private static volatile boolean loaded;

    public static Cfg get(Context ctx) {
        if (loaded) return cached;
        synchronized (LogPush.class) {
            if (!loaded) {
                cached = load(ctx);
                loaded = true;
            }
            return cached;
        }
    }

    /** 强制重读（设置页/调试按钮用）。 */
    public static Cfg reload(Context ctx) {
        synchronized (LogPush.class) {
            cached = load(ctx);
            loaded = true;
            return cached;
        }
    }

    private static Cfg load(Context ctx) {
        // 8.43：targetSdk 33 下 App 没有存储权限，读 /sdcard/Download 会被拒（Silently），
        // 所以先读自己有权限的私有目录；/sdcard 那几条只当兼容老设备兜底。
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                File f = new File(ext, "logpush.json");
                if (f.isFile() && f.length() > 0) {
                    Cfg c = parse(f, "外部私有目录 " + f.getAbsolutePath());
                    if (c != null) return c;
                }
            }
        } catch (Throwable ignored) { }
        try {
            File f = new File(ctx.getFilesDir(), "logpush.json");
            if (f.isFile()) {
                Cfg c = parse(f, "应用内部 " + f.getAbsolutePath());
                if (c != null) return c;
            }
        } catch (Throwable ignored) { }
        try {
            String[] paths = new String[]{
                    "/sdcard/Download/CarbitProbe/logpush.json",
                    "/sdcard/CarbitProbe/logpush.json"
            };
            for (String p : paths) {
                File f = new File(p);
                if (f.isFile() && f.length() > 0 && f.length() < 64 * 1024) {
                    Cfg c = parse(f, p);
                    if (c != null) return c;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static Cfg parse(File f, String src) {
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 64 * 1024)];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            in.close();
            // 去掉可能存在的 BOM
            String s = new String(buf, 0, off, "UTF-8").trim();
            if (s.startsWith("\ufeff")) s = s.substring(1);
            JSONObject o = new JSONObject(s);
            Cfg c = new Cfg();
            c.enabled = o.optBoolean("enabled", true);
            c.url = o.optString("url", "").trim();
            c.lan = o.optString("lan", "").trim();
            c.token = o.optString("token", "").trim();
            c.src = src;
            if (c.url.isEmpty() && c.lan.isEmpty()) return null;
            return c;
        } catch (Throwable t) {
            return null;
        }
    }
}
