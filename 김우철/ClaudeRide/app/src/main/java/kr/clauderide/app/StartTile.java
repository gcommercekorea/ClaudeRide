package kr.clauderide.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile: tap to start or end a Claude voice session from anywhere. */
public class StartTile extends TileService {

    static void refresh(Context ctx) {
        try {
            TileService.requestListeningState(ctx, new ComponentName(ctx, StartTile.class));
        } catch (Exception ignored) { }
    }

    @Override public void onStartListening() { update(); }

    @Override
    public void onClick() {
        AgentService svc = AgentService.instance;
        if (svc == null) {
            // The accessibility service is off: open the app so the user can turn it on.
            Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(android.app.PendingIntent.getActivity(this, 0, i,
                        android.app.PendingIntent.FLAG_IMMUTABLE));
            } else {
                startActivityAndCollapseCompat(i);
            }
            return;
        }
        svc.toggleSession();
        update();
    }

    @SuppressWarnings("deprecation")
    private void startActivityAndCollapseCompat(Intent i) {
        startActivityAndCollapse(i);
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        AgentService svc = AgentService.instance;
        boolean on = svc != null && svc.sessionActive();
        t.setState(svc == null ? Tile.STATE_UNAVAILABLE : on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("Claude");
        t.setSubtitle(svc == null ? "접근성 꺼짐" : on ? "대화 중" : "대화 시작");
        t.updateTile();
    }
}
