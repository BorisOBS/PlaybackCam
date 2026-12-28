package az.boris.playbackcam;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.media.projection.MediaProjection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Camera frames -> H.264 (via input Surface) + music -> AAC, muxed into MP4 in Movies/PlaybackCam.
 * Music comes from the phone's player (AudioPlaybackCapture) or from a track that we play ourselves
 * (built-in player: the decoded track is written digitally and also sent to the speaker/headphones).
 * The mic, if on, goes through the voice chain and is mixed in front of a peak limiter.
 */
class Recorder {
    interface Listener { void onFinished(boolean ok, String message, Uri uri); }

    private static final int CH = 2;
    private static final int CHUNK = 1024;            // audio frames per encoder input buffer
    private static final int CAPTURE_RATE = 48000;    // Android mixes at 48 kHz: capture there, no extra resampling

    final String fileName;
    final Uri uri;
    final int sampleRate;
    /** true = built-in player (our own track), false = capture of the phone's player. */
    final boolean fileMode;
    final long trackDurMs;
    /** Mic mode for the status line, "" when the mic is off. */
    final String micMode;
    /** Time-lapse factor: the camera feeds every speed-th frame, video time is compressed, audio stays real-time. */
    final int speed;
    Surface inputSurface;

    private MediaCodec venc, aenc;
    private AudioRecord playRec, micRec;
    private Audio.TrackSource track;
    private AudioTrack monitor;
    private AudioFocusRequest focus;
    private MediaMuxer muxer;
    private ParcelFileDescriptor pfd;
    private NoiseSuppressor ns;
    private AcousticEchoCanceler aec;
    private AutomaticGainControl agc;
    private Audio.VoiceChain voice;
    private Audio.Limiter limiter;
    private final AudioManager am;
    private final ContentResolver cr;
    private final Listener listener;

    private volatile boolean running = true, loopsStarted = false;
    /** Last chunk's peak of the final mix per channel and of the processed mic, 0..1 (for the meters). */
    volatile float levelL, levelR, levelMic;
    /** Phone-player mode: true once the capture has delivered any non-zero sample. */
    volatile boolean heard;
    volatile long trackPosMs;
    volatile boolean trackEnded;
    private volatile long stopAt = 0;
    private volatile boolean failed = false;
    private int vTrack = -1, aTrack = -1, doneTracks = 0;
    private volatile long lastVideoPts = 0;
    /** Time-lapse: encoded audio waits here until the (slower growing) video has caught up with it. */
    private final ArrayDeque<Pkt> pending = new ArrayDeque<>();

    private static final class Pkt {
        final long pts; final int flags; final byte[] data;
        Pkt(long pts, int flags, byte[] data) { this.pts = pts; this.flags = flags; this.data = data; }
    }
    private boolean muxStarted = false;

    /**
     * @param mp       projection for capturing the phone's player, or null in built-in player mode
     * @param trackUri track for the built-in player, or null
     * @param micDb    target speech level (dBFS RMS) for the mic leveler; NaN = mic off
     * @param speed    time-lapse factor (1 = normal)
     */
    @SuppressLint("MissingPermission")
    Recorder(Context ctx, MediaProjection mp, Uri trackUri, int w, int h, int orientation, float micDb, int speed,
             Listener l) throws IOException {
        listener = l;
        this.speed = Math.max(1, speed);
        cr = ctx.getContentResolver();
        am = ctx.getSystemService(AudioManager.class);
        fileMode = trackUri != null;
        if (fileMode) {
            track = new Audio.TrackSource(ctx, trackUri);
            sampleRate = track.rate;
            trackDurMs = track.durationUs > 0 ? track.durationUs / 1000 : -1;
        } else {
            // no projection and no track: "music through the mic" mode
            sampleRate = CAPTURE_RATE;
            trackDurMs = -1;
        }
        boolean micOn = !Float.isNaN(micDb);
        boolean speaker = micOn && isSpeakerRoute(am);
        micMode = !micOn ? "" : speaker ? "динамик, эхоподавление" : "наушники";

        // --- output file
        fileName = "PlaybackCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PlaybackCam");
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) {
            releaseAll();
            throw new IOException("Не удалось создать файл");
        }
        try {
            pfd = cr.openFileDescriptor(uri, "rw");
            if (pfd == null) throw new IOException("Не удалось открыть файл");
            muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            muxer.setOrientationHint(orientation);

            // --- video encoder
            MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            // in time-lapse the encoder really gets ~30/speed fps: frame rate and bitrate are scaled together,
            // so whichever of the two the encoder's rate control trusts, the 30 fps result keeps ~28 Mbit/s
            int fps = Math.max(1, Math.round(30f / this.speed));
            int base = w * h >= 1920 * 1080 ? 28_000_000 : 12_000_000;
            vf.setInteger(MediaFormat.KEY_BIT_RATE, (int) ((long) base * fps / 30));
            vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, this.speed);
            venc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            boolean high = setHighProfile(venc, vf);
            try {
                venc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (RuntimeException ex) {
                if (!high) throw ex;                    // High profile refused: fall back to the encoder default
                venc.release();
                vf.removeKey(MediaFormat.KEY_PROFILE);
                vf.removeKey(MediaFormat.KEY_LEVEL);
                venc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                venc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            inputSurface = venc.createInputSurface();
            venc.start();

            // --- audio encoder
            MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, CH);
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            af.setInteger(MediaFormat.KEY_BIT_RATE, 256_000);
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            aenc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            aenc.start();

            if (fileMode) {
                // --- built-in player: our own playback to the speaker/headphones
                AudioAttributes aa = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                int minOut = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                monitor = new AudioTrack.Builder()
                        .setAudioAttributes(aa)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build())
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(Math.max(minOut, CHUNK * CH * 2 * 4))
                        .build();
                focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(aa).build();
            } else if (mp == null) {
                // --- raw stereo mic: music from a speaker or a line into the phone, no voice processing
                int min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                playRec = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                .build())
                        .setBufferSizeInBytes(Math.max(min, 8192) * 4)
                        .build();
                if (playRec.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("микрофон недоступен");
            } else {
                // --- playback capture (what the phone's player is playing)
                AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(mp)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
                int minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                playRec = new AudioRecord.Builder()
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                .build())
                        .setBufferSizeInBytes(Math.max(minBuf, 8192) * 4)
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build();
                if (playRec.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("захват звука недоступен");
            }

            if (micOn) {
                // speaker: VOICE_COMMUNICATION so echo cancelling keeps the music out of the mic;
                // headphones: CAMCORDER, the natural video-recording mic, nothing to cancel
                int src = speaker ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.CAMCORDER;
                int micMin = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                micRec = new AudioRecord.Builder()
                        .setAudioSource(src)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .build())
                        .setBufferSizeInBytes(Math.max(micMin, CHUNK * 2) * 4)
                        .build();
                if (micRec.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("микрофон недоступен");
                int sid = micRec.getAudioSessionId();
                if (NoiseSuppressor.isAvailable()) {
                    try { ns = NoiseSuppressor.create(sid); if (ns != null) ns.setEnabled(true); } catch (Exception ignored) { }
                }
                if (speaker && AcousticEchoCanceler.isAvailable()) {
                    try { aec = AcousticEchoCanceler.create(sid); if (aec != null) aec.setEnabled(true); } catch (Exception ignored) { }
                }
                if (AutomaticGainControl.isAvailable()) {   // our own leveler does this job
                    try { agc = AutomaticGainControl.create(sid); if (agc != null) agc.setEnabled(false); } catch (Exception ignored) { }
                }
                voice = new Audio.VoiceChain(sampleRate, micDb);
                limiter = new Audio.Limiter(sampleRate);
            }
        } catch (IOException | RuntimeException e) {
            releaseAll();
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            throw e;
        }
    }

    /** H.264 High profile (better quality per bit) if the encoder offers it at level 4.1 or above. */
    private static boolean setHighProfile(MediaCodec enc, MediaFormat vf) {
        try {
            for (MediaCodecInfo.CodecProfileLevel pl : enc.getCodecInfo()
                    .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).profileLevels) {
                if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                        && pl.level >= MediaCodecInfo.CodecProfileLevel.AVCLevel41) {
                    vf.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                    vf.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41);
                    return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    /** true if media currently plays through the phone's own speaker (not headphones / Bluetooth / USB). */
    static boolean isSpeakerRoute(AudioManager am) {
        try {
            List<AudioDeviceInfo> devs;
            if (Build.VERSION.SDK_INT >= 33) {
                devs = am.getAudioDevicesForAttributes(
                        new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
            } else {
                devs = Arrays.asList(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
            }
            for (AudioDeviceInfo d : devs) {
                switch (d.getType()) {
                    case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                    case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                    case AudioDeviceInfo.TYPE_USB_HEADSET:
                    case AudioDeviceInfo.TYPE_USB_DEVICE:
                    case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                    case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                    case AudioDeviceInfo.TYPE_BLE_HEADSET:
                    case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                    case AudioDeviceInfo.TYPE_HEARING_AID:
                        return false;
                    default:
                }
            }
        } catch (Exception ignored) { }
        return true;
    }

    void start() {
        synchronized (this) {
            if (!running) return;            // stopped before the camera session came up
            loopsStarted = true;
        }
        if (playRec != null) playRec.startRecording();
        if (micRec != null) micRec.startRecording();
        if (monitor != null) {
            try { am.requestAudioFocus(focus); } catch (Exception ignored) { }   // other players pause
            monitor.play();
        }
        new Thread(this::videoLoop, "venc").start();
        new Thread(this::audioLoop, "aenc").start();
    }

    /** Call after the camera has stopped feeding inputSurface. */
    void stop() {
        boolean wasStarted;
        synchronized (this) {
            if (!running) return;
            stopAt = System.currentTimeMillis();
            running = false;
            wasStarted = loopsStarted;
        }
        if (!wasStarted) {                   // camera session never came up: nothing was recorded
            releaseAll();
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            new Handler(Looper.getMainLooper()).post(() -> listener.onFinished(false, "Запись не началась", null));
            return;
        }
        try { venc.signalEndOfInputStream(); } catch (Exception ignored) { }
    }

    private void releaseAll() {
        if (track != null) track.release();
        if (monitor != null) { try { monitor.release(); } catch (Exception ignored) { } }
        if (playRec != null) { try { playRec.release(); } catch (Exception ignored) { } }
        if (micRec != null) { try { micRec.release(); } catch (Exception ignored) { } }
        if (ns != null) ns.release();
        if (aec != null) aec.release();
        if (agc != null) agc.release();
        if (aenc != null) { try { aenc.release(); } catch (Exception ignored) { } }
        if (venc != null) { try { venc.release(); } catch (Exception ignored) { } }
        if (inputSurface != null) inputSurface.release();
        if (muxer != null) { try { muxer.release(); } catch (Exception ignored) { } }
        if (pfd != null) { try { pfd.close(); } catch (Exception ignored) { } }
    }

    // ---------------- muxer helpers
    private synchronized void addTrack(boolean video, MediaFormat f) {
        if (video) vTrack = muxer.addTrack(f); else aTrack = muxer.addTrack(f);
        if (vTrack >= 0 && aTrack >= 0 && !muxStarted) {
            muxer.start();
            muxStarted = true;
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                venc.setParameters(b);
            } catch (Exception ignored) { }
        }
    }

    private synchronized boolean started() { return muxStarted; }

    private synchronized void write(int track, ByteBuffer buf, MediaCodec.BufferInfo bi) {
        buf.position(bi.offset);
        buf.limit(bi.offset + bi.size);
        muxer.writeSampleData(track, buf, bi);
    }

    /** Time-lapse: keep the encoded audio and only mux what the video already covers. */
    private synchronized void queueAudio(ByteBuffer buf, MediaCodec.BufferInfo bi) {
        if (pending.size() < 60_000) {                 // ~20 min of AAC ahead of the video is plenty
            byte[] d = new byte[bi.size];
            buf.position(bi.offset);
            buf.get(d, 0, bi.size);
            pending.add(new Pkt(bi.presentationTimeUs, bi.flags, d));
        }
        flushAudio(lastVideoPts);
    }

    private synchronized void flushAudio(long upTo) {
        MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
        while (!pending.isEmpty() && pending.peekFirst().pts <= upTo) {
            Pkt p = pending.pollFirst();
            b.set(0, p.data.length, p.pts, p.flags);
            muxer.writeSampleData(aTrack, ByteBuffer.wrap(p.data), b);
        }
    }

    private void trackDone() {
        boolean last;
        synchronized (this) { last = ++doneTracks == 2; }
        if (last) finish();
    }

    private void finish() {
        boolean ok = !failed;
        synchronized (this) {
            try {
                if (muxStarted && speed > 1) flushAudio(lastVideoPts + 33_333);   // music up to the end of the video
            } catch (Exception ignored) { }
            try { if (muxStarted) muxer.stop(); else ok = false; } catch (Exception e) { ok = false; }
            try { muxer.release(); } catch (Exception ignored) { }
        }
        try { pfd.close(); } catch (Exception ignored) { }
        try { inputSurface.release(); } catch (Exception ignored) { }
        if (ok) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.IS_PENDING, 0);
            cr.update(uri, v, null, null);
        } else {
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
        }
        final boolean fOk = ok;
        new Handler(Looper.getMainLooper()).post(() -> listener.onFinished(fOk,
                fOk ? "Сохранено: Movies/PlaybackCam/" + fileName : "Ошибка записи, файл не сохранён", fOk ? uri : null));
    }

    // ---------------- video
    private void videoLoop() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long base = -1;
        boolean gotKey = false;
        try {
            while (true) {
                int idx = venc.dequeueOutputBuffer(bi, 10_000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrack(true, venc.getOutputFormat());
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!running && System.currentTimeMillis() - stopAt > 3000) break;
                } else if (idx >= 0) {
                    ByteBuffer buf = venc.getOutputBuffer(idx);
                    boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bi.size = 0;
                    if (bi.size > 0 && buf != null && started()) {
                        if (gotKey || (bi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                            gotKey = true;
                            if (base < 0) base = bi.presentationTimeUs;
                            bi.presentationTimeUs = (bi.presentationTimeUs - base) / speed;
                            if (bi.presentationTimeUs >= 0) {
                                write(vTrack, buf, bi);
                                lastVideoPts = bi.presentationTimeUs;
                            }
                        }
                    }
                    venc.releaseOutputBuffer(idx, false);
                    if (eos) break;
                }
            }
        } catch (Exception e) {
            failed = true;
        } finally {
            try { venc.stop(); } catch (Exception ignored) { }
            try { venc.release(); } catch (Exception ignored) { }
            trackDone();
        }
    }

    // ---------------- audio
    private void audioLoop() {
        final int n = CHUNK;
        float[] mix = new float[n * CH];
        short[] pcm = new short[n * CH];
        short[] mic = micRec != null ? new short[n] : null;
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long frames = 0, base = -1, lastPts = -1;
        boolean eosSent = false;
        // with the mic on, the mic read paces this loop and the monitor is written without blocking:
        // give it two chunks of head start so it never runs dry
        if (monitor != null && micRec != null) monitor.write(new short[n * CH * 2], 0, n * CH * 2, AudioTrack.WRITE_NON_BLOCKING);
        try {
            outer:
            while (true) {
                if (!eosSent) {
                    int in = aenc.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer ib = aenc.getInputBuffer(in);
                        long pts = frames * 1_000_000L / sampleRate;
                        if (!running || ib == null) {
                            aenc.queueInputBuffer(in, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosSent = true;
                        } else {
                            int want = Math.min(n, ib.capacity() / (CH * 2));
                            int got;
                            if (track != null) {
                                track.read(mix, want);
                                got = want;
                                toPcm(mix, pcm, want * CH);
                                monitor.write(pcm, 0, want * CH,
                                        micRec != null ? AudioTrack.WRITE_NON_BLOCKING : AudioTrack.WRITE_BLOCKING);
                                trackPosMs = track.positionMs();
                                trackEnded = track.ended;
                            } else {
                                int r = playRec.read(pcm, 0, want * CH);
                                got = r > 0 ? r / CH : 0;
                                for (int i = 0; i < got * CH; i++) {
                                    if (pcm[i] != 0) heard = true;
                                    mix[i] = pcm[i] / 32768f;
                                }
                            }
                            if (micRec != null && got > 0) {
                                int mr = micRec.read(mic, 0, got);
                                for (int i = 0; i < got; i++) {
                                    float s = voice.process(i < mr ? mic[i] / 32768f : 0f);
                                    mix[2 * i] += s;
                                    mix[2 * i + 1] += s;
                                }
                                levelMic = voice.takePeak();
                                limiter.process(mix, got);
                            }
                            float pl = 0, pr = 0;
                            for (int i = 0; i < got; i++) {
                                float a = Math.abs(mix[2 * i]), b = Math.abs(mix[2 * i + 1]);
                                if (a > pl) pl = a;
                                if (b > pr) pr = b;
                            }
                            levelL = pl;
                            levelR = pr;
                            toPcm(mix, pcm, got * CH);
                            ib.clear();
                            ib.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, 0, got * CH);
                            aenc.queueInputBuffer(in, 0, got * CH * 2, pts, 0);
                            frames += got;
                        }
                    }
                }
                while (true) {
                    int idx = aenc.dequeueOutputBuffer(bi, eosSent ? 10_000 : 0);
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (eosSent && System.currentTimeMillis() - stopAt > 3000) break outer;
                        break;
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        addTrack(false, aenc.getOutputFormat());
                        continue;
                    }
                    if (idx < 0) continue;
                    ByteBuffer buf = aenc.getOutputBuffer(idx);
                    boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bi.size = 0;
                    if (bi.size > 0 && buf != null && started()) {
                        if (base < 0) base = bi.presentationTimeUs;
                        bi.presentationTimeUs -= base;
                        if (bi.presentationTimeUs > lastPts) {
                            lastPts = bi.presentationTimeUs;
                            if (speed == 1) write(aTrack, buf, bi); else queueAudio(buf, bi);
                        }
                    }
                    aenc.releaseOutputBuffer(idx, false);
                    if (eos) break outer;
                }
            }
        } catch (Exception e) {
            failed = true;
        } finally {
            if (monitor != null) {
                try { monitor.pause(); monitor.flush(); monitor.stop(); } catch (Exception ignored) { }
                monitor.release();
                try { am.abandonAudioFocusRequest(focus); } catch (Exception ignored) { }
            }
            if (track != null) track.release();
            if (playRec != null) {
                try { playRec.stop(); } catch (Exception ignored) { }
                playRec.release();
            }
            if (micRec != null) {
                try { micRec.stop(); } catch (Exception ignored) { }
                micRec.release();
                if (ns != null) ns.release();
                if (aec != null) aec.release();
                if (agc != null) agc.release();
            }
            try { aenc.stop(); } catch (Exception ignored) { }
            try { aenc.release(); } catch (Exception ignored) { }
            trackDone();
        }
    }

    private static void toPcm(float[] src, short[] dst, int count) {
        for (int i = 0; i < count; i++) {
            float x = src[i] * 32767f;
            dst[i] = (short) (x >= 32767f ? 32767 : x <= -32768f ? -32768 : Math.round(x));
        }
    }
}
