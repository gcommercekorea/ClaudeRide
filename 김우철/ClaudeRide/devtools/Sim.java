package kr.clauderide.app;

import org.json.JSONArray;
import org.json.JSONObject;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

/** Drives the real ClaudeClient against the real API with a simulated KakaoTalk phone. */
public class Sim {
    enum S { HOME, FRIENDS, PROFILE, LIST, ROOM, SENT }
    static S state = S.HOME;
    static String typed = "";
    static boolean done;
    static boolean needImage = true;

    static String[][] elements() {
        switch (state) {
            case HOME: return new String[][]{{"카카오톡","120","900"},{"YouTube","300","900"},{"설정","480","900"},{"카메라","600","900"}};
            case FRIENDS: return new String[][]{{"친구","90","1540"},{"채팅","270","1540"},{"오픈채팅","450","1540"},{"더보기","630","1540"},
                    {"검색","560","90"},{"내 프로필","200","220"},{"김철수","200","400"},{"이영희","200","500"},{"가족","200","600"}};
            case PROFILE: return new String[][]{{"김철수","360","700"},{"1:1 채팅","200","1300"},{"보이스톡","360","1300"},{"페이스톡","520","1300"},{"닫기","60","90"}};
            case LIST: return new String[][]{{"친구","90","1540"},{"채팅","270","1540"},{"검색","560","90"},
                    {"가족 단톡방","300","300"},{"김철수","300","420"},{"내일 봐","300","450"},{"이영희","300","560"}};
            case ROOM: case SENT: {
                List<String[]> l = new ArrayList<>(Arrays.asList(new String[][]{{"뒤로","40","90"},{"김철수","200","90"},{"안녕","500","300"},{"이모티콘","620","1540"}}));
                if (state == S.SENT) l.add(new String[]{"ㅎㅎ","600","1380"});
                l.add(new String[]{typed.isEmpty() ? "메시지 입력" : typed, "330", "1540", "edit"});
                if (!typed.isEmpty()) l.add(new String[]{"전송","690","1540"});
                return l.toArray(new String[0][]);
            }
        }
        return new String[0][];
    }

    static String describe() {
        StringBuilder sb = new StringBuilder();
        for (String[] e : elements()) {
            sb.append("- \"").append(e[0]).append("\"").append(e.length > 3 ? " [입력칸]" : " [누를 수 있음]")
              .append(" @ (").append(e[1]).append(",").append(e[2]).append(")\n");
        }
        return sb.toString();
    }

    static String pkg() { return state == S.HOME ? "com.sec.android.app.launcher" : "com.kakao.talk"; }

    static String tapLabel(String label) {
        String l = label.replace(" ", "");
        switch (state) {
            case HOME: if (l.contains("카카오톡")) { state = S.FRIENDS; return "ok"; } break;
            case FRIENDS:
                if (l.equals("채팅")) { state = S.LIST; return "ok"; }
                if (l.contains("김철수")) { state = S.PROFILE; return "ok"; } break;
            case PROFILE: if (l.contains("1:1채팅") || l.contains("채팅")) { state = S.ROOM; return "ok"; } break;
            case LIST: if (l.contains("김철수") || l.contains("내일봐")) { state = S.ROOM; return "ok"; } break;
            case ROOM: case SENT:
                if (l.contains("전송") && !typed.isEmpty()) { state = S.SENT; typed = ""; return "ok"; }
                if (l.contains("메시지입력") || (!typed.isEmpty() && l.contains(typed.replace(" ", "")))) return "ok";
                if (l.contains("뒤로")) { state = S.LIST; return "ok"; }
                break;
        }
        return null;
    }

    static String nearest(double x, double y) {
        String best = null; double bd = 70;
        for (String[] e : elements()) {
            double d = Math.hypot(x - Double.parseDouble(e[1]), y - Double.parseDouble(e[2]));
            if (d < bd) { bd = d; best = e[0]; }
        }
        return best;
    }

    static String exec(String name, JSONObject in) {
        switch (name) {
            case "open_app":
                if (in.optString("name").contains("카카오") || in.optString("name").toLowerCase().contains("kakao")) { state = S.FRIENDS; return "'카카오톡' 실행함"; }
                return "앱을 못 찾았어요";
            case "tap_element": {
                String r = tapLabel(in.optString("label"));
                boolean found = false;
                for (String[] e : elements()) if (e[0].replace(" ","").contains(in.optString("label").replace(" ",""))) found = true;
                if (r != null) return "눌렀어요: '" + in.optString("label") + "'";
                return found ? "눌렀어요 (화면 변화 없음: 빗나갔거나 반응이 없어요. 스크린샷을 보고 확인하세요)" : "'" + in.optString("label") + "' 요소를 못 찾았어요.";
            }
            case "tap": case "long_press": {
                String n = nearest(in.optDouble("x"), in.optDouble("y"));
                if (n != null && tapLabel(n) != null) return "ok";
                needImage = true;
                return "ok (화면 변화 없음: 빗나갔거나 반응이 없어요. 스크린샷을 보고 확인하세요)";
            }
            case "type_text":
                if (state != S.ROOM && state != S.SENT) return "입력칸을 찾지 못했어요. 입력칸을 먼저 tap 하세요.";
                typed = in.optString("text"); return "입력함";
            case "press_key":
                if ("enter".equals(in.optString("key")) && (state == S.ROOM) && !typed.isEmpty()) { state = S.SENT; typed = ""; return "엔터 대신 '전송' 버튼을 눌렀어요"; }
                if ("back".equals(in.optString("key"))) { state = state == S.ROOM ? S.LIST : S.HOME; return "ok"; }
                return "ok";
            case "look": needImage = true; return "다음 턴에 스크린샷을 붙일게요";
            case "wait": return "ok";
            case "say": return "ok";
            case "done": done = true; return "ok";
            case "swipe": return "ok (화면 변화 없음)";
            case "open_url": return "열었음";
        }
        return "모르는 도구: " + name;
    }

    static String jpegB64() throws Exception {
        BufferedImage img = new BufferedImage(360, 800, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(0xFEE500)); g.fillRect(0, 0, 360, 800);
        g.setColor(Color.BLACK); g.drawString("screen " + state, 20, 40);
        g.dispose();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", bo);
        return Base64.getEncoder().encodeToString(bo.toByteArray());
    }

    static JSONObject text(String s) { return new JSONObject().put("type", "text").put("text", s); }

    static void trim(JSONArray messages, int after, int keep) {
        int full = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.getJSONObject(i);
            if (!"user".equals(m.optString("role"))) continue;
            JSONArray c = m.getJSONArray("content");
            for (int j = 0; j < c.length(); j++) { JSONObject b = c.getJSONObject(j);
                if ("image".equals(b.optString("type")) || b.optString("text").contains("현재 화면 (좌표계")) { full++; break; } }
        }
        if (full <= after) return;
        System.out.println("   [trim history: " + full + " screens]");
        int seen = 0;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.getJSONObject(i);
            if (!"user".equals(m.optString("role"))) continue;
            if (++seen <= keep) continue;
            JSONArray c = m.getJSONArray("content");
            for (int j = 0; j < c.length(); j++) {
                JSONObject b = c.getJSONObject(j);
                if ("image".equals(b.optString("type"))) c.put(j, text("(이전 화면 생략)"));
                else if (b.optString("text").contains("현재 화면 (좌표계")) c.put(j, text("(이전 화면 요소 생략)"));
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String key = System.getenv().getOrDefault("CR_TEST_KEY", "sk-ant-api03-dummy");
        String model = args.length > 0 ? args[0] : "claude-haiku-5-5";
        String command = args.length > 1 ? args[1] : "카카오톡 켜고 김철수 채팅방에 ㅎㅎ 입력하고 보내";
        int trimAfter = args.length > 2 ? Integer.parseInt(args[2]) : 8;
        Field f = Agent.class.getDeclaredField("SYSTEM"); f.setAccessible(true);
        String system = (String) f.get(null);
        Method tm = Agent.class.getDeclaredMethod("tools"); tm.setAccessible(true);
        JSONArray tools = (JSONArray) tm.invoke(null);
        ClaudeClient client = new ClaudeClient(key, model);
        client.setStatusListener(s -> System.out.println("   [status] " + s));
        JSONArray messages = new JSONArray();
        JSONArray pending = new JSONArray();
        long inTok = 0, outTok = 0, cacheRead = 0;
        for (int step = 1; step <= 15 && !done; step++) {
            JSONArray content = new JSONArray();
            for (int i = 0; i < pending.length(); i++) content.put(pending.get(i));
            if (messages.length() == 0) content.put(text("사용자 명령: " + command));
            String header = "현재 화면 (좌표계 720 x 1600 px, 앱: " + pkg() + "). 화면 요소:\n";
            if (needImage) content.put(new JSONObject().put("type", "image").put("source", new JSONObject()
                    .put("type", "base64").put("media_type", "image/jpeg").put("data", jpegB64())));
            content.put(text(header + describe()));
            needImage = false;
            messages.put(new JSONObject().put("role", "user").put("content", content));
            trim(messages, trimAfter, 2);
            JSONArray results = new JSONArray();
            final int st = step;
            ClaudeClient.Result r = client.stream(system, tools, messages, (block, err) -> {
                if (!"tool_use".equals(block.optString("type"))) return;
                String res = err != null ? "실행 안 함: " + err : exec(block.getString("name"), block.getJSONObject("input"));
                System.out.println("   step " + st + ": " + block.getString("name") + " " + block.getJSONObject("input") + " -> " + res + "   [state=" + state + "]");
                results.put(new JSONObject().put("type", "tool_result").put("tool_use_id", block.getString("id")).put("content", res));
            });
            StringBuilder types = new StringBuilder();
            for (int i = 0; i < r.content.length(); i++) {
                JSONObject b = r.content.getJSONObject(i);
                types.append(b.optString("type"));
                if ("thinking".equals(b.optString("type"))) types.append("(sig=").append(b.optString("signature").length()).append(")");
                types.append(' ');
            }
            System.out.println("step " + step + " stop=" + r.stopReason + " blocks=[" + types.toString().trim() + "] usage=" + r.usage);
            inTok += r.usage.optLong("input_tokens"); outTok += r.usage.optLong("output_tokens"); cacheRead += r.usage.optLong("cache_read_input_tokens");
            if (r.content.length() > 0) messages.put(new JSONObject().put("role", "assistant").put("content", r.content));
            pending = results;
            if (results.length() == 0) { System.out.println("no tool call; text answer"); break; }
        }
        System.out.println("RESULT: done=" + done + " finalState=" + state + " input=" + inTok + " cacheRead=" + cacheRead + " output=" + outTok);
        System.out.println("---- RunLog ----\n" + RunLog.text());
    }
}
