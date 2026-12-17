package az.boris.playbackcam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;

/** Small custom views for the "pro / cinema" look. */
final class Ui {
    static final int BG = 0xFF0E0F11;
    static final int PANEL = 0xCC16181C;
    static final int TEXT = 0xFFE6E6E6;
    static final int DIM = 0xFF8A8F98;
    static final int ACCENT = 0xFFFFC233;   // amber
    static final int RED = 0xFFFF3B30;

    private Ui() { }

    static float dp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    /** Thin-bordered pill button. */
    static Button pill(Context c, String text) {
        Button b = new Button(c);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight((int) dp(c, 34));
        int ph = (int) dp(c, 12), pv = (int) dp(c, 6);
        b.setPadding(ph, pv, ph, pv);
        b.setStateListAnimator(null);
        b.setGravity(Gravity.CENTER);
        style(b, false);
        return b;
    }

    static void style(Button b, boolean active) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(b.getContext(), 17));
        g.setColor(active ? 0x33FFC233 : 0x66000000);
        g.setStroke((int) dp(b.getContext(), 1), active ? ACCENT : 0x55FFFFFF);
        b.setBackground(g);
        b.setTextColor(active ? ACCENT : TEXT);
    }

    /** Round record button: white ring, red dot that turns into a rounded square while recording. */
    static final class RecButton extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean rec;

        RecButton(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(dp(c, 4));
            ring.setColor(Color.WHITE);
            fill.setColor(RED);
            setClickable(true);
            setContentDescription("REC");
        }

        void setRecording(boolean r) { rec = r; invalidate(); }

        @Override protected void onDraw(Canvas cv) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = Math.min(cx, cy);
            ring.setAlpha(isEnabled() ? 255 : 110);
            cv.drawCircle(cx, cy, r - ring.getStrokeWidth() / 2f - 1, ring);
            if (rec) {
                float s = r * 0.42f;
                cv.drawRoundRect(new RectF(cx - s, cy - s, cx + s, cy + s), dp(getContext(), 6), dp(getContext(), 6), fill);
            } else {
                cv.drawCircle(cx, cy, r * 0.72f, fill);
            }
        }
    }

    /** Horizontal segmented peak meter, -48..0 dBFS, with slow decay. */
    static final class LevelMeter extends View {
        private static final int SEG = 32;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String name;
        private float db = -100, peakHold = -100;
        private long holdUntil;

        LevelMeter(Context c, String name) {
            super(c);
            this.name = name;
            label.setColor(DIM);
            label.setTextSize(dp(c, 10));
            label.setTypeface(Typeface.MONOSPACE);
        }

        /** @param lin peak 0..1 */
        void push(float lin) {
            float d = lin <= 0.00001f ? -100 : (float) (20 * Math.log10(lin));
            db = d > db ? d : db - 1.2f;                 // fast attack, ~36 dB/s release at 30 fps
            long now = System.currentTimeMillis();
            if (d >= peakHold || now > holdUntil) { peakHold = Math.max(d, db); holdUntil = now + 1200; }
            invalidate();
        }

        @Override protected void onDraw(Canvas cv) {
            float lw = dp(getContext(), 26);                 // same label column for L / R / MIC
            cv.drawText(name, 0, getHeight() * 0.78f, label);
            float x0 = lw, w = getWidth() - lw, h = getHeight();
            float gap = dp(getContext(), 1.5f), sw = (w - gap * (SEG - 1)) / SEG;
            int lit = Math.round(SEG * Math.max(0, Math.min(1, (db + 48) / 48f)));
            int hold = Math.round(SEG * Math.max(0, Math.min(1, (peakHold + 48) / 48f))) - 1;
            for (int i = 0; i < SEG; i++) {
                float segDb = -48 + 48f * (i + 1) / SEG;
                int col = segDb > -3 ? RED : segDb > -12 ? ACCENT : 0xFF34C759;
                boolean on = i < lit || i == hold;
                p.setColor(on ? col : (col & 0x00FFFFFF) | 0x26000000);
                float x = x0 + i * (sw + gap);
                cv.drawRect(x, h * 0.2f, x + sw, h * 0.8f, p);
            }
        }
    }

    /** Round gallery button: thumbnail of the last clip, or a play glyph while there is none. */
    static final class ThumbButton extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint img = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix m = new Matrix();
        private final Path tri = new Path();
        private Bitmap bmp;
        private BitmapShader shader;

        ThumbButton(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(dp(c, 2));
            ring.setColor(Color.WHITE);
            bg.setColor(0x66000000);
            glyph.setColor(TEXT);
            setClickable(true);
            setContentDescription("Галерея");
        }

        void setImage(Bitmap b) {
            bmp = b;
            shader = b != null ? new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) : null;
            img.setShader(shader);
            invalidate();
        }

        @Override public void setEnabled(boolean e) { super.setEnabled(e); invalidate(); }

        @Override protected void onDraw(Canvas cv) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - ring.getStrokeWidth();
            if (bmp != null && shader != null) {
                float s = 2 * r / Math.min(bmp.getWidth(), bmp.getHeight());   // centre-crop into the circle
                m.setScale(s, s);
                m.postTranslate(cx - bmp.getWidth() * s / 2f, cy - bmp.getHeight() * s / 2f);
                shader.setLocalMatrix(m);
                img.setAlpha(isEnabled() ? 255 : 110);
                cv.drawCircle(cx, cy, r, img);
            } else {
                cv.drawCircle(cx, cy, r, bg);
                float g = r * 0.4f;
                tri.reset();
                tri.moveTo(cx - g * 0.6f, cy - g);
                tri.lineTo(cx + g, cy);
                tri.lineTo(cx - g * 0.6f, cy + g);
                tri.close();
                glyph.setAlpha(isEnabled() ? 255 : 110);
                cv.drawPath(tri, glyph);
            }
            ring.setAlpha(isEnabled() ? 230 : 90);
            cv.drawCircle(cx, cy, r, ring);
        }
    }

    /** Rule-of-thirds grid plus a thin frame. */
    static final class GridOverlay extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        GridOverlay(Context c) {
            super(c);
            p.setColor(0x66FFFFFF);
            p.setStrokeWidth(dp(c, 1));
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            for (int i = 1; i < 3; i++) {
                cv.drawLine(w * i / 3f, 0, w * i / 3f, h, p);
                cv.drawLine(0, h * i / 3f, w, h * i / 3f, p);
            }
            float c = dp(getContext(), 10);
            cv.drawLine(w / 2 - c, h / 2, w / 2 + c, h / 2, p);
            cv.drawLine(w / 2, h / 2 - c, w / 2, h / 2 + c, p);
        }
    }
}
