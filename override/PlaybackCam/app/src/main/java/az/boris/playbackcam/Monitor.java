package az.boris.playbackcam;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.media.projection.MediaProjection;

/** Level meters before recording: listens to the player and the mic, writes nothing. */
final class Monitor {
    private static final int RATE = 48000;

    volatile float levelL, levelR, levelMic;
    volatile boolean heard;

    private AudioRecord play, mic;
    private NoiseSuppressor ns;
    private AcousticEchoCanceler aec;
    private Audio.VoiceChain voice;
    private volatile boolean running = true;
    private final Thread thread;

    /** @param mp null = no player meter; @param micDb NaN = no voice meter; @param raw music through the mic */
    Monitor(MediaProjection mp, float micDb, boolean speaker, boolean raw) {
        if (raw) {
            try {
                play = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                        .setAudioFormat(format(AudioFormat.CHANNEL_IN_STEREO))
                        .setBufferSizeInBytes(bytes(AudioFormat.CHANNEL_IN_STEREO))
                        .build();
                play.startRecording();
            } catch (Exception e) {
                play = release(play);
            }
        } else if (mp != null) {
            try {
                AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(mp)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
                play = new AudioRecord.Builder()
                        .setAudioFormat(format(AudioFormat.CHANNEL_IN_STEREO))
                        .setBufferSizeInBytes(bytes(AudioFormat.CHANNEL_IN_STEREO))
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build();
                play.startRecording();
            } catch (Exception e) {
                play = release(play);
            }
        }
        if (!Float.isNaN(micDb)) {
            try {
                mic = new AudioRecord.Builder()
                        .setAudioSource(speaker ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                                : MediaRecorder.AudioSource.CAMCORDER)
                        .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
                        .setBufferSizeInBytes(bytes(AudioFormat.CHANNEL_IN_MONO))
                        .build();
                int sid = mic.getAudioSessionId();
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(sid);
                    if (ns != null) ns.setEnabled(true);
                }
                if (speaker && AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sid);
                    if (aec != null) aec.setEnabled(true);
                }
                voice = new Audio.VoiceChain(RATE, micDb);
                mic.startRecording();
            } catch (Exception e) {
                mic = release(mic);
            }
        }
        thread = new Thread(this::loop, "monitor");
        thread.start();
    }

    boolean hasPlayer() { return play != null; }

    private static AudioFormat format(int channels) {
        return new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(channels)
                .build();
    }

    private static int bytes(int channels) {
        return Math.max(AudioRecord.getMinBufferSize(RATE, channels, AudioFormat.ENCODING_PCM_16BIT), 8192) * 4;
    }

    private static AudioRecord release(AudioRecord r) {
        if (r != null) {
            try { r.release(); } catch (Exception ignored) { }
        }
        return null;
    }

    private void loop() {
        short[] pb = new short[4096], mb = new short[2048];
        try {
            while (running) {
                if (play != null) {
                    float l = 0, r = 0;
                    int n;
                    while ((n = play.read(pb, 0, pb.length, AudioRecord.READ_NON_BLOCKING)) > 0) {
                        for (int i = 0; i + 1 < n; i += 2) {
                            l = Math.max(l, Math.abs(pb[i] / 32768f));
                            r = Math.max(r, Math.abs(pb[i + 1] / 32768f));
                        }
                        if (n < pb.length) break;
                    }
                    if (l > 0 || r > 0) heard = true;
                    levelL = l;
                    levelR = r;
                }
                if (mic != null) {
                    int n;
                    while ((n = mic.read(mb, 0, mb.length, AudioRecord.READ_NON_BLOCKING)) > 0) {
                        for (int i = 0; i < n; i++) voice.process(mb[i] / 32768f);
                        if (n < mb.length) break;
                    }
                    levelMic = voice.takePeak();
                }
                Thread.sleep(30);
            }
        } catch (Exception ignored) { }
    }

    /** Returns only after the recorders are free again, so a Recorder can open them right away. */
    void stop() {
        running = false;
        try { thread.join(500); } catch (InterruptedException ignored) { }
        play = release(play);
        mic = release(mic);
        if (ns != null) ns.release();
        if (aec != null) aec.release();
    }
}
