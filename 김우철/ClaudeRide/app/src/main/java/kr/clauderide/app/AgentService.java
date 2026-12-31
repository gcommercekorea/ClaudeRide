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
    private volatile TextToSpeech tts;
    private CursorOverlay cursor;
    private volatile Agent agent;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        main = new Handler(Looper.getMainLooper());
        initTts();
        voice = new VoiceInput(this, main, voiceListener);
        // Also hold off inside a session once Claude started music: the recognizer would otherwise pause it.
        voice.setGate(this::holdOffListening);
        registerScreenReceiver();
        RunLog.init(this);
        SoundMuter.restoreAfterRestart(this); // in case the app stopped while sounds were muted
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        overlay = new AssistantOverlay(this, wm, main, overlayActions);
        overlay.attach(getSharedPreferences(MainActivity.PREFS, 0).getBoolean(KEY_HIDE_BUBBLE, false));
        cursor = new CursorOverlay(this, wm, main);
        Updater.check(this, false, info -> {
            if (info != null && info.newer && !sessionActive)
                notice("새 버전 " + info.versionName + "이 있어요 · Claude Ride 앱에서 업데이트하세요");
        });
        cursor.attach();
        main.postDelayed(this::applyPrefs, 1500);
        main.postDelayed(mediaGuard, 3000);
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
        lastClaudeAction = android.os.SystemClock.uptimeMillis();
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

    // ---- when not to keep the microphone on

    /** True while the settings screen of this app is open (no need to listen for "클로드" there). */
    private static volatile boolean appScreenOpen;
    private volatile String holdReason = "";

    /** Called by MainActivity when its screen opens/closes. */
    static void setAppScreenOpen(boolean open) {
        appScreenOpen = open;
        AgentService s = instance;
        if (s != null && s.main != null) s.main.post(() -> { if (s.voice != null) s.voice.recheckGate(); });
    }

    private boolean screenOffOrLocked() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        return (pm != null && !pm.isInteractive()) || (km != null && km.isKeyguardLocked());
    }

    /**
     * Listening (the microphone) is held off when it isn't needed: screen off or locked, this app's own screen
     * open, or music/video playing (the recognizer would pause it). A conversation keeps listening, except
     * after Claude itself started music.
     */
    private boolean holdOffListening() {
        if ((!sessionActive || musicStartedInSession) && prefs().getBoolean(KEY_MEDIA_PAUSE, true) && musicPlaying()) {
            holdReason = "음악·영상 재생 중";
            return true;
        }
        if (sessionActive) return false;
        if (screenOffOrLocked()) {
            holdReason = "화면 꺼짐/잠금";
            return true;
        }
        if (appScreenOpen) {
            holdReason = "앱 설정 화면 열림";
            return true;
        }
        return false;
    }

    private android.content.BroadcastReceiver screenReceiver;

    private void registerScreenReceiver() {
        screenReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) {
                if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                    // Screen off: Claude can't use a locked phone anyway. End the conversation, free the microphone.
                    if (sessionActive) endSession(null);
                    if (main != null) main.postDelayed(() -> voice.recheckGate(), 300);
                }
                // Screen on / unlocked: the gate notices within 2 seconds and listening resumes by itself.
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, f);
    }

    @Override
    public void onDestroy() {
        instance = null;
        sessionActive = false;
        Agent a = agent;
        agent = null;
        if (a != null) a.stop();
        if (main != null) {
            main.removeCallbacks(idleCheck);
            main.removeCallbacks(mediaGuard);
        }
        if (voice != null) voice.destroy();
        if (screenReceiver != null) {
            try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        }
        SoundMuter.release(this, "session");
        SoundMuter.release(this, "beep");
        if (tts != null) tts.shutdown();
        if (cursor != null) cursor.detach();
        if (overlay != null) overlay.detach();
        super.onDestroy();
    }

    /** Fold/unfold (Galaxy Fold cover ↔ main screen) or rotation: keep the icon on the new screen. */
    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        if (overlay != null) overlay.refitBubble();
    }

    // ---------------------------------------------------------------- session control

    static final String KEY_LISTEN = "always_listen";   // listen for "클로드" when no session is open
    static final String KEY_WAKE = "wake_word";          // outside a session, act only when called by name
    static final String KEY_BARGE_IN = "barge_in";       // talk over Claude to interrupt it
    static final String KEY_HIDE_BUBBLE = "hide_bubble";
    static final String KEY_MUTE_BEEP = "mute_beep";        // silence the recognizer's "ding" on (re)start
    static final String KEY_MEDIA_PAUSE = "media_pause";    // hold off listening while music/video plays
    static final String KEY_MUTE_TICKS = "mute_ticks";      // silence touch "tick" sounds while a session is open
    private static final long IDLE_END_MS = 3 * 60_000;  // a quiet session closes itself

    /** Ways speech recognition may write "클로드". */
    private static final String[] WAKE_WORDS = {"클로드", "클라우드", "글로드", "크로드", "클로두", "클로브", "크로브", "끌로드", "클로바", "claude"};
    private static final String[] STOP_WORDS = {"멈춰", "멈춤", "그만해", "그만", "정지", "스톱", "취소"};
    private static final String[] END_WORDS = {"대화끝", "대화종료", "끝내자", "끝낼게", "그만하자", "수고했어", "됐어고마워", "이제됐어",
            "통화종료하자", "통화끝내자", "통화정리하자", "이제끊자", "이만끊자", "끊을게", "대화정리하자", "대화마치자", "통화마치자"};
    private static final String[] MIC_OFF_WORDS = {"듣기꺼", "듣기종료", "듣기그만", "마이크꺼"};

    private VoiceInput voice;
    private volatile boolean sessionActive;
    private volatile long userSpeakingUntil; // the user is in the middle of saying something
    private long lastActivity;
    private final java.util.Map<String, String> utterances = new java.util.concurrent.ConcurrentHashMap<>();

    private SharedPreferences prefs() { return getSharedPreferences(MainActivity.PREFS, 0); }

    boolean sessionActive() { return sessionActive; }

    /** Starts a live voice session (from the icon, the tile, the widget, the app, or "클로드"). */
    public void startSession(String firstUtterance) {
        main.post(() -> {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                notice("Claude Ride 앱에서 마이크 권한을 먼저 허용해 주세요");
                return;
            }
            lastActivity = android.os.SystemClock.uptimeMillis();
            if (!sessionActive) {
                sessionActive = true;
                musicAtSessionStart = musicPlaying();
                musicStartedInSession = false;
                RunLog.init(this);
                // Claude's taps would make the phone's touch sound ("틱틱") every time: silence system sounds
                // for the whole conversation, restored when it ends.
                if (prefs().getBoolean(KEY_MUTE_TICKS, true)) muteSessionSounds();
                overlay.showSessionBar();
                overlay.setBarMode(AssistantOverlay.BAR_LISTENING);
                overlay.setWorking(true);
                Agent a = new Agent(this, null);
                agent = a;
                new Thread(a, "ClaudeSession").start();
                main.removeCallbacks(idleCheck);
                main.postDelayed(idleCheck, 30_000);
                StartTile.refresh(this);
            }
            voice.setBargeIn(prefs().getBoolean(KEY_BARGE_IN, true));
            voice.start();
            if (firstUtterance != null && !firstUtterance.trim().isEmpty()) {
                overlay.hideOrb();
                overlay.setBarCaption(firstUtterance, true, 2500);
                agent.submit(firstUtterance.trim());
            } else {
                overlay.showOrb("듣고 있어요…", 6000);
            }
        });
    }

    /** Ends the session (stop button, "대화 끝", idle, or an error). */
    public void endSession(String message) {
        main.post(() -> {
            if (!sessionActive) return;
            sessionActive = false;
            Agent a = agent;
            agent = null;
            if (a != null) a.stop();
            if (tts != null) tts.stop();
            SoundMuter.release(this, "session");
            overlay.hideOrb();
            overlay.hideSessionBar();
            overlay.setWorking(false);
            if (cursor != null) cursor.fadeOutLater();
            main.removeCallbacks(idleCheck);
            if (!prefs().getBoolean(KEY_LISTEN, true)) voice.stop();
            else voice.recheckGate(); // music playing: don't keep the microphone (it would pause the music)
            if (message != null) {
                // "대화를 마쳤어요" (stop button / toggle): the user asked for it, so close the orb quickly (0.5 s).
                lastStatus = message;
                overlay.showOrb(message, MSG_ENDED.equals(message) ? 500 : 3500);
            }
            StartTile.refresh(this);
        });
    }

    private static final String MSG_ENDED = "대화를 마쳤어요";

    /**
     * Tool end_session: the user said "통화 종료하자", "끊어"... Ends the session as soon as Claude has finished its
     * turn and its goodbye has been spoken (at most ~15 s), so the user never has to press the stop button.
     */
    void endSessionWhenQuiet() {
        final long deadline = android.os.SystemClock.uptimeMillis() + 15_000;
        main.postDelayed(new Runnable() {
            int quietChecks; // quiet twice in a row: the goodbye may take a moment to start speaking
            @Override public void run() {
                if (!sessionActive) return;
                Agent a = agent;
                boolean quiet = (a == null || !a.isBusy()) && (tts == null || !tts.isSpeaking());
                quietChecks = quiet ? quietChecks + 1 : 0;
                if (quietChecks >= 2 || android.os.SystemClock.uptimeMillis() > deadline) {
                    RunLog.add("👋 말로 대화 종료 (end_session)");
                    endSession(null);
                } else main.postDelayed(this, 300);
            }
        }, 300);
    }

    public void toggleSession() {
        if (sessionActive) endSession("대화를 마쳤어요");
        else startSession(null);
    }

    /** Old entry point (typed command in the app): opens a session with that request. */
    public void startTask(String command) { startSession(command); }

    public void stopTask() {
        Agent a = agent;
        if (a != null && a.isBusy()) a.cancelTurn();
        if (tts != null) tts.stop();
    }

    // ---- music/video playing: listening must not take the audio away from it

    private boolean musicAtSessionStart;
    private volatile boolean musicStartedInSession;
    private long musicSince;
    /** Last time Claude touched the phone (tap/swipe, open_app, open_url, key). Music counts as "Claude played it"
     *  only if it started within a few seconds after that; music from elsewhere doesn't end the conversation. */
    private volatile long lastClaudeAction;
    private static final long CLAUDE_PLAY_WINDOW_MS = 12_000;

    /** Moves the small orange icon (tool move_icon). Any thread. */
    public String moveIcon(String where) {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final boolean[] ok = {false};
        main.post(() -> {
            try {
                if (overlay != null) {
                    if (overlay.bubbleHidden()) { // the user wants to see it: undo '아이콘 숨기기'
                        prefs().edit().putBoolean(KEY_HIDE_BUBBLE, false).apply();
                        overlay.setBubbleHidden(false);
                    }
                    ok[0] = overlay.moveBubble(where);
                }
            } finally {
                done.countDown();
            }
        });
        try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return ok[0] ? "아이콘을 옮겼어요 (" + where + "). 위치는 기억돼요. 화면 캡처에는 아이콘이 안 보이니 확인하려고 찾지 마세요."
                : "아이콘을 옮기지 못했어요";
    }
    private volatile long lastSpeechEnd;

    /** Another app is playing sound (our own voice excluded). */
    boolean musicPlaying() {
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null || !am.isMusicActive()) return false;
        if (tts != null && tts.isSpeaking()) return false;
        return android.os.SystemClock.uptimeMillis() - lastSpeechEnd > 1500;
    }

    /**
     * Called when Claude's turn ends with an answer like "틀었어요": Claude says it started a song/video. The sound
     * may not be detected (our own voice hides it, and the recognizer takes the audio focus and pauses the video),
     * so trust the answer when Claude just acted in a media app: mediaGuard then ends the conversation once
     * Claude has finished speaking, and listening stops so it won't pause the music.
     */
    void claudeSaysItPlayed() {
        if (!sessionActive || musicStartedInSession || !prefs().getBoolean(KEY_MEDIA_PAUSE, true)) return;
        long act = lastClaudeAction;
        if (act <= 0 || android.os.SystemClock.uptimeMillis() - act > 60_000) return;
        String app = foregroundApp().toLowerCase(java.util.Locale.ROOT);
        if (!(app.contains("youtube") || app.contains("music") || app.contains("melon") || app.contains("genie")
                || app.contains("flo") || app.contains("bugs") || app.contains("spotify") || app.contains("vibe")
                || app.contains("podcast") || app.contains("video"))) return;
        musicStartedInSession = true;
        RunLog.add("🎵 '틀었어요' 답 + " + app + " 화면 → 말이 끝나면 대화를 끝내요");
        if (main != null) main.post(() -> { if (voice != null) voice.recheckGate(); });
    }

    private final Runnable mediaGuard = new Runnable() {
        @Override public void run() {
            long now = android.os.SystemClock.uptimeMillis();
            boolean playing = prefs().getBoolean(KEY_MEDIA_PAUSE, true) && musicPlaying();
            if (!playing) musicSince = 0;
            else if (musicSince == 0) musicSince = now;
            long act = lastClaudeAction;
            boolean claudeStartedIt = act > 0 && musicSince >= act - 1500 && musicSince - act <= CLAUDE_PLAY_WINDOW_MS;
            if (sessionActive && playing && !musicAtSessionStart && !musicStartedInSession && claudeStartedIt) {
                // Music started right after Claude's own action (Claude played a song). Music from elsewhere
                // keeps the conversation and listening going (the user asked for this). Remember it at the first
                // sight: the recognizer restarts often and takes the audio focus, pausing the video again, so the
                // music may never stay on for 2 seconds in a row (the session then never ended).
                musicStartedInSession = true;
                RunLog.add("🎵 대화 중 재생 시작 감지 → 지금 하던 일을 마치면 대화를 끝내요");
                voice.recheckGate();
            }
            if (sessionActive) {
                // Claude is done (even if it mentioned another request): end the conversation so listening
                // doesn't pause the music.
                Agent a = agent;
                if (musicStartedInSession && (a == null || !a.isBusy()) && (tts == null || !tts.isSpeaking()))
                    endSession("음악이 나오는 동안은 듣기를 쉬어요 · 부르려면 주황 아이콘을 누르세요");
            } else if (playing && now - musicSince >= 2000) {
                voice.recheckGate();
            }
            main.postDelayed(this, 1500);
        }
    };

    private final Runnable idleCheck = new Runnable() {
        @Override public void run() {
            if (!sessionActive) return;
            Agent a = agent;
            boolean quiet = (a == null || !a.isBusy()) && (tts == null || !tts.isSpeaking());
            if (quiet && android.os.SystemClock.uptimeMillis() - lastActivity > IDLE_END_MS)
                endSession("한동안 말씀이 없어서 대화를 마쳤어요");
            else main.postDelayed(this, 30_000);
        }
    };

    // Called by the session agent (any thread).
    void onTurnStarted() {
        if (overlay != null) overlay.setBarMode(AssistantOverlay.BAR_THINKING);
    }

    void onTurnFinished() {
        lastActivity = android.os.SystemClock.uptimeMillis();
        if (overlay != null && (tts == null || !tts.isSpeaking())) overlay.setBarMode(AssistantOverlay.BAR_LISTENING);
        if (cursor != null) cursor.fadeOutLater();
    }

    void thinking() {
        if (overlay != null && (tts == null || !tts.isSpeaking())) overlay.setBarMode(AssistantOverlay.BAR_THINKING);
    }

    /** True while the user is in the middle of saying something (Claude should listen, not act). */
    boolean userSpeaking() {
        return android.os.SystemClock.uptimeMillis() < userSpeakingUntil;
    }

    /** Blocks the agent thread until the user finishes the sentence (at most maxMs). Returns true if it waited. */
    boolean waitWhileUserSpeaking(long maxMs) throws InterruptedException {
        if (!userSpeaking()) return false;
        long end = android.os.SystemClock.uptimeMillis() + maxMs;
        status("끝까지 듣는 중…");
        while (userSpeaking() && android.os.SystemClock.uptimeMillis() < end) Thread.sleep(60);
        Thread.sleep(150); // let the finished words reach the agent's inbox
        return true;
    }

    /** Opens a GitHub issue page with an improvement request for the next app update (user taps Submit). */
    public String openImprovementRequest(String request) {
        String log = RunLog.lastRun();
        if (log.length() > 3000) log = "…" + log.substring(log.length() - 3000);
        String title = "[개선 요청] " + (request.length() > 60 ? request.substring(0, 60) + "…" : request);
        String body = "## 개선 요청 (Claude Ride 대화 중에 남김)\n" + request
                + "\n\n## 최근 실행 기록\n```\n" + log + "\n```\n";
        if (GitHubReporter.enabled(this)) {
            // Token saved: file it directly, nothing for the user to tap.
            try {
                String url = GitHubReporter.post(this, title, body);
                RunLog.add("📝 개선 요청 저장: " + url);
                watchForUpdate();
                return "개선 요청을 GitHub에 저장했고, 지금 바로 자동 반영이 시작됐어요. 보통 5~10분 뒤 새 버전이 나오고, "
                        + "나오면 앱이 알려 줘요. (사용자에게 그렇게 짧게 말해 주세요)";
            } catch (Exception e) {
                RunLog.add("📝 개선 요청 직접 저장 실패 → 브라우저로: " + e.getMessage());
            }
        }
        try {
            String url = "https://github.com/" + Updater.repo(this) + "/issues/new?labels=auto-report&title="
                    + enc(title) + "&body=" + enc(body);
            RunLog.add("📝 개선 요청: " + request);
            openUrl(url);
            return "GitHub에 개선 요청 작성 화면을 열었어요. 제목과 내용을 확인한 뒤 'Create'(또는 'Submit new issue') 버튼을 누르면 "
                    + "저장되고, 매일 저녁 예약 작업이 반영해서 업데이트로 보내요. 로그인 화면이 나오면 사용자에게 로그인을 부탁하세요.";
        } catch (Exception e) {
            return "개선 요청 화면을 열지 못했어요: " + e.getMessage();
        }
    }

    /** After an improvement request: check a few times for the new version and tell the user when it is out. */
    void watchForUpdate() {
        for (long min : new long[]{6, 10, 15, 25}) {
            main.postDelayed(() -> Updater.check(this, true, info -> {
                if (info != null && info.newer && !announcedVersion.equals(info.versionName)) {
                    announcedVersion = info.versionName;
                    notice("새 버전 " + info.versionName + "이 나왔어요 · Claude Ride 앱 ⑥ 업데이트에서 받으세요");
                    if (sessionActive) say("요청하신 내용이 반영된 새 버전이 나왔어요. 앱의 업데이트에서 받으시면 돼요.");
                }
            }), min * 60_000L);
        }
    }

    private String announcedVersion = "";

    private static String enc(String s) throws Exception {
        return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    /** Claude says something: spoken aloud and shown under the bar. */
    public void say(String text) {
        if (text == null || text.trim().isEmpty()) return;
        lastStatus = text;
        if (overlay != null) {
            if (overlay.barVisible()) overlay.setBarCaption(text, false, 6000);
            else overlay.showOrb(text, 3500);
        }
        speak(text);
    }

    /** What Claude is doing right now (shown briefly under the bar, not spoken). */
    public void status(String text) {
        if (text == null || text.isEmpty()) return;
        lastStatus = text;
        if (overlay != null && overlay.barVisible() && (tts == null || !tts.isSpeaking()))
            overlay.setBarCaption(text, false, 2500);
    }

    // ---------------------------------------------------------------- on-screen presence

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private final AssistantOverlay.Actions overlayActions = new AssistantOverlay.Actions() {
        @Override public void onBubbleTap() { toggleSession(); }

        @Override public void onBubbleLongPress() {
            boolean on = !prefs().getBoolean(KEY_LISTEN, true);
            prefs().edit().putBoolean(KEY_LISTEN, on).apply();
            applyPrefs();
            notice(on ? "\"클로드\"라고 부르면 대답할게요" : "부르기 듣기를 껐어요 · 아이콘을 누르면 대화할 수 있어요");
        }

        @Override public void onOrbTap() {
            if (sessionActive) {
                Agent a = agent;
                if (a != null && a.isBusy()) stopTask();
                else overlay.hideOrb();
            } else {
                overlay.hideOrb();
            }
        }

        @Override public void onStopTap() { endSession("대화를 마쳤어요"); }
    };

    /**
     * Silences the "틱틱" for the whole conversation: touch sounds (system stream) and the recognizer's
     * start/end sounds, which replay every few seconds while the user is quiet (Claude thinking or working).
     * Those used to be muted only around each recognizer start, so the end sound still ticked.
     */
    private void muteSessionSounds() {
        SoundMuter.mute(this, android.media.AudioManager.STREAM_SYSTEM, "session");
        SoundMuter.mute(this, android.media.AudioManager.STREAM_NOTIFICATION, "session");
    }

    /** Applies settings changed in the app. */
    void applyPrefs() {
        if (main == null) return;
        main.post(() -> {
            SharedPreferences p = prefs();
            if (overlay != null) overlay.setBubbleHidden(p.getBoolean(KEY_HIDE_BUBBLE, false));
            voice.setBargeIn(p.getBoolean(KEY_BARGE_IN, true));
            voice.setMuteBeep(p.getBoolean(KEY_MUTE_BEEP, true));
            if (sessionActive) {
                if (p.getBoolean(KEY_MUTE_TICKS, true)) muteSessionSounds();
                else SoundMuter.release(this, "session");
            }
            boolean listen = p.getBoolean(KEY_LISTEN, true);
            if (listen || sessionActive) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) voice.start();
            } else {
                voice.stop();
            }
            if (overlay != null) overlay.setListening(listen);
        });
    }

    /** Legacy name kept for the update notice. */
    public void setStatus(String text) { status(text); }

    /** A short message the user should see: the orb appears with it for a few seconds. */
    public void notice(String text) {
        lastStatus = text;
        if (overlay != null) overlay.showOrb(text, 3500);
    }

    /** 0 = starting, 1 = ready, -1 = failed (recreated on the next speak). */
    private volatile int ttsState;
    /** Sentences said before the voice engine was ready: spoken as soon as it is (they used to be dropped). */
    private final java.util.List<String> pendingSpeech = new java.util.ArrayList<>();

    /**
     * Creates the voice (TTS). The assistant sometimes said nothing at all: sentences sent before the engine
     * finished starting were dropped, and a failed/dead engine was never started again.
     */
    private void initTts() {
        ttsState = 0;
        final TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(this, s -> {
            TextToSpeech t = holder[0];
            if (t != null && t != tts) return; // an older engine that was replaced
            if (s != TextToSpeech.SUCCESS || t == null) { // (a failure can be reported inside the constructor)
                ttsState = -1;
                RunLog.add("🔇 목소리(TTS) 준비 실패 (" + s + ") → 다음 말할 때 다시 시작");
                return;
            }
            int r = t.setLanguage(Locale.KOREAN);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
                RunLog.add("🔇 TTS에 한국어 음성이 없어요 (" + r + ") · 설정 > 텍스트 음성 변환에서 한국어를 받아 주세요");
            ttsState = 1;
            java.util.List<String> waiting;
            synchronized (pendingSpeech) {
                waiting = new java.util.ArrayList<>(pendingSpeech);
                pendingSpeech.clear();
            }
            for (String w : waiting) speak(w);
        });
        tts = holder[0];
        // Tell the microphone what we are saying, so our own voice is not taken as the user's.
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { main.post(() -> onSpeechStart(id)); }
            @Override public void onDone(String id) { main.postDelayed(AgentService.this::onSpeechEnd, 200); }
            @Override public void onError(String id) {
                RunLog.add("🔇 말하기 오류 (TTS)");
                main.postDelayed(AgentService.this::onSpeechEnd, 200);
            }
            @Override public void onStop(String id, boolean interrupted) {
                main.postDelayed(AgentService.this::onSpeechEnd, 200);
            }
        });
    }

    public void speak(String text) {
        if (text == null || text.isEmpty()) return;
        if (tts == null || ttsState != 1) {
            synchronized (pendingSpeech) {
                if (pendingSpeech.size() < 5) pendingSpeech.add(text);
            }
            if ((tts == null || ttsState == -1) && main != null) {
                main.post(() -> {
                    if (tts != null && ttsState != -1) return;
                    if (tts != null) try { tts.shutdown(); } catch (Exception ignored) { }
                    initTts();
                });
            }
            return;
        }
        String id = "c" + System.nanoTime();
        utterances.put(id, text);
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) {
            // The engine died (updated, killed...): start it again and say this once it is ready.
            utterances.remove(id);
            RunLog.add("🔇 말하기 실패 → 목소리 다시 시작");
            ttsState = -1;
            synchronized (pendingSpeech) { pendingSpeech.add(text); }
            if (main != null) main.post(() -> {
                if (ttsState != -1) return;
                try { tts.shutdown(); } catch (Exception ignored) { }
                initTts();
            });
        }
    }

    private void onSpeechStart(String id) {
        String text = utterances.remove(id);
        if (voice != null) voice.setSpeaking(text == null ? "…" : text);
        if (overlay != null) overlay.setBarMode(AssistantOverlay.BAR_SPEAKING);
    }

    private void onSpeechEnd() {
        if (tts != null && tts.isSpeaking()) return;
        lastSpeechEnd = android.os.SystemClock.uptimeMillis();
        if (voice != null) voice.setSpeaking(null);
        Agent a = agent;
        if (overlay != null) overlay.setBarMode(a != null && a.isBusy()
                ? AssistantOverlay.BAR_THINKING : AssistantOverlay.BAR_LISTENING);
    }

    // ---------------------------------------------------------------- hearing

    private boolean wakeWordOn() { return prefs().getBoolean(KEY_WAKE, true); }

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

    private final VoiceInput.Listener voiceListener = new VoiceInput.Listener() {
        @Override public void onPartial(String text) {
            if (sessionActive) {
                lastActivity = android.os.SystemClock.uptimeMillis();
                userSpeakingUntil = lastActivity + 2500;
                if (overlay.orbVisible()) overlay.showOrb(text, 6000);
                else overlay.setBarCaption(text, true, 4000);
            } else if (!wakeWordOn() || afterWakeWord(text) != null) {
                String after = wakeWordOn() ? afterWakeWord(text) : text;
                overlay.showOrb(after == null || after.isEmpty() ? "듣고 있어요…" : after, 6000);
            }
        }

        @Override public void onUtterance(String text) {
            userSpeakingUntil = 0;
            heard(text);
        }

        @Override public void onLevel(float rmsDb) {
            if (overlay == null) return;
            overlay.setLevel(rmsDb);
            overlay.setBarLevel(rmsDb);
        }

        @Override public void onBargeIn() {
            // The user talks over Claude: stop speaking and listen.
            if (tts != null && tts.isSpeaking()) tts.stop();
        }

        @Override public void onPausedForMedia(boolean paused) {
            if (overlay != null) overlay.setListening(!paused && prefs().getBoolean(KEY_LISTEN, true));
            RunLog.add(paused ? "🎤 듣기 잠시 멈춤 (" + holdReason + ") · 마이크 꺼짐" : "🎤 다시 듣기 (" + holdReason + " 끝)");
        }

        @Override public void onFatal(String message) {
            notice(message);
            if (overlay != null) overlay.setListening(false);
        }
    };

    /** A complete phrase the user said. Main thread. */
    private void heard(String text) {
        String n = VoiceInput.norm(text);
        if (n.isEmpty()) return;
        lastActivity = android.os.SystemClock.uptimeMillis();
        if (containsAny(n, MIC_OFF_WORDS)) {
            prefs().edit().putBoolean(KEY_LISTEN, false).apply();
            endSession(null);
            voice.stop();
            notice("듣기를 껐어요 · 아이콘을 누르면 다시 대화할 수 있어요");
            return;
        }
        if (!sessionActive) {
            if (!wakeWordOn()) {
                startSession(text);
                return;
            }
            String after = afterWakeWord(text);
            if (after == null) {
                if (overlay.orbVisible()) overlay.hideOrb();
                return; // not addressed to Claude
            }
            startSession(after.isEmpty() ? null : after);
            return;
        }
        Agent a = agent;
        boolean busy = a != null && a.isBusy();
        if (n.length() <= 6 && containsAny(n, STOP_WORDS)) {
            stopTask();
            overlay.setBarCaption("멈췄어요", false, 2000);
            return;
        }
        if (!busy && containsAny(n, END_WORDS)) {
            say("네, 대화를 마칠게요.");
            main.postDelayed(() -> endSession(null), 1500);
            return;
        }
        overlay.hideOrb();
        overlay.setBarCaption(text, true, 3000);
        if (a != null) a.submit(text);
    }

    // ---------------------------------------------------------------- eyes

    private volatile long lastShotAt;

    /** Takes a screenshot (hides this app's overlays while capturing). Runs on a worker thread. */
    public Bitmap capture() throws Exception {
        if (overlay != null) overlay.setHiddenForCapture(true);
        if (cursor != null) cursor.setHidden(true);
        Thread.sleep(34); // two frames for the hidden overlays to leave the screen
        try {
            for (int attempt = 0; attempt < 4; attempt++) {
                // Android allows one accessibility screenshot per ~333 ms: wait exactly as long as needed.
                long since = android.os.SystemClock.uptimeMillis() - lastShotAt;
                if (since < 340) Thread.sleep(340 - since);
                final int[] failure = {0};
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
                    @Override public void onFailure(int code) { failure[0] = code; done.countDown(); }
                });
                done.await(5, TimeUnit.SECONDS);
                lastShotAt = android.os.SystemClock.uptimeMillis();
                if (out.get() != null) return out.get();
                if (failure[0] != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) Thread.sleep(200);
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
        lastClaudeAction = android.os.SystemClock.uptimeMillis();
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        if (overlay != null) {
            overlay.clearForGesture(); // our overlays must not cover or catch the touch
            Thread.sleep(40);          // let the window manager apply the pass-through first
        }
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

    /** Types into the focused field. append=true adds at the end (keyboard-like), false replaces the content. */
    public String typeText(String text, boolean append) throws InterruptedException {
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
        if (append) {
            CharSequence cur = f.getText();
            if (cur != null && cur.length() > 0 && !f.isShowingHintText()) text = cur + text;
        }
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
    /** Bounds of the smallest scrollable area under (x, y) that is smaller than the screen, or null. */
    public Rect scrollAreaAt(float x, float y) {
        List<AccessibilityNodeInfo> found = new ArrayList<>();
        for (AccessibilityNodeInfo r : otherRoots())
            collect(r, n -> n.isScrollable() && n.isVisibleToUser(), found, 0);
        int[] size = screenSize();
        long screen = (long) size[0] * size[1];
        Rect best = null;
        Rect b = new Rect();
        for (AccessibilityNodeInfo n : found) {
            n.getBoundsInScreen(b);
            if (!b.contains((int) x, (int) y) || b.width() < 40 || b.height() < 40) continue;
            long area = (long) b.width() * b.height();
            if (area > screen * 0.85) continue; // the page itself: no special handling needed
            if (best == null || area < (long) best.width() * best.height()) best = new Rect(b);
        }
        return best;
    }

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

    /** Moves the on-screen pointer without touching. */
    public void pointAt(float x, float y) throws InterruptedException {
        pointTo(x, y, "");
    }

    /** Circles something on the screen for a few seconds, to show the user. */
    public void highlight(float x, float y, float radius, String label) {
        if (cursor != null) cursor.highlight(x, y, radius, label);
    }

    /** Keyboard keys from the computer-use toolset, mapped to what a phone can do. */
    public String computerKey(String key, int repeat) throws InterruptedException {
        String k = key == null ? "" : key.trim().toLowerCase(Locale.ROOT).replace(" ", "");
        switch (k) {
            case "return": case "enter": case "kp_enter":
                return pressKey("enter");
            case "escape": case "esc": case "alt+left": case "browser_back":
                return pressKey("back");
            case "super": case "meta": case "win":
                return pressKey("home");
            case "backspace": case "delete": {
                AccessibilityNodeInfo f = focusedInput();
                if (f == null) return "선택된 입력칸이 없어요. 입력칸을 먼저 누르세요.";
                CharSequence cur = f.isShowingHintText() ? "" : f.getText();
                String t = cur == null ? "" : cur.toString();
                t = t.substring(0, Math.max(0, t.length() - repeat));
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t);
                return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) ? "ok" : "지우기 실패";
            }
            case "ctrl+a": {
                AccessibilityNodeInfo f = focusedInput();
                if (f == null) return "선택된 입력칸이 없어요";
                CharSequence cur = f.getText();
                Bundle sel = new Bundle();
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0);
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cur == null ? 0 : cur.length());
                return f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel) ? "ok" : "전체 선택 실패";
            }
            case "ctrl+c": case "ctrl+x": case "ctrl+v": {
                AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f == null) return "선택된 입력칸이 없어요";
                int action = k.endsWith("c") ? AccessibilityNodeInfo.ACTION_COPY
                        : k.endsWith("x") ? AccessibilityNodeInfo.ACTION_CUT : AccessibilityNodeInfo.ACTION_PASTE;
                return f.performAction(action) ? "ok" : "실패";
            }
            default:
                return "지원하지 않는 키예요 (" + key + "). 폰에서는 phone_key(back/home), scroll, 화면 버튼 누르기를 쓰세요.";
        }
    }

    public String pressKey(String key) throws InterruptedException {
        lastClaudeAction = android.os.SystemClock.uptimeMillis();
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
        lastClaudeAction = android.os.SystemClock.uptimeMillis();
        if (cursor != null) cursor.label("앱 열기: " + shorten(name, 20));
        PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(q, 0);
        String want = norm(name);
        // Names people say that differ from the app label.
        for (String[] alias : APP_ALIASES) if (want.contains(alias[0])) { want = alias[1]; break; }
        ResolveInfo best = null;
        int bestScore = 0;
        boolean partial = false;
        for (ResolveInfo ri : apps) {
            String label = norm(String.valueOf(ri.loadLabel(pm)));
            String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
            int score = 0;
            boolean weak = false;
            if (label.equals(want)) score = 1000;
            // The label contains everything that was asked for ("스마트스토어" → "네이버 스마트스토어센터").
            else if (label.contains(want)) score = 600 + 300 * want.length() / Math.max(1, label.length());
            // Only part of the request matches the label ("스마트스토어" vs "스토어"): weak, can be the wrong app.
            else if (label.length() >= 2 && want.contains(label)) {
                score = 200 * label.length() / Math.max(1, want.length());
                weak = true;
            } else if (pkg.contains(want)) score = 100;
            if (score > bestScore) { bestScore = score; best = ri; partial = weak; }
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
        String label = String.valueOf(best.loadLabel(pm));
        if (partial)
            return "'" + label + "' 실행함 (주의: 요청한 '" + name + "'과 이름이 일부만 같아요. 맞는 앱이 아니면 뒤로 가서 "
                    + "홈 화면의 폴더 안에서 정확한 이름의 앱을 찾으세요)";
        return "'" + label + "' 실행함";
    }

    /** {what the user may say, the app label to look for} (both already normalized: no spaces, lower case). */
    private static final String[][] APP_ALIASES = {
            {"스마트스토어센터", "스마트스토어센터"},
            {"스마트스토어", "스마트스토어센터"},
            {"카톡", "카카오톡"},
            {"유튜브", "youtube"},
            {"농협은행", "nh스마트뱅킹"},
            {"기업은행", "i-onebank기업"},
            // Shinhan Bank: "신한" alone opens 신한카드, so map bank names to the SOL뱅크 label.
            {"신한은행", "sol뱅크"},
            {"sol뱅크", "sol뱅크"},
    };

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }
}
