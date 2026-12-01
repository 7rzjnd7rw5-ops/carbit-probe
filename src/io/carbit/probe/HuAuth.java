package io.carbit.probe;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * 8.91：把 CarWithin（CarNineEngine / CarLifeLink，源自 CarNine，Apache-2.0）的
 * 「车机身份认证 + 内容加密」整套握手移植过来。
 *
 * 为什么需要它：8.85 只做了百度 8.9.5 那一条「渠道号(98343)+20000000」的补丁，
 * 这招只对「认渠道号」的那一支 CarLife 有效。手机上真正跑的是谁的 CarLife 决定了对端要什么：
 *   小米 CarWith 内置、百度原版 8.9.x  → 认渠道号（8.85 已解决）
 *   OPPO Car+（CarLife+ 8.6.8 内核）、vivo 智能车载、后装车机
 *                                     → 走 CarLife 2.0 完整链路：手机信息 → 车机发挑战
 *                                       → 手机回证明 → 车机判资格 → RSA-2048 换 AES
 *                                       → 之后 CMD/TOUCH/VIDEO/MEDIA 的 body 全部 AES 加密
 * 我们原来这一步整段是空的，于是「非正版/未授权」在那些机型上没法解释也过不去。
 *
 * 协议顺序（本类是车机侧，等手机来问）：
 *   1. 手机 → 65540 MD_INFO {4:brand,14:model,20:sdk}          （手机自报家门）
 *   2. 我们 → 98376 PHONE_CHALLENGE {1:"2.0;"+32hex}
 *   3. 手机 → 65609 MD_AUTHEN_RESPONSE {1:proof}
 *      proof = lower_hex(MD5("CARLIFE" + brand + model + sdk + challengeHex))
 *   4. 我们 → 98378 {1:ok}；ok 再补 98307 车机信息、98386 能力(声明 CONTENT_ENCRYPTION)
 *   5. 手机 → 65611 {1:eligible}
 *   6. 手机 → 65642 MD_START_ENCRYPT → 我们回 98411 RSA-2048 公钥(base64 X509)
 *   7. 手机 → 65644 {1:base64(RSA 密文)} 256 字节，解出来 16/24/32 字节 AES key
 *      我们回 98413（空 body，此时已加密 → 线上 16 字节）
 *   8. 手机 → 65646 MD_ENCRYPT_READY → 我们发 98311 VIDEO_ENCODER_INIT 要画布
 *
 * 兼容：手机不发 65540 就不发挑战，整段自动跳过 —— 8.85 那条老链路（ZTE + 百度 8.9.5）
 * 行为完全不变，不会因为我们多接了这套而退化。
 */
class HuAuth {

    interface Sink { void log(String s); }

    // 车机 → 手机
    static final int MSG_RECEIVER_INFO = 98307;
    static final int MSG_PHONE_CHALLENGE = 98376;
    static final int MSG_VERIFIED_PHONE_RESULT = 98378;
    static final int MSG_FEATURES = 98386;
    static final int MSG_RSA_PUBLIC_KEY = 98411;
    static final int MSG_AES_RECEIVED_ACK = 98413;

    // 手机 → 车机
    static final int MSG_MD_VERSION = 65538;
    static final int MSG_MD_INFO = 65540;
    static final int MSG_MD_AUTHEN_RESPONSE = 65609;
    static final int MSG_MD_PHONE_ELIGIBLE = 65611;
    static final int MSG_MD_START_ENCRYPT = 65642;
    static final int MSG_MD_AES_KEY = 65644;
    static final int MSG_MD_ENCRYPT_READY = 65646;

    private final Sink sink;
    /** 待发出的 {消息号, body}，由 FakeHu 主线程取走发送（保证与既有握手顺序串行）。 */
    private final ArrayDeque<Object[]> outbox = new ArrayDeque<Object[]>();

    private volatile boolean encryptionOn;
    private volatile SecretKeySpec aesKey;
    private PrivateKey rsaPrivate;

    private String challengeHex = "";
    private boolean challengeIssued;
    private boolean verified;
    private boolean eligible;
    private boolean encryptAsked;
    private boolean aesAckSent;
    private boolean encryptReady;
    private boolean infoSeen;
    private String brand = "", model = "", sdk = "";

    /**
     * 默认关。8.91 实测（ZTE 7552N + 百度 CarLife 8.9.5）：手机确实会发 65540 手机信息、
     * 我们的 MD5 证明算法也确实通过了（"√ 手机身份证明通过（ZTE ZTE 7552N sdk29）"），
     * 但接完 RSA-2048 公钥（98411）后手机回了一条 65574 len=44，4 秒后 7240 直接 broken pipe
     * —— 也就是它不认我们这把钥匙，硬接反而把 8.85 能跑的链路弄断。
     * 所以这套只在明确要试"认加密/认身份"的机型（OPPO Car+、vivo）时开，别默认上。
     */
    static volatile boolean enabled = false;

    HuAuth(Sink s) { this.sink = s; }

    boolean isEncryptionOn() { return encryptionOn; }

    /** FakeHu 取一条待发命令；没有再返回 null。 */
    synchronized Object[] poll() { return outbox.poll(); }

    /** 关掉/重连时清空（同一实例只在一条会话里用）。 */
    synchronized void reset() {
        outbox.clear();
        encryptionOn = false;
        aesKey = null;
        rsaPrivate = null;
        challengeIssued = false;
        verified = eligible = encryptAsked = aesAckSent = encryptReady = infoSeen = false;
        brand = model = sdk = "";
    }

    /**
     * 处理一条手机发来的 CMD。返回 true 表示本类已消化（FakeHu 就不用再按老逻辑打印/处理）。
     * versionMatched 由调用方在收到 65538 时先置位，再调 onVersion()。
     */
    synchronized boolean handle(int type, byte[] body) throws Exception {
        if (!enabled) return false;
        byte[] pl = encryptionOn && body != null && body.length > 0 ? decrypt(body) : body;
        switch (type) {
            case MSG_MD_INFO: {
                if (infoSeen) return true;
                infoSeen = true;
                Map<Integer, byte[]> f = fields(pl);
                brand = str(f, 4);
                model = str(f, 14);
                sdk = str(f, 20);
                log("手机信息 brand=" + brand + " model=" + model + " sdk=" + sdk);
                tryChallenge();
                return true;
            }
            case MSG_MD_AUTHEN_RESPONSE: {
                Map<Integer, byte[]> f = fields(pl);
                String proof = str(f, 1);
                if (!challengeIssued) {
                    log("× 没发挑战就收到手机证明，忽略");
                    return true;
                }
                boolean ok = expectedProof(brand, model, sdk, challengeHex).equalsIgnoreCase(proof);
                verified = ok;
                log(ok ? "√ 手机身份证明通过（" + brand + " " + model + " sdk" + sdk + "）"
                        : "× 手机身份证明失败（对端不是这套算法）");
                outbox.add(new Object[]{MSG_VERIFIED_PHONE_RESULT, pbBool(1, ok)});
                if (!ok) return true;
                outbox.add(new Object[]{MSG_RECEIVER_INFO, receiverInfo()});
                pushFeatures();
                pushEncryptRequest();
                return true;
            }
            case MSG_MD_PHONE_ELIGIBLE: {
                Map<Integer, byte[]> f = fields(pl);
                eligible = boolField(f, 1, false);
                log("手机资格：" + (eligible ? "通过" : "被拒绝"));
                if (eligible) pushEncryptRequest();
                return true;
            }
            case MSG_MD_START_ENCRYPT: {
                if (encryptAsked || rsaPrivate != null || encryptReady) return true;
                encryptAsked = true;
                KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
                kpg.initialize(2048);
                KeyPair kp = kpg.generateKeyPair();
                rsaPrivate = kp.getPrivate();
                String b64 = java.util.Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
                outbox.add(new Object[]{MSG_RSA_PUBLIC_KEY, pbStr(1, b64)});
                log("→ 已发 RSA-2048 公钥（等手机回 AES 密钥）");
                return true;
            }
            case MSG_MD_AES_KEY: {
                Map<Integer, byte[]> f = fields(pl);
                String wrapped = str(f, 1);
                if (rsaPrivate == null || wrapped == null) {
                    log("× 收到 AES 密钥但没有对应 RSA 私钥，跳过");
                    return true;
                }
                byte[] ct = java.util.Base64.getDecoder().decode(wrapped);
                if (ct.length != 256) { log("× RSA 密文长度异常 " + ct.length); return true; }
                Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                rsa.init(Cipher.DECRYPT_MODE, rsaPrivate);
                byte[] key = rsa.doFinal(ct);
                if (key.length != 16 && key.length != 24 && key.length != 32) {
                    log("× AES 密钥长度异常 " + key.length);
                    return true;
                }
                aesKey = new SecretKeySpec(key, "AES");
                encryptionOn = true;
                rsaPrivate = null;
                outbox.add(new Object[]{MSG_AES_RECEIVED_ACK, new byte[0]});
                aesAckSent = true;
                log("√ AES-" + (key.length * 8) + " 协商完成，控制与视频 body 从此加密");
                return true;
            }
            case MSG_MD_ENCRYPT_READY: {
                if (encryptReady) return true;
                encryptReady = true;
                log("√ 手机就绪，可以请求画布（加密已生效）");
                return true;
            }
            default:
                return false;
        }
    }

    /** 收到 65538 且 matchStatus=1 后调用：如果手机已经报过家门，立刻发挑战。 */
    synchronized void onVersionMatched() {
        tryChallenge();
    }

    /** 手机说版本匹配了没有 —— 由 FakeHu 转发，挑战只在匹配后才发。 */
    synchronized void onVersionMatchStatus(int st) {
        if (st == 1) tryChallenge();
    }

    private void tryChallenge() {
        if (challengeIssued || !infoSeen) return;
        try {
            byte[] rnd = new byte[16];
            new SecureRandom().nextBytes(rnd);
            StringBuilder sb = new StringBuilder(32);
            for (byte b : rnd) sb.append(String.format("%02x", b & 0xFF));
            challengeHex = sb.toString();
            challengeIssued = true;
            outbox.add(new Object[]{MSG_PHONE_CHALLENGE, pbStr(1, "2.0;" + challengeHex)});
            log("→ 已发手机身份挑战（2.0;…）");
        } catch (Throwable t) { log("发挑战失败：" + t); }
    }

    private void pushFeatures() {
        // {1:1, 2:{1:"CONTENT_ENCRYPTION", 2:1}} —— 声明"我会加解密"，手机据此才会发 65642
        byte[] feature = concat(pbStr(1, "CONTENT_ENCRYPTION"), pbInt(2, 1));
        byte[] body = concat(pbInt(1, 1), pbBytes(2, feature));
        outbox.add(new Object[]{MSG_FEATURES, body});
        log("→ 已声明 CONTENT_ENCRYPTION 能力");
    }

    private void pushEncryptRequest() {
        if (!verified || !eligible || encryptAsked) return;
        // 这里不再自己造 65642（那是手机侧的），只是把"资格已过、可以谈加密"落实成对端能看见的状态
        // 有的 CarLife 分支不回 65611，直接发 65642；两种情况都由 65642 分支兜住。
    }

    private byte[] receiverInfo() {
        return concat(concat(concat(concat(
                pbStr(1, "Android"),
                pbStr(2, android.os.Build.MANUFACTURER)),
                pbStr(3, android.os.Build.MODEL)),
                pbStr(4, String.valueOf(android.os.Build.VERSION.SDK_INT))),
                pbStr(5, "JIXIANG-HU"));
    }

    /** lower_hex(MD5("CARLIFE" + brand + model + sdk + challengeHex)) —— 与手机侧一致 */
    static String expectedProof(String brand, String model, String sdk, String challengeHex) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        md.update("CARLIFE".getBytes(StandardCharsets.US_ASCII));
        md.update(nz(brand).getBytes(StandardCharsets.UTF_8));
        md.update(nz(model).getBytes(StandardCharsets.UTF_8));
        md.update(nz(sdk).getBytes(StandardCharsets.UTF_8));
        md.update(nz(challengeHex).getBytes(StandardCharsets.UTF_8));
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(32);
        for (byte b : d) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    // ---------------------------------------------------------------- 加解密

    /** 加密一段 body（AES/ECB/PKCS5，与 CarLifeLink 一致）。 */
    byte[] encrypt(byte[] body) throws Exception {
        if (!encryptionOn || aesKey == null) return body;
        Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, aesKey);
        return c.doFinal(body == null ? new byte[0] : body);
    }

    /** 解密；失败原样返回（宁可让上层自己判异常，也不要整条链路炸掉）。 */
    byte[] decrypt(byte[] body) {
        if (!encryptionOn || aesKey == null || body == null || body.length == 0) return body;
        try {
            Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, aesKey);
            return c.doFinal(body);
        } catch (Throwable t) {
            return body;
        }
    }

    // ------------------------------------------------------------- protobuf

    /** 极简 protobuf：只按字段号收集 varint / 长度前缀两种，够读这几条消息。 */
    static Map<Integer, byte[]> fields(byte[] b) {
        Map<Integer, byte[]> out = new LinkedHashMap<Integer, byte[]>();
        if (b == null) return out;
        int i = 0;
        while (i < b.length) {
            long key = 0; int shift = 0;
            while (i < b.length) {
                int v = b[i++] & 0xff;
                key |= (long) (v & 0x7f) << shift;
                shift += 7;
                if ((v & 0x80) == 0) break;
            }
            int field = (int) (key >>> 3), wire = (int) (key & 7);
            if (field == 0) break;
            if (wire == 0) {
                long val = 0; shift = 0;
                while (i < b.length) {
                    int v = b[i++] & 0xff;
                    val |= (long) (v & 0x7f) << shift;
                    shift += 7;
                    if ((v & 0x80) == 0) break;
                }
                out.put(field, new byte[]{(byte) val});
            } else if (wire == 2) {
                long len = 0; shift = 0;
                while (i < b.length) {
                    int v = b[i++] & 0xff;
                    len |= (long) (v & 0x7f) << shift;
                    shift += 7;
                    if ((v & 0x80) == 0) break;
                }
                int n = (int) len;
                if (n < 0 || i + n > b.length) break;
                byte[] v = new byte[n];
                System.arraycopy(b, i, v, 0, n);
                out.put(field, v);
                i += n;
            } else break;
        }
        return out;
    }

    private static String str(Map<Integer, byte[]> f, int k) {
        byte[] v = f.get(k);
        return v == null ? "" : new String(v, StandardCharsets.UTF_8);
    }

    private static boolean boolField(Map<Integer, byte[]> f, int k, boolean def) {
        byte[] v = f.get(k);
        return v == null || v.length == 0 ? def : (v[0] != 0);
    }

    private static byte[] pbBool(int field, boolean v) {
        return new byte[]{(byte) ((field << 3) | 0), (byte) (v ? 1 : 0)};
    }

    private static byte[] pbStr(int field, String v) {
        return pbBytes(field, nz(v).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] pbBytes(int field, byte[] b) {
        return concat(new byte[]{(byte) ((field << 3) | 2), (byte) b.length}, b);
    }

    private static byte[] pbInt(int field, int v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write((field << 3) & 0xff);
        while (true) {
            int x = v & 0x7f;
            v >>>= 7;
            if (v != 0) o.write(x | 0x80); else { o.write(x); break; }
        }
        return o.toByteArray();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private void log(String s) { if (sink != null) sink.log(s); }
}
