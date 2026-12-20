package kr.clauderide.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Mutes sound streams on behalf of several "owners" and restores each stream only when the last owner releases it.
 * Used to silence the phone's touch "tick" sounds while Claude taps (owner "session") and the speech recognizer's
 * start "ding" (owner "beep"). Streams the user had muted themselves are never touched. What we muted is also
 * remembered in settings, so a crash can't leave the phone silent: the next start restores it.
 */
final class SoundMuter {
    private static final String KEY_MUTED = "muted_streams";
    private static final Map<Integer, Set<String>> owners = new HashMap<>();

    private SoundMuter() { }

    static synchronized void mute(Context ctx, int stream, String owner) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        Set<String> s = owners.get(stream);
        if (s == null) {
            try {
                if (am.isStreamMute(stream)) return; // muted by the user: leave it alone
                am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0);
            } catch (Exception e) {
                if ("session".equals(owner)) RunLog.add("효과음 끄기 실패 (stream " + stream + "): " + e);
                return; // some phones refuse (Do Not Disturb rules)
            }
            if ("session".equals(owner) && !am.isStreamMute(stream))
                RunLog.add("효과음 끄기가 적용되지 않음 (stream " + stream + ")");
            s = new HashSet<>();
            owners.put(stream, s);
            remember(ctx);
        }
        s.add(owner);
    }

    static synchronized void release(Context ctx, String owner) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        boolean changed = false;
        for (java.util.Iterator<Map.Entry<Integer, Set<String>>> it = owners.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Set<String>> e = it.next();
            if (!e.getValue().remove(owner) || !e.getValue().isEmpty()) continue;
            try { if (am != null) am.adjustStreamVolume(e.getKey(), AudioManager.ADJUST_UNMUTE, 0); } catch (Exception ignored) { }
            it.remove();
            changed = true;
        }
        if (changed) remember(ctx);
    }

    static synchronized boolean holds(int stream, String owner) {
        Set<String> s = owners.get(stream);
        return s != null && s.contains(owner);
    }

    /** After a crash or restart: unmute whatever this app had muted. */
    static synchronized void restoreAfterRestart(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(MainActivity.PREFS, 0);
        String saved = p.getString(KEY_MUTED, "");
        if (saved.isEmpty() || !owners.isEmpty()) return;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        for (String part : saved.split(",")) {
            try {
                if (am != null && !part.isEmpty())
                    am.adjustStreamVolume(Integer.parseInt(part), AudioManager.ADJUST_UNMUTE, 0);
            } catch (Exception ignored) { }
        }
        p.edit().remove(KEY_MUTED).apply();
    }

    private static void remember(Context ctx) {
        StringBuilder sb = new StringBuilder();
        for (Integer k : owners.keySet()) sb.append(k).append(',');
        ctx.getSharedPreferences(MainActivity.PREFS, 0).edit().putString(KEY_MUTED, sb.toString()).apply();
    }
}
