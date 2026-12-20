package kr.clauderide.app;

import android.app.Application;

/**
 * If the app crashes, write the cause to the run log and (when a GitHub token is saved) file an "[오류 보고]"
 * issue right away, so the auto-update workflow can fix it without the user doing anything.
 */
public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        RunLog.init(this);
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            try {
                StringBuilder sb = new StringBuilder(e.toString());
                Throwable cause = e;
                for (int depth = 0; cause != null && depth < 3; depth++, cause = cause.getCause()) {
                    if (depth > 0) sb.append("\nCaused by: ").append(cause);
                    StackTraceElement[] st = cause.getStackTrace();
                    for (int i = 0; i < Math.min(12, st.length); i++) sb.append("\n    at ").append(st[i]);
                }
                String trace = sb.toString();
                RunLog.error("앱이 멈춤 (" + thread.getName() + "): " + trace);
                if (GitHubReporter.enabled(this)) {
                    String version = "?";
                    try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }
                    String title = "[오류 보고] 앱이 멈춤: " + e.getClass().getSimpleName() + " (v" + version + ")";
                    String body = "## 앱이 멈췄어요 (자동 보고)\n버전 " + version + ", " + android.os.Build.MODEL
                            + ", Android " + android.os.Build.VERSION.RELEASE + "\n\n```\n" + trace + "\n```\n";
                    Thread t = new Thread(() -> {
                        try { GitHubReporter.post(this, title, body); } catch (Exception ignored) { }
                    });
                    t.start();
                    t.join(4000);
                }
            } catch (Throwable ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, e);
        });
    }
}
