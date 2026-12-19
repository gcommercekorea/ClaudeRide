package kr.clauderide.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Files GitHub issues directly from the phone when the user saved a GitHub token (fine-grained, this repository
 * only, Issues: read and write). Used so learned notes and improvement requests reach the daily update job
 * without the user tapping anything. Without a token the app falls back to opening the issue page in a browser.
 */
final class GitHubReporter {
    static final String KEY_TOKEN = "github_token";

    private GitHubReporter() { }

    static boolean enabled(Context ctx) {
        return !ctx.getSharedPreferences(MainActivity.PREFS, 0).getString(KEY_TOKEN, "").isEmpty();
    }

    /** Creates an issue labeled auto-report. Returns its web address. Network: call off the main thread. */
    static String post(Context ctx, String title, String body) throws Exception {
        String token = ctx.getSharedPreferences(MainActivity.PREFS, 0).getString(KEY_TOKEN, "");
        if (token.isEmpty()) throw new Exception("GitHub 토큰이 없어요");
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://api.github.com/repos/" + Updater.repo(ctx) + "/issues").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "ClaudeRide-app");
        c.setRequestProperty("Content-Type", "application/json");
        JSONObject json = new JSONObject().put("title", title).put("body", body)
                .put("labels", new JSONArray().put("auto-report"));
        try (OutputStream os = c.getOutputStream()) {
            os.write(json.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        String text = ClaudeClient.read(code >= 400 ? c.getErrorStream() : c.getInputStream());
        if (code == 401) throw new Exception("GitHub 토큰이 맞지 않거나 만료됐어요");
        if (code == 403 || code == 404) throw new Exception("이 토큰으로는 이슈를 만들 수 없어요 (권한: Issues 읽기/쓰기 필요)");
        if (code >= 300) throw new Exception("GitHub 응답 " + code);
        return new JSONObject(text).optString("html_url");
    }

    /** "2026-12-20 21:05 KST" */
    static String nowKst() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT);
        f.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Seoul"));
        return f.format(new java.util.Date()) + " KST";
    }
}
