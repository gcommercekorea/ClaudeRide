package kr.clauderide.app;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The "hands and eyes": takes screenshots, reads on-screen elements, performs taps/swipes/typing,
 * shows a small spark icon and a listening orb (see AssistantOverlay) and speaks results.
 */
public class AgentService extends AccessibilityService {

    static volatile AgentService instance;

    private Handler main;
    private WindowManager wm;
    private AssistantOverlay overlay;
    private volatile String lastStatus = "";
    private TextToSpeech tts;
    private SpeechRecognizer recognizer;
    private CursorOverlay cursor;
    private volatile Agent agent;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        main = new Handler(Looper.getMainLooper());
        tts = new TextToSpeech(this, s -> {
            if (s == TextToSpeech.SUCCESS) tts.setLanguage(Locale.KOREAN);
        });
        // Pause the always-on microphone while we talk, so we never hear ourselves as a command.
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { main.post(AgentService.this::pauseForSpeech); }
            @Override public void onDone(String id) { main.postDelayed(AgentService.this::resumeAfterSpeech, 350); }
            @Override public void onError(String id) { main.postDelayed(AgentService.this::resumeAfterSpeech, 350); }
            @Override public void onStop(String id, boolean interrupted) {
                main.postDelayed(AgentService.this::resumeAfterSpeech, 350);
            }
        });
        RunLog.init(this);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        overlay = new AssistantOverlay(this, wm, main, overlayActions);
        overlay.attach(getSharedPreferences(MainActivity.PREFS, 0).getBoolean(KEY_HIDE_BUBBLE, false));
        cursor = new CursorOverlay(this, wm, main);
        Updater.check(this, false, info -> {
            if (info != null && info.newer && agent == null)
                setStatus("새 버전 " + info.versionName + "이 있어요 · Claude Ride 앱에서 업데이트하세요");
        });
        cursor.attach();
        if (getSharedPreferences(MainActivity.PREFS, 0).getBoolean(KEY_LISTEN, true))
            main.postDelayed(() -> setListening(true, null), 1500);
        else updateMicUi();
    }

    private volatile long lastEvent;
    private final java.util.concurrent.atomic.AtomicLong events = new java.util.concurrent.atomic.AtomicLong();

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        CharSequence pkg = event.getPackageName();
        if (pkg != null && getPackageName().contentEquals(pkg)) return; // our own panel/status changes don't count
        lastEvent = android.os.SystemClock.uptimeMillis();
        events.incrementAndGet();
    }

    /** Number of screen-change events seen so far (other apps only). */
    public long eventCount() { return events.get(); }

    /** Waits up to maxMs for any screen change after the given count. */
    public boolean waitForChange(long since, long maxMs) throws InterruptedException {
        long end = android.os.SystemClock.uptimeMillis() + maxMs;
        while (android.os.SystemClock.uptimeMillis() < end) {
            if (events.get() > since) return true;
            Thread.sleep(40);
        }
        return events.get() > since;
    }

    /** Waits until the screen has been quiet for quietMs (or maxMs passed). Much faster than a fixed sleep. */
    public void waitForIdle(long quietMs, long maxMs) throws InterruptedException {
        long start = android.os.SystemClock.uptimeMillis();
        Thread.sleep(Math.min(quietMs, 80));
        while (true) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastEvent >= quietMs || now - start >= maxMs) return;
            Thread.sleep(40);
        }
    }

    public String openUrl(String url) {
        if (cursor != null) cursor.label("링크 열기");
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return "열었음";
        } catch (Exception e) {
            return "열기 실패: " + e.getMessage();
        }
    }
    @Override public void onInterrupt() { }

    @Override
    public void onDestroy() {
        instance = null;
        listening = false;
        stopTask();
        if (main != null) main.removeCallbacks(restartListening);
        if (recognizer != null) recognizer.destroy();
        if (tts != null) tts.shutdown();
        if (cursor != null) cursor.detach();
        if (overlay != null) overlay.detach();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- task control

    public void startTask(String command) {
        stopTask();
        RunLog.init(this);
        Agent a = new Agent(this, command);
        agent = a;
        if (cursor != null) cursor.label("명령 받음");
        if (overlay != null) overlay.setWorking(true);
        new Thread(a, "ClaudeAgent").start();
    }

    public void stopTask() {
        Agent a = agent;
        agent = null;
        if (a != null) {
            a.stop();
            if (cursor != null) cursor.fadeOutLater();
        }
        if (overlay != null) overlay.setWorking(false);
    }

    void onAgentFinished(Agent a) {
        if (agent == a) agent = null;
        if (agent == null && cursor != null) cursor.fadeOutLater();
        if (agent == null && overlay != null) overlay.setWorking(false);
    }

    // ---------------------------------------------------------------- on-screen presence

    static final String KEY_HIDE_BUBBLE = "hide_bubble";

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private final AssistantOverlay.Actions overlayActions = new AssistantOverlay.Actions() {
        @Override public void onBubbleTap() {
            if (agent != null) {
                stopTask();
                if (tts != null) tts.stop();
                notice("멈췄어요");
            } else {
                callClaude();
            }
        }

        @Override public void onBubbleLongPress() {
            if (listening) setListening(false, "듣기를 껐어요 · 아이콘을 길게 누르면 다시 켜져요");
            else setListening(true, "듣기를 켰어요 · \"클로드\"라고 불러 주세요");
        }

        @Override public void onOrbTap() {
            if (agent != null) {
                stopTask();
                if (tts != null) tts.stop();
                notice("멈췄어요");
            } else {
                wakeUntil = 0;
                overlay.hideOrb();
            }
        }
    };

    /** Called by the icon tap: show the orb and take the next phrase as the command (no wake word needed). */
    private void callClaude() {
        if (!listening) {
            setListening(true, null);
            if (!listening) return; // no permission etc.; a notice was shown
        }
        if (tts != null && tts.isSpeaking()) tts.stop();
        wakeUntil = android.os.SystemClock.uptimeMillis() + WAKE_WINDOW_MS;
        overlay.showOrb("듣고 있어요…", WAKE_WINDOW_MS);
    }

    /** Applies settings changed in the app (icon hidden or not, listening on/off). */
    void applyPrefs() {
        if (main == null) return;
        main.post(() -> {
            SharedPreferences p = getSharedPreferences(MainActivity.PREFS, 0);
            if (overlay != null) overlay.setBubbleHidden(p.getBoolean(KEY_HIDE_BUBBLE, false));
            boolean want = p.getBoolean(KEY_LISTEN, true);
            if (want != listening) setListening(want, null);
        });
    }

    /** Progress text: shown under the orb only while the orb is visible (no permanent text on screen). */
    public void setStatus(String text) {
        lastStatus = text;
        if (overlay != null) overlay.setCaption(text);
    }

    /** A short message the user should see: the orb appears with it for a few seconds. */
    public void notice(String text) {
        lastStatus = text;
        if (overlay != null) overlay.showOrb(text, 3500);
    }

    public void speak(String text) {
        if (tts != null && text != null && !text.isEmpty()) {
            main.post(this::pauseForSpeech); // stop listening before the first word comes out
            tts.speak(text, TextToSpeech.QUEUE_ADD, null, "c" + System.nanoTime());
        }
    }

    // ---------------------------------------------------------------- voice input (always-on)

    static final String KEY_LISTEN = "always_listen";
    static final String KEY_WAKE = "wake_word";
    /** Ways speech recognition may write "클로드". */
    private static final String[] WAKE_WORDS = {"클로드", "클라우드", "글로드", "크로드", "클로두", "클로브", "크로브", "claude"};
    private static final String[] STOP_WORDS = {"멈춰", "멈춤", "그만", "정지", "스톱", "취소"};
    private static final String[] MIC_OFF_WORDS = {"듣기꺼", "듣기종료", "듣기그만", "마이크꺼"};
    private static final long WAKE_WINDOW_MS = 8000;

    // All of these are touched on the main thread only.
    private boolean listening;        // always-on mode, until the user turns it off
    private boolean recognizerActive;
    private boolean ttsSpeaking;
    private int errorStreak;
    private long listenStartedAt;
    private long wakeUntil;           // after hearing only "클로드", the next phrase is the command
    private final Runnable restartListening = this::listenNow;

    private boolean wakeWordOn() {
        return getSharedPreferences(MainActivity.PREFS, 0).getBoolean(KEY_WAKE, true);
    }

    /** Turns always-on listening on or off (the 🎤 button). Main thread. */
    private void setListening(boolean on, String offMessage) {
        if (on) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                notice("Claude Ride 앱에서 마이크 권한을 먼저 허용해 주세요");
                updateMicUi();
                return;
            }
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                notice("이 폰에서 음성 인식을 쓸 수 없어요");
                updateMicUi();
                return;
            }
        }
        listening = on;
        getSharedPreferences(MainActivity.PREFS, 0).edit().putBoolean(KEY_LISTEN, on).apply();
        main.removeCallbacks(restartListening);
        if (on) {
            errorStreak = 0;
            wakeUntil = 0;
            if (offMessage != null) notice(offMessage);
            listenNow();
        } else {
            if (recognizer != null) recognizer.cancel();
            recognizerActive = false;
            wakeUntil = 0;
            if (overlay != null) overlay.hideOrb();
            if (offMessage != null) notice(offMessage);
        }
        updateMicUi();
    }

    private void updateMicUi() {
        if (overlay != null) overlay.setListening(listening);
    }

    private void scheduleListen(long delayMs) {
        main.removeCallbacks(restartListening);
        if (listening) main.postDelayed(restartListening, delayMs);
    }

    private void resetRecognizer() {
        if (recognizer != null) {
            try { recognizer.destroy(); } catch (Exception ignored) { }
            recognizer = null;
        }
        recognizerActive = false;
    }

    private void listenNow() {
        if (!listening || ttsSpeaking || recognizerActive) return;
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(recognitionListener);
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        try {
            recognizer.startListening(i);
            recognizerActive = true;
            listenStartedAt = android.os.SystemClock.uptimeMillis();
        } catch (Exception e) {
            resetRecognizer();
            scheduleListen(1000);
        }
    }

    /** Called when our own voice starts: stop the microphone so we don't hear ourselves. */
    private void pauseForSpeech() {
        ttsSpeaking = true;
        main.removeCallbacks(restartListening);
        if (recognizerActive && recognizer != null) {
            recognizer.cancel();
            recognizerActive = false;
        }
        // Safety net in case the speech engine never reports that it finished.
        main.postDelayed(this::resumeAfterSpeech, 15000);
    }

    private void resumeAfterSpeech() {
        if (tts != null && tts.isSpeaking()) return; // more speech queued; its onDone will call again
        if (!ttsSpeaking) return;
        ttsSpeaking = false;
        scheduleListen(50);
    }

    private final RecognitionListener recognitionListener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle b) { }
        @Override public void onBeginningOfSpeech() { }
        @Override public void onRmsChanged(float v) { if (overlay != null) overlay.setLevel(v); }
        @Override public void onBufferReceived(byte[] b) { }
        @Override public void onEndOfSpeech() { }
        @Override public void onEvent(int t, Bundle b) { }

        @Override public void onPartialResults(Bundle b) {
            if (agent != null || overlay == null) return;
            ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (r == null || r.isEmpty() || r.get(0).trim().isEmpty()) return;
            String p = r.get(0).trim();
            if (!wakeWordOn()) {
                overlay.showOrb(p, WAKE_WINDOW_MS);
                return;
            }
            String after = afterWakeWord(p);
            if (after != null) {
                // "클로드" heard: show the orb right away, while the user is still talking.
                overlay.showOrb(after.isEmpty() ? "듣고 있어요…" : after, WAKE_WINDOW_MS);
            } else if (android.os.SystemClock.uptimeMillis() < wakeUntil) {
                overlay.setCaption(p);
            }
        }

        @Override public void onResults(Bundle b) {
            recognizerActive = false;
            errorStreak = 0;
            ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (listening && r != null && !r.isEmpty() && !r.get(0).trim().isEmpty()) heard(r.get(0).trim());
            scheduleListen(100);
        }

        @Override public void onError(int error) {
            recognizerActive = false;
            if (!listening) return;
            long ranFor = android.os.SystemClock.uptimeMillis() - listenStartedAt;
            switch (error) {
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    setListening(false, "마이크 권한이 없어서 듣기를 껐어요");
                    return;
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    if (ranFor > 400) { // normal silence: listen again right away
                        errorStreak = 0;
                        scheduleListen(80);
                        return;
                    }
                    break; // failing instantly: back off below so we don't spin
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                case SpeechRecognizer.ERROR_CLIENT:
                    resetRecognizer();
                    break;
                default:
                    break;
            }
            errorStreak++;
            scheduleListen(Math.min(5000, 400L * errorStreak));
        }
    };

    private static boolean containsAny(String normalized, String[] words) {
        for (String w : words) if (normalized.contains(w)) return true;
        return false;
    }

    /** Text after the wake word, "" if only the wake word was said, or null if it was not said. */
    private static String afterWakeWord(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        for (String w : WAKE_WORDS) {
            int i = low.indexOf(w);
            if (i >= 0 && i <= 6) { // allow "야 클로드", "헤이 클로드"
                String rest = text.substring(i + w.length());
                rest = rest.replaceFirst("^(야|아|님)(?=[\\s,.!?~]|$)", "");
                return rest.replaceFirst("^[\\s,.!?~]+", "").trim();
            }
        }
        return null;
    }

    /** Decides what to do with a phrase heard in always-on mode. Main thread. */
    private void heard(String text) {
        String n = norm(text);
        if (containsAny(n, MIC_OFF_WORDS)) {
            setListening(false, "듣기를 껐어요 · 아이콘을 길게 누르면 다시 켜져요");
            speak("듣기를 껐어요");
            return;
        }
        if (agent != null) {
            // While working, only listen for "stop": anything else may be the phone's own sound.
            if (containsAny(n, STOP_WORDS)) {
                stopTask();
                if (tts != null) tts.stop();
                notice("멈췄어요");
            }
            return;
        }
        String command = text;
        if (wakeWordOn()) {
            long now = android.os.SystemClock.uptimeMillis();
            String after = afterWakeWord(text);
            if (after == null) {
                if (now > wakeUntil) {
                    if (overlay != null && overlay.orbVisible()) overlay.hideOrb();
                    return; // not addressed to Claude
                }
            } else if (after.isEmpty()) {
                // Only "클로드": keep the orb up and take the next phrase as the command.
                wakeUntil = now + WAKE_WINDOW_MS;
                if (overlay != null) overlay.showOrb("듣고 있어요…", WAKE_WINDOW_MS);
                return;
            } else {
                command = after;
            }
            wakeUntil = 0;
        }
        String c = norm(command);
        if (c.length() < 2) return;
        if (containsAny(c, STOP_WORDS) && c.length() <= 4) { // "그만" with nothing running
            if (overlay != null) overlay.hideOrb();
            return;
        }
        if (overlay != null) overlay.showOrb("“" + command + "”", 1400);
        startTask(command);
    }

    // ---------------------------------------------------------------- eyes

    /** Takes a screenshot (hides the floating panel while capturing). Runs on a worker thread. */
    public Bitmap capture() throws Exception {
        if (overlay != null) overlay.setHiddenForCapture(true);
        if (cursor != null) cursor.setHidden(true);
        Thread.sleep(60);
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                CountDownLatch done = new CountDownLatch(1);
                AtomicReference<Bitmap> out = new AtomicReference<>();
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override public void onSuccess(ScreenshotResult r) {
                        try (HardwareBuffer hb = r.getHardwareBuffer()) {
                            Bitmap hw = Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                            if (hw != null) {
                                out.set(hw.copy(Bitmap.Config.ARGB_8888, false));
                                hw.recycle();
                            }
                        } catch (Exception ignored) { }
                        done.countDown();
                    }
                    @Override public void onFailure(int code) { done.countDown(); }
                });
                done.await(5, TimeUnit.SECONDS);
                if (out.get() != null) return out.get();
                Thread.sleep(500);
            }
            throw new Exception("화면을 캡처하지 못했어요");
        } finally {
            if (overlay != null) overlay.setHiddenForCapture(false);
            if (cursor != null) cursor.setHidden(false);
        }
    }

    /** Real screen size in pixels (same as a screenshot). */
    public int[] screenSize() {
        android.graphics.Rect b = wm.getMaximumWindowMetrics().getBounds();
        return new int[]{b.width(), b.height()};
    }

    /** Package name of the app in front. */
    public String foregroundApp() {
        AccessibilityNodeInfo r = getRootInActiveWindow();
        return r != null && r.getPackageName() != null ? r.getPackageName().toString() : "?";
    }

    /** Text list of visible on-screen elements, with centers converted to screenshot-image coordinates. */
    public String describeScreen(double scale) {
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        int[] count = {0};
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) roots.add(r);
            }
        } catch (Exception ignored) { }
        if (roots.isEmpty()) {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r != null) roots.add(r);
        }
        for (AccessibilityNodeInfo r : roots) {
            if (r.getPackageName() != null && getPackageName().contentEquals(r.getPackageName())) continue;
            walk(r, scale, sb, seen, count, 0);
        }
        if (count[0] == 0) sb.append("(요소 정보 없음 — 스크린샷을 보고 판단하세요)\n");
        return sb.toString();
    }

    private void walk(AccessibilityNodeInfo n, double scale, StringBuilder sb, Set<String> seen, int[] count, int depth) {
        if (n == null || count[0] >= 150 || depth > 40) return;
        if (n.isVisibleToUser()) {
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            String label = t != null && t.length() > 0 ? t.toString() : (d != null ? d.toString() : "");
            label = label.replace('\n', ' ').trim();
            if (label.length() > 50) label = label.substring(0, 50) + "…";
            boolean actionable = n.isClickable() || n.isEditable() || n.isCheckable() || n.isScrollable();
            if (!label.isEmpty() || n.isEditable()) {
                Rect b = new Rect();
                n.getBoundsInScreen(b);
                if (b.width() > 0 && b.height() > 0) {
                    int cx = (int) (b.centerX() * scale), cy = (int) (b.centerY() * scale);
                    StringBuilder line = new StringBuilder("- \"").append(label).append("\"");
                    if (n.isEditable()) line.append(n.isFocused() ? " [입력칸, 선택됨]" : " [입력칸]");
                    else if (n.isCheckable()) line.append(n.isChecked() ? " [켜짐]" : " [꺼짐]");
                    else if (actionable) line.append(" [누를 수 있음]");
                    line.append(" @ (").append(cx).append(",").append(cy).append(")");
                    String key = line.toString();
                    if (seen.add(key)) {
                        sb.append(key).append('\n');
                        count[0]++;
                    }
                }
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) walk(n.getChild(i), scale, sb, seen, count, depth + 1);
    }

    // ---------------------------------------------------------------- hands

    private boolean gesture(Path path, long durationMs) throws InterruptedException {
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        main.post(() -> {
            boolean sent = dispatchGesture(g, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription d) { ok.set(true); done.countDown(); }
                @Override public void onCancelled(GestureDescription d) { done.countDown(); }
            }, null);
            if (!sent) done.countDown();
        });
        done.await(durationMs + 3000, TimeUnit.MILLISECONDS);
        return ok.get();
    }

    /** Glides the on-screen pointer to (x, y) and waits until it arrives, so the user sees where we touch. */
    private void pointTo(float x, float y, String label) throws InterruptedException {
        if (cursor == null) return;
        long ms = cursor.moveTo(x, y, label);
        if (ms > 0) Thread.sleep(ms + 20);
    }

    private static String shorten(String s, int max) {
        s = s == null ? "" : s.replace('\n', ' ');
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    public boolean tap(float x, float y, boolean longPress) throws InterruptedException {
        pointTo(x, y, longPress ? "길게 누르기" : "누르기");
        long ms = longPress ? 900 : 60;
        if (cursor != null) cursor.press(x, y, longPress ? ms : 0);
        Path p = new Path();
        p.moveTo(x, y);
        return gesture(p, ms);
    }

    public boolean swipe(float x1, float y1, float x2, float y2, long ms) throws InterruptedException {
        pointTo(x1, y1, "넘기기");
        long dur = Math.max(120, Math.min(ms, 3000));
        if (cursor != null) cursor.drag(x1, y1, x2, y2, dur);
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        return gesture(p, dur);
    }

    /** Points at the focused input field (if any) with a label. */
    private void pointAtInput(AccessibilityNodeInfo f, String label) throws InterruptedException {
        if (f == null) return;
        Rect b = new Rect();
        f.getBoundsInScreen(b);
        if (b.width() > 0 && b.height() > 0) pointTo(b.centerX(), b.centerY(), label);
    }

    private AccessibilityNodeInfo focusedInput() {
        AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f != null && f.isEditable()) return f;
        return null;
    }

    public String typeText(String text) throws InterruptedException {
        AccessibilityNodeInfo f = focusedInput();
        String how = "";
        if (f == null) {
            // Self-recovery: no field is focused, so find the visible input field and select it ourselves.
            f = findEditable();
            if (f == null) return "입력칸을 찾지 못했어요. 입력칸을 먼저 tap 하세요.";
            pointAtInput(f, "입력칸 선택");
            f.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            f.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            Thread.sleep(300);
            how = " (선택된 입력칸이 없어서 화면의 입력칸을 직접 골랐어요)";
        }
        pointAtInput(f, "입력: " + shorten(text, 20));
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        Thread.sleep(150);
        if (textLanded(f, text)) return "입력함" + how;

        // Second way: paste from the clipboard (some apps ignore direct text setting).
        try {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            cm.setPrimaryClip(ClipData.newPlainText("Claude Ride", text));
            CharSequence cur = f.getText();
            Bundle sel = new Bundle();
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0);
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cur == null ? 0 : cur.length());
            f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
            f.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            Thread.sleep(250);
            if (textLanded(f, text)) return "입력함 (붙여넣기 방식)" + how;
        } catch (Exception ignored) { }
        return ok ? "입력 명령은 성공했지만 입력칸에서 글자가 확인되지 않아요. 스크린샷으로 확인하세요." + how
                : "입력 실패" + how;
    }

    private static boolean textLanded(AccessibilityNodeInfo f, String text) {
        try {
            f.refresh();
            CharSequence now = f.getText();
            return now != null && now.toString().contains(text);
        } catch (Exception e) {
            return false;
        }
    }

    /** The visible input field to use when none is focused (the lowest one, e.g. a chat box). */
    private AccessibilityNodeInfo findEditable() {
        List<AccessibilityNodeInfo> found = new ArrayList<>();
        for (AccessibilityNodeInfo r : otherRoots()) collect(r, n -> n.isEditable() && n.isVisibleToUser(), found, 0);
        AccessibilityNodeInfo best = null;
        int bestY = -1;
        Rect b = new Rect();
        for (AccessibilityNodeInfo n : found) {
            n.getBoundsInScreen(b);
            if (b.centerY() > bestY) { bestY = b.centerY(); best = n; }
        }
        return best;
    }

    private interface NodeTest { boolean test(AccessibilityNodeInfo n); }

    private static void collect(AccessibilityNodeInfo n, NodeTest t, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 40 || out.size() > 300) return;
        if (t.test(n)) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), t, out, depth + 1);
    }

    /** Window roots of other apps (not this app's panel). */
    private List<AccessibilityNodeInfo> otherRoots() {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && (r.getPackageName() == null || !getPackageName().contentEquals(r.getPackageName())))
                    roots.add(r);
            }
        } catch (Exception ignored) { }
        if (roots.isEmpty()) {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r != null) roots.add(r);
        }
        return roots;
    }

    private static String labelOf(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        String label = t != null && t.length() > 0 ? t.toString() : (d != null ? d.toString() : "");
        return label.replace('\n', ' ').trim();
    }

    /** Finds the visible element whose label best matches. */
    private AccessibilityNodeInfo findByLabel(String label) {
        String want = norm(label.endsWith("…") ? label.substring(0, label.length() - 1) : label);
        if (want.isEmpty()) return null;
        boolean truncated = label.endsWith("…");
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        for (AccessibilityNodeInfo r : otherRoots()) collect(r, n -> n.isVisibleToUser() && !labelOf(n).isEmpty(), all, 0);
        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        for (AccessibilityNodeInfo n : all) {
            String have = norm(labelOf(n));
            int score;
            if (have.equals(want)) score = 40;
            else if (truncated && have.startsWith(want)) score = 35;
            else if (have.startsWith(want)) score = 25;
            else if (have.contains(want)) score = 20;
            else if (have.length() >= 2 && want.contains(have)) score = 10;
            else continue;
            if (n.isClickable() || hasClickableParent(n)) score += 5;
            if (score > bestScore) { bestScore = score; best = n; }
        }
        return best;
    }

    private static boolean hasClickableParent(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo p = n.getParent();
        for (int i = 0; p != null && i < 5; i++, p = p.getParent()) if (p.isClickable()) return true;
        return false;
    }

    /** Taps an element found by its label; falls back to the accessibility click if the touch did nothing. */
    public String tapElement(String label, boolean longPress) throws InterruptedException {
        AccessibilityNodeInfo node = findByLabel(label);
        if (node == null)
            return "'" + label + "' 요소를 못 찾았어요. 화면 요소 목록의 글자를 그대로 쓰거나, 좌표로 tap 하세요.";
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        int[] size = screenSize();
        b.intersect(0, 0, size[0], size[1]);
        if (b.isEmpty()) return "'" + label + "' 요소가 화면 밖에 있어요. 스크롤해서 보이게 한 뒤 누르세요.";
        float x = b.exactCenterX(), y = b.exactCenterY();
        long before = events.get();
        boolean ok = tap(x, y, longPress);
        if (ok && waitForChange(before, 700)) return "눌렀어요: '" + labelOf(node) + "'";
        // Second way: ask the app to click the element (or its clickable parent) directly.
        AccessibilityNodeInfo target = node;
        for (int i = 0; target != null && !target.isClickable() && i < 6; i++) target = target.getParent();
        if (target != null) {
            boolean done = target.performAction(longPress ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            if (done) return "눌렀어요: '" + labelOf(node) + "' (터치에 반응이 없어 앱에 직접 클릭을 보냈어요)";
        }
        return ok ? "눌렀어요: '" + labelOf(node) + "'" : "누르기 실패: '" + label + "'";
    }

    /** Taps a send/search/confirm button if one is visible. Returns its label, or null. */
    private String tapSubmitButton() throws InterruptedException {
        String[] labels = {"전송", "보내기", "send", "검색", "search", "확인", "완료", "이동", "go"};
        for (String l : labels) {
            AccessibilityNodeInfo n = findByLabel(l);
            if (n == null) continue;
            String have = norm(labelOf(n));
            if (!have.equals(l) && !(l.length() >= 2 && have.contains(l) && have.length() <= l.length() + 4)) continue;
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            if (b.isEmpty()) continue;
            if (tap(b.exactCenterX(), b.exactCenterY(), false)) return labelOf(n);
        }
        return null;
    }

    public String pressKey(String key) throws InterruptedException {
        if (cursor != null) {
            switch (key) {
                case "back": cursor.label("◀ 뒤로"); break;
                case "home": cursor.label("● 홈"); break;
                case "recents": cursor.label("■ 최근 앱"); break;
                case "notifications": cursor.label("알림창 열기"); break;
                case "quick_settings": cursor.label("빠른 설정 열기"); break;
                default: break;
            }
        }
        switch (key) {
            case "back": return performGlobalAction(GLOBAL_ACTION_BACK) ? "ok" : "실패";
            case "home": return performGlobalAction(GLOBAL_ACTION_HOME) ? "ok" : "실패";
            case "recents": return performGlobalAction(GLOBAL_ACTION_RECENTS) ? "ok" : "실패";
            case "notifications": return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS) ? "ok" : "실패";
            case "quick_settings": return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS) ? "ok" : "실패";
            case "enter": {
                AccessibilityNodeInfo f = focusedInput();
                if (f != null) {
                    pointAtInput(f, "⏎ 엔터");
                    if (f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) return "ok";
                }
                // Self-recovery: no enter key here, so press the visible send/search button instead.
                String b = tapSubmitButton();
                if (b != null) return "엔터 대신 '" + b + "' 버튼을 눌렀어요";
                return f == null ? "선택된 입력칸이 없어요" : "엔터 실패 — 화면의 검색/보내기 버튼을 tap 하세요";
            }
            default: return "모르는 키: " + key;
        }
    }

    public String openApp(String name) {
        if (cursor != null) cursor.label("앱 열기: " + shorten(name, 20));
        PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(q, 0);
        String want = norm(name);
        ResolveInfo best = null;
        int bestScore = 0;
        for (ResolveInfo ri : apps) {
            String label = norm(String.valueOf(ri.loadLabel(pm)));
            String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
            int score = 0;
            if (label.equals(want)) score = 3;
            else if (label.contains(want) || (!label.isEmpty() && want.contains(label))) score = 2;
            else if (pkg.contains(want)) score = 1;
            if (score > bestScore) { bestScore = score; best = ri; }
        }
        if (best == null) {
            StringBuilder sb = new StringBuilder("'" + name + "' 앱을 못 찾았어요. 설치된 앱 일부: ");
            int n = 0;
            for (ResolveInfo ri : apps) {
                if (n++ >= 60) break;
                sb.append(ri.loadLabel(pm)).append(", ");
            }
            return sb.toString();
        }
        Intent launch = pm.getLaunchIntentForPackage(best.activityInfo.packageName);
        if (launch == null) return "실행할 수 없는 앱이에요";
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(launch);
        return "'" + best.loadLabel(pm) + "' 실행함";
    }

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }
}
