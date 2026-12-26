package az.boris.playbackcam;

import android.annotation.SuppressLint;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Back + selfie camera in one picture: both cameras feed OpenGL textures, the back one fills the frame,
 * the front one sits in a small window. The result goes to the preview and, while recording, to the encoder.
 */
final class Dual {
    /** The back camera must render here. */
    Surface backSurface;
    /** Size of the selfie window as a fraction of the frame, both ways (both pictures are 9:16). */
    static final float WINDOW = 0.3f;
    /** Top-left corner of the selfie window, as a fraction of the frame from its top-left. */
    volatile float winX = 1f - WINDOW - 1f / 30, winY = 0.17f;

    private final HandlerThread thread = new HandlerThread("gl");
    private final Handler gl;
    private final int w, h;                       // portrait output size

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface preview = EGL14.EGL_NO_SURFACE, encoder = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture backTex, frontTex;
    private Surface frontSurface;
    private final int[] tex = new int[2];
    private int program, aPos, aTex, uMat;
    private final float[] matrix = new float[16];
    private final FloatBuffer pos = floats(-1, -1, 1, -1, -1, 1, 1, 1);
    private final FloatBuffer uv = floats(0, 0, 1, 0, 0, 1, 1, 1);
    private boolean frontReady;
    private int speed = 1, frames;

    private volatile boolean released;
    private CameraDevice front;

    Dual(Surface view, int width, int height, int backW, int backH, int frontW, int frontH) {
        w = width;
        h = height;
        thread.start();
        gl = new Handler(thread.getLooper());
        final RuntimeException[] error = new RuntimeException[1];
        run(() -> {
            try {
                init(view, backW, backH, frontW, frontH);
            } catch (RuntimeException e) {
                error[0] = e;
            }
        });
        if (error[0] != null || backSurface == null) {
            release();
            throw error[0] != null ? error[0] : new IllegalStateException("OpenGL не отвечает");
        }
    }

    /** Starts feeding the encoder (null stops it). Returns after the GL thread has switched over. */
    void setEncoder(Surface target, int timeLapse) {
        run(() -> {
            if (encoder != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, preview, preview, context);
                EGL14.eglDestroySurface(display, encoder);
                encoder = EGL14.EGL_NO_SURFACE;
            }
            speed = Math.max(1, timeLapse);
            frames = 0;
            if (target != null) {
                encoder = EGL14.eglCreateWindowSurface(display, config, target, new int[]{EGL14.EGL_NONE}, 0);
            }
        });
    }

    /** Opens the front camera; calls ready on the camera thread once it can take a session. */
    @SuppressLint("MissingPermission")
    void openFront(CameraManager cm, String id, Range<Integer> fps, Handler cam, Runnable ready, Runnable failed)
            throws Exception {
        cm.openCamera(id, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice d) {
                synchronized (Dual.this) {
                    if (released) { d.close(); return; }
                    front = d;
                }
                ready.run();
                try {
                    d.createCaptureSession(Collections.singletonList(frontSurface), new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            try {
                                CaptureRequest.Builder rb = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                rb.addTarget(frontSurface);
                                rb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                                if (fps != null) rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
                                s.setRepeatingRequest(rb.build(), null, cam);
                            } catch (Exception e) {
                                if (!released) failed.run();
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            if (!released) failed.run();
                        }
                    }, cam);
                } catch (Exception e) {
                    if (!released) failed.run();
                }
            }
            @Override public void onDisconnected(CameraDevice d) { d.close(); }
            @Override public void onError(CameraDevice d, int e) {
                d.close();
                if (!released) failed.run();
            }
        }, cam);
    }

    /** Closes the front camera and frees the preview surface for the normal camera path. */
    void release() {
        CameraDevice f;
        synchronized (this) {
            if (released) return;
            released = true;
            f = front;
            front = null;
        }
        if (f != null) { try { f.close(); } catch (Exception ignored) { } }
        run(() -> {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (encoder != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoder);
                if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, preview);
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                encoder = preview = EGL14.EGL_NO_SURFACE;
                context = EGL14.EGL_NO_CONTEXT;
            }
            if (backSurface != null) backSurface.release();
            if (frontSurface != null) frontSurface.release();
            if (backTex != null) backTex.release();
            if (frontTex != null) frontTex.release();
        });
        thread.quitSafely();
    }

    private void run(Runnable r) {
        CountDownLatch done = new CountDownLatch(1);
        if (!gl.post(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        })) return;
        try { done.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    private void init(Surface view, int backW, int backH, int frontW, int frontH) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (!EGL14.eglInitialize(display, v, 0, v, 1)) throw new IllegalStateException("EGL");
        int[] attr = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE};
        EGLConfig[] found = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(display, attr, 0, found, 0, 1, n, 0) || n[0] < 1) {
            throw new IllegalStateException("EGL config");
        }
        config = found[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        // the camera that used this surface just now may need a moment to let go of it
        for (int i = 0; i < 10 && preview == EGL14.EGL_NO_SURFACE; i++) {
            EGLSurface s = EGL14.eglCreateWindowSurface(display, config, view, new int[]{EGL14.EGL_NONE}, 0);
            if (s != null && s != EGL14.EGL_NO_SURFACE) {
                preview = s;
            } else {
                EGL14.eglGetError();
                try { Thread.sleep(100); } catch (InterruptedException ignored) { }
            }
        }
        if (preview == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, preview, preview, context)) {
            throw new IllegalStateException("экран камеры занят");
        }

        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER,
                "attribute vec4 p; attribute vec4 t; uniform mat4 m; varying vec2 v;"
                        + "void main() { gl_Position = p; v = (m * t).xy; }"));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER,
                "#extension GL_OES_EGL_image_external : require\n"
                        + "precision mediump float; varying vec2 v; uniform samplerExternalOES s;"
                        + "void main() { gl_FragColor = texture2D(s, v); }"));
        GLES20.glLinkProgram(program);
        aPos = GLES20.glGetAttribLocation(program, "p");
        aTex = GLES20.glGetAttribLocation(program, "t");
        uMat = GLES20.glGetUniformLocation(program, "m");

        GLES20.glGenTextures(2, tex, 0);
        for (int id : tex) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }
        backTex = new SurfaceTexture(tex[0]);
        backTex.setDefaultBufferSize(backW, backH);
        frontTex = new SurfaceTexture(tex[1]);
        frontTex.setDefaultBufferSize(frontW, frontH);
        frontTex.setOnFrameAvailableListener(st -> {
            if (released) return;
            st.updateTexImage();
            frontReady = true;
        }, gl);
        backTex.setOnFrameAvailableListener(st -> {
            if (released) return;
            st.updateTexImage();
            frame(st.getTimestamp());
        }, gl);
        frontSurface = new Surface(frontTex);
        backSurface = new Surface(backTex);
    }

    private void frame(long timestamp) {
        EGL14.eglMakeCurrent(display, preview, preview, context);
        draw();
        EGL14.eglSwapBuffers(display, preview);
        if (encoder != EGL14.EGL_NO_SURFACE && frames++ % speed == 0) {
            EGL14.eglMakeCurrent(display, encoder, encoder, context);
            draw();
            EGLExt.eglPresentationTimeANDROID(display, encoder, timestamp);
            EGL14.eglSwapBuffers(display, encoder);
        }
    }

    private void draw() {
        GLES20.glUseProgram(program);
        GLES20.glViewport(0, 0, w, h);
        quad(backTex, tex[0]);
        if (!frontReady) return;
        int bw = Math.round(w * WINDOW), bh = bw * 16 / 9, edge = Math.max(2, w / 270);
        int x = Math.round(winX * w), y = h - Math.round(winY * h) - bh;   // GL counts from the bottom
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        GLES20.glScissor(x - edge, y - edge, bw + 2 * edge, bh + 2 * edge);
        GLES20.glClearColor(1f, 1f, 1f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glViewport(x, y, bw, bh);
        quad(frontTex, tex[1]);
    }

    private void quad(SurfaceTexture st, int id) {
        st.getTransformMatrix(matrix);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id);
        GLES20.glUniformMatrix4fv(uMat, 1, false, matrix, 0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pos);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, uv);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }

    private static FloatBuffer floats(float... a) {
        FloatBuffer f = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        f.put(a).position(0);
        return f;
    }

    /** Front camera id that can run together with the given back camera, or null. */
    static String partner(CameraManager cm, String backId) {
        if (android.os.Build.VERSION.SDK_INT < 30) return null;
        try {
            Integer b = cm.getCameraCharacteristics(backId).get(CameraCharacteristics.LENS_FACING);
            if (b == null || b != CameraCharacteristics.LENS_FACING_BACK) return null;
            for (java.util.Set<String> set : cm.getConcurrentCameraIds()) {
                if (!set.contains(backId)) continue;
                for (String id : set) {
                    Integer f = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                    if (f != null && f == CameraCharacteristics.LENS_FACING_FRONT) return id;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }
}
