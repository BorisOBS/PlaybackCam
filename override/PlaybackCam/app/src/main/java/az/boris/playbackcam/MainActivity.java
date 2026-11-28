package az.boris.playbackcam;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 1, REQ_PROJECTION = 2;

    private TextureView texture;
    private Button recBtn, micBtn, camBtn;
    private final List<String> camIds = new ArrayList<>();
    private int camIndex = -1;
    private CameraCharacteristics camChars;
    private final List<String> camLabels = new ArrayList<>();
    private float zoom = 1f;
    private Range<Float> zoomRange;
    private LinearLayout zoomBar;
    private List<Surface> curTargets;
    private boolean pendingRecord = false;
    private volatile boolean recordWhenReady = false;
    private TextView status;

    private HandlerThread camThread;
    private Handler camHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private Surface previewSurface;
    private Size videoSize = new Size(1920, 1080);
    private int sensorOrientation = 90;

    private Recorder recorder;
    private boolean recording = false;
    private boolean withMic = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        texture = new TextureView(this);
        root.addView(texture, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0x88000000);
        status.setPadding(dp(12), dp(8), dp(12), dp(8));
        status.setText("Запусти музыку в плеере и жми REC");
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        sp.topMargin = dp(36);
        root.addView(status, sp);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        micBtn = new Button(this);
        micBtn.setText("Микрофон: ВЫКЛ");
        micBtn.setOnClickListener(v -> {
            if (recording) return;
            withMic = !withMic;
            micBtn.setText(withMic ? "Микрофон: ВКЛ" : "Микрофон: ВЫКЛ");
        });
        recBtn = new Button(this);
        recBtn.setText("● REC");
        recBtn.setTextColor(Color.RED);
        recBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        recBtn.setOnClickListener(v -> { if (recording) stopRecording(); else startRecording(); });
        camBtn = new Button(this);
        camBtn.setText("Камера");
        camBtn.setOnClickListener(v -> {
            if (recording || camIds.isEmpty()) return;
            new AlertDialog.Builder(this)
                    .setTitle("Камера")
                    .setSingleChoiceItems(camLabels.toArray(new String[0]), camIndex, (d, which) -> {
                        d.dismiss();
                        if (which == camIndex) return;
                        camIndex = which;
                        zoom = 1f;
                        closeCamera();
                        openCamera();
                    })
                    .show();
        });
        bar.addView(camBtn);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-2, -2);
        mp.leftMargin = dp(8);
        bar.addView(micBtn, mp);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-2, -2);
        rp.leftMargin = dp(8);
        bar.addView(recBtn, rp);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        bp.bottomMargin = dp(56);
        root.addView(bar, bp);

        zoomBar = new LinearLayout(this);
        zoomBar.setOrientation(LinearLayout.HORIZONTAL);
        zoomBar.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams zp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        zp.bottomMargin = dp(120);
        root.addView(zoomBar, zp);

        setContentView(root);

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { openCamera(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                st.setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });

        List<String> perms = new ArrayList<>(Arrays.asList(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO));
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(perms.toArray(new String[0]), REQ_PERMS);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private boolean hasPerms() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (hasPerms()) {
            openCamera();
            if (CaptureService.projection == null) requestProjection(false);
        } else status.setText("Нужны разрешения на камеру и запись звука");
    }

    @Override
    protected void onResume() {
        super.onResume();
        camThread = new HandlerThread("cam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());
        if (texture.isAvailable()) openCamera();
    }

    @Override
    protected void onPause() {
        if (recording) stopRecording();
        closeCamera();
        camThread.quitSafely();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (isFinishing()) stopService(new Intent(this, CaptureService.class));
        super.onDestroy();
    }

    // ---------------- camera
    @SuppressLint("MissingPermission")
    private void openCamera() {
        if (camera != null || camHandler == null || !texture.isAvailable() || !hasPerms()) return;
        CameraManager cm = getSystemService(CameraManager.class);
        try {
            if (camIds.isEmpty()) {
                List<String> back = new ArrayList<>(), other = new ArrayList<>();
                for (String c : cm.getCameraIdList()) {
                    Integer f = cm.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING);
                    if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) back.add(c); else other.add(c);
                }
                camIds.addAll(back);
                camIds.addAll(other);
                for (int i = 0; i < camIds.size(); i++) {
                    CameraCharacteristics c = cm.getCameraCharacteristics(camIds.get(i));
                    Integer f = c.get(CameraCharacteristics.LENS_FACING);
                    boolean fr = f != null && f == CameraCharacteristics.LENS_FACING_FRONT;
                    double e = equivFocal(c);
                    Range<Float> zr = zoomRangeOf(c);
                    String l = "Камера " + camIds.get(i) + (fr ? " — фронтальная" : " — задняя")
                            + (e > 0 ? ", " + Math.round(e) + " мм" : "");
                    if (zr != null && (zr.getLower() < 0.99f || zr.getUpper() > 1.01f))
                        l += ", зум " + fmt(zr.getLower()) + "–" + fmt(zr.getUpper()) + "x";
                    camLabels.add(l);
                }
                // default: back camera with widest zoom range (logical multi-camera),
                // otherwise the one closest to ~26 mm equivalent (main lens)
                double best = Double.MAX_VALUE;
                for (int i = 0; i < back.size(); i++) {
                    CameraCharacteristics c = cm.getCameraCharacteristics(back.get(i));
                    double eq = equivFocal(c);
                    Range<Float> zr = zoomRangeOf(c);
                    double d = eq > 0 ? Math.abs(eq - 26) : 1000 + i;
                    if (zr != null && zr.getLower() < 0.99f) d -= 100; // can reach ultrawide via zoom
                    if (d < best) { best = d; camIndex = i; }
                }
                if (camIndex < 0) camIndex = 0;
            }
            String id = camIds.get(camIndex);
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            camChars = ch;
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            boolean front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            double eq = equivFocal(ch);
            camBtn.setText("Кам " + id + (front ? " фр" : "") + (eq > 0 ? " " + Math.round(eq) + "мм" : "") + " ▾");
            zoomRange = zoomRangeOf(ch);
            buildZoomBar();
            if (!recording) status.setText(stabInfo() + (CaptureService.projection != null ? ". Жми REC" : ""));
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = so != null ? so : 90;
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) videoSize = chooseSize(map.getOutputSizes(MediaCodec.class));

            // fit preview (portrait) to screen width
            int sw = getResources().getDisplayMetrics().widthPixels;
            int sh = sw * videoSize.getWidth() / videoSize.getHeight();
            texture.setLayoutParams(new FrameLayout.LayoutParams(sw, sh, Gravity.CENTER));

            SurfaceTexture st = texture.getSurfaceTexture();
            st.setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
            if (previewSurface == null) previewSurface = new Surface(st);

            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    camera = d;
                    createSession(Collections.singletonList(previewSurface), null);
                }
                @Override public void onDisconnected(CameraDevice d) { d.close(); camera = null; }
                @Override public void onError(CameraDevice d, int e) {
                    d.close(); camera = null;
                    runOnUiThread(() -> status.setText("Ошибка камеры: " + e));
                }
            }, camHandler);
        } catch (CameraAccessException | RuntimeException e) {
            status.setText("Камера недоступна: " + e.getMessage());
        }
    }

    private static Range<Float> zoomRangeOf(CameraCharacteristics ch) {
        if (Build.VERSION.SDK_INT < 30) return null;
        return ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
    }

    private static String fmt(float v) {
        return Math.abs(v - Math.round(v)) < 0.05f ? String.valueOf(Math.round(v)) : String.format(java.util.Locale.US, "%.1f", v);
    }

    private void buildZoomBar() {
        zoomBar.removeAllViews();
        if (zoomRange == null) return;
        float lo = zoomRange.getLower(), hi = zoomRange.getUpper();
        List<Float> steps = new ArrayList<>();
        if (lo < 0.99f) steps.add(lo);
        for (float z : new float[]{1f, 2f, 3f, 5f, 10f}) if (z >= lo && z <= hi) steps.add(z);
        if (steps.size() < 2) return;
        for (float z : steps) {
            Button b = new Button(this);
            b.setText(fmt(z) + "x");
            b.setTextColor(Math.abs(z - zoom) < 0.01f ? Color.YELLOW : Color.WHITE);
            b.setBackgroundColor(0x66000000);
            b.setOnClickListener(v -> { zoom = z; buildZoomBar(); applyRequest(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = dp(4);
            zoomBar.addView(b, lp);
        }
    }

    /** Re-issues the repeating request (e.g. after a zoom change). */
    private void applyRequest() {
        if (camera == null || session == null || curTargets == null) return;
        try {
            session.setRepeatingRequest(buildRequest(curTargets), null, camHandler);
        } catch (CameraAccessException | RuntimeException e) {
            status.setText("Зум: " + e.getMessage());
        }
    }

    private CaptureRequest buildRequest(List<Surface> targets) throws CameraAccessException {
        CaptureRequest.Builder rb = camera.createCaptureRequest(
                targets.size() > 1 ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        for (Surface t : targets) rb.addTarget(t);
        rb.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        int[] dm = camChars != null ? camChars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) : null;
        if (dm != null) for (int m : dm) if (m == CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
            rb.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY);
        // stabilization: OIS if the lens has it, plus EIS (preview stabilization on Android 13+ when supported)
        int[] ois = camChars != null ? camChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) : null;
        if (contains(ois, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON))
            rb.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        int[] vs = camChars != null ? camChars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) : null;
        if (Build.VERSION.SDK_INT >= 33 && contains(vs, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION))
            rb.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION);
        else if (contains(vs, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON))
            rb.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        if (Build.VERSION.SDK_INT >= 30 && zoomRange != null)
            rb.set(CaptureRequest.CONTROL_ZOOM_RATIO, Math.max(zoomRange.getLower(), Math.min(zoomRange.getUpper(), zoom)));
        return rb.build();
    }

    private static boolean contains(int[] a, int v) {
        if (a == null) return false;
        for (int x : a) if (x == v) return true;
        return false;
    }

    private String stabInfo() {
        if (camChars == null) return "";
        int[] ois = camChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        int[] vs = camChars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        String o = contains(ois, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) ? "OIS" : "без OIS";
        String e = Build.VERSION.SDK_INT >= 33 && contains(vs, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                ? "EIS+" : contains(vs, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) ? "EIS" : "без EIS";
        return "Стабилизация: " + o + ", " + e;
    }

    /** 35mm-equivalent focal length, or -1 if unknown. */
    private static double equivFocal(CameraCharacteristics ch) {
        float[] fl = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF ps = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (fl == null || fl.length == 0 || ps == null) return -1;
        double diag = Math.hypot(ps.getWidth(), ps.getHeight());
        return diag > 0 ? fl[0] * 43.27 / diag : -1;
    }

    private static Size chooseSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(1280, 720);
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() == 1920 && s.getHeight() == 1080) return s;
            if (s.getWidth() * 9 == s.getHeight() * 16 && s.getWidth() <= 1920
                    && (best == null || s.getWidth() > best.getWidth())) best = s;
        }
        return best != null ? best : new Size(1280, 720);
    }

    private void createSession(List<Surface> targets, Runnable onStarted) {
        if (camera == null) return;
        SurfaceTexture tex = texture.getSurfaceTexture();
        if (tex != null) tex.setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
        curTargets = targets;
        try {
            camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (camera == null) return;
                    session = s;
                    try {
                        s.setRepeatingRequest(buildRequest(targets), null, camHandler);
                        if (onStarted != null) onStarted.run();
                        if (targets.size() == 1 && recordWhenReady) {
                            recordWhenReady = false;
                            runOnUiThread(() -> startRecording());
                        }
                    } catch (CameraAccessException | RuntimeException e) {
                        runOnUiThread(() -> status.setText("Ошибка сессии: " + e.getMessage()));
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    runOnUiThread(() -> status.setText("Камера: не удалось настроить сессию"));
                }
            }, camHandler);
        } catch (CameraAccessException | RuntimeException e) {
            status.setText("Ошибка камеры: " + e.getMessage());
        }
    }

    private void closeCamera() {
        if (session != null) { try { session.close(); } catch (Exception ignored) { } session = null; }
        if (camera != null) { camera.close(); camera = null; }
    }

    // ---------------- recording
    private void startRecording() {
        if (camera == null) { status.setText("Камера не готова"); return; }
        if (CaptureService.projection == null) {
            requestProjection(true);
            return;
        }
        try {
            recorder = new Recorder(this, CaptureService.projection, videoSize.getWidth(), videoSize.getHeight(),
                    sensorOrientation, withMic, (ok, msg) -> {
                        status.setText(msg);
                        recBtn.setEnabled(true);
                    });
        } catch (Exception e) {
            status.setText("Не удалось начать запись: " + e.getMessage());
            recorder = null;
            return;
        }
        recording = true;
        recBtn.setText("■ STOP");
        micBtn.setEnabled(false);
        camBtn.setEnabled(false);
        status.setText("Идёт запись… (звук плеера" + (withMic ? " + микрофон)" : ")"));
        final Recorder r = recorder;
        createSession(Arrays.asList(previewSurface, r.inputSurface), r::start);
    }

    private void stopRecording() {
        recording = false;
        recBtn.setText("● REC");
        recBtn.setEnabled(false);
        micBtn.setEnabled(true);
        camBtn.setEnabled(true);
        status.setText("Сохранение…");
        if (session != null) {
            try { session.stopRepeating(); } catch (Exception ignored) { }
        }
        if (recorder != null) { recorder.stop(); recorder = null; }
        if (camera != null) createSession(Collections.singletonList(previewSurface), null);
        else recBtn.setEnabled(true);
    }

    /** Asks once for audio capture; on Android 14+ forces "entire screen" so no app gets launched. */
    private void requestProjection(boolean thenRecord) {
        pendingRecord = thenRecord;
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent i = Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent();
        startActivityForResult(i, REQ_PROJECTION);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PROJECTION) return;
        if (res != RESULT_OK || data == null) {
            status.setText("Без разрешения на захват звук плеера записать нельзя");
            return;
        }
        CaptureService.onReady = () -> {
            if (CaptureService.projection == null) status.setText("Не удалось получить захват звука");
            else if (pendingRecord) {
                if (session != null && camera != null && curTargets != null && curTargets.size() == 1) startRecording();
                else recordWhenReady = true; // start once the camera preview is back
            }
            else status.setText("Захват звука готов. Включи музыку и жми REC");
            pendingRecord = false;
        };
        Intent i = new Intent(this, CaptureService.class)
                .putExtra(CaptureService.EXTRA_CODE, res)
                .putExtra(CaptureService.EXTRA_DATA, data);
        startForegroundService(i);
    }
}
