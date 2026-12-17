package az.boris.playbackcam;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.graphics.Rect;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.media.MediaCodec;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.graphics.Typeface;
import android.view.WindowInsets;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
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
    private Ui.RecButton recBtn;
    private Button micBtn, camBtn;
    private Ui.LevelMeter meterL, meterR;
    private Ui.GridOverlay grid;
    private boolean gridOn = false;
    private TextView timecode, recDot, stabText;
    private long recStart;
    private final Handler ui = new Handler(Looper.getMainLooper());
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
    private boolean afFast = false;
    private boolean launchingProjection = false;
    /** System "close dialogs" broadcast: reason=homekey for Home, recentapps for Recents. */
    private final BroadcastReceiver homeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if ("homekey".equals(i.getStringExtra("reason")) && !launchingProjection) closeApp();
        }
    };
    private MeteringRectangle[] afRegions = null;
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
    /** Mic levels: OFF, LOW (-12 dB), MID (-6 dB), HIGH (0 dB). */
    private static final String[] MIC_NAMES = {"OFF", "LOW", "MID", "HIGH"};
    private static final float[] MIC_GAINS = {0f, 0.25f, 0.5f, 1f};
    private int micLevel = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars());
                top = i.top; bottom = i.bottom;
            } else { top = in.getSystemWindowInsetTop(); bottom = in.getSystemWindowInsetBottom(); }
            v.setPadding(0, top, 0, bottom);
            return in;
        });

        texture = new TextureView(this);
        root.addView(texture, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        grid = new Ui.GridOverlay(this);
        grid.setVisibility(View.GONE);
        root.addView(grid, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        // ---- top panel: REC + timecode, L/R meters, status
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setBackgroundColor(Ui.PANEL);
        top.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout tc = new LinearLayout(this);
        tc.setGravity(Gravity.CENTER_VERTICAL);
        recDot = new TextView(this);
        recDot.setText("●");
        recDot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        recDot.setTextColor(0xFF3A3D44);
        tc.addView(recDot);
        TextView recLbl = new TextView(this);
        recLbl.setText(" REC  ");
        recLbl.setTextColor(Ui.DIM);
        recLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        recLbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tc.addView(recLbl);
        timecode = new TextView(this);
        timecode.setText("00:00:00:00");
        timecode.setTextColor(Ui.TEXT);
        timecode.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        timecode.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tc.addView(timecode, new LinearLayout.LayoutParams(0, -2, 1));
        stabText = new TextView(this);
        stabText.setTextColor(Ui.DIM);
        stabText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        stabText.setTypeface(Typeface.MONOSPACE);
        tc.addView(stabText);
        top.addView(tc);
        meterL = new Ui.LevelMeter(this, "L");
        meterR = new Ui.LevelMeter(this, "R");
        top.addView(meterL, new LinearLayout.LayoutParams(-1, dp(12)));
        top.addView(meterR, new LinearLayout.LayoutParams(-1, dp(12)));
        status = new TextView(this);
        status.setTextColor(Ui.DIM);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setText("Запусти музыку в плеере и жми REC");
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(-1, -2);
        stp.topMargin = dp(4);
        top.addView(status, stp);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // ---- bottom panel: AF / GRID / zoom pills, then MIC  (REC)  CAM
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(Ui.PANEL);
        bottom.setPadding(dp(12), dp(10), dp(12), dp(14));
        zoomBar = new LinearLayout(this);
        zoomBar.setOrientation(LinearLayout.HORIZONTAL);
        zoomBar.setGravity(Gravity.CENTER);
        bottom.addView(zoomBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        micBtn = Ui.pill(this, "MIC  OFF");
        micBtn.setOnClickListener(v -> {
            if (recording) return;
            micLevel = (micLevel + 1) % MIC_NAMES.length;
            micBtn.setText("MIC  " + MIC_NAMES[micLevel]);
            Ui.style(micBtn, micLevel > 0);
            status.setText(micLevel == 0 ? "Микрофон выключен"
                    : "Микрофон: " + MIC_NAMES[micLevel] + " (голосовой фильтр включён)");
        });
        recBtn = new Ui.RecButton(this);
        recBtn.setOnClickListener(v -> { if (recording) stopRecording(); else startRecording(); });
        camBtn = Ui.pill(this, "CAM");
        camBtn.setOnClickListener(v -> {
            if (recording || camIds.isEmpty()) return;
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Камера")
                    .setSingleChoiceItems(camLabels.toArray(new String[0]), camIndex, (d, which) -> {
                        d.dismiss();
                        if (which == camIndex) return;
                        camIndex = which;
                        zoom = 1f;
                        afRegions = null;
                        closeCamera();
                        openCamera();
                    })
                    .show();
        });
        LinearLayout leftBox = new LinearLayout(this), rightBox = new LinearLayout(this);
        leftBox.setGravity(Gravity.CENTER);
        rightBox.setGravity(Gravity.CENTER);
        leftBox.addView(micBtn);
        rightBox.addView(camBtn);
        bar.addView(leftBox, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(recBtn, new LinearLayout.LayoutParams(dp(76), dp(76)));
        bar.addView(rightBox, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, -2);
        barLp.topMargin = dp(10);
        bottom.addView(bar, barLp);
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        setContentView(root);

        GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) { focusAt(e.getX(), e.getY()); return true; }
            @Override public boolean onDoubleTap(MotionEvent e) {
                afRegions = null;
                applyRequest();
                status.setText("Фокус: весь кадр");
                return true;
            }
        });
        texture.setOnTouchListener((v, ev) -> gd.onTouchEvent(ev));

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

        IntentFilter f = new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(homeReceiver, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(homeReceiver, f);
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
    public void onBackPressed() { closeApp(); }

    /** Saves any recording, stops audio capture and removes the app from Recents. */
    private void closeApp() {
        if (recording) stopRecording();
        stopService(new Intent(this, CaptureService.class));
        finishAndRemoveTask();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(homeReceiver); } catch (Exception ignored) { }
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
            camBtn.setText("CAM " + id + (front ? " FR" : "") + (eq > 0 ? " · " + Math.round(eq) + "mm" : "") + " ▾");
            zoomRange = zoomRangeOf(ch);
            buildZoomBar();
            stabText.setText(stabInfo());
            if (!recording && CaptureService.projection != null) status.setText("Готово. Включи музыку и жми REC");
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = so != null ? so : 90;
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) videoSize = chooseSize(map.getOutputSizes(MediaCodec.class));

            // fit preview (portrait) to screen width
            int sw = getResources().getDisplayMetrics().widthPixels;
            int sh = sw * videoSize.getWidth() / videoSize.getHeight();
            texture.setLayoutParams(new FrameLayout.LayoutParams(sw, sh, Gravity.CENTER));
            grid.setLayoutParams(new FrameLayout.LayoutParams(sw, sh, Gravity.CENTER));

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

    private void addPill(Button b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        zoomBar.addView(b, lp);
    }

    private void buildZoomBar() {
        zoomBar.removeAllViews();
        Button af = Ui.pill(this, afFast ? "AF·F" : "AF·S");
        Ui.style(af, afFast);
        af.setOnClickListener(v -> {
            afFast = !afFast;
            afRegions = null;
            buildZoomBar();
            applyRequest();
            status.setText(afFast ? "Автофокус: быстрый" : "Автофокус: плавный (для видео)");
        });
        addPill(af);
        Button g = Ui.pill(this, "#");
        Ui.style(g, gridOn);
        g.setOnClickListener(v -> {
            gridOn = !gridOn;
            grid.setVisibility(gridOn ? View.VISIBLE : View.GONE);
            buildZoomBar();
        });
        addPill(g);
        if (zoomRange == null) return;
        float lo = zoomRange.getLower(), hi = zoomRange.getUpper();
        List<Float> steps = new ArrayList<>();
        if (lo < 0.99f) steps.add(lo);
        for (float z : new float[]{1f, 2f, 3f, 5f, 10f}) if (z >= lo && z <= hi) steps.add(z);
        if (steps.size() < 2) return;
        for (float z : steps) {
            boolean on = Math.abs(z - zoom) < 0.01f;
            Button b = Ui.pill(this, fmt(z) + (on ? "×" : ""));
            Ui.style(b, on);
            b.setOnClickListener(v -> { zoom = z; buildZoomBar(); applyRequest(); });
            addPill(b);
        }
    }

    /** Tap-to-focus: maps a point on the portrait preview to sensor coordinates and triggers AF there. */
    private void focusAt(float x, float y) {
        if (camera == null || session == null || camChars == null || curTargets == null) return;
        Integer maxAf = camChars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Rect act = camChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (maxAf == null || maxAf < 1 || act == null) { status.setText("Фокус по тапу не поддерживается"); return; }
        float vw = texture.getWidth(), vh = texture.getHeight();
        if (vw <= 0 || vh <= 0) return;
        float u = y / vh, w = x / vw;        // u: along sensor long side, w: across
        float sx, sy;
        if (sensorOrientation == 270) { sx = 1f - u; sy = w; } else { sx = u; sy = 1f - w; }
        int W = act.width(), H = act.height();
        float visH = Math.min(H, W * (float) videoSize.getHeight() / videoSize.getWidth()); // 16:9 crop of the sensor
        int cx = act.left + Math.round(sx * W);
        int cy = act.top + Math.round((H - visH) / 2f + sy * visH);
        int half = Math.max(50, W / 20);
        int l = Math.max(act.left, cx - half), t = Math.max(act.top, cy - half);
        int r = Math.min(act.right - 1, cx + half), b = Math.min(act.bottom - 1, cy + half);
        afRegions = new MeteringRectangle[]{new MeteringRectangle(l, t, r - l, b - t, MeteringRectangle.METERING_WEIGHT_MAX - 1)};
        // no AF trigger/cancel: continuous AF just moves to the new region smoothly
        applyRequest();
        status.setText("Фокус по точке (двойной тап — весь кадр)");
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
        int[] afModes = camChars != null ? camChars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) : null;
        if (afFast && contains(afModes, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            rb.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        } else if (contains(afModes, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            rb.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
        if (afRegions != null) {
            rb.set(CaptureRequest.CONTROL_AF_REGIONS, afRegions);
            Integer maxAe = camChars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            if (maxAe != null && maxAe > 0) rb.set(CaptureRequest.CONTROL_AE_REGIONS, afRegions);
        }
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
                    sensorOrientation, MIC_GAINS[micLevel], (ok, msg) -> {
                        status.setText(msg);
                        recBtn.setEnabled(true);
                    });
        } catch (Exception e) {
            status.setText("Не удалось начать запись: " + e.getMessage());
            recorder = null;
            return;
        }
        recording = true;
        recBtn.setRecording(true);
        recStart = SystemClock.elapsedRealtime();
        ui.removeCallbacks(ticker);
        ui.post(ticker);
        micBtn.setEnabled(false);
        camBtn.setEnabled(false);
        status.setText("Запись: звук плеера" + (micLevel > 0 ? " + микрофон " + MIC_NAMES[micLevel] : ""));
        final Recorder r = recorder;
        createSession(Arrays.asList(previewSurface, r.inputSurface), r::start);
    }

    private void stopRecording() {
        recording = false;
        recBtn.setRecording(false);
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

    /** Updates timecode, blinking REC dot and L/R meters ~30 times a second while recording. */
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            Recorder r = recorder;
            if (recording) {
                long ms = SystemClock.elapsedRealtime() - recStart;
                long s = ms / 1000;
                timecode.setText(String.format(java.util.Locale.US, "%02d:%02d:%02d:%02d",
                        s / 3600, (s / 60) % 60, s % 60, (ms % 1000) * 30 / 1000));
                timecode.setTextColor(Ui.RED);
                recDot.setTextColor((ms / 500) % 2 == 0 ? Ui.RED : 0xFF3A3D44);
            } else {
                timecode.setTextColor(Ui.TEXT);
                recDot.setTextColor(0xFF3A3D44);
            }
            meterL.push(r != null ? r.levelL : 0);
            meterR.push(r != null ? r.levelR : 0);
            if (recording || r != null) ui.postDelayed(this, 33);
            else { meterL.push(0); meterR.push(0); }
        }
    };

    /** Asks once for audio capture; on Android 14+ forces "entire screen" so no app gets launched. */
    private void requestProjection(boolean thenRecord) {
        pendingRecord = thenRecord;
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent i = Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent();
        launchingProjection = true;
        startActivityForResult(i, REQ_PROJECTION);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PROJECTION) return;
        launchingProjection = false;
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
