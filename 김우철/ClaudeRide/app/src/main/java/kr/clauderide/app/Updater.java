package kr.clauderide.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * In-app updates from the project's GitHub Releases: checks the latest release, downloads its APK and hands it to
 * Android's installer. Android always asks the user to confirm the install (one tap).
 */
final class Updater {
    static final String ACTION_INSTALL_STATUS = "kr.clauderide.app.INSTALL_STATUS";
    private static final String KEY_LAST_CHECK = "update_last_check";

    private Updater() { }

    static final class Info {
        boolean newer;
        long versionCode;
        String versionName = "";
        String apkUrl;
        String notes = "";
        String error;
    }

    interface Callback { void done(Info info); }

    static String repo(Context ctx) {
        return ctx.getString(R.string.update_repo);
    }

    static long installedVersion(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Checks GitHub for a newer release. Unless force, checks at most every 6 hours. Callback on main thread. */
    static void check(Context ctx, boolean force, Callback cb) {
        SharedPreferences prefs = ctx.getSharedPreferences(MainActivity.PREFS, 0);
        long now = System.currentTimeMillis();
        if (!force && now - prefs.getLong(KEY_LAST_CHECK, 0) < 6 * 3600_000L) {
            cb.done(null);
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        Context app = ctx.getApplicationContext();
        new Thread(() -> {
            Info info = new Info();
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                        "https://api.github.com/repos/" + repo(app) + "/releases/latest").openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "ClaudeRide-app");
                int code = c.getResponseCode();
                if (code == 404) throw new Exception("아직 올라온 버전이 없어요");
                if (code != 200) throw new Exception("GitHub 응답 " + code);
                JSONObject rel = new JSONObject(ClaudeClient.read(c.getInputStream()));
                String tag = rel.optString("tag_name").replaceAll("[^0-9]", "");
                info.versionCode = tag.isEmpty() ? 0 : Long.parseLong(tag);
                info.versionName = rel.optString("name", rel.optString("tag_name"));
                info.notes = rel.optString("body", "");
                if (info.versionCode > 0) {
                    String one = firstLine(info.notes);
                    if (!one.isEmpty()) prefs.edit().putString(KEY_NOTE + info.versionCode, one).apply();
                }
                JSONArray assets = rel.optJSONArray("assets");
                for (int i = 0; assets != null && i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    if (a.optString("name").endsWith(".apk")) info.apkUrl = a.optString("browser_download_url");
                }
                info.newer = info.apkUrl != null && info.versionCode > installedVersion(app);
                prefs.edit().putLong(KEY_LAST_CHECK, now).apply();
            } catch (Exception e) {
                info.error = e.getMessage();
            }
            main.post(() -> cb.done(info));
        }, "UpdateCheck").start();
    }

    // ---- Installed version history (shown in ⑥ and given to Claude at session start) ----
    private static final String KEY_HISTORY = "version_history";
    private static final String KEY_NOTE = "release_note_";

    /** First non-empty line of release notes (the commit subject), at most 80 chars. */
    private static String firstLine(String notes) {
        if (notes == null) return "";
        for (String line : notes.split("\n")) {
            String t = line.replaceAll("^[#*\\-\\s]+", "").trim();
            if (!t.isEmpty()) return t.length() > 80 ? t.substring(0, 80) + "…" : t;
        }
        return "";
    }

    /** Records the installed version (with Android's install/update time) if it is new to the history. */
    static synchronized void rememberInstalled(Context ctx) {
        try {
            android.content.pm.PackageInfo p = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            SharedPreferences prefs = ctx.getSharedPreferences(MainActivity.PREFS, 0);
            JSONArray old = new JSONArray(prefs.getString(KEY_HISTORY, "[]"));
            long code = p.getLongVersionCode();
            if (old.length() > 0 && old.getJSONObject(0).optLong("code") == code) return;
            JSONArray h = new JSONArray();
            h.put(new JSONObject().put("code", code).put("name", p.versionName == null ? "" : p.versionName)
                    .put("time", p.lastUpdateTime));
            for (int i = 0; i < old.length() && h.length() < 20; i++) {
                if (old.getJSONObject(i).optLong("code") != code) h.put(old.getJSONObject(i));
            }
            prefs.edit().putString(KEY_HISTORY, h.toString()).apply();
        } catch (Exception ignored) { }
    }

    private static String kst(long millis, String pattern) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(pattern, java.util.Locale.KOREAN);
        f.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Seoul"));
        return f.format(new java.util.Date(millis));
    }

    /** Newest first: "0.5.127 · 2026-12-27 (일) 01:10 KST" plus " — note" when known. */
    private static java.util.List<String> historyLines(Context ctx, String pattern) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(MainActivity.PREFS, 0);
            JSONArray h = new JSONArray(prefs.getString(KEY_HISTORY, "[]"));
            for (int i = 0; i < h.length(); i++) {
                JSONObject e = h.getJSONObject(i);
                String note = prefs.getString(KEY_NOTE + e.optLong("code"), "");
                out.add(e.optString("name") + " · " + kst(e.optLong("time"), pattern) + " KST"
                        + (note.isEmpty() ? "" : "\n   " + note));
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Text for the ⑥ card: current version with its install time, then earlier versions. */
    static String currentText(Context ctx) {
        java.util.List<String> lines = historyLines(ctx, "M월 d일 (E) HH:mm");
        if (lines.isEmpty()) return "현재 버전 ?";
        return "현재 버전 " + lines.get(0).replaceFirst(" · ", " · 설치 ");
    }

    static String earlierText(Context ctx) {
        java.util.List<String> lines = historyLines(ctx, "M월 d일 (E) HH:mm");
        if (lines.size() <= 1) return "이전 버전 기록은 이번 버전부터 쌓여요.";
        StringBuilder sb = new StringBuilder("이전 버전 (최근 것부터)");
        for (int i = 1; i < lines.size(); i++) sb.append("\n• ").append(lines.get(i));
        return sb.toString();
    }

    /** For Claude's system prompt, so it can answer "너 업그레이드 됐니?". */
    static String historyForClaude(Context ctx) {
        java.util.List<String> lines = historyLines(ctx, "yyyy-MM-dd (E) HH:mm");
        if (lines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n\n--- 이 앱(Claude Ride) 버전 (사용자가 업데이트 여부·시각을 물으면 이걸로 답하기) ---\n");
        sb.append("현재 버전 (설치·업데이트 시각): ").append(lines.get(0).replace("\n   ", " — ")).append('\n');
        for (int i = 1; i < lines.size() && i <= 5; i++)
            sb.append("이전: ").append(lines.get(i).replace("\n   ", " — ")).append('\n');
        if (lines.size() == 1) sb.append("(이전 버전 기록은 이 기능이 생긴 뒤부터 쌓임)\n");
        return sb.toString();
    }

    /** True if Android lets this app install updates; otherwise opens the setting so the user can allow it. */
    static boolean ensureInstallPermission(Activity a) {
        if (a.getPackageManager().canRequestPackageInstalls()) return true;
        a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + a.getPackageName())));
        return false;
    }

    interface Progress { void update(String message); }

    /** Downloads the APK and starts the system installer. The result arrives at MainActivity.onNewIntent. */
    static void downloadAndInstall(Activity a, Info info, Progress progress) {
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            PackageInstaller.Session session = null;
            try {
                PackageInstaller pi = a.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params =
                        new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(a.getPackageName());
                int id = pi.createSession(params);
                session = pi.openSession(id);

                HttpURLConnection c = (HttpURLConnection) new URL(info.apkUrl).openConnection();
                c.setConnectTimeout(20000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", "ClaudeRide-app");
                c.setInstanceFollowRedirects(true);
                if (c.getResponseCode() != 200) throw new Exception("다운로드 실패 (" + c.getResponseCode() + ")");
                long total = c.getContentLengthLong();
                try (InputStream in = c.getInputStream(); OutputStream out = session.openWrite("update.apk", 0, total)) {
                    byte[] buf = new byte[64 * 1024];
                    long got = 0, lastShown = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        got += n;
                        if (total > 0 && got - lastShown > total / 20) {
                            lastShown = got;
                            long pct = got * 100 / total;
                            main.post(() -> progress.update("받는 중… " + pct + "%"));
                        }
                    }
                    session.fsync(out);
                }
                Intent status = new Intent(a, MainActivity.class).setAction(ACTION_INSTALL_STATUS)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                PendingIntent pending = PendingIntent.getActivity(a, id, status,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                session.commit(pending.getIntentSender());
                session.close();
                main.post(() -> progress.update("설치 화면을 여는 중…"));
            } catch (Exception e) {
                if (session != null) session.abandon();
                main.post(() -> progress.update("업데이트 실패: " + e.getMessage()));
            }
        }, "UpdateDownload").start();
    }

    /** Handles the installer's answer (delivered to MainActivity). Returns a message to show, or null. */
    @SuppressWarnings("deprecation")
    static String onInstallStatus(Activity a, Intent intent) {
        int st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) a.startActivity(confirm);
            return "‘설치’를 눌러 주세요";
        }
        if (st == PackageInstaller.STATUS_SUCCESS) return "업데이트 완료!";
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (st == PackageInstaller.STATUS_FAILURE_CONFLICT || st == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)
            return "서명이 달라서 업데이트할 수 없어요. 앱을 지우고 새로 설치해 주세요. (" + msg + ")";
        if (st == PackageInstaller.STATUS_FAILURE_ABORTED) return "설치를 취소했어요";
        return "설치 실패: " + msg;
    }
}
