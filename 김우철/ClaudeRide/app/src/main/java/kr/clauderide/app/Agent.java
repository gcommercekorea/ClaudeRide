package kr.clauderide.app;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The "brain" loop: screen → Claude → action → repeat.
 *
 * Self-recovery built in:
 * - API errors are retried (waiting out rate limits); a rejected conversation is rebuilt from a progress summary.
 * - Each action is checked: a tap that changed nothing, a typed text that did not land, or the same action repeated
 *   is reported back to Claude with a screenshot, so it diagnoses and tries another way.
 * - Everything is written to {@link RunLog} so a failure that still gets through can be reported and fixed.
 */
public class Agent implements Runnable {

    private static final int MAX_STEPS = 40;
    private static final int KEEP_SCREENS = 2;
    /** Old screens are trimmed in batches (not every step) so the cached prefix survives longer. */
    private static final int TRIM_AFTER_SCREENS = 8;
    private static final int MAX_CONVERSATION_RESETS = 2;

    // Usage of the most recent run, shown in the app.
    static volatile long lastInputTokens, lastOutputTokens;
    static volatile int lastSteps;

    private final AgentService svc;
    private final String command;
    private volatile boolean stopped;

    private double scale = 1.0; // model coordinate = screen px * scale
    private boolean needImage = true; // first look includes a screenshot
    private final List<String> history = new ArrayList<>(); // short "action → result" lines
    private final List<String> recentActions = new ArrayList<>();

    Agent(AgentService svc, String command) {
        this.svc = svc;
        this.command = command;
    }

    void stop() { stopped = true; }

    private static final String SYSTEM =
            "You operate the user's Android phone (usually a Samsung Galaxy, Korean UI) on their behalf using tools.\n" +
            "Each turn you receive a text list of visible on-screen elements with their center coordinates, and " +
            "sometimes a screenshot. All coordinates share one pixel space (given each turn).\n" +
            "Speed matters: the user wants this to feel live.\n" +
            "- Work from the element list. Prefer tap_element (by its label) for anything that has a label; use tap " +
            "with coordinates for unlabeled things. Call look when the list is not enough or something went wrong.\n" +
            "- Chain several actions in one turn when you are confident of the result, e.g. tap a field, type_text, " +
            "tap the send button. Stop chaining at any step whose result you need to see.\n" +
            "- Prefer open_url / open_app shortcuts over many taps when they reach the goal directly.\n" +
            "- Do not write text before tool calls; just call tools.\n" +
            "- Remote desktop apps (e.g. Chrome Remote Desktop) show a PC screen as video: its contents are only in " +
            "the screenshot, not in the element list. Read and act on it from the screenshot; a tap there clicks the " +
            "PC. To type on the PC, open the remote app's keyboard first and check the screenshot that text arrived.\n" +
            "How-to:\n" +
            "- Use open_app to launch apps by name instead of searching the home screen.\n" +
            "- To type: tap the input field first, then type_text (it replaces the field's whole content).\n" +
            "- Chat apps (KakaoTalk 카카오톡, 메시지, etc.): to open a chat room, tap it in the chat list (use the " +
            "search icon if it is not visible). After type_text, send by tapping the send button (labels like " +
            "'전송', '보내기', 'Send'), not press_key enter, which may only add a new line.\n" +
            "- To scroll down a list, swipe upward (e.g. from 70% to 30% of the height).\n" +
            "Self-check and recovery:\n" +
            "- Tool results tell you when something failed, when the screen did not change after a tap, or when you " +
            "repeated an action. Then diagnose why (look at the screenshot: wrong spot? popup? keyboard covering? " +
            "not loaded yet?) and try a different approach: another element, scroll, back, wait, open_app again.\n" +
            "- Try up to 3 different approaches before giving up. Before calling done, make sure the goal is " +
            "actually visible on screen (e.g. the sent message appears in the chat).\n" +
            "- Use say for a very short Korean progress update only when something takes long.\n" +
            "- When finished, call done with a short, friendly Korean summary of the result (it is read aloud).\n" +
            "Safety:\n" +
            "- Never buy, pay, transfer money, post publicly, call, delete data, or change security settings unless " +
            "the user's command explicitly asks for that exact action. Sending a message is fine when the command " +
            "asks to send it (e.g. '보내', '전송', '보내줘'), to the person or room the user named.\n" +
            "- If a needed step was not clearly asked for, stop and call done explaining what you need. Never type " +
            "passwords or verification codes.\n" +
            "- The small orange spark icon, the orange orb and the orange pointer belong to this app; ignore them.";

    private static JSONArray tools() throws Exception {
        JSONArray t = new JSONArray();
        t.put(tool("tap_element", "Tap the on-screen element whose label (text or description) matches. More reliable " +
                        "than coordinates. Use the label exactly as shown in the element list.",
                props("label", "string", "long_press", "boolean"), "label"));
        t.put(tool("tap", "Tap at a point.", props("x", "integer", "y", "integer"), "x", "y"));
        t.put(tool("long_press", "Long-press at a point.", props("x", "integer", "y", "integer"), "x", "y"));
        t.put(tool("swipe", "Swipe from (x1,y1) to (x2,y2). Use for scrolling.",
                props("x1", "integer", "y1", "integer", "x2", "integer", "y2", "integer", "duration_ms", "integer"),
                "x1", "y1", "x2", "y2"));
        t.put(tool("type_text", "Replace the content of the focused input field with text (if no field is focused, " +
                "the visible input field is used).", props("text", "string"), "text"));
        JSONObject key = new JSONObject().put("type", "string")
                .put("enum", new JSONArray().put("back").put("home").put("recents").put("enter")
                        .put("notifications").put("quick_settings"));
        t.put(tool("press_key", "Press a system key. 'enter' submits the focused input (search boxes).",
                new JSONObject().put("key", key), "key"));
        t.put(tool("open_app", "Launch an installed app by its name (Korean or English).",
                props("name", "string"), "name"));
        t.put(tool("open_url", "Open a URL or deep link directly (often skips many taps). Examples: " +
                "https://www.youtube.com/results?search_query=날씨 , https://m.search.naver.com/search.naver?query=맛집 , " +
                "https://www.google.com/search?q=... , geo:0,0?q=강남역 , tel:01012345678 (opens dialer only).",
                props("url", "string"), "url"));
        t.put(tool("look", "Attach a screenshot to the next turn.", new JSONObject()));
        t.put(tool("wait", "Wait for the screen to load.", props("seconds", "number"), "seconds"));
        t.put(tool("say", "Speak a short Korean message to the user aloud.", props("text", "string"), "text"));
        t.put(tool("done", "Finish the task. summary is read aloud to the user in Korean.",
                props("summary", "string"), "summary"));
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

    /** Per-request state shared with the streaming callback. */
    private static final class Step {
        final JSONArray results = new JSONArray();
        boolean finished, usedTool;
        final StringBuilder plain = new StringBuilder();
    }

    @Override
    public void run() {
        SharedPreferences prefs = svc.getSharedPreferences(MainActivity.PREFS, 0);
        String key = prefs.getString(MainActivity.KEY_API, "");
        String model = prefs.getString(MainActivity.KEY_MODEL, MainActivity.DEFAULT_MODEL);
        lastInputTokens = 0;
        lastOutputTokens = 0;
        lastSteps = 0;
        RunLog.start(svc, command, model);
        if (key.isEmpty()) {
            RunLog.error("API 키 없음");
            svc.notice("API 키가 없어요. Claude Ride 앱에서 키를 저장해 주세요");
            svc.speak("API 키가 없어요. Claude Ride 앱에서 키를 먼저 저장해 주세요.");
            RunLog.end("API 키 없음");
            svc.onAgentFinished(this);
            return;
        }
        ClaudeClient client = new ClaudeClient(key, model);
        client.setStatusListener(svc::setStatus);
        svc.setStatus("명령: " + command);
        JSONArray messages = new JSONArray();
        JSONArray pendingResults = new JSONArray();
        int resets = 0;
        boolean afterReset = false;
        String outcome = "중단됨";
        try {
            JSONArray tools = tools();
            for (int step = 1; step <= MAX_STEPS && !stopped; step++) {
                lastSteps = step;
                JSONArray content = new JSONArray();
                for (int i = 0; i < pendingResults.length(); i++) content.put(pendingResults.get(i));
                if (messages.length() == 0) content.put(text("사용자 명령: " + command));
                addObservation(content, needImage, afterReset);
                needImage = false;
                afterReset = false;
                if (stopped) break;
                JSONObject userMsg = new JSONObject().put("role", "user").put("content", content);
                messages.put(userMsg);
                trimOldScreens(messages);

                svc.setStatus("생각 중… (" + step + "단계)");
                Step st;
                ClaudeClient.Result resp;
                final int stepNo = step;
                try {
                    Step first = new Step();
                    st = first;
                    resp = client.stream(SYSTEM, tools, messages, (block, err) -> onBlock(first, stepNo, block, err));
                    if (!st.usedTool && "max_tokens".equals(resp.stopReason) && !stopped) {
                        // Ran out of room before acting: ask again for a short answer (nothing was executed).
                        RunLog.add("응답이 길이 제한에 걸림 → 다시 요청");
                        content.put(text("(이전 응답이 너무 길어 잘렸어요. 바로 다음 동작 도구를 호출하세요.)"));
                        Step second = new Step();
                        st = second;
                        resp = client.stream(SYSTEM, tools, messages, (block, err) -> onBlock(second, stepNo, block, err));
                    }
                } catch (ClaudeClient.ApiException e) {
                    boolean recoverable = !e.fatal && e.conversation && resets < MAX_CONVERSATION_RESETS;
                    String line = "API " + e.code + ": " + e.getMessage() + " / " + e.detail;
                    if (!recoverable) {
                        RunLog.error(line);
                        throw e;
                    }
                    RunLog.add("⚠ " + line + " → 대화를 새로 시작해서 복구");
                    // The request was rejected: start a fresh conversation that summarizes what happened so far.
                    resets++;
                    svc.setStatus("대화를 정리하고 다시 시도하는 중…");
                    messages = new JSONArray();
                    pendingResults = new JSONArray();
                    needImage = true;
                    afterReset = true;
                    step--;
                    continue;
                }
                if (stopped) break;
                JSONObject usage = resp.usage;
                lastInputTokens += usage.optLong("input_tokens") + usage.optLong("cache_read_input_tokens")
                        + usage.optLong("cache_creation_input_tokens");
                lastOutputTokens += usage.optLong("output_tokens");

                if ("refusal".equals(resp.stopReason)) {
                    RunLog.error("Claude가 요청을 거절함 (refusal)");
                    say("Claude가 이 요청은 처리할 수 없다고 했어요.");
                    outcome = "거절됨";
                    return;
                }
                if (resp.interrupted) svc.setStatus("응답이 끊겼지만 이어서 진행해요…");
                if (resp.content.length() > 0)
                    messages.put(new JSONObject().put("role", "assistant").put("content", resp.content));
                pendingResults = st.results;
                if (st.finished) {
                    outcome = "완료";
                    return;
                }
                if (!st.usedTool) { // model answered in plain text
                    String s = st.plain.toString().trim();
                    if (s.isEmpty()) RunLog.error("Claude가 아무 동작 없이 끝냄 (stop_reason=" + resp.stopReason + ")");
                    say(s.isEmpty() ? "끝났어요." : s);
                    outcome = "완료 (텍스트 답변)";
                    return;
                }
                svc.waitForIdle(250, 1500); // wait until the screen stops changing
            }
            if (!stopped) {
                RunLog.error("단계 수 초과 (" + MAX_STEPS + ")");
                say("단계가 너무 많아져서 여기서 멈출게요.");
                outcome = "단계 초과";
            }
        } catch (InterruptedException ignored) {
        } catch (ClaudeClient.ApiException e) {
            if (!stopped) {
                svc.notice("오류: " + e.getMessage() + (e.fatal ? "" : " · 앱에서 '오류 보고하기'를 눌러 주세요"));
                svc.speak(e.getMessage());
                outcome = "API 오류: " + e.getMessage();
            }
        } catch (Exception e) {
            if (!stopped) {
                RunLog.error("예상 못 한 오류: " + e + stack(e));
                svc.notice("오류: " + e.getMessage() + " · 앱에서 '오류 보고하기'를 눌러 주세요");
                svc.speak("오류가 났어요.");
                outcome = "오류: " + e;
            }
        } finally {
            if (stopped) outcome = "사용자가 멈춤";
            RunLog.end(outcome + " · " + lastSteps + "단계, 입력 " + lastInputTokens + " / 출력 " + lastOutputTokens + " 토큰");
            svc.onAgentFinished(this);
        }
    }

    /** Runs one tool call the moment it has streamed in, and records its result. */
    private void onBlock(Step st, int step, JSONObject block, String parseError) throws Exception {
        if (stopped) return;
        String type = block.optString("type");
        if ("text".equals(type)) st.plain.append(block.optString("text"));
        if (!"tool_use".equals(type)) return;
        if (st.usedTool) svc.waitForIdle(150, 800); // short gap between chained actions
        st.usedTool = true;
        String name = block.getString("name");
        JSONObject in = block.optJSONObject("input");
        if (in == null) in = new JSONObject();
        String result;
        boolean error = false;
        if (st.finished) result = "(작업이 이미 끝나서 실행 안 함)";
        else if (parseError != null) {
            result = "실행 안 함: " + parseError + ". 다시 호출하세요.";
            error = true;
        } else {
            try {
                result = execute(name, in);
            } catch (InterruptedException ie) {
                throw ie;
            } catch (Exception e) {
                result = "오류: " + e;
            }
            if (isFailure(result)) error = true;
            result = checkRepeat(name, in, result);
        }
        if ("done".equals(name)) st.finished = true;
        if (error) needImage = true;
        String line = name + " " + shortInput(in) + " → " + result;
        history.add(line);
        RunLog.add((error ? "⚠ " : "") + step + "단계 " + line);
        JSONObject r = new JSONObject().put("type", "tool_result")
                .put("tool_use_id", block.getString("id")).put("content", result);
        if (error) r.put("is_error", true);
        st.results.put(r);
    }

    private static String stack(Exception e) {
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = e.getStackTrace();
        for (int i = 0; i < Math.min(6, st.length); i++) sb.append("\n    at ").append(st[i]);
        return sb.toString();
    }

    private static boolean isFailure(String result) {
        return result.contains("실패") || result.startsWith("오류") || result.contains("못 찾") || result.contains("없어요")
                || result.contains("화면 변화 없음");
    }

    /** Notices when the same action is repeated, which usually means it is not working. */
    private String checkRepeat(String name, JSONObject in, String result) {
        if ("wait".equals(name) || "look".equals(name) || "say".equals(name) || "done".equals(name)) return result;
        String sig = name + in;
        recentActions.add(sig);
        if (recentActions.size() > 6) recentActions.remove(0);
        int same = 0;
        for (int i = recentActions.size() - 1; i >= 0 && recentActions.get(i).equals(sig); i--) same++;
        if (same >= 3) {
            needImage = true;
            return result + " (같은 동작을 " + same + "번 반복했어요. 효과가 없으니 원인을 살펴보고 다른 방법을 쓰세요.)";
        }
        return result;
    }

    private static String shortInput(JSONObject in) {
        String s = in.toString();
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    private void say(String s) {
        svc.setStatus(s);
        svc.speak(s);
    }

    private static JSONObject text(String s) throws Exception {
        return new JSONObject().put("type", "text").put("text", s);
    }

    private void addObservation(JSONArray content, boolean withImage, boolean afterReset) throws Exception {
        int[] size = svc.screenSize();
        int w = size[0], h = size[1];
        // Keep the long side ≤ 1280 px and the area ≤ ~1.15 MP so the API does not resize it again.
        double s = Math.min(1.0, 1280.0 / Math.max(w, h));
        s = Math.min(s, Math.sqrt(1_150_000.0 / ((double) w * h)));
        scale = s;
        int iw = Math.max(1, (int) Math.round(w * s)), ih = Math.max(1, (int) Math.round(h * s));
        String elements = svc.describeScreen(s);
        int count = 0;
        for (String line : elements.split("\n")) if (line.startsWith("- ")) count++;
        String app = svc.foregroundApp();
        boolean remote = isRemoteDesktop(app);
        if (count < 4 || remote) withImage = true; // little text, or a remote PC video → must see it
        StringBuilder header = new StringBuilder();
        if (afterReset && !history.isEmpty()) {
            // Fresh conversation after a reset: tell Claude what already happened.
            header.append("(앞선 대화에 문제가 생겨 새로 시작합니다. 지금까지 한 동작:\n");
            for (int i = Math.max(0, history.size() - 15); i < history.size(); i++)
                header.append("  ").append(history.get(i)).append('\n');
            header.append(")\n");
        }
        header.append("현재 화면 (좌표계 ").append(iw).append(" x ").append(ih).append(" px, 앱: ").append(app).append(")")
                .append(remote ? " — 원격 데스크톱: PC 화면은 스크린샷으로만 보입니다" : "").append(". 화면 요소:\n");
        if (!withImage) {
            content.put(text(header + elements));
            return;
        }
        Bitmap shot = svc.capture();
        Bitmap small = Bitmap.createScaledBitmap(shot, iw, ih, true);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        small.compress(Bitmap.CompressFormat.JPEG, 70, bo);
        if (small != shot) small.recycle();
        shot.recycle();
        String b64 = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);

        content.put(new JSONObject().put("type", "image").put("source", new JSONObject()
                .put("type", "base64").put("media_type", "image/jpeg").put("data", b64)));
        content.put(text(header + elements));
    }

    private static boolean isRemoteDesktop(String pkg) {
        String p = pkg.toLowerCase(java.util.Locale.ROOT);
        return p.contains("chromeremotedesktop") || p.contains("remotedesktop") || p.contains("teamviewer")
                || p.contains("anydesk") || p.contains("rdclient") || p.contains(".rdp") || p.contains("vnc")
                || p.contains("parsec") || p.contains("splashtop") || p.contains("rustdesk");
    }

    private static boolean isScreen(JSONObject b) {
        return "image".equals(b.optString("type"))
                || "text".equals(b.optString("type")) && b.optString("text").contains("현재 화면 (좌표계");
    }

    /**
     * Replace screenshots/element lists older than the last KEEP_SCREENS turns with a placeholder to save tokens.
     * This edits history, so it is done in batches: only once TRIM_AFTER_SCREENS full screens have piled up.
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
            }
        }
    }

    private String execute(String name, JSONObject in) throws Exception {
        svc.setStatus(describe(name, in));
        long before = svc.eventCount();
        switch (name) {
            case "tap_element": {
                String r = svc.tapElement(in.getString("label"), in.optBoolean("long_press", false));
                return r.startsWith("눌렀") ? withChangeCheck(before, r) : r;
            }
            case "tap":
                return svc.tap(px(in.getDouble("x")), px(in.getDouble("y")), false)
                        ? withChangeCheck(before, "ok") : "탭 실패";
            case "long_press":
                return svc.tap(px(in.getDouble("x")), px(in.getDouble("y")), true)
                        ? withChangeCheck(before, "ok") : "길게 누르기 실패";
            case "swipe":
                return svc.swipe(px(in.getDouble("x1")), px(in.getDouble("y1")),
                        px(in.getDouble("x2")), px(in.getDouble("y2")), in.optLong("duration_ms", 400))
                        ? withChangeCheck(before, "ok") : "스와이프 실패";
            case "type_text":
                return svc.typeText(in.getString("text"));
            case "press_key":
                return svc.pressKey(in.getString("key"));
            case "open_app": {
                String r = svc.openApp(in.getString("name"));
                Thread.sleep(400);
                svc.waitForIdle(300, 2500);
                return r;
            }
            case "open_url": {
                String r = svc.openUrl(in.getString("url"));
                Thread.sleep(400);
                svc.waitForIdle(300, 2500);
                return r;
            }
            case "look":
                needImage = true;
                return "다음 턴에 스크린샷을 붙일게요";
            case "wait":
                Thread.sleep((long) (Math.max(0.2, Math.min(in.optDouble("seconds", 1), 10)) * 1000));
                return "ok";
            case "say":
                svc.speak(in.getString("text"));
                return "ok";
            case "done":
                say(in.optString("summary", "끝났어요."));
                return "ok";
            default:
                return "모르는 도구: " + name;
        }
    }

    /** Self-check after a touch: if nothing on screen reacted, say so (the tap probably missed). */
    private String withChangeCheck(long before, String ok) throws InterruptedException {
        if (svc.waitForChange(before, 900)) return ok;
        needImage = true;
        return ok + " (화면 변화 없음: 빗나갔거나 반응이 없어요. 스크린샷을 보고 확인하세요)";
    }

    private float px(double imageCoord) {
        return (float) (imageCoord / scale);
    }

    private static String describe(String name, JSONObject in) {
        switch (name) {
            case "tap_element": return "'" + in.optString("label") + "' 누르는 중…";
            case "tap": return "누르는 중…";
            case "long_press": return "길게 누르는 중…";
            case "swipe": return "넘기는 중…";
            case "type_text": return "입력: " + in.optString("text");
            case "press_key": return "키: " + in.optString("key");
            case "open_app": return in.optString("name") + " 여는 중…";
            case "open_url": return "링크 여는 중…";
            case "look": return "화면 보는 중…";
            case "wait": return "기다리는 중…";
            case "say": return in.optString("text");
            default: return "";
        }
    }
}
