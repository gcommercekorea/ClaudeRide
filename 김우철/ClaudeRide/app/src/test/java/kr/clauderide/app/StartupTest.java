package kr.clauderide.app;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** The app must open, and the accessibility service must start, without crashing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class StartupTest {

    @Test
    public void settingsScreenOpens() {
        Robolectric.buildActivity(MainActivity.class).setup().pause().resume().get();
    }

    @Test
    public void accessibilityServiceStarts() throws Exception {
        AgentService svc = Robolectric.buildService(AgentService.class).create().get();
        java.lang.reflect.Method m = AgentService.class.getDeclaredMethod("onServiceConnected");
        m.setAccessible(true);
        m.invoke(svc);
        org.robolectric.shadows.ShadowLooper.idleMainLooper(5, java.util.concurrent.TimeUnit.SECONDS);
        svc.onDestroy();
    }
}
