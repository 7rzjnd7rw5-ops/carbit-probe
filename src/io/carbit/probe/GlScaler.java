package io.carbit.probe;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 8.114：GPU 强制缩放。
 *
 * 背景：CarWith / CarLife 那边给出来的分辨率千奇百怪（1024x576、848x480、768x432…），
 * 仪表却只认它自己那块（DS625X 是 800x480）。点对点时直接透传，一旦不同就必须缩。
 * 早期版本把这个差事丢给解码器（video-scaling-mode=SCALE_TO_FIT），实测很多 SoC 根本不理这个键，
 * 解码器会把 1024x576 按原尺寸往 800x480 的编码 Surface 上写，行距错位 → 整屏细密斜条纹（花屏）。
 *
 * 所以这里照 CarWithin 的做法：解码器输出到 SurfaceTexture（外部纹理），我们自己用 GL 画一遍，
 * 把画面按目标尺寸铺满 → 再交给编码器输入 Surface。缩放这一步由我们保证，不信任何厂商实现。
 *
 * 全程在单独的 GL 线程上跑（EGL 上下文就在那条线程），解码线程只管 releaseOutputBuffer(render=true)。
 */
final class GlScaler implements SurfaceTexture.OnFrameAvailableListener {

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VS =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform mat4 uST;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = (uST * aTex).xy;\n" +
            "}\n";

    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(uTex, vTex);\n" +
            "}\n";

    private final int dstW, dstH;
    private HandlerThread ht;
    private Handler h;

    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surf = EGL14.EGL_NO_SURFACE;

    private SurfaceTexture st;
    private Surface out;
    private int tex, prog, aPos, aTex, uST, uTex;
    private final float[] mtx = new float[16];
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile Throwable err;
    private volatile boolean dead;
    private volatile long frames, lastFrameMs, drawErr;

    private GlScaler(int dstW, int dstH) {
        this.dstW = dstW;
        this.dstH = dstH;
    }

    /** 建一条 GPU 缩放通路。返回后 decoder 应该输出到 {@link #surface()}。 */
    static GlScaler create(Surface encoderInput, int srcW, int srcH, int dstW, int dstH) throws Throwable {
        final GlScaler g = new GlScaler(dstW, dstH);
        g.ht = new HandlerThread("tx-gl");
        g.ht.start();
        g.h = new Handler(g.ht.getLooper());
        final Surface in = encoderInput;
        final int sw = srcW, sh = srcH;
        g.h.post(new Runnable() {
            @Override public void run() {
                try { g.init(in, sw, sh); }
                catch (Throwable t) { g.err = t; }
                finally { g.ready.countDown(); }
            }
        });
        if (!g.ready.await(3, TimeUnit.SECONDS)) throw new RuntimeException("GL 线程 3 秒没就绪");
        if (g.err != null) throw g.err;
        return g;
    }

    Surface surface() { return out; }

    long frameCount() { return frames; }

    long lastFrameAt() { return lastFrameMs; }

    long drawErrors() { return drawErr; }

    private void init(Surface encoderInput, int srcW, int srcH) {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (dpy == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay 失败");
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new RuntimeException("eglInitialize 失败");

        EGLConfig cfg = pickConfig(true);
        if (cfg == null) cfg = pickConfig(false);
        if (cfg == null) throw new RuntimeException("没有可用的 EGLConfig");

        int[] ca = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, ca, 0);
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext 失败");

        int[] sa = {EGL14.EGL_NONE};
        surf = EGL14.eglCreateWindowSurface(dpy, cfg, encoderInput, sa, 0);
        if (surf == null || surf == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface 失败");
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");

        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        tex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        prog = build();
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aTex = GLES20.glGetAttribLocation(prog, "aTex");
        uST = GLES20.glGetUniformLocation(prog, "uST");
        uTex = GLES20.glGetUniformLocation(prog, "uTex");

        st = new SurfaceTexture(tex);
        st.setDefaultBufferSize(srcW > 0 ? srcW : dstW, srcH > 0 ? srcH : dstH);
        st.setOnFrameAvailableListener(this, h);
        out = new Surface(st);
        android.util.Log.i("CarbitTx", "GL 缩放就绪：" + (srcW > 0 ? srcW + "x" + srcH : "?") + " → " + dstW + "x" + dstH);
    }

    private EGLConfig pickConfig(boolean recordable) {
        int[] attr;
        if (recordable) {
            attr = new int[]{
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE};
        } else {
            attr = new int[]{
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE};
        }
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, n, 0) || n[0] < 1) return null;
        return cfgs[0];
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] okk = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, okk, 0);
        if (okk[0] == 0) {
            String info = GLES20.glGetShaderInfoLog(s);
            GLES20.glDeleteShader(s);
            throw new RuntimeException("着色器编译失败：" + info);
        }
        return s;
    }

    private static int build() {
        int vs = compile(GLES20.GL_VERTEX_SHADER, VS);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, FS);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] okk = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, okk, 0);
        if (okk[0] == 0) {
            String info = GLES20.glGetProgramInfoLog(p);
            GLES20.glDeleteProgram(p);
            throw new RuntimeException("着色器链接失败：" + info);
        }
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return p;
    }

    /** 解码器每出一帧就回调一次（在 GL 线程上），这里画进编码器的输入 Surface。 */
    @Override public void onFrameAvailable(SurfaceTexture s) {
        if (dead) return;
        try {
            s.updateTexImage();
            s.getTransformMatrix(mtx);
            draw();
            frames++;
            lastFrameMs = System.currentTimeMillis();
        } catch (Throwable t) {
            drawErr++;
            if (drawErr == 1) android.util.Log.w("CarbitTx", "GL 画帧失败：" + t);
        }
    }

    private void draw() {
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");
        GLES20.glViewport(0, 0, dstW, dstH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniformMatrix4fv(uST, 1, false, mtx, 0);

        // 铺满：顶点直接是 -1..1 的全屏矩形，不按源比例留黑边 → 强制缩放到仪表尺寸
        FloatBuffer pos = quad(POS);
        FloatBuffer tx = quad(TEX);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pos);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 4, GLES20.GL_FLOAT, false, 0, tx);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);

        long ts = st.getTimestamp();
        android.opengl.EGLExt.eglPresentationTimeANDROID(dpy, surf, ts > 0 ? ts : System.nanoTime());
        if (!EGL14.eglSwapBuffers(dpy, surf)) throw new RuntimeException("eglSwapBuffers 失败");
    }

    private static final float[] POS = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    private static final float[] TEX = {0f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, 1f, 1f, 0f, 1f};

    private static FloatBuffer quad(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a).position(0);
        return b;
    }

    void release() {
        dead = true;
        Handler hh = h;
        if (hh != null) {
            hh.post(new Runnable() {
                @Override public void run() { destroy(); }
            });
        }
        HandlerThread t = ht;
        if (t != null) { try { t.quitSafely(); } catch (Throwable ignored) { } }
        ht = null; h = null;
    }

    private void destroy() {
        try { if (out != null) out.release(); } catch (Throwable ignored) { }
        out = null;
        try { if (st != null) st.release(); } catch (Throwable ignored) { }
        st = null;
        if (prog != 0) { try { GLES20.glDeleteProgram(prog); } catch (Throwable ignored) { } prog = 0; }
        if (tex != 0) { try { GLES20.glDeleteTextures(1, new int[]{tex}, 0); } catch (Throwable ignored) { } tex = 0; }
        try {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
            if (dpy != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(dpy);
        } catch (Throwable ignored) { }
        surf = EGL14.EGL_NO_SURFACE; ctx = EGL14.EGL_NO_CONTEXT; dpy = EGL14.EGL_NO_DISPLAY;
    }
}
