package io.carbit.probe;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.Vibrator;
import android.util.Range;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.InvertedLuminanceSource;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 极享扫码 · 独立调试版
 *
 * 目的：把 CarbitProbe 里那套扫码单独拿出来，所有可疑的点都做成现场可切的开关，
 * 一边看实时指标一边试，找到"到底哪一档组合能扫得动"。
 *
 * 可调：取流源(YUV 灰度/JPEG 彩色)、取流尺寸、二值化器、TRY_HARDER、反相、镜像、
 *       ROI(全图/中 60%/中 35%/上次命中)、解码节流、变焦、手电、手动 AF、失败帧落盘。
 * 可看：每帧尝试次数 / 每次耗时 / 命中走的是哪一条路（含第几 pass）/ 帧均值标准差 / 锐度。
 * 可带走：一键导出日志 + 失败帧 PNG，adb pull 出来就能离线复现。
 */
public class ScanActivity extends Activity {

    private static final String TAG = "ScanProbe";
    private static final int REQ_CAMERA = 31;

    // ---------------- 可调参数 ----------------
    private static final int MODE_YUV = 0, MODE_JPEG = 1;
    private volatile int srcMode = MODE_YUV;
    private static final String[] SIZE_KEYS = {"1920x1080", "1280x720", "960x540", "640x480"};
    private volatile int sizeIdx = 1;
    private volatile int binMode = 0;        // 0 自适应(Hybrid) 1 全局直方图
    private volatile boolean tryHarder = true;
    private volatile int invertMode = 0;     // 0 自动(正+反各一次) 1 只反相 2 不反相
    private volatile int mirrorMode = 0;     // 0 自动(正+镜像各一次) 1 只镜像 2 不镜像
    private volatile int roiMode = 1;        // 0 全图 1 中60% 2 中35% 3 上次命中
    private volatile int throttleMs = 60;
    private volatile boolean saveFails = true;
    private volatile boolean autoZoom = true;
    private volatile boolean continuous = true;
    private volatile float zoom = 2f;      // 1.3：默认 2x，配合「站远一点」也能让小码占满取样区
    private volatile boolean hitReturn = true;   // 极享：命中即回传并关闭
    private volatile int afMode = 0;       // 1.3：0=连续 1=微距 2=锁定最近 3=单次
    private volatile int failStreak = 0;   // 连续未命中次数，用于自动重对焦
    private volatile boolean torch = false;
    private volatile int rotOffset = 0;      // 人工旋转微调，点「转90°」
    private volatile boolean showGray = true;

    // ---------------- 相机 ----------------
    private CameraManager cm;
    private CameraDevice cam;
    private CameraCaptureSession session;
    private CaptureRequest.Builder reqB;
    private ImageReader reader;
    private HandlerThread bgT;
    private Handler bg;
    private String camId;
    private CameraCharacteristics chars;
    private int sensorOri = 90;
    private Size streamSize;
    private volatile boolean decoding;

    // ---------------- 界面 ----------------
    private FrameLayout root;
    private ImageView preview;
    private GuideView guide;
    private TextView statusTop, resultTxt, logTxt;
    private LinearLayout panel;
    private final List<Button> chipRefs = new ArrayList<Button>();

    // ---------------- 统计 ----------------
    private long frames, attempts, hits, decodeMsSum, lastFrameAt, lastDecodeAt;
    private float lumaMean, lumaStd;
    private int sharpness;
    private int lastPassCount;
    private long lastPassMs;
    private String lastHitPath = "-";
    private long lastHitAt;
    private long lastZoomAttempt;
    private float trackCx = 0.5f, trackCy = 0.5f, trackFrac = 0.35f;

    private final List<String> logs = new ArrayList<String>();
    private int failSaved;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(buildUi());
        cm = (CameraManager) getSystemService(CAMERA_SERVICE);
        bgT = new HandlerThread("sp-cam");
        bgT.start();
        bg = new Handler(bgT.getLooper());
        log("启动 极享扫码 · 目标：找出能扫得动的参数组合");
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        } else {
            openCamera();
        }
        refreshChips();
        tick();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        if (req == REQ_CAMERA) {
            if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) openCamera();
            else log("× 相机权限被拒");
        }
    }

    // ================= UI =================

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setBackgroundColor(Color.BLACK);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        preview.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    focusAt(e.getX() / v.getWidth(), e.getY() / v.getHeight());
                    status("点按对焦中…");
                }
                return true;
            }
        });

        guide = new GuideView(this);
        root.addView(guide, new FrameLayout.LayoutParams(-1, -1));

        statusTop = new TextView(this);
        statusTop.setTextColor(0xFFB6FFD0);
        statusTop.setTextSize(11);
        statusTop.setTypeface(Typeface.MONOSPACE);
        statusTop.setBackgroundColor(0xB3000000);
        statusTop.setPadding(dp(8), dp(6), dp(8), dp(6));
        FrameLayout.LayoutParams stLp = new FrameLayout.LayoutParams(-1, -2);
        root.addView(statusTop, stLp);

        ScrollView sc = new ScrollView(this);
        sc.setBackgroundColor(0xE6101014);
        FrameLayout.LayoutParams scLp = new FrameLayout.LayoutParams(-1, dp(360));
        scLp.gravity = Gravity.BOTTOM;
        root.addView(sc, scLp);

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(8), dp(10), dp(14));
        sc.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        sc.setVisibility(View.GONE);   // 极享：调试面板默认收起，只留取景框
        final ScrollView dbgPanel = sc;

        // 右下角「调试」小按钮：点一下展开/收起面板（不占取景面积）
        TextView dbgBtn = new TextView(this);
        dbgBtn.setText("调试");
        dbgBtn.setTextSize(11);
        dbgBtn.setTextColor(0xFF9FD8FF);
        dbgBtn.setBackgroundColor(0x99000000);
        dbgBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        dbgBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dbgPanel.setVisibility(dbgPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            }
        });
        FrameLayout.LayoutParams dbgLp = new FrameLayout.LayoutParams(-2, -2);
        dbgLp.gravity = Gravity.BOTTOM | Gravity.END;
        dbgLp.setMargins(0, 0, dp(12), dp(16));
        root.addView(dbgBtn, dbgLp);

        resultTxt = new TextView(this);
        resultTxt.setText("未识别");
        resultTxt.setTextColor(0xFFFFD479);
        resultTxt.setTextSize(13);
        resultTxt.setTypeface(Typeface.MONOSPACE);
        resultTxt.setPadding(0, dp(2), 0, dp(6));
        panel.addView(resultTxt);

        logTxt = new TextView(this);
        logTxt.setTextColor(0xFF9AA0A6);
        logTxt.setTextSize(10);
        logTxt.setTypeface(Typeface.MONOSPACE);
        logTxt.setPadding(0, 0, 0, dp(8));
        panel.addView(logTxt);

        addRow("取流", new String[]{"YUV灰度", "JPEG彩色"}, new int[]{srcMode}, new Runnable2() {
            @Override public void run(int i, Button btn) {
                if (srcMode == i) return;
                srcMode = i;
                log("切换取流源 → " + (i == 0 ? "YUV(灰度,快)" : "JPEG(彩色,慢)"));
                reopen();
            }
        });

        addRow("尺寸", SIZE_KEYS, new int[]{sizeIdx}, new Runnable2() {
            @Override public void run(int i, Button btn) {
                if (sizeIdx == i) return;
                sizeIdx = i;
                log("切换取流尺寸 → " + SIZE_KEYS[i]);
                reopen();
            }
        });

        addRow("二值化", new String[]{"自适应", "全局直方图"}, new int[]{binMode}, new Runnable2() {
            @Override public void run(int i, Button btn) { binMode = i; log("二值化 → " + (i == 0 ? "Hybrid(自适应)" : "GlobalHistogram")); refreshChips(); }
        });

        addRow("TRY_HARDER", new String[]{"开", "关"}, new int[]{tryHarder ? 0 : 1}, new Runnable2() {
            @Override public void run(int i, Button btn) { tryHarder = i == 0; log("TRY_HARDER=" + tryHarder + "（关掉更快但歪一点就解不出）"); refreshChips(); }
        });

        addRow("反相", new String[]{"自动", "只反相", "不反相"}, new int[]{invertMode}, new Runnable2() {
            @Override public void run(int i, Button btn) { invertMode = i; log("反相 → " + new String[]{"自动", "只反相", "不反相"}[i]); refreshChips(); }
        });

        addRow("镜像", new String[]{"自动", "只镜像", "不镜像"}, new int[]{mirrorMode}, new Runnable2() {
            @Override public void run(int i, Button btn) { mirrorMode = i; log("镜像 → " + new String[]{"自动", "只镜像", "不镜像"}[i]); refreshChips(); }
        });

        addRow("ROI", new String[]{"全图", "中60%", "中35%", "上次命中"}, new int[]{roiMode}, new Runnable2() {
            @Override public void run(int i, Button btn) { roiMode = i; log("ROI → " + new String[]{"全图", "中60%", "中35%", "上次命中附近"}[i]); refreshChips(); }
        });

        addRow("节流ms", new String[]{"0", "50", "100", "200"}, new int[]{throttleIdx()}, new Runnable2() {
            @Override public void run(int i, Button btn) {
                throttleMs = new int[]{0, 50, 100, 200}[i];
                log("解码节流 → " + throttleMs + "ms");
                refreshChips();
            }
        });

        addRow("对焦模式", new String[]{"连续", "微距", "锁定近", "单次"}, new int[]{afMode}, new Runnable2() {
            @Override public void run(int i, Button btn) {
                afMode = i;
                String[] nm = {"连续对焦(默认)", "微距(近处清楚)", "锁定最近(贴很近扫屏)", "单次对焦"};
                log("对焦模式 → " + nm[i]);
                applyAfNow();
                status(nm[i]);
                refreshChips();
            }
        });

        addRow("动作", new String[]{"手电", "变焦", "对焦", "存帧", "拍一张"}, new int[]{-1}, new Runnable2() {
            @Override public void run(int i, Button btn) {
                switch (i) {
                    case 0: torch = !torch; applyTorch(); status(torch ? "手电开" : "手电关"); break;
                    case 1: zoom = zoom < 1.4f ? 2f : (zoom < 2.4f ? 3f : (zoom < 3.4f ? 4f : 1f));
                        applyZoom(); status("变焦 " + (int) zoom + "x"); break;
                    case 2: triggerAf(); status("重新对焦"); break;
                    case 3: dumpNow(); break;
                    case 4: snapOne(); break;
                    default: break;
                }
            }
        });

        addRow("开关", new String[]{"失败帧", "自动变焦", "连续扫", "转90°", "灰度看"}, new int[]{-1}, new Runnable2() {
            @Override public void run(int i, Button btn) {
                switch (i) {
                    case 0: saveFails = !saveFails; log("失败帧落盘 " + (saveFails ? "开" : "关")); break;
                    case 1: autoZoom = !autoZoom; log("自动变焦 " + (autoZoom ? "开（连续失败就加 0.5x）" : "关")); break;
                    case 2: continuous = !continuous; log("连续扫描 " + (continuous ? "开" : "关（命中后停）")); break;
                    case 3: rotOffset = (rotOffset + 90) % 360; log("人工旋转 +90° → " + rotOffset + "°"); break;
                    case 4: showGray = !showGray; log("预览 " + (showGray ? "灰度" : "彩色(仅JPEG源)")); break;
                    default: break;
                }
                refreshChips();
            }
        });

        addRow("工具", new String[]{"相册", "命中即回", "导出日志", "重置统计", "目录"}, new int[]{-1}, new Runnable2() {
            @Override public void run(int i, Button btn) {
                switch (i) {
                    case 0: pickImage(); break;
                    case 1: hitReturn = !hitReturn; log("命中即回 " + (hitReturn ? "开（返回极享）" : "关（只看参数）")); break;
                    case 2: exportLog(); break;
                    case 3: frames = attempts = hits = decodeMsSum = 0; log("统计已清零"); break;
                    default: log("日志/帧目录：" + baseDir()); break;
                }
            }
        });

        return root;
    }

    private int throttleIdx() {
        for (int i = 0; i < 4; i++) if (new int[]{0, 50, 100, 200}[i] == throttleMs) return i;
        return 2;
    }

    interface Runnable2 { void run(int idx, Button btn); }

    private void addRow(String title, final String[] labels, final int[] selected, final Runnable2 cb) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setPadding(0, dp(6), 0, dp(2));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFF7FD1FF);
        t.setTextSize(11);
        head.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        panel.addView(head);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            Button btn = new Button(this);
            btn.setAllCaps(false);
            btn.setText(labels[i]);
            btn.setTextSize(11);
            btn.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
            lp.rightMargin = dp(4);
            row.addView(btn, lp);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { cb.run(idx, (Button) v); refreshChips(); }
            });
            btn.setTag(title + "#" + i);
            chipRefs.add(btn);
        }
        panel.addView(row);
    }

    /** 按钮选中态与当前参数保持一致 */
    private void refreshChips() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                for (Button b : chipRefs) {
                    String tag = String.valueOf(b.getTag());
                    if (!tag.contains("#")) continue;
                    String title = tag.substring(0, tag.indexOf('#'));
                    int i = Integer.parseInt(tag.substring(tag.indexOf('#') + 1));
                    boolean on = false;
                    if ("取流".equals(title)) on = srcMode == i;
                    else if ("尺寸".equals(title)) on = sizeIdx == i;
                    else if ("二值化".equals(title)) on = binMode == i;
                    else if ("TRY_HARDER".equals(title)) on = (tryHarder ? 0 : 1) == i;
                    else if ("反相".equals(title)) on = invertMode == i;
                    else if ("镜像".equals(title)) on = mirrorMode == i;
                    else if ("ROI".equals(title)) on = roiMode == i;
                    else if ("节流ms".equals(title)) on = throttleIdx() == i;
                    else if ("开关".equals(title))
                        on = (i == 0 && saveFails) || (i == 1 && autoZoom) || (i == 2 && continuous);
                    b.setSelected(on);
                    b.setTextColor(on ? 0xFF0B2E1C : 0xFFDDDDDD);
                    try {
                        b.getBackground().setTint(on ? 0xFF57C88A : 0xFF2A2A32);
                    } catch (Throwable ignored) { }
                }
            }
        });
    }

    private void status(String s) { log("· " + s); }

    private void log(String s) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + "  " + s;
        synchronized (logs) {
            logs.add(line);
            while (logs.size() > 400) logs.remove(0);
        }
        android.util.Log.i(TAG, s);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (logTxt == null) return;
                StringBuilder sb = new StringBuilder();
                synchronized (logs) {
                    int from = Math.max(0, logs.size() - 7);
                    for (int i = from; i < logs.size(); i++) sb.append(logs.get(i)).append('\n');
                }
                logTxt.setText(sb.toString());
            }
        });
    }

    // ================= 相机 =================

    private void reopen() {
        closeCamera();
        bg.postDelayed(new Runnable() { @Override public void run() { openCamera(); } }, 350);
    }

    private String pickBack() {
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) return id;
            }
        } catch (Throwable ignored) { }
        try { return cm.getCameraIdList()[0]; } catch (Exception e) { return null; }
    }

    private void openCamera() {
        try {
            if (camId == null) camId = pickBack();
            chars = cm.getCameraCharacteristics(camId);
            Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOri = so == null ? 90 : so;

            int fmt = srcMode == MODE_YUV ? ImageFormat.YUV_420_888 : ImageFormat.JPEG;
            Size[] sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(fmt);
            if (sizes == null || sizes.length == 0) {
                log("× 相机不支持该输出格式，回退 JPEG");
                srcMode = MODE_JPEG;
                sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.JPEG);
            }
            String[] k = SIZE_KEYS[sizeIdx].split("x");
            int wantW = Integer.parseInt(k[0]), wantH = Integer.parseInt(k[1]);
            streamSize = pickSize(sizes, wantW, wantH);
            log("相机 " + camId + " 传感器方向 " + sensorOri + "° 屏幕 "
                    + (getWindowManager().getDefaultDisplay().getRotation() * 90) + "° 取流 "
                    + streamSize.getWidth() + "x" + streamSize.getHeight()
                    + " 格式 " + (srcMode == MODE_YUV ? "YUV_420_888" : "JPEG"));

            reader = ImageReader.newInstance(streamSize.getWidth(), streamSize.getHeight(), fmt, 3);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader r) { onFrame(r); }
            }, bg);

            cm.openCamera(camId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice c) { cam = c; startSession(); }
                @Override public void onDisconnected(CameraDevice c) { c.close(); cam = null; log("相机断开"); }
                @Override public void onError(CameraDevice c, int code) { c.close(); cam = null; log("× 相机错误 " + code); }
            }, bg);
        } catch (Throwable t) {
            log("× 打开相机失败 " + t);
        }
    }

    private Size pickSize(Size[] sizes, int wantW, int wantH) {
        Size best = null;
        for (Size s : sizes) if (s.getWidth() == wantW && s.getHeight() == wantH) return s;
        long want = (long) wantW * wantH;
        long bestD = Long.MAX_VALUE;
        for (Size s : sizes) {
            long d = Math.abs((long) s.getWidth() * s.getHeight() - want);
            if (d < bestD) { bestD = d; best = s; }
        }
        return best == null ? sizes[0] : best;
    }

    private int rot() {
        int disp;
        try { disp = getWindowManager().getDefaultDisplay().getRotation() * 90; } catch (Throwable t) { disp = 0; }
        return ((sensorOri - disp + 360) % 360 + rotOffset) % 360;
    }

    private MeteringRectangle[] centerMet() {
        try {
            Rect a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            int w = a.width(), h = a.height();
            int cw = (int) (w * 0.3f), ch = (int) (h * 0.3f);
            Rect r = new Rect(a.left + (w - cw) / 2, a.top + (h - ch) / 2,
                    a.left + (w + cw) / 2, a.top + (h + ch) / 2);
            return new MeteringRectangle[]{new MeteringRectangle(r, 1000)};
        } catch (Throwable t) { return null; }
    }

    private void startSession() {
        try {
            List<Surface> targets = new ArrayList<Surface>();
            targets.add(reader.getSurface());
            cam.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        CaptureRequest.Builder b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        b.addTarget(reader.getSurface());
                        applyAfTo(b);
                        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0);
                        MeteringRectangle[] mr = centerMet();
                        if (mr != null) {
                            b.set(CaptureRequest.CONTROL_AF_REGIONS, mr);
                            b.set(CaptureRequest.CONTROL_AE_REGIONS, mr);
                        }
                        try { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<Integer>(15, 30)); } catch (Throwable ignored) { }
                        try { b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, 0); } catch (Throwable ignored) { }
                        try { b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, 0); } catch (Throwable ignored) { }
                        try { b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST); } catch (Throwable ignored) { }
                        applyZoomTo(b);
                        if (torchSupported()) b.set(CaptureRequest.FLASH_MODE,
                                torch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
                        reqB = b;
                        s.setRepeatingRequest(b.build(), null, bg);
                        log("√ 预览已起");
                    } catch (Throwable t) { log("× 起预览失败 " + t); }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) { log("× 会话配置失败"); }
            }, bg);
        } catch (Throwable t) { log("× 建会话失败 " + t); }
    }

    private boolean torchSupported() {
        try { Boolean f = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE); return f != null && f; }
        catch (Throwable t) { return false; }
    }

    /** 1.3：这台机子支持哪些 AF 模式（不支持就别硬塞，部分机型塞了会整段预览失败）。 */
    private boolean afSupported(int mode) {
        try {
            int[] modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (modes == null) return false;
            for (int m : modes) if (m == mode) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    /** 按当前 afMode 设置请求；不支持的模式逐级回退到连续对焦。 */
    private void applyAfTo(CaptureRequest.Builder b) {
        try {
            switch (afMode) {
                case 1:   // 微距
                    if (afSupported(CaptureRequest.CONTROL_AF_MODE_MACRO)) {
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO);
                        return;
                    }
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                    return;
                case 2:   // 锁定最近（手动焦距 0，适合贴很近扫屏幕码）
                    if (afSupported(CaptureRequest.CONTROL_AF_MODE_OFF)) {
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f);
                        return;
                    }
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                    return;
                case 3:   // 单次（AF-S）
                    if (afSupported(CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                        return;
                    }
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                    return;
                default:
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }
        } catch (Throwable ignored) {
            try { b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE); } catch (Throwable ignored2) { }
        }
    }

    private void applyZoomTo(CaptureRequest.Builder b) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                float max = 4f;
                Range<Float> rr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                if (rr != null) max = rr.getUpper();
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, Math.min(zoom, max));
            } else {
                Rect a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                int cw = (int) (a.width() / Math.max(1f, zoom)), ch = (int) (a.height() / Math.max(1f, zoom));
                b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(a.centerX() - cw / 2, a.centerY() - ch / 2,
                        a.centerX() + cw / 2, a.centerY() + ch / 2));
            }
        } catch (Throwable ignored) { }
    }

    private void applyAfNow() {
        try {
            if (reqB == null || session == null) return;
            applyAfTo(reqB);
            reqB.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.setRepeatingRequest(reqB.build(), null, bg);
            bg.postDelayed(new Runnable() { @Override public void run() {
                try {
                    if (reqB == null || session == null) return;
                    reqB.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    session.setRepeatingRequest(reqB.build(), null, bg);
                } catch (Throwable ignored) { }
            } }, 800);
        } catch (Throwable ignored) { }
    }

    private void applyZoom() {
        try { if (reqB != null && session != null) { applyZoomTo(reqB); session.setRepeatingRequest(reqB.build(), null, bg); } }
        catch (Throwable ignored) { }
    }

    private void applyTorch() {
        try {
            if (reqB != null && session != null && torchSupported()) {
                reqB.set(CaptureRequest.FLASH_MODE, torch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
                session.setRepeatingRequest(reqB.build(), null, bg);
            }
        } catch (Throwable ignored) { }
    }

    private void triggerAf() {
        try {
            if (reqB == null || session == null) return;
            applyAfTo(reqB);
            reqB.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.setRepeatingRequest(reqB.build(), null, bg);
            bg.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (reqB == null || session == null) return;
                        reqB.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                        applyAfTo(reqB);
                        session.setRepeatingRequest(reqB.build(), null, bg);
                    } catch (Throwable ignored) { }
                }
            }, 1200);
        } catch (Throwable ignored) { }
    }

    private void focusAt(float fx, float fy) {
        try {
            Rect a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            int w = a.width(), h = a.height(), side = (int) (Math.min(w, h) * 0.25f);
            int cx = a.left + (int) (fx * w), cy = a.top + (int) (fy * h);
            Rect r = new Rect(Math.max(a.left, cx - side / 2), Math.max(a.top, cy - side / 2),
                    Math.min(a.right, cx + side / 2), Math.min(a.bottom, cy + side / 2));
            MeteringRectangle[] mr = {new MeteringRectangle(r, 1000)};
            reqB.set(CaptureRequest.CONTROL_AF_REGIONS, mr);
            reqB.set(CaptureRequest.CONTROL_AE_REGIONS, mr);
            triggerAf();
        } catch (Throwable ignored) { }
    }

    private void closeCamera() {
        try { if (session != null) session.close(); } catch (Throwable ignored) { }
        session = null;
        try { if (cam != null) cam.close(); } catch (Throwable ignored) { }
        cam = null;
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        reader = null;
        reqB = null;
    }

    // ================= 帧处理 =================

    private void onFrame(ImageReader r) {
        if (srcMode == MODE_YUV) onFrameYuv(r);
        else onFrameJpeg(r);
    }

    private void onFrameYuv(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            int w = img.getWidth(), h = img.getHeight();
            byte[] y = new byte[w * h];
            java.nio.ByteBuffer buf = img.getPlanes()[0].getBuffer();
            int rowStride = img.getPlanes()[0].getRowStride();
            if (rowStride == w) {
                buf.get(y, 0, Math.min(buf.remaining(), w * h));
            } else {
                byte[] row = new byte[rowStride];
                int pos = 0;
                for (int i = 0; i < h && buf.remaining() > 0; i++) {
                    int len = Math.min(rowStride, buf.remaining());
                    buf.get(row, 0, len);
                    int copy = Math.min(w, len);
                    System.arraycopy(row, 0, y, pos, copy);
                    pos += copy;
                }
            }
            img.close();
            img = null;

            int rot = rot();
            byte[] up = y;
            int uw = w, uh = h;
            if (rot == 90) { up = rotate90(y, w, h); uw = h; uh = w; }
            else if (rot == 180) { up = rotate180(y, w, h); }
            else if (rot == 270) { up = rotate270(y, w, h); uw = h; uh = w; }

            frames++;
            long now = SystemClock.elapsedRealtime();
            if (frames % 15 == 1) stats(up, uw, uh);
            drawPreview(up, uw, uh);
            if (now - lastDecodeAt < throttleMs || decoding) return;
            lastDecodeAt = now;
            decoding = true;
            try { scan(up, uw, uh, now); } finally { decoding = false; }
        } catch (Throwable t) {
            log("× 帧处理异常 " + t);
        } finally {
            if (img != null) try { img.close(); } catch (Throwable ignored) { }
        }
    }

    private void onFrameJpeg(ImageReader r) {
        Image img = null;
        byte[] data;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            java.nio.ByteBuffer buf = img.getPlanes()[0].getBuffer();
            data = new byte[buf.remaining()];
            buf.get(data);
            img.close();
            img = null;
        } catch (Throwable t) { if (img != null) img.close(); return; }

        long now = SystemClock.elapsedRealtime();
        if (now - lastDecodeAt < throttleMs || decoding) return;
        lastDecodeAt = now;
        decoding = true;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = 2;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap raw = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (raw == null) return;
            int rot = rot();
            Bitmap up = raw;
            if (rot != 0) {
                Matrix m = new Matrix();
                m.postRotate(rot);
                up = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
                if (up != raw) raw.recycle();
            }
            frames++;
            int w = up.getWidth(), h = up.getHeight();
            int[] pix = new int[w * h];
            up.getPixels(pix, 0, w, 0, 0, w, h);
            byte[] lum = new byte[w * h];
            for (int i = 0; i < pix.length; i++) {
                int p = pix[i];
                lum[i] = (byte) ((((p >> 16) & 0xff) * 77 + ((p >> 8) & 0xff) * 150 + (p & 0xff) * 29) >> 8);
            }
            if (showGray) drawPreview(lum, w, h);
            else {
                final Bitmap show = up;
                if (now - lastDrawAt > 120) {
                    lastDrawAt = now;
                    runOnUiThread(new Runnable() { @Override public void run() { preview.setImageBitmap(show); } });
                }
            }
            if (frames % 15 == 1) stats(lum, w, h);
            scan(lum, w, h, now);
        } catch (Throwable t) {
            log("× JPEG 处理异常 " + t);
        } finally { decoding = false; }
    }

    private long lastDrawAt;

    private void stats(byte[] lum, int w, int h) {
        long sum = 0, sq = 0;
        int mn = 255, mx = 0;
        int n = Math.min(lum.length, w * h);
        for (int i = 0; i < n; i += 2) {
            int v = lum[i] & 0xff;
            sum += v; sq += v * v;
            if (v < mn) mn = v;
            if (v > mx) mx = v;
        }
        int cnt = (n + 1) / 2;
        double mean = sum / (double) cnt;
        lumaMean = (float) mean;
        lumaStd = (float) Math.sqrt(Math.max(0, sq / (double) cnt - mean * mean));
        // 锐度：中心区域拉普拉斯绝对值和（模糊时急剧下降）
        long lap = 0;
        int x0 = w / 4, x1 = w * 3 / 4, y0 = h / 4, y1 = h * 3 / 4;
        for (int y = y0 + 1; y < y1 - 1; y += 3) {
            for (int x = x0 + 1; x < x1 - 1; x += 3) {
                int c = lum[y * w + x] & 0xff;
                int l = lum[y * w + x - 1] & 0xff, r2 = lum[y * w + x + 1] & 0xff;
                int u = lum[(y - 1) * w + x] & 0xff, d = lum[(y + 1) * w + x] & 0xff;
                lap += Math.abs(4 * c - l - r2 - u - d);
            }
        }
        sharpness = (int) (lap / Math.max(1, ((x1 - x0) / 3) * ((y1 - y0) / 3)));
        updateStatus();
    }

    private void updateStatus() {
        final String s = String.format(Locale.US,
                "%s %s  rot%d°  均值%.0f 标准差%.0f 锐度%d\n帧%d 尝试%d 命中%d 平均%.1fms/次  上次%d次/%dms  %s",
                srcMode == 0 ? "YUV" : "JPEG",
                streamSize == null ? "?" : (streamSize.getWidth() + "x" + streamSize.getHeight()),
                rot(), lumaMean, lumaStd, sharpness,
                frames, attempts, hits,
                attempts == 0 ? 0f : decodeMsSum / (float) attempts,
                lastPassCount, lastPassMs, lastHitPath);
        runOnUiThread(new Runnable() {
            @Override public void run() { statusTop.setText(s); }
        });
    }

    // ================= 解码 =================

    private void scan(byte[] lum, int w, int h, long now) {
        if (continuous && now - lastHitAt < 800) return;   // 命中后冷却，免得每一帧都重复播报
        long t0 = SystemClock.elapsedRealtime();
        int passes = 0;
        String hit = null;

        // 1) ROI 裁剪
        // 1.4：变焦本身已经裁掉画面，再叠 ROI 会把码裁没（4x×60% 只剩 15% 视野）。
        // 所以只要 zoom>1，解码一律用全图，ROI 只在 1x 下生效。
        boolean roiEffective = roiMode != 0 && zoom <= 1.05f;
        float frac = !roiEffective ? 1f : (roiMode == 1 ? 0.60f : (roiMode == 2 ? 0.35f : trackFrac));
        float cx = roiMode == 3 ? trackCx : 0.5f;
        float cy = roiMode == 3 ? trackCy : 0.5f;
        byte[] region = lum;
        int rw = w, rh = h;
        if (frac < 0.999f) {
            int cw = Math.max(16, (int) (w * frac)), ch = Math.max(16, (int) (h * frac));
            int l = Math.max(0, Math.min(w - cw, (int) (cx * w) - cw / 2));
            int t = Math.max(0, Math.min(h - ch, (int) (cy * h) - ch / 2));
            region = crop(lum, w, h, l, t, cw, ch);
            rw = cw; rh = ch;
        }

        boolean[] inverts = invertMode == 0 ? new boolean[]{false, true} : new boolean[]{invertMode == 1};
        boolean[] mirrors = mirrorMode == 0 ? new boolean[]{false, true} : new boolean[]{mirrorMode == 1};
        // 先按当前选定的二值化器扫完所有组合，全失败再用另一套补一次（顺序固定，日志才好对比）
        int[] bins = {binMode, 1 - binMode};

        outer:
        for (int b = 0; b < 2; b++) {
            int useBin = bins[b];
            for (boolean inv : inverts) {
                for (boolean mir : mirrors) {
                    byte[] d = mir ? flipH(region, rw, rh) : region;
                    long a0 = SystemClock.elapsedRealtime();
                    String r = decodeOnce(d, rw, rh, useBin, inv);
                    long ms = SystemClock.elapsedRealtime() - a0;
                    attempts++;
                    decodeMsSum += ms;
                    passes++;
                    if (r != null) {
                        lastHitPath = "ROI" + (int) (frac * 100) + "%" + (zoom > 1.05f ? "(变焦" + (int) zoom + "x,全图解)" : "") + " "
                                + (useBin == 0 ? "Hybrid" : "Global")
                                + (inv ? " 反相" : "") + (mir ? " 镜像" : "");
                        hit = r;
                        break outer;
                    }
                    if (passes >= 8) break outer;
                }
            }
        }

        lastPassCount = passes;
        lastPassMs = (int) (SystemClock.elapsedRealtime() - t0);

        if (hit != null) {
            hits++;
            failStreak = 0;
            lastZoomAttempt = attempts;
            lastHitAt = now;
            onHit(hit);
            if (autoZoom && zoom > 1f) { /* 命中不动变焦 */ }
        } else {
            if (saveFails && now - lastHitAt > 700 && frames % 4 == 0) dumpFrame(lum, w, h);
            // 1.3：连续扫不到就自己重新对一次焦（屏幕这种低对比目标，连续对焦常常不肯动）
            failStreak++;
            if (afMode != 2 && failStreak % 15 == 0) {
                triggerAf();
                log("连续 " + failStreak + " 次没命中 → 重新对焦一次");
            }
            if (failStreak == 60) {
                status("扫不到？变焦会自己 1x/2x/3x 循环试，也可手动按「变焦」，或换「微距/锁定近」对焦");
            }
            // 1.4：原来只加不减，4x 之后就永远卡在最窄的视野里出不来。
            // 改成 1x→2x→3x→1x 循环，每档 100 次尝试，切档时清失败计数。
            if (autoZoom && attempts - lastZoomAttempt > 100) {
                lastZoomAttempt = attempts;
                zoom = zoom < 1.5f ? 2f : (zoom < 2.5f ? 3f : 1f);
                failStreak = 0;
                applyZoom();
                log("连续没命中 → 变焦循环到 " + (int) zoom + "x（" + (zoom > 1.05f ? "此档解码用全图" : "此档可用 ROI") + "）");
            }
        }
        updateStatus();
    }

    private String decodeOnce(byte[] data, int w, int h, int wantBin, boolean invert) {
        try {
            LuminanceSource src = new PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
            if (invert) src = new InvertedLuminanceSource(src);
            BinaryBitmap bmp = new BinaryBitmap(wantBin == 0 ? new HybridBinarizer(src) : new GlobalHistogramBinarizer(src));
            Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
            List<BarcodeFormat> fmts = new ArrayList<BarcodeFormat>();
            fmts.add(BarcodeFormat.QR_CODE);
            fmts.add(BarcodeFormat.DATA_MATRIX);
            fmts.add(BarcodeFormat.AZTEC);
            fmts.add(BarcodeFormat.CODE_128);
            fmts.add(BarcodeFormat.EAN_13);
            fmts.add(BarcodeFormat.PDF_417);
            hints.put(DecodeHintType.POSSIBLE_FORMATS, fmts);
            if (tryHarder) hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
            hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
            MultiFormatReader rd = new MultiFormatReader();
            rd.setHints(hints);
            Result res = rd.decodeWithState(bmp);
            rd.reset();
            return res == null ? null : res.getText();
        } catch (Throwable t) {
            return null;
        }
    }

    private void onHit(String text) {
        final String t = text;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                resultTxt.setText("√ " + t + "\n（" + lastHitPath + "，" + lastPassMs + "ms/" + lastPassCount + " 次尝试）");
            }
        });
        log("√ 命中 [" + lastHitPath + "] " + lastPassMs + "ms/" + lastPassCount + "次 → " + t);
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(60);
        } catch (Throwable ignored) { }
        guide.flash();
        if (!continuous) {
            decoding = true;
            bg.postDelayed(new Runnable() { @Override public void run() { decoding = false; } }, 1500);
        }
        if (hitReturn) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Intent out = new Intent();
                    out.putExtra("qr", t);
                    setResult(RESULT_OK, out);
                    finish();
                }
            });
        }
    }

    // ================= 预览与工具 =================

    private byte[] lastLuma;
    private int lastW, lastH;
    private long lastPreviewAt;

    private void drawPreview(byte[] lum, int w, int h) {
        lastLuma = lum; lastW = w; lastH = h;
        long now = SystemClock.elapsedRealtime();
        if (now - lastPreviewAt < 90) return;
        lastPreviewAt = now;
        final Bitmap b = grayBitmap(lum, w, h, 480);
        runOnUiThread(new Runnable() {
            @Override public void run() { preview.setImageBitmap(b); }
        });
    }

    private static Bitmap grayBitmap(byte[] luma, int w, int h, int targetW) {
        int step = Math.max(1, w / targetW);
        int ow = w / step, oh = h / step;
        int[] pix = new int[ow * oh];
        for (int y = 0; y < oh; y++) {
            int srow = (y * step) * w;
            for (int x = 0; x < ow; x++) {
                int v = luma[srow + x * step] & 0xff;
                pix[y * ow + x] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
        }
        return Bitmap.createBitmap(pix, ow, oh, Bitmap.Config.ARGB_8888);
    }

    private static byte[] crop(byte[] src, int w, int h, int l, int t, int cw, int ch) {
        byte[] out = new byte[cw * ch];
        for (int y = 0; y < ch; y++) System.arraycopy(src, (t + y) * w + l, out, y * cw, cw);
        return out;
    }

    private static byte[] flipH(byte[] src, int w, int h) {
        byte[] out = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int base = y * w;
            for (int x = 0; x < w; x++) out[base + x] = src[base + (w - 1 - x)];
        }
        return out;
    }

    private static byte[] rotate90(byte[] s, int w, int h) {
        byte[] o = new byte[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) o[x * h + (h - 1 - y)] = s[y * w + x];
        return o;
    }

    private static byte[] rotate180(byte[] s, int w, int h) {
        byte[] o = new byte[w * h];
        for (int i = 0, j = w * h - 1; i < w * h; i++, j--) o[j] = s[i];
        return o;
    }

    private static byte[] rotate270(byte[] s, int w, int h) {
        byte[] o = new byte[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) o[(w - 1 - x) * h + y] = s[y * w + x];
        return o;
    }

    private static final int REQ_PHOTO = 22;

    private void pickImage() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            startActivityForResult(i, REQ_PHOTO);
        } catch (Throwable t) { log("× 打不开相册 " + t); }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PHOTO || resultCode != RESULT_OK || data == null) return;
        try {
            Bitmap bmp = BitmapFactory.decodeStream(getContentResolver().openInputStream(data.getData()));
            if (bmp == null) { log("× 图片读不出来"); return; }
            int w = bmp.getWidth(), h = bmp.getHeight();
            int[] px = new int[w * h];
            bmp.getPixels(px, 0, w, 0, 0, w, h);
            com.google.zxing.LuminanceSource ls = new com.google.zxing.RGBLuminanceSource(w, h, px);
            com.google.zxing.BinaryBitmap bb = new com.google.zxing.BinaryBitmap(
                    new com.google.zxing.common.HybridBinarizer(ls));
            com.google.zxing.Result r = new com.google.zxing.MultiFormatReader().decode(bb);
            if (r != null) { log("√ 相册命中 " + r.getText()); onHit(r.getText()); }
            else log("× 这张图里没二维码");
        } catch (Throwable t) { log("× 相册解码失败 " + t); }
    }

    private File baseDir() {
        File ext = getExternalFilesDir(null);
        if (ext == null) ext = getFilesDir();
        File d = new File(ext, "scanprobe");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void dumpFrame(byte[] lum, int w, int h) {
        if (failSaved >= 40) return;
        try {
            failSaved++;
            Bitmap b = grayBitmap(lum, w, h, 640);
            File f = new File(baseDir(), "fail-" + failSaved + "-" + System.currentTimeMillis() + ".png");
            FileOutputStream fo = new FileOutputStream(f);
            b.compress(Bitmap.CompressFormat.PNG, 100, fo);
            fo.close();
            log("失败帧已存 " + f.getName() + "（共 " + failSaved + "/40）");
        } catch (Throwable t) { log("× 存失败帧失败 " + t); }
    }

    private void dumpNow() {
        if (lastLuma == null) { log("还没有帧"); return; }
        try {
            failSaved++;
            Bitmap b = grayBitmap(lastLuma, lastW, lastH, lastW);
            File f = new File(baseDir(), "shot-" + System.currentTimeMillis() + ".png");
            FileOutputStream fo = new FileOutputStream(f);
            b.compress(Bitmap.CompressFormat.PNG, 100, fo);
            fo.close();
            log("已存当前帧（原尺寸）" + f.getAbsolutePath());
        } catch (Throwable t) { log("× 存帧失败 " + t); }
    }

    private void snapOne() {
        if (lastLuma == null) { log("还没有帧"); return; }
        final byte[] l = lastLuma; final int w = lastW, h = lastH;
        new Thread(new Runnable() {
            @Override public void run() {
                long t0 = SystemClock.elapsedRealtime();
                String r = null;
                int n = 0;
                for (int bm = 0; bm < 2 && r == null; bm++) {
                    for (boolean inv : new boolean[]{false, true}) {
                        for (boolean mir : new boolean[]{false, true}) {
                            byte[] d = mir ? flipH(l, w, h) : l;
                            n++;
                            r = decodeOnce(d, w, h, bm, inv);
                            if (r != null) { log("拍一张命中：bin=" + (bm == 0 ? "Hybrid" : "Global")
                                    + " inv=" + inv + " mir=" + mir + " 尝试" + n + "次 "
                                    + (SystemClock.elapsedRealtime() - t0) + "ms"); break; }
                        }
                        if (r != null) break;
                    }
                }
                if (r == null) log("拍一张：8 种组合全试过，解不出（这帧已存盘，可 adb pull 分析）");
                else {
                    final String t = r;
                    runOnUiThread(new Runnable() { @Override public void run() {
                        resultTxt.setText("√(单帧) " + t);
                    } });
                }
                dumpNow();
            }
        }).start();
    }

    private void exportLog() {
        try {
            File f = new File(baseDir(), "log-" + new SimpleDateFormat("MMdd-HHmmss", Locale.US).format(new Date()) + ".txt");
            PrintWriter pw = new PrintWriter(f, "UTF-8");
            pw.println("# 极享扫码调试日志");
            pw.println("# 取流=" + (srcMode == 0 ? "YUV" : "JPEG") + " " + SIZE_KEYS[sizeIdx]
                    + " 二值化=" + (binMode == 0 ? "Hybrid" : "Global")
                    + " tryHarder=" + tryHarder + " 反相=" + invertMode + " 镜像=" + mirrorMode
                    + " ROI=" + roiMode + " 节流=" + throttleMs + " 变焦=" + zoom + " AF=" + afMode + " rot=" + rot());
            pw.println("# 帧=" + frames + " 尝试=" + attempts + " 命中=" + hits);
            synchronized (logs) {
                for (String s : logs) pw.println(s);
            }
            pw.close();
            log("日志已导出 " + f.getAbsolutePath());
            Toast.makeText(this, "已导出：" + f.getName(), Toast.LENGTH_LONG).show();
        } catch (Throwable t) { log("× 导出失败 " + t); }
    }

    private void tick() {
        bg.postDelayed(new Runnable() {
            @Override public void run() {
                updateStatus();
                tick();
            }
        }, 1000);
    }

    /** 取景框 / ROI 指示 + 命中闪光 */
    class GuideView extends View {
        private final Paint pCorner = new Paint();
        private final Paint pBorder = new Paint();
        private final Paint pScrim = new Paint();
        private final Paint pFlash = new Paint();
        private long flashAt;

        GuideView(android.content.Context c) {
            super(c);
            pCorner.setColor(0xFF57C88A);
            pCorner.setStyle(Paint.Style.STROKE);
            pCorner.setStrokeWidth(6f);
            pBorder.setColor(0x66FFFFFF);
            pBorder.setStyle(Paint.Style.STROKE);
            pBorder.setStrokeWidth(2f);
            pScrim.setColor(0x40000000);
            pFlash.setColor(0x6657C88A);
            pFlash.setStyle(Paint.Style.FILL);
        }

        void flash() { flashAt = SystemClock.elapsedRealtime(); postInvalidateOnAnimation(); }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float side = Math.min(getWidth(), getHeight()) * 0.62f;
            float cx = getWidth() / 2f, cy = getHeight() * 0.42f;
            RectF box = new RectF(cx - side / 2, cy - side / 2, cx + side / 2, cy + side / 2);
            canvas.drawRect(0, 0, getWidth(), box.top, pScrim);
            canvas.drawRect(0, box.bottom, getWidth(), getHeight(), pScrim);
            canvas.drawRect(0, box.top, box.left, box.bottom, pScrim);
            canvas.drawRect(box.right, box.top, getWidth(), box.bottom, pScrim);
            canvas.drawRect(box, pBorder);
            float len = side / 5f;
            canvas.drawLine(box.left, box.top, box.left + len, box.top, pCorner);
            canvas.drawLine(box.left, box.top, box.left, box.top + len, pCorner);
            canvas.drawLine(box.right - len, box.top, box.right, box.top, pCorner);
            canvas.drawLine(box.right, box.top, box.right, box.top + len, pCorner);
            canvas.drawLine(box.left, box.bottom - len, box.left, box.bottom, pCorner);
            canvas.drawLine(box.left, box.bottom, box.left + len, box.bottom, pCorner);
            canvas.drawLine(box.right, box.bottom - len, box.right, box.bottom, pCorner);
            canvas.drawLine(box.right - len, box.bottom, box.right, box.bottom, pCorner);
            if (SystemClock.elapsedRealtime() - flashAt < 400) {
                canvas.drawRect(box, pFlash);
                postInvalidateOnAnimation();
            }
        }
    }

    @Override protected void onDestroy() {
        try { closeCamera(); } catch (Throwable ignored) { }
        try { if (bgT != null) bgT.quitSafely(); } catch (Throwable ignored) { }
        super.onDestroy();
    }
}
