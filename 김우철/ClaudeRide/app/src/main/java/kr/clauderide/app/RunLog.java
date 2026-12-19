package kr.clauderide.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * A small diagnostic log of recent runs (commands, actions, results, API errors), kept on the phone so a failed
 * command can be reported and fixed. The API key is never written here.
 */
final class RunLog {
    private static final int MAX_CHARS = 40_000;
    private static final StringBuilder buf = new StringBuilder();
    private static File file;
    private static volatile boolean lastRunFailed;

    private RunLog() { }

    static synchronized void init(Context ctx) {
        if (file != null) return;
        file = new File(ctx.getFilesDir(), "runlog.txt");
        try {
            if (file.exists()) buf.append(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    private static String now() {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA).format(new Date());
    }

    static synchronized void start(Context ctx, String command, String model) {
        init(ctx);
        lastRunFailed = false;
        String version = "?";
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            version = pi.versionName + " (" + pi.getLongVersionCode() + ")";
        } catch (Exception ignored) { }
        buf.append("\n===== ").append(now()).append(" 실행 시작\n")
                .append("명령: ").append(command).append('\n')
                .append("모델: ").append(model).append(" · 앱 ").append(version)
                .append(" · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE).append('\n');
        save();
    }

    static synchronized void add(String line) {
        buf.append(now().substring(6)).append(' ').append(line).append('\n');
        save();
    }

    static synchronized void error(String line) {
        lastRunFailed = true;
        add("❌ " + line);
    }

    static synchronized void end(String outcome) {
        add("===== 끝: " + outcome);
    }

    static boolean lastRunFailed() { return lastRunFailed; }

    private static void save() {
        if (buf.length() > MAX_CHARS) {
            int cut = buf.indexOf("\n===== ", buf.length() - MAX_CHARS);
            buf.delete(0, cut > 0 ? cut : buf.length() - MAX_CHARS);
        }
        if (file == null) return;
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    static synchronized String text() {
        return buf.toString();
    }

    /** The most recent run only. */
    static synchronized String lastRun() {
        int i = buf.lastIndexOf("\n===== ", Math.max(0, buf.lastIndexOf("실행 시작")));
        return i >= 0 ? buf.substring(i + 1) : buf.toString();
    }

    static synchronized void clear() {
        buf.setLength(0);
        save();
    }
}
