package az.boris.playbackcam;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Camera frames -> H.264 (via input Surface) + playback audio (AudioPlaybackCapture,
 * optionally mixed with mic) -> AAC, muxed into MP4 in Movies/PlaybackCam.
 */
class Recorder {
    interface Listener { void onFinished(boolean ok, String message); }

    private static final int SR = 44100;
    private static final int CH = 2;

    final Surface inputSurface;
    final String fileName;

    private final MediaCodec venc;
    private final MediaCodec aenc;
    private final AudioRecord playRec;
    private final AudioRecord micRec;
    private final MediaMuxer muxer;
    private final ParcelFileDescriptor pfd;
    private final Uri uri;
    private final ContentResolver cr;
    private final Listener listener;

    private volatile boolean running = true;
    /** Last chunk's peak level per channel, 0..1 (for the UI meters). */
    volatile float levelL, levelR;
    private volatile long stopAt = 0;
    private volatile boolean failed = false;
    private int vTrack = -1, aTrack = -1, doneTracks = 0;
    private boolean muxStarted = false;

    @SuppressLint("MissingPermission")
    Recorder(Context ctx, MediaProjection mp, int w, int h, int orientation, boolean withMic, Listener l)
            throws IOException {
        listener = l;
        cr = ctx.getContentResolver();

        // --- output file
        fileName = "PlaybackCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PlaybackCam");
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("Не удалось создать файл");
        pfd = cr.openFileDescriptor(uri, "rw");
        if (pfd == null) throw new IOException("Не удалось открыть файл");
        muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(orientation);

        // --- video encoder
        MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        vf.setInteger(MediaFormat.KEY_BIT_RATE, w * h >= 1920 * 1080 ? 16_000_000 : 8_000_000);
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        venc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        venc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = venc.createInputSurface();
        venc.start();

        // --- audio encoder
        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SR, CH);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        aenc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        aenc.start();

        // --- playback capture (what the player is playing)
        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
        AudioFormat pf = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        playRec = new AudioRecord.Builder()
                .setAudioFormat(pf)
                .setBufferSizeInBytes(Math.max(minBuf, 8192) * 4)
                .setAudioPlaybackCaptureConfig(cfg)
                .build();

        if (withMic) {
            int micMin = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            micRec = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SR)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(micMin, 4096) * 4)
                    .build();
        } else {
            micRec = null;
        }
    }

    void start() {
        playRec.startRecording();
        if (micRec != null) micRec.startRecording();
        new Thread(this::videoLoop, "venc").start();
        new Thread(this::audioLoop, "aenc").start();
    }

    /** Call after the camera has stopped feeding inputSurface. */
    void stop() {
        if (!running) return;
        stopAt = System.currentTimeMillis();
        running = false;
        try { venc.signalEndOfInputStream(); } catch (Exception ignored) { }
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

    private void trackDone() {
        boolean last;
        synchronized (this) { last = ++doneTracks == 2; }
        if (last) finish();
    }

    private void finish() {
        boolean ok = !failed;
        synchronized (this) {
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
                fOk ? "Сохранено: Movies/PlaybackCam/" + fileName : "Ошибка записи, файл не сохранён"));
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
                            bi.presentationTimeUs -= base;
                            if (bi.presentationTimeUs >= 0) write(vTrack, buf, bi);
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
        final int chunk = 2048 * CH * 2; // bytes
        byte[] pb = new byte[chunk];
        byte[] mb = micRec != null ? new byte[chunk / 2] : null;
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long frames = 0, base = -1, lastPts = -1;
        boolean eosSent = false;
        try {
            outer:
            while (true) {
                if (!eosSent) {
                    int in = aenc.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer ib = aenc.getInputBuffer(in);
                        long pts = frames * 1_000_000L / SR;
                        if (!running || ib == null) {
                            aenc.queueInputBuffer(in, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosSent = true;
                        } else {
                            ib.clear();
                            int cap = Math.min(ib.remaining(), chunk);
                            cap -= cap % 4;
                            int n = playRec.read(pb, 0, cap);
                            if (n < 0) n = 0;
                            n -= n % 4;
                            if (mb != null && n > 0) mix(pb, n, mb, micRec.read(mb, 0, n / 2));
                            int pl = 0, pr = 0;
                            for (int k = 0; k + 3 < n; k += 4) {
                                int a = Math.abs((short) ((pb[k] & 0xff) | (pb[k + 1] << 8)));
                                int c = Math.abs((short) ((pb[k + 2] & 0xff) | (pb[k + 3] << 8)));
                                if (a > pl) pl = a;
                                if (c > pr) pr = c;
                            }
                            levelL = pl / 32768f;
                            levelR = pr / 32768f;
                            ib.put(pb, 0, n);
                            aenc.queueInputBuffer(in, 0, n, pts, 0);
                            frames += n / (CH * 2);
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
                            write(aTrack, buf, bi);
                        }
                    }
                    aenc.releaseOutputBuffer(idx, false);
                    if (eos) break outer;
                }
            }
        } catch (Exception e) {
            failed = true;
        } finally {
            try { playRec.stop(); } catch (Exception ignored) { }
            playRec.release();
            if (micRec != null) {
                try { micRec.stop(); } catch (Exception ignored) { }
                micRec.release();
            }
            try { aenc.stop(); } catch (Exception ignored) { }
            try { aenc.release(); } catch (Exception ignored) { }
            trackDone();
        }
    }

    /** Adds mono mic (16-bit LE) into stereo playback buffer with clipping. */
    private static void mix(byte[] st, int stLen, byte[] mono, int monoLen) {
        if (monoLen <= 0) return;
        for (int i = 0, j = 0; i + 3 < stLen && j + 1 < monoLen; i += 4, j += 2) {
            int m = (short) ((mono[j] & 0xff) | (mono[j + 1] << 8));
            for (int k = 0; k < 4; k += 2) {
                int p = (short) ((st[i + k] & 0xff) | (st[i + k + 1] << 8));
                int s = p + m;
                if (s > 32767) s = 32767; else if (s < -32768) s = -32768;
                st[i + k] = (byte) s;
                st[i + k + 1] = (byte) (s >> 8);
            }
        }
    }
}
