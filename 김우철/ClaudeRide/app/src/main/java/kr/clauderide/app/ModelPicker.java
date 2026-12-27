package kr.clauderide.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Keeps the chosen Claude family (Haiku / Sonnet / Opus) on its newest version automatically:
 * if the user picked "Opus 5.5" and "claude-opus-5-6" comes out, sessions use 5.6 without an app update.
 * Asks the Models API (newest first) at most every 12 hours; on any failure the saved choice is used as is.
 */
final class ModelPicker {
    private static final String URL_MODELS = "https://api.anthropic.com/v1/models?limit=100";
    private static final String KEY_LATEST = "latest_model", KEY_LATEST_FOR = "latest_model_for",
            KEY_LATEST_AT = "latest_model_at";
    private static final long REFRESH_MS = 12 * 3600_000L;

    private ModelPicker() { }

    /** "claude-opus-5-5" → "opus"; null when the id doesn't look like a Claude family model. */
    static String family(String model) {
        if (model == null || !model.startsWith("claude-")) return null;
        String rest = model.substring(7);
        int dash = rest.indexOf('-');
        return dash > 0 ? rest.substring(0, dash) : null;
    }

    /** The newest model of the same family as {@code chosen}, or {@code chosen} when unknown/offline. */
    static String resolve(Context ctx, String apiKey, String chosen) {
        String fam = family(chosen);
        if (fam == null || apiKey == null || apiKey.isEmpty()) return chosen;
        SharedPreferences p = ctx.getSharedPreferences(MainActivity.PREFS, 0);
        String cached = p.getString(KEY_LATEST, "");
        boolean fresh = chosen.equals(p.getString(KEY_LATEST_FOR, ""))
                && System.currentTimeMillis() - p.getLong(KEY_LATEST_AT, 0) < REFRESH_MS;
        if (fresh && !cached.isEmpty()) return cached;
        try {
            String found = newestOf(apiKey, fam);
            if (found == null) found = chosen;
            p.edit().putString(KEY_LATEST, found).putString(KEY_LATEST_FOR, chosen)
                    .putLong(KEY_LATEST_AT, System.currentTimeMillis()).apply();
            if (!found.equals(chosen)) RunLog.add("모델 자동 최신화: " + chosen + " → " + found);
            return found;
        } catch (Exception e) {
            RunLog.add("모델 최신 버전 확인 실패 (" + e.getMessage() + ") → " + (cached.isEmpty() || !chosen.equals(
                    p.getString(KEY_LATEST_FOR, "")) ? chosen : cached) + " 사용");
            return !cached.isEmpty() && chosen.equals(p.getString(KEY_LATEST_FOR, "")) ? cached : chosen;
        }
    }

    /** First (= most recently released) model id of the family, e.g. "claude-opus-5-6". */
    private static String newestOf(String apiKey, String fam) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(URL_MODELS).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestProperty("x-api-key", apiKey);
            c.setRequestProperty("anthropic-version", "2023-06-01");
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            JSONArray data = new JSONObject(ClaudeClient.read(c.getInputStream())).optJSONArray("data");
            if (data == null) return null;
            String prefix = "claude-" + fam.toLowerCase(Locale.ROOT) + "-";
            for (int i = 0; i < data.length(); i++) {
                String id = data.getJSONObject(i).optString("id");
                if (id.startsWith(prefix)) return id;
            }
            return null;
        } finally {
            c.disconnect();
        }
    }
}
