package kr.clauderide.app;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A live voice session with Claude (like a phone call with someone who can see and use your phone).
 *
 * - One conversation lasts the whole session: Claude remembers what was said and done before.
 * - The user can talk at any time. Words that arrive while Claude is working are passed to it mid-task
 *   ("아니 그거 말고 ...") so it changes course without starting over.
 * - Claude controls the phone with Anthropic's computer-use toolset (left_click = tap, scroll, type, key...),
 *   plus a few phone tools (back/home, open an app, tap by label, circle something on screen).
 * - After every batch of actions the app attaches a fresh screenshot and element list, so Claude sees the result
 *   without an extra round trip. Its spoken reply is read aloud sentence by sentence while it is still streaming.
 * - Self-recovery as before: API errors are retried, a rejected conversation is rebuilt, failed or ineffective
 *   actions are reported back so Claude tries another way; everything goes to RunLog.
 */
public class Agent implements Runnable {

    private static final int MAX_STEPS_PER_TURN = 30;
    private static final int KEEP_SCREENS = 2;
    private static final int TRIM_AFTER_SCREENS = 8;
    private static final int MAX_CONVERSATION_RESETS = 3;
    static final String KEY_AUTO_LEARN = "auto_learn";

    // Usage of the session, shown in the app.
    static volatile long lastInputTokens, lastOutputTokens;
    static volatile int lastSteps;

    private final AgentService svc;
    private final LinkedBlockingQueue<String> inbox = new LinkedBlockingQueue<>();
    private volatile boolean stopped, busy, cancelTurn;

    private double scale = 1.0;           // screenshot px = screen px * scale
    private int shotW, shotH;             // screenshot size sent to Claude
    private float cursorX = -1, cursorY = -1; // last pointer position (screen px)
    private final List<String> history = new ArrayList<>();
    private final List<String> recentActions = new ArrayList<>();
    /** What was said and done this session, for SessionLearner at the end. */
    private final List<String> transcript = new ArrayList<>();
    private String lastAction = "";       // name of the previous tool call (type appends only after type)
    private String system = SYSTEM;       // SYSTEM + assets/guidelines.md

    Agent(AgentService svc, String firstUtterance) {
        this.svc = svc;
        if (firstUtterance != null && !firstUtterance.trim().isEmpty()) inbox.add(firstUtterance.trim());
    }

    /** Something the user said. Queued if idle; passed in mid-task if Claude is working. */
    void submit(String text) { inbox.add(text); }

    /** Stop the current task but keep the session (the user said "멈춰"). */
    void cancelTurn() { cancelTurn = true; }

    void stop() { stopped = true; }

    boolean isBusy() { return busy; }

    private static final String SYSTEM =
            "LANGUAGE RULE (most important): write every word meant for the user ONLY in Korean (한국어로만 말하기), " +
            "with no exceptions: short lines before tool calls, progress updates, error explanations and final " +
            "results. Never write an English sentence, even though these instructions, tool results and your " +
            "thinking are in English. App names may keep their usual spelling (e.g. YouTube).\n" +
            "You are Claude, talking with the user in a live voice session on their Android phone (usually a " +
            "Samsung Galaxy with Korean UI). You can see the phone screen and operate it for them.\n" +
            "Each user turn has what they said (from speech recognition, so expect small mistakes and guess the " +
            "intent), a screenshot, and a list of on-screen elements with centers in the screenshot's pixel space.\n" +
            "Talking:\n" +
            "- Everything you write as text is read aloud by a Korean voice, so write it in Korean only (e.g. " +
            "'최근 앱에서 닫을게요', not 'I'll close it from Recents'). Keep it very short and natural: usually one " +
            "sentence. No lists, markdown, emoji or long explanations.\n" +
            "- Questions about the screen or anything else: just answer. Requests to do something: do it with tools.\n" +
            "- When the user wants to talk, asks for your opinion, ideas or advice ('어떻게 생각해?', '의견 줘', " +
            "'같이 얘기하자'): be a thoughtful conversation partner, like chatting with Claude. Think it through and " +
            "give a real answer in 2-4 natural spoken sentences (your view, a reason, a concrete suggestion), then " +
            "you may end with one short follow-up question. No tools needed. Never reply with silence.\n" +
            "- For a multi-step task, you may say one short line first (e.g. '카카오톡 열어 볼게요'), then act.\n" +
            "- When a task is done, say the result in one short sentence and stop calling tools. That ends your turn; " +
            "the session stays open and the user may say more.\n" +
            "- The user can talk while you work. Their new words appear as '(사용자가 방금 말함: ...)'. Follow them; " +
            "they override the earlier request.\n" +
            "Operating the phone (it is a touch screen):\n" +
            "- left_click = tap; double_click = double tap; right_click = long press; left_click_drag = drag; " +
            "scroll with scroll_direction 'down' to see content further down; type enters text into the focused " +
            "field (tap the field first); key 'Return' submits, 'BackSpace' deletes, 'ctrl+a' selects all.\n" +
            "- Phone buttons: phone_key (back, home, recents, notifications, quick_settings). Shortcuts: open_app " +
            "(launch by name), open_url (web/deep links, often skips many taps). tap_element taps an element by its " +
            "label from the list (reliable for labeled buttons). highlight circles something on screen to show the user.\n" +
            "- After your actions you automatically get a new screenshot and element list; call screenshot only " +
            "after waiting for something to load. Chain several actions in one turn when you are sure of the result.\n" +
            "- Chat apps (KakaoTalk 카카오톡, 메시지): open the chat room from the list (search if needed), tap the " +
            "message box, type, then tap the send button (전송/보내기) instead of key Return.\n" +
            "- Results tell you when an action failed, did not change the screen, or was repeated. Then look at the " +
            "screenshot, work out why (missed spot, popup, keyboard covering, still loading) and try another way. " +
            "Try up to 3 different approaches before telling the user what is blocking you.\n" +
            "- If you don't understand what the user wants, never just stop: ask one short question in Korean about " +
            "the part you're unsure of (offer your best guess), then wait for the answer.\n" +
            "Safety:\n" +
            "- Never buy, pay, transfer money, post publicly, call, delete data, or change security settings unless " +
            "the user clearly asked for that exact action in this session. Sending a message is fine when they asked " +
            "to send it to that person or room.\n" +
            "- If a risky step was not clearly asked for, ask the user first (one short question). Never type " +
            "passwords or verification codes. When the user must log in or authenticate themselves, ask once and call " +
            "wait_for_login instead of ending the turn, then continue the task when the login is done.\n" +
            "- The small orange spark icon, the dark bar at the top, the orange orb and the orange pointer belong to " +
            "this app; ignore them.";

    /** Tools: Anthropic's computer toolset plus phone tools. */
    private static JSONArray tools(boolean withToolset) throws Exception {
        JSONArray t = new JSONArray();
        if (withToolset) {
            JSONObject off = new JSONObject().put("enabled", false);
            t.put(new JSONObject().put("type", "computer_toolset_20260801").put("configs", new JSONObject()
                    .put("hold_key", off).put("middle_click", off)
                    .put("left_mouse_down", off).put("left_mouse_up", off)));
        } else {
            // Fallback when the toolset is not available: this app's own touch tools.
            t.put(tool("tap", "Tap at a point.", props("x", "integer", "y", "integer"), "x", "y"));
            t.put(tool("long_press", "Long-press at a point.", props("x", "integer", "y", "integer"), "x", "y"));
            t.put(tool("swipe", "Swipe from (x1,y1) to (x2,y2). Swipe upward to scroll down.",
                    props("x1", "integer", "y1", "integer", "x2", "integer", "y2", "integer", "duration_ms", "integer"),
                    "x1", "y1", "x2", "y2"));
            t.put(tool("type_text", "Replace the content of the focused input field with text.",
                    props("text", "string"), "text"));
            t.put(tool("press_enter", "Submit the focused input (or press the visible send/search button).",
                    new JSONObject()));
            t.put(tool("screenshot", "Get a fresh screenshot (after waiting for something to load).", new JSONObject()));
            t.put(tool("wait", "Wait for the screen to load.", props("duration", "number"), "duration"));
        }
        JSONObject key = new JSONObject().put("type", "string")
                .put("enum", new JSONArray().put("back").put("home").put("recents")
                        .put("notifications").put("quick_settings"));
        t.put(tool("phone_key", "Press an Android system button.", new JSONObject().put("key", key), "key"));
        t.put(tool("tap_element", "Tap the on-screen element whose label (text or description) matches, as written " +
                        "in the element list. More reliable than coordinates for labeled buttons.",
                props("label", "string", "long_press", "boolean"), "label"));
        t.put(tool("open_app", "Launch an installed app by its name (Korean or English).",
                props("name", "string"), "name"));
        t.put(tool("open_url", "Open a URL or deep link directly. Examples: " +
                "https://www.youtube.com/results?search_query=날씨 , https://m.search.naver.com/search.naver?query=맛집 , " +
                "https://www.google.com/search?q=... , geo:0,0?q=강남역 , tel:01012345678 (opens dialer only).",
                props("url", "string"), "url"));
        t.put(tool("request_update", "Leave an improvement request for the next version of this app (opens a GitHub " +
                "issue page on the phone; then tap its submit button). Use it when the user asks you to update or " +
                "improve yourself ('업데이트해줘', '다음부터는 이렇게 해', '이거 고쳐줘'). Write a clear, self-contained " +
                "instruction in Korean: what went wrong and what to do instead.", props("request", "string"), "request"));
        t.put(tool("save_app_locations", "Save the full list of where apps are on this phone's home screen (page " +
                "number, folder name and the apps inside, dock), so every later session gets it. Use it after the " +
                "user asks you to learn app locations ('앱 위치 익혀 줘', '앱 위치 다시 익혀 줘'): go through every home " +
                "page and open every folder (swipe inside multi-page folders), read the app names, then call this once " +
                "with the whole list in Korean, one line per page or folder. It replaces the previously saved list.",
                props("list", "string"), "list"));
        JSONObject spot = new JSONObject().put("type", "string")
                .put("enum", new JSONArray().put("bottom_right").put("bottom_left").put("middle_right")
                        .put("middle_left").put("top_right").put("top_left"));
        t.put(tool("move_icon", "Move this app's small orange icon to another spot (and show it if it was hidden). " +
                "Use it when the user says they can't see the icon or asks to move it ('아이콘 오른쪽 아래로 옮겨 줘'). " +
                "Screenshots never show the icon, so don't look for it on the screen.",
                new JSONObject().put("position", spot), "position"));
        t.put(tool("end_session", "End this voice conversation and stop listening, like hanging up. Use it when the " +
                "user wants to finish ('통화 종료하자', '통화 정리하자', '대화 끝내자', '그만하자', '이제 끊자', '끊어'; speech " +
                "recognition may write '대화' as '통화'). Call it, then say one short goodbye in Korean (e.g. '네, 종료할게요') " +
                "and call no more tools; the session closes after that line is spoken. Never ask the user to press the stop button.",
                new JSONObject()));
        t.put(tool("wait_for_login", "Wait (inside this turn) while the user logs in or authenticates by themselves " +
                "(fingerprint, password, certificate) in a bank or payment app. First say one short Korean line asking " +
                "them to log in, then call this. It returns when the screen changes and settles, when the user speaks, " +
                "or after 'seconds' (default 90, max 120). Then look at the screen: if the login is done, say '로그인됐네요, " +
                "이어서 할게요' and continue the task without waiting to be asked; if it is still in progress, call it again.",
                props("seconds", "integer")));
        t.put(tool("highlight", "Draw a circle on the screen around (x, y) to show the user something, with an " +
                "optional short label.", props("x", "integer", "y", "integer", "radius", "integer", "label", "string"),
                "x", "y"));
        return t;
    }

    private static JSONObject props(String... kv) throws Exception {
        JSONObject p = new JSONObject();
        for (int i = 0; i < kv.length; i += 2) p.put(kv[i], new JSONObject().put("type", kv[i + 1]));
        return p;
    }

    private static JSONObject tool(String name, String desc, JSONObject props, String... required) throws Exception {
        JSONArray req = new JSONArray();
        for (String r : required) req.put(r);
        return new JSONObject().put("name", name).put("description", desc)
                .put("input_schema", new JSONObject().put("type", "object").put("properties", props).put("required", req));
    }

    // ------------------------------------------------------------------------------------ session loop

    @Override
    public void run() {
        SharedPreferences prefs = svc.getSharedPreferences(MainActivity.PREFS, 0);
        String key = prefs.getString(MainActivity.KEY_API, "");
        String model = prefs.getString(MainActivity.KEY_MODEL, MainActivity.DEFAULT_MODEL);
        lastInputTokens = 0;
        lastOutputTokens = 0;
        lastSteps = 0;
        RunLog.start(svc, "(대화 세션)", model);
        String outcome = "세션 종료";
        try {
            if (key.isEmpty()) {
                RunLog.error("API 키 없음");
                svc.say("API 키가 없어요. Claude Ride 앱에서 키를 먼저 저장해 주세요.");
                svc.endSession(null);
                return;
            }
            Updater.rememberInstalled(svc);
            model = ModelPicker.resolve(svc, key, model); // same family, newest version (e.g. Opus 5.5 → 5.6)
            system = SYSTEM + Updater.historyForClaude(svc) + loadGuidelines();
            ClaudeClient client = new ClaudeClient(key, model);
            client.setStatusListener(s -> svc.status(s));
            JSONArray toolset = tools(true), legacy = tools(false);
            JSONArray messages = new JSONArray();
            JSONArray pending = new JSONArray(); // tool results owed from an interrupted turn
            int resets = 0;
            while (!stopped) {
                String said = inbox.poll(400, TimeUnit.MILLISECONDS);
                if (said == null) continue;
                said = said + drainInbox(" ");
                busy = true;
                cancelTurn = false;
                svc.onTurnStarted();
                RunLog.add("🗣 " + said);
                transcript.add("사용자: " + said);
                try {
                    pending = runTurn(client, toolset, legacy, messages, pending, said);
                } catch (ClaudeClient.ApiException e) {
                    boolean recoverable = !e.fatal && e.conversation && resets < MAX_CONVERSATION_RESETS;
                    String line = "API " + e.code + ": " + e.getMessage() + " / " + e.detail;
                    if (!recoverable) {
                        RunLog.error(line);
                        svc.say(e.fatal ? e.getMessage() : "오류가 났어요. " + e.getMessage());
                        if (e.fatal) {
                            svc.endSession(null);
                            return;
                        }
                    } else {
                        RunLog.add("⚠ " + line + " → 대화를 새로 시작해서 복구");
                        resets++;
                        messages = new JSONArray();
                        pending = new JSONArray();
                        inbox.add("(대화 기록에 문제가 생겨 새로 시작해요. 하던 일을 이어서 해 주세요) " + said);
                    }
                } finally {
                    busy = false;
                    svc.onTurnFinished();
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            if (!stopped) {
                RunLog.error("예상 못 한 오류: " + e + stack(e));
                svc.say("오류가 났어요.");
                outcome = "오류: " + e;
            }
        } finally {
            RunLog.end(outcome + " · " + lastSteps + "단계, 입력 " + lastInputTokens + " / 출력 " + lastOutputTokens + " 토큰");
            // Learn from this session for the next one (in the background, no user action needed).
            if (svc.getSharedPreferences(MainActivity.PREFS, 0).getBoolean(KEY_AUTO_LEARN, true))
                SessionLearner.learnAsync(svc, key, model, transcript);
            // On-phone conversation history (never sent to GitHub), so the next session can continue.
            if (svc.getSharedPreferences(MainActivity.PREFS, 0).getBoolean(ConversationLog.KEY_SAVE, true)) {
                try {
                    ConversationLog.save(svc, key, model, transcript);
                } catch (Exception e) {
                    RunLog.add("🗂 대화 기록 저장 실패: " + e.getMessage());
                }
            }
        }
    }

    private String drainInbox(String sep) {
        StringBuilder sb = new StringBuilder();
        String s;
        while ((s = inbox.poll()) != null) sb.append(sep).append(s);
        return sb.toString();
    }

    /** Per-request state shared with the streaming callback. */
    private static final class Step {
        final JSONArray results = new JSONArray();
        boolean usedTool, batchFailed, userTalked;
        final StringBuilder spoken = new StringBuilder();
        final StringBuilder sentence = new StringBuilder();
        final StringBuilder dropped = new StringBuilder(); // English sentences that were not spoken
    }

    /** "틀었어요", "재생했어요"... (but not "못 틀었어요" or a question). */
    private static final Pattern PLAYED = Pattern.compile("(?<!못 |안 |못|안)(틀었|틀어 ?드렸|틀어 ?놨|틀어 ?놓았|재생했|재생하고 있|나오고 있)[^?？]*$");
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?。？！…]\\s|[.!?。？！…]$|\\n");

    /** Runs one user turn: Claude acts and talks until it answers without a tool call. Returns owed tool results. */
    private JSONArray runTurn(ClaudeClient client, JSONArray toolset, JSONArray legacy, JSONArray messages,
                              JSONArray pending, String said) throws Exception {
        JSONArray content = new JSONArray();
        for (int i = 0; i < pending.length(); i++) content.put(pending.get(i));
        if (pending.length() > 0) content.put(text("(이전 작업은 사용자가 말을 걸어서 중단됐어요)"));
        content.put(text(nowLine() + "\n사용자: " + said));
        addObservation(content);
        messages.put(new JSONObject().put("role", "user").put("content", content));

        for (int step = 1; step <= MAX_STEPS_PER_TURN && !stopped; step++) {
            lastSteps++;
            trimOldScreens(messages);
            if (svc.waitWhileUserSpeaking(10_000)) {
                // The user was still talking: add what they said before asking Claude for the next move.
                String more = drainInbox(" ").trim();
                if (!more.isEmpty()) {
                    RunLog.add("🗣 (작업 중) " + more);
                    JSONArray last = messages.getJSONObject(messages.length() - 1).getJSONArray("content");
                    last.put(text("(사용자가 방금 말함: " + more + ")"));
                }
            }
            svc.thinking();
            Step st = new Step();
            final int stepNo = step;
            ClaudeClient.Result resp = client.stream(system, toolset, legacy, messages, new ClaudeClient.BlockListener() {
                @Override public void onBlock(JSONObject block, String err) throws Exception {
                    onBlockDone(st, stepNo, block, err);
                }
                @Override public void onTextDelta(String delta) {
                    speakAsItStreams(st, delta);
                }
            });
            flushSpeech(st);
            JSONObject u = resp.usage;
            lastInputTokens += u.optLong("input_tokens") + u.optLong("cache_read_input_tokens")
                    + u.optLong("cache_creation_input_tokens");
            lastOutputTokens += u.optLong("output_tokens");
            if (stopped) return new JSONArray();
            if ("refusal".equals(resp.stopReason)) {
                RunLog.error("Claude가 요청을 거절함 (refusal)");
                svc.say("그 요청은 도와드리기 어려워요.");
                // Drop the refused user message so the session can go on; keep any tool results it owed.
                return owedFrom(messages);
            }
            if (resp.content.length() > 0)
                messages.put(new JSONObject().put("role", "assistant").put("content", resp.content));
            if (!st.usedTool) {
                if (st.spoken.length() == 0 && "max_tokens".equals(resp.stopReason))
                    RunLog.error("응답이 길이 제한에 걸림");
                if (st.spoken.length() == 0 && !stopped) {
                    // Nothing was said: the answer came out in English only, or empty (e.g. only thinking).
                    // Ask once more for a spoken Korean answer instead of leaving the user in silence.
                    boolean english = st.dropped.length() > 0;
                    String nudge = english
                            ? "(방금 답을 영어로 했어요. 사용자에게는 한국어로만 말해야 해요. 같은 내용을 한국어 한 문장으로만 "
                                    + "다시 말해 주세요. 도구는 쓰지 마세요.)"
                            : "(방금 아무 말도 하지 않았어요. 사용자가 대답을 기다려요. 한국어로 대답해 주세요. 대화나 의견을 "
                                    + "원하면 생각을 2~4문장으로 말해 주세요. 도구는 쓰지 마세요.)";
                    boolean appended = resp.content.length() == 0; // no assistant message: keep roles alternating
                    if (appended) messages.getJSONObject(messages.length() - 1).getJSONArray("content").put(text(nudge));
                    else messages.put(new JSONObject().put("role", "user").put("content", new JSONArray().put(text(nudge))));
                    if (!english) RunLog.add("⚠ 빈 답 → 한 번 더 요청");
                    Step again = new Step();
                    ClaudeClient.Result r2 = client.stream(system, toolset, legacy, messages, new ClaudeClient.BlockListener() {
                        @Override public void onBlock(JSONObject block, String err) { }
                        @Override public void onTextDelta(String delta) { speakAsItStreams(again, delta); }
                    });
                    flushSpeech(again);
                    if (r2.content.length() > 0)
                        messages.put(new JSONObject().put("role", "assistant").put("content", r2.content));
                    else if (appended) {
                        JSONArray last = messages.getJSONObject(messages.length() - 1).getJSONArray("content");
                        last.remove(last.length() - 1);
                    } else messages.remove(messages.length() - 1);
                    if (again.spoken.length() == 0)
                        svc.say(english ? "끝났어요." : "잘 못 알아들었어요. 한 번만 다시 말씀해 주세요.");
                    st.spoken.append(again.spoken);
                }
                RunLog.add("💬 " + st.spoken.toString().trim());
                transcript.add("비서: " + st.spoken.toString().trim());
                if (PLAYED.matcher(st.spoken).find()) svc.claudeSaysItPlayed(); // end the session even if no sound is detected
                return new JSONArray(); // turn finished: Claude answered
            }
            JSONArray next = st.results;
            String interjection = drainInbox(" ").trim();
            if (cancelTurn) {
                RunLog.add("■ 사용자가 하던 일을 멈춤");
                return next; // owed results go first in the next user turn
            }
            JSONArray c = new JSONArray();
            for (int i = 0; i < next.length(); i++) c.put(next.get(i));
            if (!interjection.isEmpty()) {
                RunLog.add("🗣 (작업 중) " + interjection);
                transcript.add("사용자(작업 중에): " + interjection);
                c.put(text("(사용자가 방금 말함: " + interjection + ")"));
            }
            svc.waitForIdle(200, 1000); // let the screen settle, then look
            addObservation(c);
            messages.put(new JSONObject().put("role", "user").put("content", c));
        }
        if (!stopped) {
            RunLog.error("한 번에 너무 많은 단계 (" + MAX_STEPS_PER_TURN + ")");
            svc.say("단계가 너무 많아져서 여기서 멈출게요. 어떻게 할까요?");
            return owedFrom(messages);
        }
        return new JSONArray();
    }

    /** Removes the trailing user message and returns the tool results it carried (still owed to Claude). */
    private static JSONArray owedFrom(JSONArray messages) throws Exception {
        JSONArray owed = new JSONArray();
        if (messages.length() == 0) return owed;
        JSONObject last = messages.getJSONObject(messages.length() - 1);
        if (!"user".equals(last.optString("role"))) return owed;
        messages.remove(messages.length() - 1);
        JSONArray lc = last.getJSONArray("content");
        for (int i = 0; i < lc.length(); i++)
            if ("tool_result".equals(lc.getJSONObject(i).optString("type"))) owed.put(lc.get(i));
        return owed;
    }

    // ------------------------------------------------------------------------------------ speaking

    private void speakAsItStreams(Step st, String delta) {
        st.sentence.append(delta);
        Matcher m = SENTENCE_END.matcher(st.sentence);
        int end = -1;
        while (m.find()) end = m.end();
        if (end < 0 && st.sentence.length() > 80) end = st.sentence.lastIndexOf(" ") + 1;
        if (end > 0) {
            String s = st.sentence.substring(0, end).trim();
            st.sentence.delete(0, end);
            if (!s.isEmpty()) speakKorean(st, s);
        }
    }

    private void flushSpeech(Step st) {
        String s = st.sentence.toString().trim();
        st.sentence.setLength(0);
        if (!s.isEmpty()) speakKorean(st, s);
    }

    /** Speaks a sentence only if it is Korean; English sentences are held back (the user wants Korean only). */
    private void speakKorean(Step st, String s) {
        if (isEnglish(s)) {
            st.dropped.append(s).append(' ');
            RunLog.add("🔤 영어 문장이라 말하지 않음: " + s);
            return;
        }
        st.spoken.append(s).append(' ');
        svc.say(s);
    }

    /** True for text with Latin words but no Hangul (app names inside Korean sentences are fine). */
    static boolean isEnglish(String s) {
        int hangul = 0, latin = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0xAC00 && c <= 0xD7A3 || c >= 0x3131 && c <= 0x318E) hangul++;
            else if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z') latin++;
        }
        return hangul == 0 && latin >= 3;
    }

    // ------------------------------------------------------------------------------------ tools

    /** Runs one tool call the moment it has streamed in, and records its result. */
    private void onBlockDone(Step st, int step, JSONObject block, String parseError) throws Exception {
        if (stopped || !"tool_use".equals(block.optString("type"))) return;
        flushSpeech(st); // say the lead-in sentence before acting
        if (st.usedTool) svc.waitForIdle(120, 600); // short gap between chained actions
        st.usedTool = true;
        String name = block.getString("name");
        String toolset = block.optString("toolset_name", "");
        JSONObject in = block.optJSONObject("input");
        if (in == null) in = new JSONObject();
        String result;
        boolean error;
        JSONArray image = null;
        if (!cancelTurn && !st.userTalked && svc.waitWhileUserSpeaking(10_000) && !inbox.isEmpty())
            st.userTalked = true; // the user said something new mid-batch: listen first, re-plan
        if (cancelTurn) {
            result = "Not executed: the user interrupted.";
            error = true;
        } else if (st.userTalked) {
            result = "Not executed: the user started talking; their words follow. Re-plan from them.";
            error = true;
        } else if (!toolset.isEmpty() && st.batchFailed) {
            result = "Not executed: an earlier computer action in this turn failed.";
            error = true;
        } else if (parseError != null) {
            result = "실행 안 함: " + parseError + ". 다시 호출하세요.";
            error = true;
        } else {
            try {
                if ("screenshot".equals(name) || "zoom".equals(name)) {
                    image = "zoom".equals(name) ? zoomImage(in) : screenshotImage();
                    result = "ok";
                } else {
                    result = execute(name, in);
                }
            } catch (InterruptedException ie) {
                throw ie;
            } catch (Exception e) {
                result = "오류: " + e;
            }
            error = isFailure(result);
            if (!error) result = checkRepeat(name, in, result);
            if (error && !toolset.isEmpty()) st.batchFailed = true;
        }
        lastAction = name;
        String line = name + " " + shortInput(in) + " → " + result;
        history.add(line);
        transcript.add((error ? "동작(실패): " : "동작: ") + (line.length() > 200 ? line.substring(0, 200) + "…" : line));
        RunLog.add((error ? "⚠ " : "") + step + "단계 " + line);
        JSONObject r = new JSONObject().put("type", "tool_result").put("tool_use_id", block.getString("id"));
        if (!toolset.isEmpty()) r.put("toolset_name", toolset);
        if (image != null) r.put("content", image);
        else r.put("content", error && !result.startsWith("Not executed") ? "Error: " + result : result);
        if (error) r.put("is_error", true);
        st.results.put(r);
    }

    private static boolean isFailure(String result) {
        return result.startsWith("오류") || result.contains("실패") || result.contains("못 찾") || result.contains("없어요")
                || result.startsWith("지원하지 않") || result.startsWith("Not executed");
    }

    private String checkRepeat(String name, JSONObject in, String result) {
        if ("wait".equals(name) || "screenshot".equals(name) || "zoom".equals(name) || "highlight".equals(name)
                || "wait_for_login".equals(name))
            return result;
        String sig = name + in;
        recentActions.add(sig);
        if (recentActions.size() > 6) recentActions.remove(0);
        int same = 0;
        for (int i = recentActions.size() - 1; i >= 0 && recentActions.get(i).equals(sig); i--) same++;
        if (same >= 3) return result + " (같은 동작을 " + same + "번 반복했어요. 효과가 없으니 원인을 살펴보고 다른 방법을 쓰세요.)";
        return result;
    }

    private static String shortInput(JSONObject in) {
        String s = in.toString();
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    private float px(double shotCoord) { return (float) (shotCoord / scale); }

    private float[] point(JSONObject in, String key) {
        JSONArray c = in.optJSONArray(key);
        if (c != null && c.length() >= 2) return new float[]{px(c.optDouble(0)), px(c.optDouble(1))};
        if (in.has("x") && in.has("y")) return new float[]{px(in.optDouble("x")), px(in.optDouble("y"))};
        if (cursorX >= 0) return new float[]{cursorX, cursorY};
        return null;
    }

    private String execute(String name, JSONObject in) throws Exception {
        svc.status(describe(name, in));
        long before = svc.eventCount();
        switch (name) {
            // ---- computer toolset members (and the fallback equivalents)
            case "left_click": case "tap": case "double_click": case "triple_click": {
                float[] p = point(in, "coordinate");
                if (p == null) return "오류: 좌표가 필요해요";
                cursorX = p[0];
                cursorY = p[1];
                int times = "double_click".equals(name) ? 2 : "triple_click".equals(name) ? 3 : 1;
                boolean ok = true;
                for (int i = 0; i < times && ok; i++) {
                    ok = svc.tap(p[0], p[1], false);
                    if (times > 1) Thread.sleep(60);
                }
                return ok ? changeCheck(before, "ok") : "탭 실패";
            }
            case "right_click": case "long_press": {
                float[] p = point(in, "coordinate");
                if (p == null) return "오류: 좌표가 필요해요";
                cursorX = p[0];
                cursorY = p[1];
                return svc.tap(p[0], p[1], true) ? changeCheck(before, "ok (길게 누름)") : "길게 누르기 실패";
            }
            case "left_click_drag": {
                float[] a = point(in, "start_coordinate"), b = point(in, "coordinate");
                if (a == null || b == null) return "오류: 시작/끝 좌표가 필요해요";
                cursorX = b[0];
                cursorY = b[1];
                return svc.swipe(a[0], a[1], b[0], b[1], 600) ? changeCheck(before, "ok") : "끌기 실패";
            }
            case "swipe": {
                float x1 = px(in.getDouble("x1")), y1 = px(in.getDouble("y1"));
                float x2 = px(in.getDouble("x2")), y2 = px(in.getDouble("y2"));
                return svc.swipe(x1, y1, x2, y2, in.optLong("duration_ms", 400)) ? changeCheck(before, "ok") : "스와이프 실패";
            }
            case "mouse_move": {
                float[] p = point(in, "coordinate");
                if (p == null) return "오류: 좌표가 필요해요";
                cursorX = p[0];
                cursorY = p[1];
                svc.pointAt(p[0], p[1]);
                return "ok";
            }
            case "cursor_position":
                return cursorX < 0 ? "X=0, Y=0"
                        : "X=" + Math.round(cursorX * scale) + ", Y=" + Math.round(cursorY * scale);
            case "scroll": {
                float[] p = point(in, "coordinate");
                int[] size = svc.screenSize();
                float cx = p != null ? p[0] : size[0] / 2f, cy = p != null ? p[1] : size[1] / 2f;
                // Keep the drag inside the scrollable area under the point (a table inside a web page scrolls
                // on its own; a long swipe that leaves it would scroll the whole page instead).
                Rect area = p != null ? svc.scrollAreaAt(p[0], p[1]) : null;
                float left = 0, top = 0, right = size[0], bottom = size[1];
                String where = "";
                if (area != null) {
                    left = area.left; top = area.top; right = area.right; bottom = area.bottom;
                    cx = area.exactCenterX();
                    cy = area.exactCenterY();
                    where = " (안쪽 스크롤 영역에서)";
                }
                float aw = right - left, ah = bottom - top;
                int amount = Math.max(1, Math.min(10, in.optInt("scroll_amount", 3)));
                float dist = Math.min(0.7f, 0.12f * amount);
                String dir = in.optString("scroll_direction", "down");
                float dx = 0, dy = 0;
                switch (dir) {
                    case "down": dy = -dist * ah; break;   // content moves up: finger swipes up
                    case "up": dy = dist * ah; break;
                    case "right": dx = -dist * aw; break;
                    case "left": dx = dist * aw; break;
                    default: return "오류: scroll_direction은 up/down/left/right";
                }
                float sx = within(cx - dx / 2, left, right), sy = within(cy - dy / 2, top, bottom);
                float ex = within(cx + dx / 2, left, right), ey = within(cy + dy / 2, top, bottom);
                return svc.swipe(sx, sy, ex, ey, 350) ? changeCheck(before, "ok" + where) : "스크롤 실패";
            }
            case "type":
                // Continue the text only right after typing into it; otherwise clear the field first
                // (suggested phrases or old drafts must not mix into what Claude types).
                return svc.typeText(in.optString("text"), "type".equals(lastAction));
            case "type_text":
                return svc.typeText(in.optString("text"), false);
            case "key":
                return svc.computerKey(in.optString("text"), Math.max(1, Math.min(20, in.optInt("repeat", 1))));
            case "press_enter":
                return svc.computerKey("Return", 1);
            case "wait": {
                double sec = in.optDouble("duration", in.optDouble("seconds", 1));
                Thread.sleep((long) (Math.max(0.2, Math.min(sec, 10)) * 1000));
                return "ok";
            }
            // ---- phone tools
            case "phone_key":
                return svc.pressKey(in.optString("key"));
            case "tap_element": {
                String r = svc.tapElement(in.optString("label"), in.optBoolean("long_press", false));
                return r.startsWith("눌렀") ? changeCheck(before, r) : r;
            }
            case "open_app": {
                String r = svc.openApp(in.optString("name"));
                Thread.sleep(300);
                svc.waitForIdle(250, 2000);
                return r;
            }
            case "open_url": {
                String r = svc.openUrl(in.optString("url"));
                Thread.sleep(300);
                svc.waitForIdle(250, 2000);
                return r;
            }
            case "request_update":
                return svc.openImprovementRequest(in.optString("request"));
            case "move_icon":
                return svc.moveIcon(in.optString("position", "bottom_right"));
            case "save_app_locations":
                return saveAppLocations(in.optString("list"));
            case "end_session":
                svc.endSessionWhenQuiet();
                return "대화를 끝내요. 짧은 한국어 인사 한 문장만 하고 도구는 더 부르지 마세요.";
            case "wait_for_login":
                return waitForLogin(Math.max(10, Math.min(120, in.optInt("seconds", 90))));
            case "highlight": {
                float x = px(in.optDouble("x")), y = px(in.optDouble("y"));
                float r = in.has("radius") ? px(in.optDouble("radius")) : 0;
                svc.highlight(x, y, r, in.optString("label", ""));
                return "ok";
            }
            default:
                return "지원하지 않는 도구예요: " + name;
        }
    }

    /**
     * Tool wait_for_login: stays in the turn (so the session doesn't go idle) while the user logs in, and returns
     * as soon as the screen settles into something different, so Claude notices and continues by itself.
     */
    private String waitForLogin(int seconds) throws InterruptedException {
        String start = svc.describeScreen(scale);
        long end = android.os.SystemClock.uptimeMillis() + seconds * 1000L;
        while (!stopped && !cancelTurn && android.os.SystemClock.uptimeMillis() < end) {
            if (!inbox.isEmpty() || svc.userSpeaking())
                return "기다리기를 멈췄어요: 사용자가 말을 했어요. 그 말을 듣고 다시 계획하세요.";
            if (svc.waitForChange(svc.eventCount(), 1000)) {
                svc.waitForIdle(1500, 5000); // let the login dialog / next page finish drawing
                if (!svc.describeScreen(scale).equals(start))
                    return "화면이 바뀌었어요. 스크린샷을 보고, 로그인 창이 사라지고 다음 화면이 나왔으면 '로그인됐네요, 이어서 할게요'라고 "
                            + "말하고 하던 일을 바로 이어서 하세요. 아직 인증 중이면 말없이 wait_for_login을 다시 부르세요.";
            }
        }
        if (stopped || cancelTurn) return "ok";
        return "아직 화면이 그대로예요 (" + seconds + "초). 로그인을 기다리고 있다고 짧게 한 번만 알리고 wait_for_login을 다시 부르세요. "
                + "이미 알렸으면 말없이 다시 부르세요.";
    }

    /** Keeps a drag point inside [lo, hi] with a 10% margin, so the finger stays in the scroll area. */
    private static float within(float v, float lo, float hi) {
        float m = Math.max(2, (hi - lo) * 0.1f);
        return Math.max(lo + m, Math.min(hi - m, v));
    }

    /** "현재 시각: 2026-12-19 (토) 22:10 KST / 13:10 UTC" — Claude should say times in KST and mark UTC values. */
    private static String nowLine() {
        java.util.Date now = new java.util.Date();
        java.text.SimpleDateFormat kst = new java.text.SimpleDateFormat("yyyy-MM-dd (E) HH:mm", java.util.Locale.KOREAN);
        kst.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Seoul"));
        java.text.SimpleDateFormat utc = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT);
        utc.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return "현재 시각: " + kst.format(now) + " KST / " + utc.format(now) + " UTC";
    }

    /** The lessons file (app/src/main/assets/guidelines.md), appended to the system prompt. */
    private String loadGuidelines() {
        try (java.io.InputStream in = svc.getAssets().open("guidelines.md")) {
            String g = ClaudeClient.read(in).trim();
            String out = g.isEmpty() ? "" : "\n\n--- 사용하면서 배운 지침 (꼭 지킬 것) ---\n" + g;
            String learned = SessionLearner.notes(svc);
            if (!learned.isEmpty())
                out += "\n\n--- 지난 대화에서 자동으로 배운 점 (참고해서 따르되, 위의 안전 규칙과 지침이 우선. "
                        + "위 지침과 어긋나는 항목은 무시. [메모]는 이 사용자에 대한 메모(앱 위치, 방 이름·별명, 자주 보내는 사람, "
                        + "말투), [규칙]은 지난 실수에서 배운 규칙) ---\n" + learned;
            String apps = readAppLocations();
            if (!apps.isEmpty())
                out += "\n\n--- 이 폰의 앱 위치 (사용자가 '앱 위치 익히기'로 저장한 최신 목록. 위 지침의 앱 위치 목록보다 우선. "
                        + "open_app이 안 되거나 이름이 애매하면 이 목록의 페이지·폴더로 가서 찾기. 화면과 다르면 화면을 믿기) ---\n" + apps;
            if (svc.getSharedPreferences(MainActivity.PREFS, 0).getBoolean(ConversationLog.KEY_SAVE, true))
                out += ConversationLog.forClaude(svc);
            return out;
        } catch (Exception e) {
            RunLog.add("지침 파일을 읽지 못함: " + e.getMessage());
            return "";
        }
    }

    private static final String APP_LOCATIONS = "app_locations.md";
    private static final int MAX_APP_LOCATIONS = 8000;

    /** Tool save_app_locations: keeps the home-screen app map for later sessions (files/app_locations.md). */
    private String saveAppLocations(String list) {
        String s = list == null ? "" : list.trim();
        if (s.isEmpty()) return "목록이 비어 있어서 저장하지 않았어요.";
        if (s.length() > MAX_APP_LOCATIONS) s = s.substring(0, MAX_APP_LOCATIONS);
        try {
            java.nio.file.Files.write(new java.io.File(svc.getFilesDir(), APP_LOCATIONS).toPath(),
                    s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            RunLog.add("📍 앱 위치 목록 저장 (" + s.length() + "자)");
            return "앱 위치 목록을 저장했어요. 다음 대화부터 참고해요. (사용자에게 짧게 알려 주세요)";
        } catch (Exception e) {
            return "저장하지 못했어요: " + e.getMessage();
        }
    }

    private String readAppLocations() {
        try {
            java.io.File f = new java.io.File(svc.getFilesDir(), APP_LOCATIONS);
            return f.exists() ? new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Self-check after a touch: if nothing on screen reacted, say so (the tap probably missed). */
    private String changeCheck(long before, String ok) throws InterruptedException {
        if (svc.waitForChange(before, 800)) return ok;
        return ok + " (화면 변화 없음: 빗나갔거나 반응이 없어요. 스크린샷을 보고 확인하세요)";
    }

    private static String describe(String name, JSONObject in) {
        switch (name) {
            case "tap_element": return "'" + in.optString("label") + "' 누르는 중";
            case "left_click": case "tap": case "double_click": case "triple_click": return "누르는 중";
            case "right_click": case "long_press": return "길게 누르는 중";
            case "left_click_drag": case "swipe": return "끄는 중";
            case "scroll": return "넘기는 중";
            case "type": case "type_text": return "입력: " + in.optString("text");
            case "key": return "키: " + in.optString("text");
            case "phone_key": return "버튼: " + in.optString("key");
            case "open_app": return in.optString("name") + " 여는 중";
            case "open_url": return "링크 여는 중";
            case "wait": return "기다리는 중";
            case "wait_for_login": return "로그인 기다리는 중";
            default: return "";
        }
    }

    // ------------------------------------------------------------------------------------ seeing

    private static JSONObject text(String s) throws Exception {
        return new JSONObject().put("type", "text").put("text", s);
    }

    private void computeScale() {
        int[] size = svc.screenSize();
        int w = size[0], h = size[1];
        // Long side ≤ 1280 px and ≤ ~1.15 MP: sharp enough to read, small enough to send fast.
        double s = Math.min(1.0, 1280.0 / Math.max(w, h));
        s = Math.min(s, Math.sqrt(1_150_000.0 / ((double) w * h)));
        scale = s;
        shotW = Math.max(1, (int) Math.round(w * s));
        shotH = Math.max(1, (int) Math.round(h * s));
    }

    private JSONObject jpegBlock(Bitmap bmp) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, bo);
        return new JSONObject().put("type", "image").put("source", new JSONObject()
                .put("type", "base64").put("media_type", "image/jpeg")
                .put("data", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)));
    }

    private JSONObject screenshotBlock() throws Exception {
        computeScale();
        Bitmap shot = svc.capture();
        Bitmap small = Bitmap.createScaledBitmap(shot, shotW, shotH, true);
        try {
            return jpegBlock(small);
        } finally {
            if (small != shot) small.recycle();
            shot.recycle();
        }
    }

    private JSONArray screenshotImage() throws Exception {
        return new JSONArray().put(screenshotBlock());
    }

    /** zoom: the region (in screenshot pixels) at full resolution, scaled to fit the screenshot size. */
    private JSONArray zoomImage(JSONObject in) throws Exception {
        JSONArray r = in.optJSONArray("region");
        if (r == null || r.length() < 4) throw new Exception("region [x0,y0,x1,y1]이 필요해요");
        computeScale();
        Bitmap shot = svc.capture();
        try {
            Rect box = new Rect((int) px(r.getDouble(0)), (int) px(r.getDouble(1)),
                    (int) px(r.getDouble(2)), (int) px(r.getDouble(3)));
            if (!box.intersect(0, 0, shot.getWidth(), shot.getHeight()) || box.width() < 2 || box.height() < 2)
                throw new Exception("영역이 화면 밖이에요");
            Bitmap crop = Bitmap.createBitmap(shot, box.left, box.top, box.width(), box.height());
            double f = Math.min((double) shotW / box.width(), (double) shotH / box.height());
            f = Math.min(f, 2.0);
            Bitmap out = Bitmap.createScaledBitmap(crop, Math.max(1, (int) (box.width() * f)),
                    Math.max(1, (int) (box.height() * f)), true);
            try {
                return new JSONArray().put(jpegBlock(out));
            } finally {
                if (out != crop) out.recycle();
                crop.recycle();
            }
        } finally {
            shot.recycle();
        }
    }

    /** The screen as Claude sees it each step: a screenshot plus the element list (same pixel space). */
    private void addObservation(JSONArray content) throws Exception {
        JSONObject shot = screenshotBlock();
        String elements = svc.describeScreen(scale);
        String app = svc.foregroundApp();
        content.put(shot);
        content.put(text("현재 화면 (좌표계 " + shotW + " x " + shotH + " px, 앱: " + app + "). 화면 요소:\n" + elements));
    }

    private static boolean isScreen(JSONObject b) {
        return "image".equals(b.optString("type"))
                || "text".equals(b.optString("type")) && b.optString("text").contains("현재 화면 (좌표계");
    }

    /**
     * Replace screenshots/element lists older than the last KEEP_SCREENS user turns with placeholders to save
     * tokens. This edits history, so it is done in batches (once TRIM_AFTER_SCREENS screens have piled up).
     */
    private static void trimOldScreens(JSONArray messages) throws Exception {
        int full = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.getJSONObject(i);
            if (!"user".equals(m.optString("role"))) continue;
            JSONArray c = m.getJSONArray("content");
            for (int j = 0; j < c.length(); j++) if (isScreen(c.getJSONObject(j))) { full++; break; }
        }
        if (full <= TRIM_AFTER_SCREENS) return;
        int seen = 0;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.getJSONObject(i);
            if (!"user".equals(m.optString("role"))) continue;
            if (++seen <= KEEP_SCREENS) continue;
            JSONArray c = m.getJSONArray("content");
            for (int j = 0; j < c.length(); j++) {
                JSONObject b = c.getJSONObject(j);
                if ("image".equals(b.optString("type"))) c.put(j, text("(이전 화면 생략)"));
                else if (isScreen(b)) c.put(j, text("(이전 화면 요소 생략)"));
                else if ("tool_result".equals(b.optString("type")) && b.optJSONArray("content") != null) {
                    // An old screenshot/zoom result: keep the result, drop the picture.
                    JSONArray rc = b.getJSONArray("content");
                    for (int k = 0; k < rc.length(); k++)
                        if ("image".equals(rc.getJSONObject(k).optString("type"))) rc.put(k, text("(이전 화면 생략)"));
                }
            }
        }
    }

    private static String stack(Exception e) {
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = e.getStackTrace();
        for (int i = 0; i < Math.min(6, st.length); i++) sb.append("\n    at ").append(st[i]);
        return sb.toString();
    }
}
