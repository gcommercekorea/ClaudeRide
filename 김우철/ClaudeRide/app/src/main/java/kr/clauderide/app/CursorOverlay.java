package kr.clauderide.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * A mouse-like pointer drawn over every app so the user can see where Claude is about to tap.
 * The window is not touchable, so real and injected touches pass straight through it.
 * Worker-thread methods only post to the main thread; the view itself is touched on the main thread only.
 */
final class CursorOverlay {

    private static final long FADE_OUT_DELAY_MS = 1500;

    private final Context ctx;
    private final WindowManager wm;
    private final Handler main;
    private final float density;
    private CursorView view;

    // Last target the agent thread sent; -1 means "hidden, start next move from the screen centre".
    private volatile float lastX = -1, lastY = -1;

    private final Runnable fadeOut = () -> {
        if (view != null) view.fadeOut();
        lastX = -1;
        lastY = -1;
    };

    CursorOverlay(Context ctx, WindowManager wm, Handler main) {
        this.ctx = ctx;
        this.wm = wm;
        this.main = main;
        this.density = ctx.getResources().getDisplayMetrics().density;
    }

    /** Adds the full-screen overlay window. Main thread. */
    void attach() {
        view = new CursorView(ctx);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        try {
            wm.addView(view, lp);
        } catch (Exception e) {
            view = null;
        }
    }

    /** Removes the overlay window. Main thread. */
    void detach() {
        main.removeCallbacks(fadeOut);
        if (view != null) {
            try { wm.removeView(view); } catch (Exception ignored) { }
            view = null;
        }
    }

    private float[] center() {
        Rect b = wm.getMaximumWindowMetrics().getBounds();
        return new float[]{b.width() / 2f, b.height() / 2f};
    }

    /**
     * Glides the pointer to (x, y) in screen pixels and shows a label next to it.
     * Returns how long the glide takes, so the caller can wait before touching.
     */
    long moveTo(float x, float y, String label) {
        float fx = lastX, fy = lastY;
        if (fx < 0) {
            float[] c = center();
            fx = c[0];
            fy = c[1];
        }
        double distDp = Math.hypot(x - fx, y - fy) / density;
        long dur = (long) Math.max(180, Math.min(480, 160 + distDp * 0.45));
        lastX = x;
        lastY = y;
        final float sx = fx, sy = fy;
        main.post(() -> {
            main.removeCallbacks(fadeOut);
            if (view != null) view.glide(sx, sy, x, y, dur, false, label);
        });
        return dur;
    }

    /** Shows a tap ripple at (x, y); holdMs > 0 keeps a "finger down" dot for a long press. */
    void press(float x, float y, long holdMs) {
        main.post(() -> { if (view != null) view.press(x, y, holdMs); });
    }

    /** Moves the pointer along a swipe, in step with the real gesture. */
    void drag(float x1, float y1, float x2, float y2, long ms) {
        lastX = x2;
        lastY = y2;
        main.post(() -> {
            main.removeCallbacks(fadeOut);
            if (view != null) view.glide(x1, y1, x2, y2, ms, true, null);
        });
    }

    /** Shows a label at the pointer (appearing at the screen centre if hidden). */
    void label(String text) {
        float x = lastX, y = lastY;
        if (x < 0) {
            float[] c = center();
            x = c[0];
            y = c[1];
            lastX = x;
            lastY = y;
        }
        final float fx = x, fy = y;
        main.post(() -> {
            main.removeCallbacks(fadeOut);
            if (view != null) view.showAt(fx, fy, text);
        });
    }

    /** Draws a ring around (x, y) for a few seconds with an optional label (Claude pointing something out). */
    void highlight(float x, float y, float radius, String label) {
        main.post(() -> {
            main.removeCallbacks(fadeOut);
            if (view != null) view.ring(x, y, radius > 0 ? radius : 0, label);
        });
    }

    /** Hides the pointer for a screenshot so Claude never sees it. */
    void setHidden(boolean hidden) {
        main.post(() -> { if (view != null) view.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE); });
    }

    /** Fades the pointer out a moment after the task ends. */
    void fadeOutLater() {
        main.post(() -> {
            main.removeCallbacks(fadeOut);
            main.postDelayed(fadeOut, FADE_OUT_DELAY_MS);
        });
    }

    // ------------------------------------------------------------------------------------ view

    private static final class CursorView extends View {
        private static final int ORANGE = 0xFFD97757;

        private final float d;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trail = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bubble = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();
        private final RectF rect = new RectF();
        private final int[] loc = new int[2];

        // Movement (screen pixels).
        private float fromX, fromY, toX, toY;
        private long moveStart, moveDur;
        private boolean dragging;

        // Show / hide fade.
        private boolean shown;
        private long fadeStart = -10_000;

        // Press ripple.
        private float pressX, pressY;
        private long pressStart = -10_000, pressHold;

        // Label bubble.
        private String label;
        private long labelUntil;

        // Highlight ring.
        private float ringX, ringY, ringR;
        private String ringLabel;
        private long ringUntil;
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CursorView(Context c) {
            super(c);
            d = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1, c.getResources().getDisplayMetrics());

            fill.setColor(ORANGE);
            fill.setStyle(Paint.Style.FILL);
            fill.setShadowLayer(4 * d, 0, 2 * d, 0x66000000);
            outline.setColor(Color.WHITE);
            outline.setStyle(Paint.Style.STROKE);
            outline.setStrokeWidth(2 * d);
            outline.setStrokeJoin(Paint.Join.ROUND);
            ring.setColor(ORANGE);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3 * d);
            dot.setColor(ORANGE);
            dot.setStyle(Paint.Style.FILL);
            trail.setColor(ORANGE);
            trail.setStyle(Paint.Style.STROKE);
            trail.setStrokeWidth(6 * d);
            trail.setStrokeCap(Paint.Cap.ROUND);
            bubble.setColor(0xE61F1B16);
            text.setColor(Color.WHITE);
            text.setTextSize(13 * TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1,
                    c.getResources().getDisplayMetrics()));

            // Classic mouse-pointer arrow, tip at (0, 0).
            float s = 1.5f * d;
            arrow.moveTo(0, 0);
            arrow.lineTo(0, 18 * s);
            arrow.lineTo(4.5f * s, 13.8f * s);
            arrow.lineTo(7.6f * s, 20.6f * s);
            arrow.lineTo(10.4f * s, 19.4f * s);
            arrow.lineTo(7.3f * s, 12.6f * s);
            arrow.lineTo(13f * s, 12.6f * s);
            arrow.close();
        }

        private void appear(long now) {
            if (!shown) {
                shown = true;
                fadeStart = now;
            }
        }

        void glide(float x1, float y1, float x2, float y2, long dur, boolean drag, String newLabel) {
            long now = SystemClock.uptimeMillis();
            appear(now);
            fromX = x1;
            fromY = y1;
            toX = x2;
            toY = y2;
            moveStart = now;
            moveDur = dur;
            dragging = drag;
            if (newLabel != null) setLabel(newLabel, now);
            invalidate();
        }

        void press(float x, float y, long hold) {
            long now = SystemClock.uptimeMillis();
            appear(now);
            pressX = x;
            pressY = y;
            pressStart = now;
            pressHold = hold;
            invalidate();
        }

        void showAt(float x, float y, String newLabel) {
            long now = SystemClock.uptimeMillis();
            if (!shown) {
                fromX = toX = x;
                fromY = toY = y;
                moveDur = 0;
            }
            appear(now);
            setLabel(newLabel, now);
            invalidate();
        }

        void ring(float x, float y, float r, String text) {
            ringX = x;
            ringY = y;
            ringR = r > 0 ? r : 48 * d;
            ringLabel = text;
            ringUntil = SystemClock.uptimeMillis() + 3500;
            invalidate();
        }

        void fadeOut() {
            if (shown) {
                shown = false;
                fadeStart = SystemClock.uptimeMillis();
                invalidate();
            }
        }

        private void setLabel(String s, long now) {
            label = s;
            labelUntil = now + 1800;
        }

        private static float easeInOut(float t) {
            return t < 0.5f ? 4 * t * t * t : 1 - (float) Math.pow(-2 * t + 2, 3) / 2;
        }

        private static int a(float base, float alpha) {
            return Math.max(0, Math.min(255, (int) (base * alpha)));
        }

        @Override
        protected void onDraw(Canvas c) {
            long now = SystemClock.uptimeMillis();
            boolean animating = false;

            // Highlight ring, drawn even when the pointer is hidden.
            long ringLeft = ringUntil - now;
            if (ringLeft > 0) {
                getLocationOnScreen(loc);
                float ra = Math.min(1f, ringLeft / 400f);
                float pulse = 1f + 0.06f * (float) Math.sin(now / 160.0);
                ringPaint.setStyle(Paint.Style.STROKE);
                ringPaint.setStrokeWidth(4 * d);
                ringPaint.setColor(0xFFD97757);
                ringPaint.setAlpha((int) (240 * ra));
                c.drawCircle(ringX - loc[0], ringY - loc[1], ringR * pulse, ringPaint);
                if (ringLabel != null && !ringLabel.isEmpty()) {
                    float tw = text.measureText(ringLabel), pad = 8 * d;
                    float bx = ringX - loc[0] - tw / 2f - pad, by = ringY - loc[1] + ringR + 8 * d;
                    rect.set(bx, by, bx + tw + 2 * pad, by + text.getTextSize() + 1.4f * pad);
                    bubble.setAlpha((int) (230 * ra));
                    c.drawRoundRect(rect, 10 * d, 10 * d, bubble);
                    text.setAlpha((int) (255 * ra));
                    c.drawText(ringLabel, bx + pad, rect.centerY() - (text.descent() + text.ascent()) / 2f, text);
                }
                postInvalidateOnAnimation();
            }

            float fade = Math.min(1f, (now - fadeStart) / (shown ? 150f : 400f));
            float alpha = shown ? fade : 1f - fade;
            if (fade < 1f) animating = true;
            if (alpha <= 0f) return;

            getLocationOnScreen(loc);
            float t = moveDur <= 0 ? 1f : Math.min(1f, (now - moveStart) / (float) moveDur);
            if (t < 1f) animating = true;
            float e = dragging ? t : easeInOut(t);
            float cx = fromX + (toX - fromX) * e - loc[0];
            float cy = fromY + (toY - fromY) * e - loc[1];

            // Swipe: a fading trail and a "finger" dot travelling with the pointer.
            if (dragging) {
                long after = now - (moveStart + moveDur);
                float ta = after <= 0 ? 1f : Math.max(0f, 1f - after / 350f);
                if (ta > 0f) {
                    trail.setAlpha(a(110 * ta, alpha));
                    c.drawLine(fromX - loc[0], fromY - loc[1], cx, cy, trail);
                    dot.setAlpha(a(150 * ta, alpha));
                    c.drawCircle(cx, cy, 12 * d, dot);
                    animating = true;
                }
            }

            // Tap: a dot while the finger is down, then an expanding ring.
            long pe = now - pressStart;
            float px = pressX - loc[0], py = pressY - loc[1];
            if (pe < pressHold) {
                float pulse = 1f + 0.15f * (float) Math.sin(pe / 90.0);
                dot.setAlpha(a(140, alpha));
                c.drawCircle(px, py, 14 * d * pulse, dot);
                animating = true;
            }
            long re = pe - pressHold;
            if (re >= 0 && re < 450) {
                float rt = re / 450f;
                ring.setAlpha(a(230 * (1f - rt), alpha));
                c.drawCircle(px, py, (8 + 28 * rt) * d, ring);
                dot.setAlpha(a(150 * (1f - rt), alpha));
                c.drawCircle(px, py, 9 * d * (1f - rt * 0.5f), dot);
                animating = true;
            }

            // Pointer arrow.
            c.save();
            c.translate(cx, cy);
            fill.setAlpha(a(255, alpha));
            outline.setAlpha(a(255, alpha));
            c.drawPath(arrow, fill);
            c.drawPath(arrow, outline);
            c.restore();

            // Label bubble below-right of the pointer, kept on screen.
            if (label != null && !label.isEmpty()) {
                long left = labelUntil - now;
                if (left > 0) {
                    float la = Math.min(1f, left / 300f) * alpha;
                    float pad = 8 * d;
                    float tw = text.measureText(label);
                    float w = tw + pad * 2, h = text.getTextSize() + pad * 1.4f;
                    float bx = cx + 18 * d, by = cy + 30 * d;
                    if (bx + w > getWidth() - 4 * d) bx = Math.max(4 * d, cx - w - 8 * d);
                    if (by + h > getHeight() - 4 * d) by = Math.max(4 * d, cy - h - 8 * d);
                    rect.set(bx, by, bx + w, by + h);
                    bubble.setAlpha(a(230, la));
                    c.drawRoundRect(rect, 10 * d, 10 * d, bubble);
                    text.setAlpha(a(255, la));
                    c.drawText(label, bx + pad, by + h / 2f - (text.descent() + text.ascent()) / 2f, text);
                    animating = true;
                }
            }

            if (animating) postInvalidateOnAnimation();
        }
    }
}
