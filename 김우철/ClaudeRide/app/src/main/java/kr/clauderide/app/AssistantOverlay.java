package kr.clauderide.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The assistant's on-screen presence:
 * - a small orange spark icon at the edge (no text). Tap: call Claude (or stop while it works). Long-press: turn
 *   listening on/off. Drag: move it. It can be hidden entirely, so nothing shows until Claude is called.
 * - a glowing orb in the middle of the screen that appears when Claude is called and pulses with the user's voice,
 *   with what was heard written underneath.
 * Public methods may be called from any thread.
 */
final class AssistantOverlay {

    interface Actions {
        void onBubbleTap();
        void onBubbleLongPress();
        void onOrbTap();
        void onStopTap();
    }

    static final int BAR_LISTENING = 0, BAR_THINKING = 1, BAR_SPEAKING = 2;

    static final int ORANGE = 0xFFD97757;

    private final Context ctx;
    private final WindowManager wm;
    private final Handler main;
    private final Actions actions;

    private SparkBubble bubble;
    private WindowManager.LayoutParams bubbleLp;
    private boolean bubbleHidden;

    private LinearLayout orbRoot;
    private OrbView orb;
    private TextView caption;
    private WindowManager.LayoutParams orbLp;
    private volatile boolean orbVisible;
    private final Runnable hideOrb = this::hideOrbNow;

    // Session bar (top pill: voice bars | stop) and the caption bubble under it.
    private LinearLayout bar;
    private VoiceBars bars;
    private WindowManager.LayoutParams barLp;
    private TextView barCaption;
    private WindowManager.LayoutParams captionLp;
    private volatile boolean barVisible;
    private final Runnable hideCaption = () -> { if (barCaption != null) barCaption.setVisibility(View.GONE); };

    AssistantOverlay(Context ctx, WindowManager wm, Handler main, Actions actions) {
        this.ctx = ctx;
        this.wm = wm;
        this.main = main;
        this.actions = actions;
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------------------------------ setup

    /** Main thread. */
    void attach(boolean hideBubble) {
        bubbleHidden = hideBubble;
        createOrb();
        createBar();
        createBubble();
    }

    /** Main thread. */
    void detach() {
        main.removeCallbacks(hideOrb);
        try { if (bubble != null) wm.removeView(bubble); } catch (Exception ignored) { }
        try { if (orbRoot != null) wm.removeView(orbRoot); } catch (Exception ignored) { }
        try { if (bar != null) wm.removeView(bar); } catch (Exception ignored) { }
        try { if (barCaption != null) wm.removeView(barCaption); } catch (Exception ignored) { }
        bubble = null;
        orbRoot = null;
        bar = null;
        barCaption = null;
    }

    private void createBubble() {
        bubble = new SparkBubble(ctx);
        int size = dp(48);
        bubbleLp = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        bubbleLp.gravity = Gravity.TOP | Gravity.END;
        // Default: bottom right (above the navigation bar); a dragged/moved position is remembered.
        android.content.SharedPreferences p = ctx.getSharedPreferences(MainActivity.PREFS, 0);
        bubbleLp.x = p.getInt(KEY_BUBBLE_X, dp(6));
        bubbleLp.y = p.getInt(KEY_BUBBLE_Y, defaultBubbleY());
        clampBubble();
        bubble.setOnTouchListener(new View.OnTouchListener() {
            final int slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
            float sx, sy;
            int ox, oy;
            boolean dragging, longPressed;
            final Runnable longPress = () -> {
                longPressed = true;
                bubble.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                actions.onBubbleLongPress();
            };

            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX(); sy = e.getRawY(); ox = bubbleLp.x; oy = bubbleLp.y;
                        dragging = false; longPressed = false;
                        main.postDelayed(longPress, 550);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!dragging && Math.hypot(e.getRawX() - sx, e.getRawY() - sy) > slop) {
                            dragging = true;
                            main.removeCallbacks(longPress);
                        }
                        if (dragging) {
                            bubbleLp.x = ox - (int) (e.getRawX() - sx);
                            bubbleLp.y = oy + (int) (e.getRawY() - sy);
                            try { wm.updateViewLayout(bubble, bubbleLp); } catch (Exception ignored) { }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        main.removeCallbacks(longPress);
                        if (dragging) {
                            clampBubble();
                            try { wm.updateViewLayout(bubble, bubbleLp); } catch (Exception ignored) { }
                            saveBubblePos();
                        }
                        if (!dragging && !longPressed) actions.onBubbleTap();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        main.removeCallbacks(longPress);
                        return true;
                }
                return false;
            }
        });
        bubble.setVisibility(bubbleHidden ? View.GONE : View.VISIBLE);
        if (bubbleHidden) bubbleLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        try { wm.addView(bubble, bubbleLp); } catch (Exception e) { bubble = null; }
    }

    static final String KEY_BUBBLE_X = "bubble_x", KEY_BUBBLE_Y = "bubble_y";

    private int defaultBubbleY() {
        return screenWH()[1] - dp(48) - dp(160);
    }

    /** Current screen size; on a foldable it changes between the cover and the main screen. */
    private int[] screenWH() {
        try {
            android.graphics.Rect b = wm.getCurrentWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) return new int[]{b.width(), b.height()};
        } catch (Exception ignored) { }
        android.util.DisplayMetrics m = ctx.getResources().getDisplayMetrics();
        return new int[]{m.widthPixels, m.heightPixels};
    }

    /** Keeps the icon fully on the screen (it could be dragged past an edge and get lost). */
    private void clampBubble() {
        int[] s = screenWH();
        int size = dp(48);
        bubbleLp.x = Math.max(0, Math.min(s[0] - size, bubbleLp.x));
        bubbleLp.y = Math.max(dp(24), Math.min(s[1] - size - dp(48), bubbleLp.y));
    }

    /**
     * The screen changed (fold/unfold, rotation): a position saved on the bigger screen could leave the icon
     * outside the smaller one, so the call button seemed to disappear. Pull it back on screen. Any thread.
     */
    void refitBubble() {
        main.post(() -> {
            if (bubble == null || bubbleLp == null) return;
            clampBubble();
            try { wm.updateViewLayout(bubble, bubbleLp); } catch (Exception ignored) { }
        });
    }

    private void saveBubblePos() {
        ctx.getSharedPreferences(MainActivity.PREFS, 0).edit()
                .putInt(KEY_BUBBLE_X, bubbleLp.x).putInt(KEY_BUBBLE_Y, bubbleLp.y).apply();
    }

    /**
     * Moves the small icon to a spot on the screen (voice request "아이콘 오른쪽 아래로 옮겨 줘").
     * where: bottom_right, bottom_left, middle_right, middle_left, top_right, top_left. Main thread.
     */
    boolean bubbleHidden() { return bubbleHidden; }

    boolean moveBubble(String where) {
        if (bubble == null || bubbleLp == null) return false;
        int[] s = screenWH();
        int size = dp(48);
        String w = where == null ? "" : where;
        bubbleLp.x = w.endsWith("left") ? s[0] - size - dp(6) : dp(6); // gravity END: x counts from the right
        if (w.startsWith("top")) bubbleLp.y = s[1] / 6;
        else if (w.startsWith("middle")) bubbleLp.y = s[1] * 2 / 5;
        else bubbleLp.y = defaultBubbleY();
        clampBubble();
        try { wm.updateViewLayout(bubble, bubbleLp); } catch (Exception ignored) { }
        saveBubblePos();
        return true;
    }

    private void createOrb() {
        orbRoot = new LinearLayout(ctx);
        orbRoot.setOrientation(LinearLayout.VERTICAL);
        orbRoot.setGravity(Gravity.CENTER_HORIZONTAL);
        orb = new OrbView(ctx);
        orbRoot.addView(orb, new LinearLayout.LayoutParams(dp(190), dp(190)));
        caption = new TextView(ctx);
        caption.setTextColor(Color.WHITE);
        caption.setTextSize(16);
        caption.setGravity(Gravity.CENTER);
        caption.setMaxWidth(dp(300));
        caption.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xD91F1B16);
        bg.setCornerRadius(dp(16));
        caption.setBackground(bg);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(4);
        orbRoot.addView(caption, clp);
        orbRoot.setOnClickListener(v -> actions.onOrbTap());
        orbRoot.setVisibility(View.GONE);

        orbLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        orbLp.gravity = Gravity.CENTER;
        try { wm.addView(orbRoot, orbLp); } catch (Exception e) { orbRoot = null; }
    }

    private void createBar() {
        bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2141414);
        bg.setCornerRadius(dp(24));
        bar.setBackground(bg);
        bar.setPadding(dp(14), dp(6), dp(10), dp(6));
        bar.setElevation(dp(6));
        bars = new VoiceBars(ctx);
        bar.addView(bars, new LinearLayout.LayoutParams(dp(34), dp(30)));
        View divider = new View(ctx);
        divider.setBackgroundColor(0x40FFFFFF);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(1), dp(20));
        dlp.leftMargin = dp(12);
        dlp.rightMargin = dp(6);
        bar.addView(divider, dlp);
        TextView stop = new TextView(ctx);
        stop.setText("■");
        stop.setTextColor(0xFFFF5A52);
        stop.setTextSize(18);
        stop.setGravity(Gravity.CENTER);
        stop.setPadding(dp(8), 0, dp(8), dp(2));
        stop.setContentDescription("대화 끝내기");
        stop.setOnClickListener(v -> actions.onStopTap());
        bar.addView(stop, new LinearLayout.LayoutParams(dp(36), dp(34)));
        bar.setVisibility(View.GONE);
        barLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        barLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        barLp.y = dp(34);
        try { wm.addView(bar, barLp); } catch (Exception e) { bar = null; }

        barCaption = new TextView(ctx);
        barCaption.setTextColor(Color.WHITE);
        barCaption.setTextSize(16);
        barCaption.setMaxWidth(dp(320));
        barCaption.setMaxLines(4);
        barCaption.setEllipsize(android.text.TextUtils.TruncateAt.START);
        barCaption.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(0xF2141414);
        cbg.setCornerRadius(dp(18));
        barCaption.setBackground(cbg);
        barCaption.setVisibility(View.GONE);
        captionLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        captionLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        captionLp.y = dp(86);
        try { wm.addView(barCaption, captionLp); } catch (Exception e) { barCaption = null; }
    }

    // ------------------------------------------------------------------------------------ session bar

    boolean barVisible() { return barVisible; }

    void showSessionBar() {
        barVisible = true;
        main.post(() -> {
            if (bar == null) return;
            bar.setVisibility(View.VISIBLE);
            barLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            try { wm.updateViewLayout(bar, barLp); } catch (Exception ignored) { }
        });
    }

    void hideSessionBar() {
        barVisible = false;
        main.post(() -> {
            main.removeCallbacks(hideCaption);
            if (barCaption != null) barCaption.setVisibility(View.GONE);
            if (bar == null) return;
            bar.setVisibility(View.GONE);
            barLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            try { wm.updateViewLayout(bar, barLp); } catch (Exception ignored) { }
        });
    }

    void setBarMode(int mode) {
        main.post(() -> { if (bars != null) bars.setMode(mode); });
    }

    void setBarLevel(float rmsDb) {
        if (!barVisible) return;
        float l = Math.max(0f, Math.min(1f, (rmsDb + 2f) / 12f));
        main.post(() -> { if (bars != null) bars.setLevel(l); });
    }

    /** Caption under the bar: what the user is saying (user=true) or what Claude says/does. */
    void setBarCaption(String text, boolean user, long holdMs) {
        if (!barVisible) return;
        main.post(() -> {
            if (barCaption == null) return;
            main.removeCallbacks(hideCaption);
            if (text == null || text.isEmpty()) {
                barCaption.setVisibility(View.GONE);
                return;
            }
            barCaption.setText(text);
            barCaption.setTextColor(user ? Color.WHITE : 0xFFFFD2C2);
            barCaption.setVisibility(View.VISIBLE);
            if (holdMs > 0) main.postDelayed(hideCaption, holdMs);
        });
    }

    // ------------------------------------------------------------------------------------ bubble

    void setBubbleHidden(boolean hidden) {
        main.post(() -> {
            bubbleHidden = hidden;
            if (bubble == null) return;
            bubble.setVisibility(hidden ? View.GONE : View.VISIBLE);
            if (hidden) bubbleLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            else bubbleLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            try { wm.updateViewLayout(bubble, bubbleLp); } catch (Exception ignored) { }
        });
    }

    void setListening(boolean on) {
        main.post(() -> { if (bubble != null) bubble.setListening(on); });
    }

    void setWorking(boolean on) {
        main.post(() -> { if (bubble != null) bubble.setWorking(on); });
    }

    // ------------------------------------------------------------------------------------ orb

    boolean orbVisible() { return orbVisible; }

    /** Shows the orb with a caption; hides it again after autoHideMs (0 = stay until hideOrb). */
    void showOrb(String text, long autoHideMs) {
        orbVisible = true;
        main.post(() -> {
            if (orbRoot == null) return;
            main.removeCallbacks(hideOrb);
            caption.setText(text);
            caption.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
            if (orbRoot.getVisibility() != View.VISIBLE) {
                orbRoot.setVisibility(View.VISIBLE);
                orb.appear();
                orbLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                try { wm.updateViewLayout(orbRoot, orbLp); } catch (Exception ignored) { }
            }
            if (autoHideMs > 0) main.postDelayed(hideOrb, autoHideMs);
        });
    }

    /** Updates the caption if the orb is showing. */
    void setCaption(String text) {
        if (!orbVisible) return;
        main.post(() -> {
            if (caption == null) return;
            caption.setText(text);
            caption.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
        });
    }

    /** Microphone level (SpeechRecognizer RMS dB, roughly -2..10) to animate the orb. */
    void setLevel(float rmsDb) {
        if (!orbVisible) return;
        float l = Math.max(0f, Math.min(1f, (rmsDb + 2f) / 12f));
        main.post(() -> { if (orb != null) orb.setLevel(l); });
    }

    void hideOrb() {
        main.post(this::hideOrbNow);
    }

    private void hideOrbNow() {
        orbVisible = false;
        main.removeCallbacks(hideOrb);
        if (orbRoot == null) return;
        orbRoot.setVisibility(View.GONE);
        orbLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        try { wm.updateViewLayout(orbRoot, orbLp); } catch (Exception ignored) { }
    }

    /** Hides everything for a screenshot so Claude never sees it. */
    void setHiddenForCapture(boolean hidden) {
        main.post(() -> {
            int v = hidden ? View.INVISIBLE : View.VISIBLE;
            if (bubble != null && !bubbleHidden) bubble.setVisibility(v);
            if (orbRoot != null && orbVisible) orbRoot.setVisibility(v);
            if (bar != null && barVisible) bar.setVisibility(v);
            if (barCaption != null && barCaption.getVisibility() != View.GONE) barCaption.setVisibility(v);
        });
    }

    /**
     * While Claude taps or swipes, the icon, the top bar and its caption disappear and let touches through,
     * so they never cover or catch the target (e.g. a search box under the bar). Restored shortly after.
     */
    private final Runnable restoreAfterGesture = () -> applyGestureClear(false);

    void clearForGesture() {
        main.post(() -> {
            main.removeCallbacks(restoreAfterGesture);
            applyGestureClear(true);
            main.postDelayed(restoreAfterGesture, 1500);
        });
    }

    private void applyGestureClear(boolean clear) {
        float a = clear ? 0f : 1f;
        if (bubble != null && bubbleLp != null && !bubbleHidden) {
            bubble.setAlpha(a);
            if (clear) bubbleLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            else bubbleLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            try { wm.updateViewLayout(bubble, bubbleLp); } catch (Exception ignored) { }
        }
        if (bar != null && barLp != null) {
            bar.setAlpha(a);
            if (clear || !barVisible) barLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            else barLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            try { wm.updateViewLayout(bar, barLp); } catch (Exception ignored) { }
        }
        if (barCaption != null) barCaption.setAlpha(a);
    }

    // ------------------------------------------------------------------------------------ drawing

    /** An original orange spark (rays of different lengths around a centre). */
    static void drawSpark(Canvas c, float cx, float cy, float radius, float rotationDeg, Paint p) {
        int rays = 12;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(radius * 0.2f);
        for (int i = 0; i < rays; i++) {
            double a = Math.toRadians(rotationDeg + i * 360.0 / rays);
            float len = radius * (i % 3 == 0 ? 1f : i % 3 == 1 ? 0.7f : 0.85f);
            float inner = radius * 0.12f;
            c.drawLine(cx + (float) Math.cos(a) * inner, cy + (float) Math.sin(a) * inner,
                    cx + (float) Math.cos(a) * len, cy + (float) Math.sin(a) * len, p);
        }
    }

    private static final class SparkBubble extends View {
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint spark = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arc = new RectF();
        private boolean listening = true, working;

        SparkBubble(Context c) {
            super(c);
            bg.setColor(0xE61F1B16);
            float d = c.getResources().getDisplayMetrics().density;
            bg.setShadowLayer(3 * d, 0, 1 * d, 0x55000000);
            ring.setColor(ORANGE);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeCap(Paint.Cap.ROUND);
            ring.setStrokeWidth(3 * d);
            setContentDescription("Claude");
        }

        void setListening(boolean on) { listening = on; invalidate(); }
        void setWorking(boolean on) { working = on; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f - ring.getStrokeWidth();
            bg.setAlpha(working ? 235 : 200);
            c.drawCircle(cx, cy, r, bg);
            spark.setColor(listening ? ORANGE : 0xFF8A847C);
            long t = SystemClock.uptimeMillis();
            drawSpark(c, cx, cy, r * 0.62f, working ? (t / 12f) % 360 : 0, spark);
            if (working) {
                float in = ring.getStrokeWidth() / 2f;
                arc.set(cx - r + in, cy - r + in, cx + r - in, cy + r - in);
                c.drawArc(arc, (t / 3f) % 360, 100, false, ring);
                postInvalidateOnAnimation();
            }
        }
    }

    private static final class OrbView extends View {
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint core = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint spark = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float level, shown;
        private long appearedAt;
        private int lastW;

        OrbView(Context c) {
            super(c);
            glow.setColor(ORANGE);
            spark.setColor(0xFFFFF6EE);
        }

        void appear() {
            appearedAt = SystemClock.uptimeMillis();
            level = 0;
            shown = 0;
            invalidate();
        }

        void setLevel(float l) { level = l; }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float base = Math.min(w, h) * 0.30f;
            long t = SystemClock.uptimeMillis();
            if (lastW != (int) w) {
                lastW = (int) w;
                core.setShader(new RadialGradient(cx - base * 0.3f, cy - base * 0.3f, base * 1.5f,
                        0xFFF4B39A, ORANGE, Shader.TileMode.CLAMP));
            }
            // Pop in with a small overshoot.
            float a = Math.min(1f, (t - appearedAt) / 260f);
            float pop = a >= 1f ? 1f : (float) (1 + 2.2 * Math.pow(a - 1, 3) + 1.2 * Math.pow(a - 1, 2));
            shown += (level - shown) * 0.25f; // smooth the voice level
            float breathe = 0.04f * (float) Math.sin(t / 380.0);
            float s = pop * (1f + breathe + shown * 0.28f);

            for (int i = 3; i >= 1; i--) {
                glow.setAlpha((int) ((70 - i * 18) * Math.min(1f, a * 1.5f)));
                c.drawCircle(cx, cy, base * s * (1f + i * 0.22f + shown * 0.15f * i), glow);
            }
            c.save();
            c.scale(s, s, cx, cy);
            c.drawCircle(cx, cy, base, core);
            drawSpark(c, cx, cy, base * 0.5f, (t / 25f) % 360, spark);
            c.restore();
            postInvalidateOnAnimation();
        }
    }

    /** Five rounded bars: follow the voice while listening, wave while thinking, pulse while speaking. */
    private static final class VoiceBars extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float[] shown = new float[5];
        private int mode = BAR_LISTENING;
        private float level;

        VoiceBars(Context c) { super(c); }

        void setMode(int m) { mode = m; invalidate(); }
        void setLevel(float l) { level = l; }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            int n = shown.length;
            float gap = w / (n * 2f), bw = gap;
            long t = SystemClock.uptimeMillis();
            paint.setColor(mode == BAR_LISTENING ? 0xFF7CC4FF : ORANGE);
            for (int i = 0; i < n; i++) {
                float target;
                double ph = t / 140.0 + i * 0.9;
                if (mode == BAR_THINKING) target = 0.35f + 0.3f * (float) Math.sin(t / 180.0 - i * 0.7);
                else if (mode == BAR_SPEAKING) target = 0.35f + 0.45f * (float) Math.abs(Math.sin(ph) * Math.cos(ph * 0.53));
                else target = 0.18f + level * (0.55f + 0.45f * (float) Math.abs(Math.sin(ph)));
                shown[i] += (target - shown[i]) * 0.35f;
                float bh = Math.max(bw, h * Math.min(1f, shown[i]));
                float x = gap / 2f + i * 2 * gap;
                r.set(x, (h - bh) / 2f, x + bw, (h + bh) / 2f);
                c.drawRoundRect(r, bw / 2f, bw / 2f, paint);
            }
            postInvalidateOnAnimation();
        }
    }
}
