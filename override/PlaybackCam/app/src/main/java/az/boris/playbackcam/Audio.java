package az.boris.playbackcam;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Audio DSP (mic voice chain, limiter, resampler) and the decoder behind the built-in player. */
final class Audio {
    private Audio() { }

    static float dbToLin(double db) { return (float) Math.pow(10, db / 20); }

    /** One-pole smoothing coefficient for a time constant (seconds) at the given rate. */
    static float coef(double seconds, double rate) { return (float) (1 - Math.exp(-1 / (seconds * rate))); }

    // ------------------------------------------------------------------ biquad
    /** RBJ biquad (direct form I). */
    static final class Biquad {
        private final float b0, b1, b2, a1, a2;
        private float x1, x2, y1, y2;

        private Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = (float) (b0 / a0); this.b1 = (float) (b1 / a0); this.b2 = (float) (b2 / a0);
            this.a1 = (float) (a1 / a0); this.a2 = (float) (a2 / a0);
        }

        static Biquad highPass(int fs, double f, double q) {
            double w = 2 * Math.PI * f / fs, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
        }

        static Biquad lowPass(int fs, double f, double q) {
            double w = 2 * Math.PI * f / fs, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
        }

        float process(float x) {
            float y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            return y;
        }
    }

    // ------------------------------------------------------------------ mic voice chain
    /**
     * Band-pass 100 Hz..8 kHz, a noise gate whose threshold follows the noise floor (9 dB above it),
     * and a slow leveler that brings speech to a target RMS. The leveler adapts only while the gate
     * is open, so pauses and room noise are never pumped up.
     */
    static final class VoiceChain {
        private static final float MIN_GAIN = 0.5f, MAX_GAIN = 32f;      // -6 .. +30 dB
        private final Biquad hpf, lpf;
        private final float kEnvUp, kEnvDown, gateUp, gateDown, kRms, kLevUp, kLevDown, target;
        private final int holdLen, blockLen;
        private final float[] subMin = new float[6];                       // 6 x 0.5 s = 3 s noise window
        private float env, gate, rms2, lev = 2f, peak;
        private float blockMin = 1f, curSub = 1f, noiseDb = -60f, thr;
        private int hold, blockPos, subBlocks, subIdx;

        VoiceChain(int sr, double targetDb) {
            hpf = Biquad.highPass(sr, 100, 0.707);
            lpf = Biquad.lowPass(sr, 8000, 0.707);
            kEnvUp = coef(0.001, sr);
            kEnvDown = coef(0.060, sr);
            gateUp = 1f / (0.003f * sr);
            gateDown = 1f / (0.150f * sr);
            holdLen = sr * 15 / 100;                                       // 150 ms
            blockLen = Math.max(1, sr / 200);                              // 5 ms
            kRms = coef(0.4, sr);
            kLevUp = coef(2.0, sr);
            kLevDown = coef(0.3, sr);
            target = dbToLin(targetDb);
            rms2 = (target / lev) * (target / lev);                        // start as if the level already fits
            Arrays.fill(subMin, dbToLin(-60));
            thr = dbToLin(-51);
        }

        /** @param x mic sample, -1..1; returns the processed voice sample. */
        float process(float x) {
            x = lpf.process(hpf.process(x));
            float a = Math.abs(x);
            env += (a - env) * (a > env ? kEnvUp : kEnvDown);
            if (env < blockMin) blockMin = env;
            if (++blockPos >= blockLen) { trackNoise(); blockPos = 0; blockMin = 1f; }
            boolean open = env > thr;
            if (open) hold = holdLen; else if (hold > 0) hold--;
            gate = open || hold > 0 ? Math.min(1f, gate + gateUp) : Math.max(0f, gate - gateDown);
            if (open) {
                rms2 += (x * x - rms2) * kRms;
                float want = rms2 > 1e-12f ? target / (float) Math.sqrt(rms2) : MAX_GAIN;
                if (want > MAX_GAIN) want = MAX_GAIN; else if (want < MIN_GAIN) want = MIN_GAIN;
                lev += (want - lev) * (want < lev ? kLevDown : kLevUp);
            }
            float y = x * gate * lev;
            float ay = Math.abs(y);
            if (ay > peak) peak = ay;
            return y;
        }

        /** Every 5 ms: noise floor = quietest envelope over the last ~3 s, smoothed in dB. */
        private void trackNoise() {
            if (blockMin < curSub) curSub = blockMin;
            if (++subBlocks >= 100) {
                subMin[subIdx] = curSub;
                subIdx = (subIdx + 1) % subMin.length;
                curSub = 1f;
                subBlocks = 0;
            }
            float m = curSub;
            for (float s : subMin) if (s < m) m = s;
            float d = m > 1e-6f ? (float) (20 * Math.log10(m)) : -120f;
            noiseDb += (d - noiseDb) * (d < noiseDb ? 0.2f : 0.01f);
            float t = noiseDb + 9f;
            if (t < -62f) t = -62f; else if (t > -38f) t = -38f;
            thr = dbToLin(t);
        }

        /** Peak of the processed voice since the previous call (for the meter). */
        float takePeak() {
            float p = peak;
            peak = 0f;
            return p;
        }

        float gainDb() { return (float) (20 * Math.log10(lev)); }

        float thresholdDb() { return (float) (20 * Math.log10(thr)); }
    }

    // ------------------------------------------------------------------ limiter
    /** Stereo look-ahead peak limiter at -1 dBFS: 1.5 ms look-ahead, 120 ms release. */
    static final class Limiter {
        static final float THR = 0.891f;
        private final int la;
        private final float[] dl, dr, need;
        private final float att, rel;
        private int w;
        private float g = 1f;

        Limiter(int sr) {
            la = Math.max(8, sr * 3 / 2000);
            dl = new float[la];
            dr = new float[la];
            need = new float[la];
            Arrays.fill(need, 1f);
            att = coef(la / 5.0, 1);       // ~99% of the needed reduction is reached within the look-ahead
            rel = coef(0.12, sr);
        }

        /** In place on interleaved stereo; delays the signal by the look-ahead. */
        void process(float[] b, int frames) {
            for (int i = 0; i < frames; i++) {
                float l = b[2 * i], r = b[2 * i + 1];
                float p = Math.max(Math.abs(l), Math.abs(r));
                need[w] = p > THR ? THR / p : 1f;
                float m = 1f;
                for (float v : need) if (v < m) m = v;
                g += (m - g) * (m < g ? att : rel);
                float ol = dl[w] * g, or = dr[w] * g;
                dl[w] = l;
                dr[w] = r;
                if (++w == la) w = 0;
                b[2 * i] = ol > 1f ? 1f : ol < -1f ? -1f : ol;
                b[2 * i + 1] = or > 1f ? 1f : or < -1f ? -1f : or;
            }
        }
    }

    // ------------------------------------------------------------------ resampler
    /** Windowed-sinc sample-rate converter (Kaiser window, interpolated coefficient table), interleaved stereo. */
    static final class Resampler {
        private static final int PHASES = 256;
        final int half;
        private final int taps;
        private final float[] table;          // (PHASES + 1) rows x taps
        private final double step;            // input frames per output frame
        private double pos;                   // input position of the next output frame
        private float[] buf;
        private int len;                      // buffered input frames

        Resampler(int inRate, int outRate) {
            step = (double) inRate / outRate;
            double fc = 0.5 * Math.min(1.0, (double) outRate / inRate) * 0.92;   // cycles per input sample
            half = (int) Math.ceil(12 / (2 * fc));                               // 12 zero crossings per side
            taps = 2 * half;
            table = new float[(PHASES + 1) * taps];
            double beta = 8.0, i0b = bessel0(beta);
            for (int p = 0; p <= PHASES; p++) {
                double frac = (double) p / PHASES, sum = 0;
                for (int k = 0; k < taps; k++) {
                    double t = (k - half + 1) - frac;
                    double x = 2 * fc * t;
                    double sinc = Math.abs(x) < 1e-9 ? 1 : Math.sin(Math.PI * x) / (Math.PI * x);
                    double r = t / half;
                    double win = Math.abs(r) >= 1 ? 0 : bessel0(beta * Math.sqrt(1 - r * r)) / i0b;
                    double h = sinc * win;
                    table[p * taps + k] = (float) h;
                    sum += h;
                }
                for (int k = 0; k < taps; k++) table[p * taps + k] /= (float) sum;
            }
            buf = new float[Math.max(8192, taps * 8) * 2];
            len = half - 1;                   // zero history, so output 0 lines up with input frame 0
            pos = half - 1;
        }

        private static double bessel0(double x) {
            double sum = 1, term = 1, q = x * x / 4;
            for (int k = 1; k < 60; k++) {
                term *= q / ((double) k * k);
                sum += term;
                if (term < 1e-12 * sum) break;
            }
            return sum;
        }

        void push(float[] src, int frames) {
            ensure(frames);
            System.arraycopy(src, 0, buf, len * 2, frames * 2);
            len += frames;
        }

        void pushZeros(int frames) {
            ensure(frames);
            Arrays.fill(buf, len * 2, (len + frames) * 2, 0f);
            len += frames;
        }

        private void ensure(int frames) {
            if ((len + frames) * 2 > buf.length) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, (len + frames) * 2));
        }

        /** Writes up to max frames into out starting at frame off; returns how many the buffered input allowed. */
        int pull(float[] out, int off, int max) {
            int n = 0;
            while (n < max) {
                int i0 = (int) pos;
                if (i0 + half >= len) break;
                double pf = (pos - i0) * PHASES;
                int p = (int) pf;
                float a = (float) (pf - p);
                int t0 = p * taps, t1 = t0 + taps;
                int s = (i0 - half + 1) * 2;
                float l = 0, r = 0;
                for (int k = 0; k < taps; k++) {
                    float c = table[t0 + k] + a * (table[t1 + k] - table[t0 + k]);
                    l += buf[s] * c;
                    r += buf[s + 1] * c;
                    s += 2;
                }
                int o = (off + n) * 2;
                out[o] = l;
                out[o + 1] = r;
                n++;
                pos += step;
            }
            int drop = (int) pos - half + 1;          // input frames no longer needed as history
            if (drop > 2048) {
                System.arraycopy(buf, drop * 2, buf, 0, (len - drop) * 2);
                len -= drop;
                pos -= drop;
            }
            return n;
        }
    }

    // ------------------------------------------------------------------ built-in player source
    /** Decodes an audio file and delivers interleaved stereo float frames at {@link #rate}. */
    static final class TrackSource {
        final int rate;
        final long durationUs;
        private final MediaExtractor ex = new MediaExtractor();
        private final MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        private MediaCodec dec;
        private Resampler rs;
        private boolean inEos, outEos, flushed, ready;
        private int srcRate = -1, srcCh = 2, pcm = AudioFormat.ENCODING_PCM_16BIT;
        private float[] q = new float[16384];
        private int qLen;
        private long outFrames;
        volatile boolean ended;

        TrackSource(Context ctx, Uri uri) throws IOException {
            long dur = -1;
            try {
                ex.setDataSource(ctx, uri, null);
                MediaFormat f = null;
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat t = ex.getTrackFormat(i);
                    String mime = t.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) {
                        ex.selectTrack(i);
                        f = t;
                        break;
                    }
                }
                if (f == null) throw new IOException("в файле нет звука");
                if (f.containsKey(MediaFormat.KEY_DURATION)) dur = f.getLong(MediaFormat.KEY_DURATION);
                dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
                dec.configure(f, null, null, 0);
                dec.start();
                long t0 = SystemClock.uptimeMillis();
                while (qLen == 0 && !outEos && SystemClock.uptimeMillis() - t0 < 3000) step();
                if (srcRate <= 0 || qLen == 0) throw new IOException("не удалось прочитать трек");
            } catch (IOException | RuntimeException e) {
                release();
                if (e instanceof IOException) throw (IOException) e;
                throw new IOException("формат не поддерживается (" + e.getMessage() + ")", e);
            }
            durationUs = dur;
            rate = srcRate == 44100 || srcRate == 48000 ? srcRate : 48000;
            rs = rate != srcRate ? new Resampler(srcRate, rate) : null;
            ready = true;
        }

        /** Fills frames stereo frames at {@link #rate}; silence once the track is over. */
        void read(float[] out, int frames) {
            int n = 0, guard = 0;
            while (n < frames && guard++ < 10000) {
                if (rs == null) {
                    if (qLen == 0 && !refill()) break;
                    int k = Math.min(qLen, frames - n);
                    System.arraycopy(q, 0, out, n * 2, k * 2);
                    qLen -= k;
                    System.arraycopy(q, k * 2, q, 0, qLen * 2);
                    n += k;
                } else {
                    n += rs.pull(out, n, frames - n);
                    if (n >= frames) break;
                    if (qLen == 0 && !refill()) {
                        if (flushed) break;
                        rs.pushZeros(rs.half + 1);         // let the filter tail out
                        flushed = true;
                        continue;
                    }
                    rs.push(q, qLen);
                    qLen = 0;
                }
            }
            if (n < frames) {
                Arrays.fill(out, n * 2, frames * 2, 0f);
                if (outEos && qLen == 0 && (rs == null || flushed)) ended = true;
            }
            outFrames += n;
        }

        long positionMs() { return outFrames * 1000 / rate; }

        private boolean refill() {
            int guard = 0;
            while (qLen == 0 && !outEos && guard++ < 500) step();
            return qLen > 0;
        }

        private void step() {
            if (!inEos) {
                int ii = dec.dequeueInputBuffer(2000);
                if (ii >= 0) {
                    ByteBuffer b = dec.getInputBuffer(ii);
                    int n = b != null ? ex.readSampleData(b, 0) : -1;
                    if (n < 0) {
                        dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inEos = true;
                    } else {
                        dec.queueInputBuffer(ii, 0, n, Math.max(0, ex.getSampleTime()), 0);
                        ex.advance();
                    }
                }
            }
            int oi = dec.dequeueOutputBuffer(bi, 2000);
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                setFormat(dec.getOutputFormat());
            } else if (oi >= 0) {
                if (srcRate < 0) setFormat(dec.getOutputFormat());
                ByteBuffer o = dec.getOutputBuffer(oi);
                if (o != null && bi.size > 0) {
                    o.position(bi.offset);
                    o.limit(bi.offset + bi.size);
                    append(o.slice().order(ByteOrder.LITTLE_ENDIAN));
                }
                dec.releaseOutputBuffer(oi, false);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
            }
        }

        private void setFormat(MediaFormat f) {
            int sr = f.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? f.getInteger(MediaFormat.KEY_SAMPLE_RATE) : srcRate;
            if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = Math.max(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
            pcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ? f.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
            if (srcRate > 0 && sr != srcRate && sr > 0) {      // rate changed mid-stream (e.g. HE-AAC): re-plan
                qLen = 0;
                if (ready) rs = sr != rate ? new Resampler(sr, rate) : null;
            }
            srcRate = sr;
        }

        private void append(ByteBuffer b) {
            int bps = pcm == AudioFormat.ENCODING_PCM_FLOAT || pcm == AudioFormat.ENCODING_PCM_32BIT ? 4
                    : pcm == AudioFormat.ENCODING_PCM_24BIT_PACKED ? 3 : pcm == AudioFormat.ENCODING_PCM_8BIT ? 1 : 2;
            int frames = b.remaining() / (bps * srcCh);
            if ((qLen + frames) * 2 > q.length) q = Arrays.copyOf(q, Math.max(q.length * 2, (qLen + frames) * 2));
            int o = qLen * 2;
            for (int i = 0; i < frames; i++) {
                float l = sample(b), r = srcCh > 1 ? sample(b) : l;
                for (int c = 2; c < srcCh; c++) sample(b);
                q[o++] = l;
                q[o++] = r;
            }
            qLen += frames;
        }

        private float sample(ByteBuffer b) {
            switch (pcm) {
                case AudioFormat.ENCODING_PCM_FLOAT:
                    return b.getFloat();
                case AudioFormat.ENCODING_PCM_32BIT:
                    return b.getInt() / 2147483648f;
                case AudioFormat.ENCODING_PCM_24BIT_PACKED: {
                    int v = (b.get() & 0xff) | (b.get() & 0xff) << 8 | b.get() << 16;
                    return v / 8388608f;
                }
                case AudioFormat.ENCODING_PCM_8BIT:
                    return ((b.get() & 0xff) - 128) / 128f;
                default:
                    return b.getShort() / 32768f;
            }
        }

        void release() {
            if (dec != null) {
                try { dec.stop(); } catch (Exception ignored) { }
                try { dec.release(); } catch (Exception ignored) { }
                dec = null;
            }
            try { ex.release(); } catch (Exception ignored) { }
        }
    }
}
