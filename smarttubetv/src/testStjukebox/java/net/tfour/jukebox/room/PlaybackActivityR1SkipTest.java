package net.tfour.jukebox.room;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.KeyEvent;

import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.PlaybackActivity;

import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Gamepad R1 held down in {@link PlaybackActivity} sends exactly one host skip frame:
 * {@link PlaybackActivity#onKeyDown} skips on {@code repeatCount == 0}, consumes repeats
 * ({@code repeatCount > 0}) without calling {@code skipToNext()}, and ignores {@code ACTION_UP}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class PlaybackActivityR1SkipTest {
    private static final String VIDEO_ID = "dQw4w9WgXcQ";
    private static final String TOKEN = "unit" + "-test" + "-bridge";

    RecordingTransport transport;
    JukeboxRoom room;
    JukeboxRoomClient client;
    ActivityController<PlaybackActivity> controller;
    final List<HandlerThread> threads = new ArrayList<>();
    long nowMs = 10_000L;

    @Before
    public void setUp() throws Exception {
        clearProcessSingletons();
        transport = new RecordingTransport();
        room = new JukeboxRoom(RuntimeEnvironment.getApplication(), (thread, listener) -> {
            threads.add(thread);
            client = new JukeboxRoomClient("https://jukebox.example", transport,
                    new JukeboxJoinColdLaunchTest.FakeHttp(),
                    new JukeboxJoinColdLaunchTest.FakeScheduler(),
                    new JukeboxJoinColdLaunchTest.MapStore(),
                    listener, TOKEN);
            return client;
        }, Runnable::run);
        setSingleton(JukeboxRoom.class, room);
        // Keep openVideo from hitting YouTube over the network in this unit test;
        // onPlay still updates JukeboxMode and JukeboxRoomClient's current song.
        JukeboxForeground.setTestOverride(false);
    }

    @After
    public void tearDown() throws Exception {
        if (controller != null) {
            controller.pause().stop().destroy();
            controller = null;
        }
        if (room != null) {
            room.stop();
        }
        for (HandlerThread thread : threads) {
            thread.quitSafely();
        }
        clearProcessSingletons();
    }

    @Test
    public void heldR1SendsExactlyOneSkipFrame() throws Exception {
        controller = Robolectric.buildActivity(PlaybackActivity.class).setup();
        PlaybackActivity activity = controller.get();
        PlaybackPresenter presenter = PlaybackPresenter.instance(RuntimeEnvironment.getApplication());
        presenter.getController(JukeboxRoomController.class).onInit();
        room.start();
        transport.open();
        client.setClockForTests(() -> nowMs);
        transport.msg("{\"t\":\"play\",\"song\":{\"songId\":\"s1\",\"videoId\":\"" + VIDEO_ID
                + "\",\"title\":\"Song\",\"durationMs\":null}}");
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue(activity.dispatchKeyEvent(r1(KeyEvent.ACTION_DOWN, 0)));
        assertEquals(1, transport.skipCount());

        // Advance past the client's 500 ms backstop so only PlaybackActivity's repeatCount guard
        // can stop the held-key repeats from sending another skip frame.
        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS + 100L;
        assertTrue(activity.dispatchKeyEvent(r1(KeyEvent.ACTION_DOWN, 1)));
        nowMs += 50L;
        assertTrue(activity.dispatchKeyEvent(r1(KeyEvent.ACTION_DOWN, 2)));
        activity.dispatchKeyEvent(r1(KeyEvent.ACTION_UP, 0));

        assertEquals("held R1 repeats must not send another skip frame", 1, transport.skipCount());

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS;
        assertTrue(activity.dispatchKeyEvent(r1(KeyEvent.ACTION_DOWN, 0)));
        assertEquals("a fresh R1 press after key-up sends the next skip frame", 2, transport.skipCount());
    }

    private static KeyEvent r1(int action, int repeatCount) {
        return new KeyEvent(0L, 0L, action, KeyEvent.KEYCODE_BUTTON_R1, repeatCount);
    }

    private static void clearProcessSingletons() throws Exception {
        setSingleton(PlaybackPresenter.class, null);
        setSingleton(JukeboxRoom.class, null);
        JukeboxMode.setNextPressListener(null);
        JukeboxMode.setSongSet(false);
        JukeboxMode.setRoomActive(false);
        JukeboxForeground.setTestOverride(null);
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null);
    }

    private static void setSingleton(Class<?> owner, Object value) throws Exception {
        java.lang.reflect.Field instance = owner.getDeclaredField("sInstance");
        instance.setAccessible(true);
        instance.set(null, value);
    }

    private static final class RecordingTransport extends JukeboxJoinColdLaunchTest.FakeTransport {
        final List<String> sent = new ArrayList<>();

        @Override
        public boolean send(String text) {
            if (!up) {
                return false;
            }
            sent.add(text);
            return true;
        }

        int skipCount() throws Exception {
            int count = 0;
            for (String frame : sent) {
                if ("skip".equals(new JSONObject(frame).optString("t"))) {
                    count++;
                }
            }
            return count;
        }
    }
}
