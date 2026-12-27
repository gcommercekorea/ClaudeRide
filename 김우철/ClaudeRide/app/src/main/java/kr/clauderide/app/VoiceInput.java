package kr.clauderide.app;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Continuous listening that feels live and does not cut the user off.
 *
 * - Prefers Android's segmented session (API 33+): one recognition session that keeps listening across pauses,
 *   so there is no restart gap (and no restart beep). Falls back to a fast restart loop where it is unsupported.
 * - Decides itself when the user has finished speaking ("endpointing"): after a phrase that ends in a connective
 *   ("…하고", "…는데") it waits longer, and any new speech within the wait is joined to the same utterance.
 * - Barge-in: while the app is speaking, the microphone stays on; words that match what the app is saying (its own
 *   voice coming back through the speaker) are ignored, anything else interrupts the app.
 * All methods run on the main thread.
 */
final class VoiceInput {

    interface Listener {
        /** Live words of the phrase being spoken right now (already-finished parts included). */
        void onPartial(String text);
        /** The user finished saying something. */
        void onUtterance(String text);
        /** Microphone level (dB, roughly -2..10). */
        void onLevel(float rmsDb);
        /** The user started talking while the app was speaking (barge-in). */
        void onBargeIn();
        /** Listening could not continue (no permission, no recognizer). */
        void onFatal(String message);

        /** Listening paused (true) or resumed (false) because music/video is playing. */
        void onPausedForMedia(boolean paused);
    }

    /** Decides whether listening must hold off right now (e.g. music is playing and no conversation is open). */
    interface Gate { boolean holdOff(); }

    private Gate gate;
    private boolean heldOff;

    void setGate(Gate g) { gate = g; }

    /**
     * The recognizer takes the phone's audio focus whenever it starts, which pauses YouTube/music. While the gate
     * says so, stop listening and don't restart; check again every 2 seconds.
     */
    void recheckGate() {
        if (!running || gate == null || !gate.holdOff()) return;
        if (active && recognizer != null) {
            try { recognizer.cancel(); } catch (Exception ignored) { }
            active = false;
        }
        holdOffNow();
    }

    private void holdOffNow() {
        if (!heldOff) {
            heldOff = true;
            listener.onPausedForMedia(true);
        }
        schedule(2000);
    }

    /** Phrase endings that mean "I'm not done yet". */
    private static final Pattern UNFINISHED = Pattern.compile(
            "(고|서|면|는데|은데|인데|니까|지만|거나|하고|랑|이랑|와|과|를|을|에|에서|로|으로|의|도|그리고|그래서|그러면|근데|그다음|다음에|음|어|저기|그)[\\s,.]*$");
    // User asked for 2–3 s before the turn ends (0.9 s cut them off mid-thought), then a bit more when the
    // phrase sounds unfinished (they often pause and continue).
    private static final long WAIT_FINISHED_MS = 2000;
    private static final long WAIT_UNFINISHED_MS = 3500;

    private final Context ctx;
    private final Handler main;
    private final Listener listener;

    private SpeechRecognizer recognizer;
    private boolean running, active, segmented = Build.VERSION.SDK_INT >= 33, segmentedFailed;
    private int errorStreak;
    private long startedAt;

    private final StringBuilder pending = new StringBuilder(); // finished phrases not yet delivered
    private String live = "";                                  // current partial phrase
    private final Runnable flush = this::flushUtterance;

    // Barge-in / echo filtering.
    private boolean bargeIn = true;
    private boolean paused;            // used when barge-in is off: mic off while the app speaks
    private String speaking = "";      // what the app is saying now (normalized)
    private long speakingUntil;        // echo can arrive a little after the speech ends
    private final Runnable restart = this::listenNow;

    // Silencing the recognizer's start "ding": mute system/notification sounds (and media, only when nothing is
    // playing) for the moment the recognizer starts, then restore them.
    private boolean muteBeep = true;
    private final Runnable unmute = this::unmuteNow;

    VoiceInput(Context ctx, Handler main, Listener listener) {
        this.ctx = ctx;
        this.main = main;
        this.listener = listener;
    }

    boolean running() { return running; }

    void setBargeIn(boolean on) { bargeIn = on; }

    void setMuteBeep(boolean on) {
        muteBeep = on;
        if (!on) unmuteNow();
    }

    private void muteForStart() {
        if (!muteBeep) return;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        SoundMuter.mute(ctx, AudioManager.STREAM_SYSTEM, "beep");
        SoundMuter.mute(ctx, AudioManager.STREAM_NOTIFICATION, "beep");
        // Media too, but never while music/video or our own voice is playing.
        // Never the media stream: it would cut out music/video the user is playing.
        beepMuted = true;
        main.removeCallbacks(unmute);
        main.postDelayed(unmute, 1500); // safety net if the recognizer never reports ready
    }

    private boolean beepMuted;

    private void unmuteNow() {
        main.removeCallbacks(unmute);
        if (!beepMuted) return;
        beepMuted = false;
        SoundMuter.release(ctx, "beep");
    }

    void start() {
        if (running) {
            // Already listening (e.g. for "클로드") and a conversation opens: make sure the recognizer is really
            // alive, and don't wait up to 2 s for a held-off restart.
            if (heldOff) schedule(50);
            else checkStalled();
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            listener.onFatal("이 폰에서 음성 인식을 쓸 수 없어요");
            return;
        }
        running = true;
        errorStreak = 0;
        listenNow();
        main.removeCallbacks(watchdog);
        main.postDelayed(watchdog, 3000);
    }

    // Watchdog: the recognizer sometimes stops calling back without an error (no level, no result), leaving
    // "active" stuck so nothing is ever heard again (the user talked and the app did not react at all).
    private static final long STALL_MS = 8000;
    private long lastSign; // last callback from the recognizer

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (!running) return;
            checkStalled();
            main.postDelayed(this, 3000);
        }
    };

    private void checkStalled() {
        if (!running || !active || paused) return;
        long quiet = SystemClock.uptimeMillis() - lastSign;
        if (quiet < STALL_MS) return;
        RunLog.add("🎤 음성 인식이 " + (quiet / 1000) + "초 동안 응답 없음 → 다시 시작");
        resetRecognizer();
        schedule(100);
    }

    void stop() {
        running = false;
        unmuteNow();
        main.removeCallbacks(watchdog);
        main.removeCallbacks(restart);
        main.removeCallbacks(flush);
        pending.setLength(0);
        live = "";
        if (recognizer != null) {
            try { recognizer.cancel(); } catch (Exception ignored) { }
        }
        active = false;
    }

    void destroy() {
        stop();
        if (recognizer != null) {
            try { recognizer.destroy(); } catch (Exception ignored) { }
            recognizer = null;
        }
    }

    /** The app started saying this (null/empty when it stopped). */
    void setSpeaking(String text) {
        if (text != null && !text.isEmpty()) {
            speaking = speaking.length() > 400 ? norm(text) : speaking + norm(text);
            speakingUntil = Long.MAX_VALUE;
            if (!bargeIn && !paused) {
                paused = true;
                main.removeCallbacks(restart);
                if (recognizer != null && active) {
                    try { recognizer.cancel(); } catch (Exception ignored) { }
                    active = false;
                }
            }
        } else {
            speakingUntil = SystemClock.uptimeMillis() + 1200;
            if (paused) {
                paused = false;
                schedule(150);
            }
        }
    }

    private boolean appSpeaking() {
        if (SystemClock.uptimeMillis() > speakingUntil) speaking = "";
        return !speaking.isEmpty();
    }

    /** True if the heard words are (mostly) the app's own voice coming back through the speaker. */
    private boolean isEcho(String heard) {
        if (!appSpeaking()) return false;
        String h = norm(heard);
        if (h.length() < 2) return true;
        Set<String> said = bigrams(speaking);
        Set<String> got = bigrams(h);
        if (got.isEmpty()) return true;
        int hit = 0;
        for (String g : got) if (said.contains(g)) hit++;
        return hit >= got.size() * 0.5;
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) out.add(s.substring(i, i + 2));
        return out;
    }

    static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}…“”‘’]", "");
    }

    // ------------------------------------------------------------------------------------ recognizer

    private void schedule(long ms) {
        main.removeCallbacks(restart);
        if (running) main.postDelayed(restart, ms);
    }

    private void listenNow() {
        if (!running || active || paused) return;
        if (gate != null && gate.holdOff()) {
            holdOffNow();
            return;
        }
        if (heldOff) {
            heldOff = false;
            listener.onPausedForMedia(false);
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(ctx);
            recognizer.setRecognitionListener(callbacks);
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        // Hints (some recognizers ignore them): don't end a phrase on a short pause.
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000);
        if (segmented && !segmentedFailed) {
            // One long session that reports each phrase as a segment, without stopping in between.
            i.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS);
            i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 10 * 60_000L);
        }
        try {
            muteForStart();
            recognizer.startListening(i);
            active = true;
            startedAt = SystemClock.uptimeMillis();
            lastSign = startedAt;
        } catch (Exception e) {
            resetRecognizer();
            schedule(1000);
        }
    }

    private void resetRecognizer() {
        if (recognizer != null) {
            try { recognizer.destroy(); } catch (Exception ignored) { }
            recognizer = null;
        }
        active = false;
    }

    private void heardPhrase(String text) {
        if (text == null) return;
        text = text.trim();
        if (text.isEmpty()) return;
        if (isEcho(text)) return;
        if (appSpeaking()) listener.onBargeIn();
        if (pending.length() > 0) pending.append(' ');
        pending.append(text);
        live = "";
        listener.onPartial(pending.toString());
        main.removeCallbacks(flush);
        main.postDelayed(flush, UNFINISHED.matcher(text).find() ? WAIT_UNFINISHED_MS : WAIT_FINISHED_MS);
    }

    private void flushUtterance() {
        String u = pending.toString().trim();
        pending.setLength(0);
        live = "";
        if (!u.isEmpty()) listener.onUtterance(u);
    }

    private static String first(Bundle b) {
        if (b == null) return null;
        ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return r == null || r.isEmpty() ? null : r.get(0);
    }

    private final RecognitionListener callbacks = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle b) {
            lastSign = SystemClock.uptimeMillis();
            errorStreak = 0;
            main.removeCallbacks(unmute);
            main.postDelayed(unmute, 350); // the start sound has played (silently) by now
        }
        @Override public void onBeginningOfSpeech() { lastSign = SystemClock.uptimeMillis(); }
        @Override public void onRmsChanged(float v) {
            lastSign = SystemClock.uptimeMillis();
            listener.onLevel(v);
        }
        @Override public void onBufferReceived(byte[] b) { lastSign = SystemClock.uptimeMillis(); }
        @Override public void onEndOfSpeech() { lastSign = SystemClock.uptimeMillis(); }
        @Override public void onEvent(int t, Bundle b) { lastSign = SystemClock.uptimeMillis(); }

        @Override public void onPartialResults(Bundle b) {
            lastSign = SystemClock.uptimeMillis();
            String p = first(b);
            if (p == null || p.trim().isEmpty() || isEcho(p)) return;
            if (appSpeaking()) listener.onBargeIn();
            // The user is still talking: hold the utterance open.
            main.removeCallbacks(flush);
            live = p.trim();
            listener.onPartial(pending.length() > 0 ? pending + " " + live : live);
        }

        @Override public void onSegmentResults(Bundle b) {
            lastSign = SystemClock.uptimeMillis();
            heardPhrase(first(b));
        }

        @Override public void onEndOfSegmentedSession() {
            active = false;
            schedule(50);
        }

        @Override public void onResults(Bundle b) {
            active = false;
            heardPhrase(first(b));
            schedule(50);
        }

        @Override public void onError(int error) {
            active = false;
            main.removeCallbacks(unmute);
            main.postDelayed(unmute, 300);
            if (!running) return;
            long ranFor = SystemClock.uptimeMillis() - startedAt;
            switch (error) {
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    running = false;
                    listener.onFatal("마이크 권한이 없어요. Claude Ride 앱에서 허용해 주세요");
                    return;
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    if (ranFor > 400) {
                        errorStreak = 0;
                        schedule(50);
                        return;
                    }
                    break;
                case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
                case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                case SpeechRecognizer.ERROR_CLIENT:
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    // A segmented session the recognizer can't do usually fails right away: use the classic loop.
                    if (segmented && !segmentedFailed && ranFor < 1500) {
                        segmentedFailed = true;
                        RunLog.add("음성 인식: 연속 듣기(세그먼트) 미지원 → 일반 방식으로 전환 (오류 " + error + ")");
                        resetRecognizer();
                        schedule(100);
                        return;
                    }
                    resetRecognizer();
                    break;
                default:
                    break;
            }
            errorStreak++;
            if (errorStreak == 3) RunLog.add("🎤 음성 인식 오류가 계속됨 (오류 " + error + ")");
            schedule(Math.min(5000, 300L * errorStreak));
        }
    };
}
