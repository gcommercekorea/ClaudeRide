package kr.clauderide.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Minimal Claude Messages API client (no external libraries), streaming with tools.
 *
 * Current Claude models think by default: their responses carry {@code thinking} blocks whose
 * {@code signature} arrives as {@code signature_delta} events. Those blocks must be sent back unchanged,
 * signature included, or the next request is rejected. This client keeps them intact.
 */
public class ClaudeClient {
    private static final String URL_MESSAGES = "https://api.anthropic.com/v1/messages";
    /** Lets us say "drop thinking blocks that no longer match the (trimmed) history" instead of failing. */
    private static final String BETA_BINDING = "thinking-binding-controls-2026-08-01";
    private static final int MAX_TOKENS = 16000;
    private static final long MAX_TOTAL_WAIT_MS = 120_000;

    private final String apiKey;
    private final String model;
    private boolean useBlockBinding = true;
    private boolean useAutoCache = true;
    private boolean useEffort = true;
    private boolean useToolset = true;
    /** Lower effort = less thinking before acting = faster replies (the user wants it to feel live). */
    private String effort = "low";
    private StatusListener status;

    public ClaudeClient(String apiKey, String model) {
        this.apiKey = apiKey;
        this.model = model;
    }

    public interface StatusListener {
        void onStatus(String message);
    }

    public void setStatusListener(StatusListener l) { status = l; }

    /** Called as soon as each content block is complete, while the rest still streams. */
    public interface BlockListener {
        /** parseError is non-null when a tool call's input could not be read (it must not be executed). */
        void onBlock(JSONObject block, String parseError) throws Exception;

        /** Text as it streams in, so it can be spoken sentence by sentence before the reply is complete. */
        default void onTextDelta(String delta) { }
    }

    /** Whether the official computer-use toolset is in use (false after the API rejected it). */
    public boolean usingToolset() { return useToolset; }

    /** An API failure, already classified and explained in Korean. */
    public static class ApiException extends Exception {
        public final int code;
        /** fatal: retrying cannot help (bad key, no credit...). The user must act. */
        public final boolean fatal;
        /** conversation: the request itself was rejected; starting a fresh conversation may fix it. */
        public final boolean conversation;
        public final String detail;

        ApiException(int code, String userMessage, String detail, boolean fatal, boolean conversation) {
            super(userMessage);
            this.code = code;
            this.detail = detail;
            this.fatal = fatal;
            this.conversation = conversation;
        }
    }

    public static class Result {
        public JSONArray content = new JSONArray();
        public JSONObject usage = new JSONObject();
        public String stopReason = "";
        /** The stream broke after some tool calls already ran; content holds the blocks up to the last one. */
        public boolean interrupted;
    }

    private void report(String s) {
        StatusListener l = status;
        if (l != null) l.onStatus(s);
    }

    private JSONObject body(String system, JSONArray tools, JSONArray legacyTools, JSONArray messages) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("max_tokens", MAX_TOKENS);
        body.put("stream", true);
        // Stable prefix (system + tools) is cached; the top-level marker also caches the growing history.
        body.put("system", new JSONArray().put(new JSONObject().put("type", "text").put("text", system)
                .put("cache_control", new JSONObject().put("type", "ephemeral"))));
        if (useAutoCache) body.put("cache_control", new JSONObject().put("type", "ephemeral"));
        JSONArray useTools = useToolset || legacyTools == null ? tools : legacyTools;
        if (useTools != null) body.put("tools", useTools);
        body.put("messages", messages);
        JSONObject thinking = new JSONObject().put("type", "adaptive");
        if (useBlockBinding)
            thinking.put("block_binding", new JSONObject().put("prefix_mismatch_behavior", "drop_block"));
        body.put("thinking", thinking);
        if (useEffort) body.put("output_config", new JSONObject().put("effort", effort));
        return body;
    }

    /**
     * Streaming request. Tool calls are handed to the listener the moment they finish streaming, so the phone
     * can act on the first action while Claude is still writing the next one.
     */
    public Result stream(String system, JSONArray tools, JSONArray legacyTools, JSONArray messages,
                         BlockListener listener) throws Exception {
        long started = System.currentTimeMillis();
        Exception last = null;
        boolean strippedThinking = false;
        for (int attempt = 0; attempt < 8; attempt++) {
            byte[] payload = body(system, tools, legacyTools, messages).toString().getBytes(StandardCharsets.UTF_8);
            HttpURLConnection c = (HttpURLConnection) new URL(URL_MESSAGES).openConnection();
            Result res = new Result();
            boolean toolEmitted = false;
            try {
                c.setRequestMethod("POST");
                c.setConnectTimeout(20000);
                c.setReadTimeout(90000);
                c.setDoOutput(true);
                c.setRequestProperty("content-type", "application/json");
                c.setRequestProperty("accept", "text/event-stream");
                c.setRequestProperty("x-api-key", apiKey);
                c.setRequestProperty("anthropic-version", "2023-06-01");
                if (useBlockBinding) c.setRequestProperty("anthropic-beta", BETA_BINDING);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(payload);
                }
                int code = c.getResponseCode();
                if (code != 200) {
                    String text = read(c.getErrorStream());
                    String type = "", msg = text;
                    try {
                        JSONObject err = new JSONObject(text).getJSONObject("error");
                        type = err.optString("type");
                        msg = err.optString("message", text);
                    } catch (Exception ignored) { }
                    String low = msg.toLowerCase(Locale.ROOT);

                    if (code == 400 && useBlockBinding && (low.contains("block_binding") || low.contains("beta"))) {
                        useBlockBinding = false; // this account/endpoint doesn't take the option: go without it
                        RunLog.add("API: block_binding 미지원 → 끄고 재시도 (" + shorten(msg) + ")");
                        attempt--;
                        continue;
                    }
                    if (code == 400 && useToolset && legacyTools != null
                            && (low.contains("computer_toolset") || low.contains("toolset"))) {
                        useToolset = false; // fall back to this app's own touch tools
                        RunLog.add("API: 컴퓨터 사용 도구 미지원 → 앱 자체 도구로 전환 (" + shorten(msg) + ")");
                        attempt--;
                        continue;
                    }
                    if (code == 400 && useAutoCache && low.contains("cache_control")) {
                        useAutoCache = false;
                        RunLog.add("API: 자동 캐시 미지원 → 끄고 재시도 (" + shorten(msg) + ")");
                        attempt--;
                        continue;
                    }
                    if (code == 400 && useEffort && (low.contains("effort") || low.contains("output_config"))) {
                        useEffort = false;
                        RunLog.add("API: effort 미지원 → 끄고 재시도 (" + shorten(msg) + ")");
                        attempt--;
                        continue;
                    }
                    if (code == 400 && !strippedThinking && (low.contains("signature") || low.contains("thinking"))) {
                        // Recovery the API docs give for a broken thinking chain: remove the blocks and retry.
                        strippedThinking = true;
                        stripThinking(messages);
                        RunLog.add("API: thinking 블록 오류 → 제거 후 재시도 (" + shorten(msg) + ")");
                        attempt--;
                        continue;
                    }
                    if (code == 401)
                        throw new ApiException(code, "API 키가 맞지 않아요. 앱에서 키를 다시 저장해 주세요.", msg, true, false);
                    if (code == 402 || low.contains("credit balance"))
                        throw new ApiException(code, "API 크레딧이 부족해요. console.anthropic.com에서 충전해 주세요.", msg, true, false);
                    if (code == 403)
                        throw new ApiException(code, "이 API 키로는 쓸 수 없어요 (권한 없음).", msg, true, false);
                    if (code == 404)
                        throw new ApiException(code, "모델을 찾을 수 없어요. 앱에서 다른 모델을 골라 주세요.", msg, true, false);
                    if (code == 429 && low.contains("spend"))
                        throw new ApiException(code, "이번 달 API 사용 한도에 도달했어요. 콘솔에서 한도를 올려 주세요.", msg, true, false);
                    if (code == 400 || code == 413)
                        throw new ApiException(code, "요청 오류", type + ": " + msg, false, true);

                    // 429 / 5xx / 529: wait and retry, honouring retry-after.
                    long wait = retryAfterMs(c, attempt);
                    last = new ApiException(code, code == 429 ? "요청이 너무 많아요 (사용량 제한)"
                            : code == 529 ? "Claude 서버가 바빠요" : "Claude 서버 오류 " + code, msg, false, false);
                    if (System.currentTimeMillis() - started + wait > MAX_TOTAL_WAIT_MS) break;
                    RunLog.add("API " + code + " " + type + " → " + wait / 1000 + "초 후 재시도: " + shorten(msg));
                    report((code == 429 ? "사용량 제한" : "서버가 바빠서") + " " + Math.max(1, wait / 1000) + "초 기다리는 중…");
                    Thread.sleep(wait);
                    continue;
                }

                JSONObject current = null;
                StringBuilder buf = new StringBuilder();
                StringBuilder sig = new StringBuilder();
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    JSONObject ev = new JSONObject(line.substring(5).trim());
                    switch (ev.optString("type")) {
                        case "message_start": {
                            JSONObject u = ev.getJSONObject("message").optJSONObject("usage");
                            if (u != null) {
                                res.usage.put("input_tokens", u.optLong("input_tokens"));
                                res.usage.put("cache_read_input_tokens", u.optLong("cache_read_input_tokens"));
                                res.usage.put("cache_creation_input_tokens", u.optLong("cache_creation_input_tokens"));
                            }
                            break;
                        }
                        case "content_block_start":
                            current = ev.getJSONObject("content_block");
                            buf.setLength(0);
                            sig.setLength(0);
                            break;
                        case "content_block_delta": {
                            JSONObject d = ev.getJSONObject("delta");
                            switch (d.optString("type")) {
                                case "input_json_delta": buf.append(d.optString("partial_json")); break;
                                case "text_delta": {
                                    String t = d.optString("text");
                                    buf.append(t);
                                    listener.onTextDelta(t);
                                    break;
                                }
                                case "thinking_delta": buf.append(d.optString("thinking")); break;
                                case "signature_delta": sig.append(d.optString("signature")); break;
                                default: break;
                            }
                            break;
                        }
                        case "content_block_stop": {
                            if (current == null) break;
                            String bt = current.optString("type");
                            String parseError = null;
                            if ("tool_use".equals(bt)) {
                                try {
                                    current.put("input", buf.length() == 0 ? new JSONObject() : new JSONObject(buf.toString()));
                                } catch (Exception e) {
                                    current.put("input", new JSONObject());
                                    parseError = "도구 입력이 잘렸거나 잘못됐어요";
                                }
                            } else if ("text".equals(bt)) {
                                current.put("text", buf.toString());
                            } else if ("thinking".equals(bt)) {
                                current.put("thinking", current.optString("thinking") + buf);
                                if (sig.length() > 0) current.put("signature", sig.toString());
                            }
                            // redacted_thinking and unknown block types are kept exactly as sent.
                            JSONObject block = current;
                            current = null;
                            if ("text".equals(bt) && block.optString("text").trim().isEmpty()) break; // API rejects empty text
                            res.content.put(block);
                            if ("tool_use".equals(bt)) toolEmitted = true;
                            listener.onBlock(block, parseError);
                            break;
                        }
                        case "message_delta": {
                            JSONObject d = ev.optJSONObject("delta");
                            if (d != null && !d.isNull("stop_reason")) res.stopReason = d.optString("stop_reason");
                            JSONObject u = ev.optJSONObject("usage");
                            if (u != null) res.usage.put("output_tokens", u.optLong("output_tokens"));
                            break;
                        }
                        case "error": {
                            JSONObject e = ev.optJSONObject("error");
                            throw new IOException("stream error: " + (e != null ? e.optString("type") + " " + e.optString("message") : ""));
                        }
                        default:
                            break;
                    }
                }
                return res;
            } catch (IOException io) {
                if (toolEmitted) {
                    // Actions already ran on the phone: never replay them. Keep what completed and carry on.
                    RunLog.add("API: 응답 도중 끊김 (" + io.getMessage() + ") → 실행된 동작까지만 기록하고 계속");
                    res.interrupted = true;
                    trimAfterLastToolUse(res.content);
                    return res;
                }
                last = new ApiException(0, "네트워크 오류", io.getMessage(), false, false);
                long wait = Math.min(10000, 1000L << Math.min(attempt, 3));
                if (System.currentTimeMillis() - started + wait > MAX_TOTAL_WAIT_MS) break;
                RunLog.add("네트워크 오류 → " + wait / 1000 + "초 후 재시도: " + io.getMessage());
                report("연결이 불안정해서 다시 시도하는 중…");
                Thread.sleep(wait);
            } finally {
                c.disconnect();
            }
        }
        throw last != null ? last : new ApiException(0, "알 수 없는 오류", "", false, false);
    }

    private static long retryAfterMs(HttpURLConnection c, int attempt) {
        String ra = c.getHeaderField("retry-after");
        if (ra != null) {
            try {
                return Math.max(1000, Math.min(60_000, (long) (Double.parseDouble(ra.trim()) * 1000)));
            } catch (NumberFormatException ignored) { }
        }
        return Math.min(30_000, 2000L << Math.min(attempt, 4)); // 2, 4, 8, 16, 30 s
    }

    /** Removes every thinking block from the history (documented recovery for a broken thinking chain). */
    static void stripThinking(JSONArray messages) throws Exception {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.getJSONObject(i);
            if (!"assistant".equals(m.optString("role"))) continue;
            JSONArray c = m.optJSONArray("content");
            if (c == null) continue;
            JSONArray kept = new JSONArray();
            for (int j = 0; j < c.length(); j++) {
                String t = c.getJSONObject(j).optString("type");
                if (!"thinking".equals(t) && !"redacted_thinking".equals(t)) kept.put(c.get(j));
            }
            m.put("content", kept);
        }
    }

    private static void trimAfterLastToolUse(JSONArray content) {
        int last = -1;
        for (int i = 0; i < content.length(); i++)
            if ("tool_use".equals(content.optJSONObject(i).optString("type"))) last = i;
        for (int i = content.length() - 1; i > last; i--) content.remove(i);
    }

    private static String shorten(String s) {
        if (s == null) return "";
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream is = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }
}
