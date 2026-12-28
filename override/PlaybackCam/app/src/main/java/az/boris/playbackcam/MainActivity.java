package az.boris.playbackcam;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.AudioManager;
import android.media.MediaCodec;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 1, REQ_PROJECTION = 2, REQ_TRACK = 3;
    private static final int SRC_PHONE = 0, SRC_FILE = 1, SRC_MIC = 2;
    /** In the background the app closes itself after this long (longer while the user is in the gallery from here). */
    private static final long AUTO_CLOSE_MS = 60_000, AUTO_CLOSE_GALLERY_MS = 10 * 60_000;
    /** Mic levels: OFF, LOW, MID, HIGH = target speech level (dBFS RMS) for the auto-leveler. */
    private static final String[] MIC_NAMES = {"OFF", "LOW", "MID", "HIGH"};
    private static final float[] MIC_DB = {Float.NaN, -24f, -17f, -10f};
    /** Time-lapse factors; music always stays at normal speed. */
    private static final int[] SPEEDS = {1, 2, 4, 8, 15, 30};

    private TextureView texture;
    private Ui.RecButton recBtn;
    private Ui.ThumbButton galleryBtn;
    private Button micBtn, camBtn, srcBtn, speedBtn;
    private Ui.LevelMeter meterL, meterR, meterMic;
    private Ui.GridOverlay grid;
    private boolean gridOn = false;
    private TextView timecode, recDot, stabText, status;
    private long recStart, statusTick;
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
    private MeteringRectangle[] afRegions = null;

    // lifecycle / flow
    private volatile boolean started = false, opening = false;
    private boolean silenceShown, firstStart = true, launchingProjection = false, projectionDenied = false;
    private boolean pickingTrack = false, inGallery = false, closeArmed = false;

    private HandlerThread camThread;
    private Handler camHandler;
    private volatile CameraDevice camera;
    private CameraCaptureSession session;
    private Surface previewSurface;
    private boolean selfie = false;          // back + front camera in one picture
    private volatile Dual dual;
    private Size videoSize = new Size(1920, 1080);
    private int sensorOrientation = 90;

    private Recorder recorder;
    private boolean recording = false;
    private int micLevel = 0;
    private int speedIdx = 0, recSpeed = 1;

    // music source: the phone's player (capture) or our own track (built-in player)
    private SharedPreferences prefs;
    private int srcMode = SRC_PHONE;
    private Uri trackUri;
    private String trackName = "";
    private Uri lastVideo;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("pc", MODE_PRIVATE);
        micLevel = Math.max(0, Math.min(MIC_NAMES.length - 1, prefs.getInt("mic", 0)));
        speedIdx = Math.max(0, Math.min(SPEEDS.length - 1, prefs.getInt("speed", 0)));
        String saved = prefs.getString("track", null);
        if (saved != null) {
            trackUri = Uri.parse(saved);
            trackName = prefs.getString("trackName", "трек");
        }
        srcMode = prefs.getInt("src", SRC_PHONE);
        if (srcMode == SRC_FILE && trackUri == null) srcMode = SRC_PHONE;

        camThread = new HandlerThread("cam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());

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

        // ---- top panel: REC + timecode, L / R / MIC meters, status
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
        timecode.setSingleLine(true);
        tc.addView(timecode, new LinearLayout.LayoutParams(-2, -2));
        stabText = new TextView(this);
        stabText.setTextColor(Ui.DIM);
        stabText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        stabText.setTypeface(Typeface.MONOSPACE);
        stabText.setSingleLine(true);
        stabText.setEllipsize(TextUtils.TruncateAt.END);
        stabText.setGravity(Gravity.END);
        tc.addView(stabText, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(tc);
        meterL = new Ui.LevelMeter(this, "L");
        meterR = new Ui.LevelMeter(this, "R");
        meterMic = new Ui.LevelMeter(this, "MIC");
        top.addView(meterL, new LinearLayout.LayoutParams(-1, dp(12)));
        top.addView(meterR, new LinearLayout.LayoutParams(-1, dp(12)));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, dp(12));
        mlp.topMargin = dp(3);
        top.addView(meterMic, mlp);
        status = new TextView(this);
        status.setTextColor(Ui.DIM);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(-1, -2);
        stp.topMargin = dp(4);
        top.addView(status, stp);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // ---- bottom panel: AF / GRID / zoom pills; music source + MIC; gallery (REC) CAM
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(Ui.PANEL);
        bottom.setPadding(dp(12), dp(10), dp(12), dp(14));
        zoomBar = new LinearLayout(this);
        zoomBar.setOrientation(LinearLayout.HORIZONTAL);
        zoomBar.setGravity(Gravity.CENTER);
        bottom.addView(zoomBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout audioRow = new LinearLayout(this);
        audioRow.setOrientation(LinearLayout.HORIZONTAL);
        audioRow.setGravity(Gravity.CENTER_VERTICAL);
        srcBtn = Ui.pill(this, "");
        srcBtn.setSingleLine(true);
        srcBtn.setEllipsize(TextUtils.TruncateAt.END);
        srcBtn.setOnClickListener(v -> chooseSource());
        micBtn = Ui.pill(this, "");
        micBtn.setOnClickListener(v -> {
            if (recording) return;
            micLevel = (micLevel + 1) % MIC_NAMES.length;
            prefs.edit().putInt("mic", micLevel).apply();
            updateMicBtn();
            status.setText(micLevel == 0 ? "Микрофон выключен"
                    : "Микрофон " + MIC_NAMES[micLevel] + ": автоуровень голоса, шумодав, гейт");
        });
        speedBtn = Ui.pill(this, "");
        speedBtn.setOnClickListener(v -> {
            if (recording) return;
            speedIdx = (speedIdx + 1) % SPEEDS.length;
            prefs.edit().putInt("speed", speedIdx).apply();
            updateSpeedBtn();
            int k = SPEEDS[speedIdx];
            status.setText(k == 1 ? "Обычная съёмка"
                    : "Ускорение ×" + k + ": минута съёмки = " + mmss(60_000L / k)
                    + " видео. Музыка с нормальной скоростью, микрофон выключен");
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, -2, 1);
        sp.rightMargin = dp(8);
        audioRow.addView(srcBtn, sp);
        LinearLayout.LayoutParams spd = new LinearLayout.LayoutParams(-2, -2);
        spd.rightMargin = dp(8);
        audioRow.addView(speedBtn, spd);
        audioRow.addView(micBtn, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams arp = new LinearLayout.LayoutParams(-1, -2);
        arp.topMargin = dp(8);
        arp.leftMargin = dp(4);
        arp.rightMargin = dp(4);
        bottom.addView(audioRow, arp);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        galleryBtn = new Ui.ThumbButton(this);
        galleryBtn.setOnClickListener(v -> { if (!recording) openLastVideo(); });
        galleryBtn.setOnLongClickListener(v -> { if (!recording) openGalleryApp(); return true; });
        recBtn = new Ui.RecButton(this);
        recBtn.setOnClickListener(v -> { if (recording) stopRecording(true); else startRecording(); });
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
        leftBox.addView(galleryBtn, new LinearLayout.LayoutParams(dp(52), dp(52)));
        rightBox.addView(camBtn);
        bar.addView(leftBox, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(recBtn, new LinearLayout.LayoutParams(dp(76), dp(76)));
        bar.addView(rightBox, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, -2);
        barLp.topMargin = dp(10);
        bottom.addView(bar, barLp);
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        updateSrcBtn();
        updateMicBtn();
        updateSpeedBtn();
        status.setText(srcMode == SRC_FILE ? readyText() : "Запусти музыку в плеере и жми REC");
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
        texture.setOnTouchListener((v, ev) -> dragSelfie(ev) || gd.onTouchEvent(ev));

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { openCamera(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                if (dual != null) st.setDefaultBufferSize(videoSize.getHeight(), videoSize.getWidth());
                else st.setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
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

    private boolean draggingSelfie, torch;
    private float grabX, grabY;              // where inside the selfie window the finger took it

    /** Moves the selfie window with a finger; false = the touch was not on it (tap-to-focus gets it). */
    private boolean dragSelfie(MotionEvent e) {
        Dual two = dual;
        int action = e.getActionMasked();
        if (two == null || texture.getWidth() <= 0 || texture.getHeight() <= 0) {
            draggingSelfie = false;
            return false;
        }
        float x = e.getX() / texture.getWidth(), y = e.getY() / texture.getHeight();
        if (action == MotionEvent.ACTION_DOWN) {
            grabX = x - two.winX;
            grabY = y - two.winY;
            draggingSelfie = grabX >= 0 && grabX <= Dual.WINDOW && grabY >= 0 && grabY <= Dual.WINDOW;
            return draggingSelfie;
        }
        if (!draggingSelfie) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            two.winX = Math.max(0f, Math.min(1f - Dual.WINDOW, x - grabX));
            two.winY = Math.max(0f, Math.min(1f - Dual.WINDOW, y - grabY));
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            draggingSelfie = false;
            prefs.edit().putFloat("selfieX", two.winX).putFloat("selfieY", two.winY).apply();
        }
        return true;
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
            refreshThumb();
            if (srcMode == SRC_PHONE && CaptureService.projection == null && !launchingProjection) requestProjection(false);
            else status.setText(readyText());
        } else status.setText("Нужны разрешения на камеру и запись звука");
    }

    // ---------------- lifecycle: Home / Back only send the app to the background
    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        cancelAutoClose();
        inGallery = false;
        if (texture.isAvailable()) openCamera();
        if (hasPerms()) {
            refreshThumb();
            // back from the background but the system dropped the audio capture (e.g. screen lock): ask again
            if (!firstStart && srcMode == SRC_PHONE && CaptureService.projection == null
                    && !launchingProjection && !pickingTrack && !projectionDenied) requestProjection(false);
        }
        firstStart = false;
        ui.removeCallbacks(idleMeters);
        ui.post(idleMeters);
    }

    @Override
    protected void onStop() {
        started = false;
        if (recording) stopRecording(false);
        ui.removeCallbacks(idleMeters);
        stopMonitor();
        torch = false;                       // never come back with the light already on
        closeCamera();
        if (!isChangingConfigurations() && !isFinishing() && !launchingProjection && !pickingTrack)
            ui.postDelayed(autoClose, inGallery ? AUTO_CLOSE_GALLERY_MS : AUTO_CLOSE_MS);
        super.onStop();
    }

    /**
     * Two-step close. If the process was frozen in the background and only wakes up because the user is
     * coming back, the overdue first step runs first and onStart, queued right behind it, cancels the second.
     */
    private final Runnable closeNow = () -> { if (closeArmed && !started) closeApp(); };
    private final Runnable autoClose = () -> {
        if (started) return;
        closeArmed = true;
        ui.postDelayed(closeNow, 500);
    };

    private void cancelAutoClose() {
        closeArmed = false;
        ui.removeCallbacks(autoClose);
        ui.removeCallbacks(closeNow);
    }

    /** Back works like Home: the app goes to the background and closes itself if not reopened within a minute. */
    @Override
    public void onBackPressed() { moveTaskToBack(true); }

    /** Saves any recording, stops audio capture and removes the app from Recents. */
    private void closeApp() {
        if (recording) stopRecording(false);
        stopService(new Intent(this, CaptureService.class));
        finishAndRemoveTask();
    }

    @Override
    protected void onDestroy() {
        cancelAutoClose();
        ui.removeCallbacks(ticker);
        if (!isChangingConfigurations()) stopService(new Intent(this, CaptureService.class));
        camThread.quitSafely();
        super.onDestroy();
    }

    // ---------------- meters before recording
    private Monitor monitor;
    private String monitorKey = "";
    private long monitorSince, monitorChecked;
    private boolean speakerRoute, idleSilenceShown;

    private void stopMonitor() {
        if (monitor != null) monitor.stop();
        monitor = null;
        monitorKey = "";
    }

    /** Runs while the app is visible: keeps the monitor matched to the settings and feeds the meters. */
    private final Runnable idleMeters = new Runnable() {
        @Override public void run() {
            if (!started) return;
            ui.postDelayed(this, 33);
            // while recording (or still saving) the recorder owns the audio inputs
            if (recording || !recBtn.isEnabled() || !hasPerms()) return;
            long now = SystemClock.elapsedRealtime();
            boolean check = now - monitorChecked >= 1000;
            if (check) {
                monitorChecked = now;
                speakerRoute = Recorder.isSpeakerRoute(getSystemService(AudioManager.class));
            }
            MediaProjection mp = srcMode == SRC_PHONE ? CaptureService.projection : null;
            boolean raw = srcMode == SRC_MIC;
            float micDb = raw || SPEEDS[speedIdx] > 1 ? Float.NaN : MIC_DB[micLevel];
            boolean speaker = !Float.isNaN(micDb) && speakerRoute;
            String key = System.identityHashCode(mp) + " " + micDb + " " + speaker + " " + raw;
            if (!key.equals(monitorKey)) {
                stopMonitor();
                monitor = new Monitor(mp, micDb, speaker, raw);
                monitorKey = key;
                monitorSince = now;
            }
            meterL.push(monitor.levelL);
            meterR.push(monitor.levelR);
            meterMic.push(monitor.levelMic);
            if (check && monitor.hasPlayer()) {
                if (!monitor.heard && now - monitorSince > 3000
                        && getSystemService(AudioManager.class).isMusicActive()) {
                    idleSilenceShown = true;
                    status.setText("НЕТ ЗВУКА! В плеере нажми паузу и снова плей");
                } else if (monitor.heard && idleSilenceShown) {
                    idleSilenceShown = false;
                    status.setText(readyText());
                }
            }
        }
    };

    // ---------------- music source
    private void updateSrcBtn() {
        srcBtn.setText(srcMode == SRC_FILE ? "♪  " + trackName : srcMode == SRC_MIC ? "♪  Микрофон" : "♪  Плеер телефона");
        Ui.style(srcBtn, srcMode != SRC_PHONE);
    }

    private void updateMicBtn() {
        micBtn.setText("MIC  " + MIC_NAMES[micLevel]);
        Ui.style(micBtn, micLevel > 0);
    }

    private void updateSpeedBtn() {
        int k = SPEEDS[speedIdx];
        speedBtn.setText(k == 1 ? "×1" : "⏩ ×" + k);
        Ui.style(speedBtn, k > 1);
    }

    private String readyText() {
        if (srcMode == SRC_FILE) return "Готово. REC — «" + trackName + "» стартует вместе с записью";
        if (srcMode == SRC_MIC) return "Готово. Музыка пишется микрофоном: включи её на динамик и жми REC";
        return "Готово. Включи музыку в плеере и жми REC";
    }

    private void chooseSource() {
        if (recording) return;
        final List<String> items = new ArrayList<>();
        items.add("Плеер телефона (любое приложение, нужно разрешение на захват)");
        items.add("Микрофон: музыка с динамика или по кабелю (если плеер даёт тишину)");
        int checked = srcMode == SRC_PHONE ? 0 : srcMode == SRC_MIC ? 1 : -1;
        if (trackUri != null) {
            items.add("Трек: " + trackName);
            if (srcMode == SRC_FILE) checked = 2;
        }
        items.add("Выбрать трек из памяти…");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Источник музыки")
                .setSingleChoiceItems(items.toArray(new String[0]), checked, (d, which) -> {
                    d.dismiss();
                    if (which == items.size() - 1) pickTrack();
                    else setSource(which == 0 ? SRC_PHONE : which == 1 ? SRC_MIC : SRC_FILE);
                })
                .show();
    }

    private void pickTrack() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/*");
        try {
            pickingTrack = true;
            startActivityForResult(i, REQ_TRACK);
        } catch (Exception e) {
            pickingTrack = false;
            status.setText("Не удалось открыть выбор файла");
        }
    }

    private void setSource(int mode) {
        srcMode = mode;
        prefs.edit().putInt("src", mode).apply();
        updateSrcBtn();
        if (mode != SRC_PHONE) {
            stopService(new Intent(this, CaptureService.class));   // only the phone player needs capture permission
            status.setText(readyText());
        } else {
            projectionDenied = false;
            if (CaptureService.projection == null) requestProjection(false);
            else status.setText(readyText());
        }
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) {
                    int dot = n.lastIndexOf('.');
                    return dot > 0 ? n.substring(0, dot) : n;
                }
            }
        } catch (Exception ignored) { }
        return "трек";
    }

    // ---------------- gallery
    private void openLastVideo() {
        if (lastVideo == null) { openGalleryApp(); return; }
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(lastVideo, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            inGallery = true;
            startActivity(i);
        } catch (Exception e) {
            openGalleryApp();
        }
    }

    private void openGalleryApp() {
        try {
            inGallery = true;
            startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY));
        } catch (Exception e) {
            inGallery = false;
            status.setText("Галерея не найдена");
        }
    }

    /** Finds our newest clip and puts its thumbnail on the gallery button. */
    private void refreshThumb() {
        new Thread(() -> {
            Uri u = queryLastVideo();
            Bitmap bm = null;
            if (u != null) {
                try { bm = getContentResolver().loadThumbnail(u, new Size(256, 256), null); } catch (Exception ignored) { }
            }
            final Uri fu = u;
            final Bitmap fb = bm;
            ui.post(() -> {
                lastVideo = fu;
                galleryBtn.setImage(fb);
            });
        }, "thumb").start();
    }

    private Uri queryLastVideo() {
        Uri coll = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        String sel = MediaStore.Video.Media.RELATIVE_PATH + " LIKE ?";
        String[] args = {Environment.DIRECTORY_MOVIES + "/PlaybackCam%"};
        try (Cursor c = getContentResolver().query(coll, new String[]{MediaStore.Video.Media._ID}, sel, args,
                MediaStore.Video.Media.DATE_ADDED + " DESC, " + MediaStore.Video.Media._ID + " DESC")) {
            if (c != null && c.moveToFirst()) return ContentUris.withAppendedId(coll, c.getLong(0));
        } catch (Exception ignored) { }
        return null;
    }

    // ---------------- camera
    @SuppressLint("MissingPermission")
    private void openCamera() {
        if (camera != null || opening || !started || camHandler == null || !texture.isAvailable() || !hasPerms()) return;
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
            if (!recording && (srcMode != SRC_PHONE || CaptureService.projection != null)) status.setText(readyText());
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

            final String frontId = selfie ? Dual.partner(cm, id) : null;
            if (selfie && frontId == null) {
                selfie = false;
                buildZoomBar();
                status.setText("Эта камера не работает вместе с селфи");
            }
            if (frontId != null) startDual(cm, st);

            opening = true;
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    opening = false;
                    if (!started || camera != null) { d.close(); return; }   // app went to the background meanwhile
                    camera = d;
                    final Dual two = dual;
                    if (two == null) { createSession(Collections.singletonList(previewSurface), null); return; }
                    // both cameras are opened first, then both sessions are configured
                    try {
                        two.openFront(cm, frontId, pickFpsRange(), camHandler,
                                () -> createSession(Collections.singletonList(two.backSurface), null),
                                () -> runOnUiThread(() -> selfieFailed(two)));
                    } catch (Exception e) {
                        runOnUiThread(() -> selfieFailed(two));
                    }
                }
                @Override public void onDisconnected(CameraDevice d) {
                    opening = false;
                    d.close();
                    if (camera == d) camera = null;
                }
                @Override public void onError(CameraDevice d, int e) {
                    opening = false;
                    d.close();
                    if (camera == d) camera = null;
                    runOnUiThread(() -> status.setText("Ошибка камеры: " + e));
                }
            }, camHandler);
        } catch (CameraAccessException | RuntimeException e) {
            opening = false;
            status.setText("Камера недоступна: " + e.getMessage());
        }
    }

    private void startDual(CameraManager cm, SurfaceTexture st) {
        if (dual != null) { dual.release(); dual = null; }
        Size front = new Size(1280, 720);
        try {
            String id = Dual.partner(cm, camIds.get(camIndex));
            StreamConfigurationMap map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
                if (!Arrays.asList(sizes).contains(front)) front = chooseSize(sizes);
            }
            st.setDefaultBufferSize(videoSize.getHeight(), videoSize.getWidth());
            dual = new Dual(previewSurface, videoSize.getHeight(), videoSize.getWidth(),
                    videoSize.getWidth(), videoSize.getHeight(), front.getWidth(), front.getHeight());
            dual.winX = prefs.getFloat("selfieX", dual.winX);
            dual.winY = prefs.getFloat("selfieY", dual.winY);
        } catch (Exception e) {
            dual = null;
            selfie = false;
            st.setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
            buildZoomBar();
            status.setText("Селфи не запустилось: " + e.getMessage());
        }
    }

    /** The phone refused to run both cameras: go back to the normal one. */
    private void selfieFailed(Dual which) {
        if (dual != which) return;
        if (recording) stopRecording(false);
        selfie = false;
        closeCamera();
        openCamera();
        status.setText("Телефон не дал включить обе камеры сразу");
    }

    private void toggleSelfie() {
        if (recording || !recBtn.isEnabled() || camIds.isEmpty() || opening) return;
        if (!selfie) {
            CameraManager cm = getSystemService(CameraManager.class);
            if (Dual.partner(cm, camIds.get(camIndex)) == null) {
                int other = -1;
                for (int i = 0; i < camIds.size() && other < 0; i++) if (Dual.partner(cm, camIds.get(i)) != null) other = i;
                if (other < 0) {
                    status.setText("Этот телефон не умеет снимать обеими камерами сразу");
                    return;
                }
                camIndex = other;
                zoom = 1f;
                afRegions = null;
            }
        }
        selfie = !selfie;
        closeCamera();
        openCamera();
    }

    private static Range<Float> zoomRangeOf(CameraCharacteristics ch) {
        if (Build.VERSION.SDK_INT < 30) return null;
        return ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
    }

    private static String fmt(float v) {
        return Math.abs(v - Math.round(v)) < 0.05f ? String.valueOf(Math.round(v)) : String.format(Locale.US, "%.1f", v);
    }

    private void addPill(Button b) {
        // equal shares of the row, so that all pills fit a narrow screen
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        b.setPadding(dp(1), dp(6), dp(1), dp(6));
        b.setSingleLine(true);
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
        Button two = Ui.pill(this, "🤳");
        Ui.style(two, selfie);
        two.setOnClickListener(v -> toggleSelfie());
        addPill(two);
        if (hasFlash()) {
            Button light = Ui.pill(this, "🔦");
            Ui.style(light, torch);
            light.setOnClickListener(v -> {
                torch = !torch;
                buildZoomBar();
                applyRequest();
            });
            addPill(light);
        }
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
            setRepeat(session, curTargets);
        } catch (CameraAccessException | RuntimeException e) {
            status.setText("Зум: " + e.getMessage());
        }
    }

    /**
     * Repeating request; in time-lapse a burst where only every recSpeed-th frame also goes to the encoder
     * (the preview stays smooth).
     */
    private void setRepeat(CameraCaptureSession s, List<Surface> targets) throws CameraAccessException {
        boolean rec = targets.size() > 1;
        if (rec && recSpeed > 1) {
            List<CaptureRequest> burst = new ArrayList<>();
            burst.add(buildRequest(targets, true));
            CaptureRequest previewOnly = buildRequest(Collections.singletonList(targets.get(0)), true);
            for (int i = 1; i < recSpeed; i++) burst.add(previewOnly);
            s.setRepeatingBurst(burst, null, camHandler);
        } else {
            s.setRepeatingRequest(buildRequest(targets, rec || dual != null), null, camHandler);
        }
    }

    private CaptureRequest buildRequest(List<Surface> targets, boolean record) throws CameraAccessException {
        CaptureRequest.Builder rb = camera.createCaptureRequest(
                record ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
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
        // low light: let auto-exposure drop to 15-24 fps for longer exposures instead of pushing ISO (daylight stays 30)
        Range<Integer> fr = pickFpsRange();
        if (fr != null) rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fr);
        int[] nr = camChars != null ? camChars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) : null;
        if (contains(nr, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY))
            rb.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY);
        int[] em = camChars != null ? camChars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) : null;
        if (contains(em, CameraMetadata.EDGE_MODE_HIGH_QUALITY))
            rb.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY);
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
        if (torch && hasFlash()) {
            rb.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
            rb.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH);
        }
        return rb.build();
    }

    private boolean hasFlash() {
        return camChars != null && Boolean.TRUE.equals(camChars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
    }

    /** AE range with a 30 fps top and the lowest bottom that is still 15 fps or more, e.g. [15, 30]. */
    private Range<Integer> pickFpsRange() {
        Range<Integer>[] rs = camChars != null ? camChars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) : null;
        if (rs == null) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : rs) {
            if (r.getUpper() != 30 || r.getLower() < 15) continue;
            if (best == null || r.getLower() < best.getLower()) best = r;
        }
        return best;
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
        boolean o = contains(ois, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        String e = Build.VERSION.SDK_INT >= 33 && contains(vs, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                ? "EIS+" : contains(vs, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) ? "EIS" : null;
        if (!o && e == null) return "STAB —";
        return "STAB " + (o ? "OIS" : "") + (o && e != null ? "·" : "") + (e != null ? e : "");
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
        final CameraDevice cam = camera;
        if (cam == null) return;
        SurfaceTexture tex = texture.getSurfaceTexture();
        if (tex != null && dual == null) tex.setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
        curTargets = targets;
        try {
            cam.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (camera != cam) { try { s.close(); } catch (Exception ignored) { } return; }   // camera closed meanwhile
                    session = s;
                    try {
                        setRepeat(s, targets);
                        if (onStarted != null) onStarted.run();
                        if (targets.size() == 1 && recordWhenReady) {
                            recordWhenReady = false;
                            runOnUiThread(() -> startRecording());
                        }
                    } catch (CameraAccessException | RuntimeException e) {
                        if (camera == cam && started) runOnUiThread(() -> status.setText("Ошибка сессии: " + e.getMessage()));
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    if (camera == cam && started) runOnUiThread(() -> status.setText("Камера: не удалось настроить сессию"));
                }
            }, camHandler);
        } catch (CameraAccessException | RuntimeException e) {
            if (camera == cam && started) runOnUiThread(() -> status.setText("Ошибка камеры: " + e.getMessage()));
        }
    }

    private void closeCamera() {
        CameraCaptureSession s = session;
        session = null;
        CameraDevice c = camera;
        camera = null;                       // first, so late callbacks see the camera as gone
        if (s != null) { try { s.close(); } catch (Exception ignored) { } }
        if (c != null) { try { c.close(); } catch (Exception ignored) { } }
        Dual two = dual;
        dual = null;
        if (two != null) two.release();
    }

    // ---------------- recording
    private void startRecording() {
        if (camera == null || previewSurface == null) { status.setText("Камера не готова"); return; }
        MediaProjection mp = null;
        Uri tr = null;
        if (srcMode == SRC_FILE) {
            if (trackUri == null) { pickTrack(); return; }
            tr = trackUri;
        } else if (srcMode == SRC_PHONE) {
            if (CaptureService.projection == null) {
                projectionDenied = false;
                requestProjection(true);
                return;
            }
            mp = CaptureService.projection;
        }
        stopMonitor();
        recSpeed = SPEEDS[speedIdx];
        float micDb = recSpeed > 1 || srcMode == SRC_MIC ? Float.NaN : MIC_DB[micLevel];   // a sped-up voice makes no sense
        try {
            // two cameras are composed upright by OpenGL: portrait frame, no rotation flag
            boolean two = dual != null;
            recorder = new Recorder(this, mp, tr, two ? videoSize.getHeight() : videoSize.getWidth(),
                    two ? videoSize.getWidth() : videoSize.getHeight(),
                    two ? 0 : sensorOrientation, micDb, recSpeed, (ok, msg, uri) -> {
                        status.setText(msg);
                        recBtn.setEnabled(true);
                        if (ok) refreshThumb();
                    });
        } catch (SecurityException e) {
            status.setText("Нет доступа к треку — выбери его заново (кнопка ♪)");
            recorder = null;
            return;
        } catch (Exception e) {
            status.setText((srcMode == SRC_FILE ? "Трек не открылся: " : "Не удалось начать запись: ") + e.getMessage());
            recorder = null;
            return;
        }
        recording = true;
        recBtn.setRecording(true);
        recStart = SystemClock.elapsedRealtime();
        statusTick = recStart;
        ui.removeCallbacks(ticker);
        ui.post(ticker);
        setControlsEnabled(false);
        final Recorder r = recorder;
        String mic = recSpeed > 1 ? " · ускорение ×" + recSpeed
                : micLevel > 0 ? " + микрофон " + MIC_NAMES[micLevel] + " (" + r.micMode + ")" : "";
        if (srcMode == SRC_MIC) status.setText("Запись: микрофон, без обработки");
        else status.setText((r.fileMode ? "Запись: ♪ " + trackName : "Запись: звук плеера") + mic);
        if (dual != null) {
            r.start();
            dual.setEncoder(r.inputSurface, recSpeed);
        } else createSession(Arrays.asList(previewSurface, r.inputSurface), r::start);
    }

    private void stopRecording(boolean restartPreview) {
        recording = false;
        recBtn.setRecording(false);
        recBtn.setEnabled(false);
        setControlsEnabled(true);
        status.setText("Сохранение…");
        if (dual != null) dual.setEncoder(null, 1);    // the preview keeps running
        else if (session != null) {
            try { session.stopRepeating(); } catch (Exception ignored) { }
        }
        if (recorder != null) { recorder.stop(); recorder = null; }
        stabText.setText(stabInfo());
        if (restartPreview && camera != null) {
            if (dual == null) createSession(Collections.singletonList(previewSurface), null);
        }
        else recBtn.setEnabled(true);
    }

    private void setControlsEnabled(boolean on) {
        for (View v : new View[]{micBtn, camBtn, srcBtn, speedBtn, galleryBtn}) {
            v.setEnabled(on);
            v.setAlpha(on ? 1f : 0.45f);
        }
    }

    private static String mmss(long ms) {
        long s = Math.max(0, ms) / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    /** Updates timecode, blinking REC dot, meters and track progress ~30 times a second while recording. */
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            Recorder r = recorder;
            long now = SystemClock.elapsedRealtime();
            if (recording) {
                long ms = now - recStart;
                long s = ms / 1000;
                timecode.setText(String.format(Locale.US, "%02d:%02d:%02d:%02d",
                        s / 3600, (s / 60) % 60, s % 60, (ms % 1000) * 30 / 1000));
                timecode.setTextColor(Ui.RED);
                recDot.setTextColor((ms / 500) % 2 == 0 ? Ui.RED : 0xFF3A3D44);
                if (recSpeed > 1) stabText.setText("⏩×" + recSpeed + "  ВИДЕО " + mmss(ms / recSpeed));
                // some phones hand out pure silence while the player plays: say so instead of recording a mute video
                if (r != null && !r.fileMode && ms > 3000 && now - statusTick >= 1000) {
                    statusTick = now;
                    if (!r.heard) {
                        silenceShown = true;
                        status.setText(getSystemService(AudioManager.class).isMusicActive()
                                ? "НЕТ ЗВУКА! В плеере нажми паузу и снова плей"
                                : "НЕТ ЗВУКА! Включи музыку в плеере");
                    } else if (silenceShown) {
                        silenceShown = false;
                        status.setText("Запись: звук плеера");
                    }
                }
                if (r != null && r.fileMode && now - statusTick >= 1000) {
                    statusTick = now;
                    status.setText(r.trackEnded ? "♪ Трек закончился — запись идёт"
                            : "♪ " + mmss(r.trackPosMs) + (r.trackDurMs > 0 ? " / " + mmss(r.trackDurMs) : "")
                            + "   " + trackName);
                }
            } else {
                timecode.setTextColor(Ui.TEXT);
                recDot.setTextColor(0xFF3A3D44);
            }
            meterL.push(r != null ? r.levelL : 0);
            meterR.push(r != null ? r.levelR : 0);
            meterMic.push(r != null ? r.levelMic : 0);
            if (recording || r != null) ui.postDelayed(this, 33);
            else { meterL.push(0); meterR.push(0); meterMic.push(0); }
        }
    };

    /** Asks for audio capture; on Android 14+ forces "entire screen" so no app gets launched. */
    private void requestProjection(boolean thenRecord) {
        pendingRecord = thenRecord;
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent i = Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent();
        launchingProjection = true;
        try {
            startActivityForResult(i, REQ_PROJECTION);
        } catch (Exception e) {
            launchingProjection = false;
            status.setText("Не удалось запросить захват звука");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_TRACK) {
            pickingTrack = false;
            if (res == RESULT_OK && data != null && data.getData() != null) {
                Uri u = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) { }
                trackUri = u;
                trackName = displayName(u);
                prefs.edit().putString("track", u.toString()).putString("trackName", trackName).apply();
                setSource(SRC_FILE);
            }
            return;
        }
        if (req != REQ_PROJECTION) return;
        launchingProjection = false;
        if (res != RESULT_OK || data == null) {
            projectionDenied = true;
            pendingRecord = false;
            status.setText("Без разрешения звук плеера не записать. Можно выбрать трек из памяти — кнопка ♪");
            return;
        }
        projectionDenied = false;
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
