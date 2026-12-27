package net.tfour.jukebox.room;

import android.content.Intent;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.view.KeyEvent;

import com.google.android.exoplayer2.ext.mediasession.MediaSessionConnector;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.PlaybackActivity;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.PlaybackFragment;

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
 * Skip-next key repeat filtering through the real {@link PlaybackActivity} and
 * {@link PlaybackFragment} {@link MediaSessionConnector}: repeats are dropped while a
 * jukebox room is active and left untouched outside a room (and in other flavors).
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
        setStatic(JukeboxRoom.class, "sInstance", room);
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
        PlaybackActivity activity = startHostingPlayback();

        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_DOWN, 0)));
        assertEquals(1, transport.skipCount());

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS + 100L;
        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_DOWN, 1)));
        nowMs += 50L;
        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_DOWN, 2)));
        activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_UP, 0));

        assertEquals("held R1 repeats must not send another skip frame", 1, transport.skipCount());

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS;
        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_DOWN, 0)));
        assertEquals("a fresh R1 press after key-up sends the next skip frame", 2, transport.skipCount());
    }

    @Test
    public void r1RepeatStillSkipsOutsideRoom() {
        int[] nextClicks = {0};
        PlaybackActivity activity = startPlaybackOutsideRoom(nextClicks);

        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_DOWN, 0)));
        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_DOWN, 1)));
        activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_UP, 0));

        assertEquals("outside a room, R1 repeats still reach skipToNext / onNextClicked", 2, nextClicks[0]);
    }

    @Test
    public void heldMediaNextThroughMediaSessionSendsOneSkipFrame() throws Exception {
        PlaybackActivity activity = startHostingPlayback();

        deliverMediaButton(activity, key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 0));
        assertEquals(1, transport.skipCount());

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS;
        deliverMediaButton(activity, key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 1));
        nowMs += 50L;
        deliverMediaButton(activity, key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 2));
        deliverMediaButton(activity, key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_UP, 0));

        assertEquals("held KEYCODE_MEDIA_NEXT repeats on MediaSession must not send another skip",
                1, transport.skipCount());

        nowMs += 600L;
        deliverMediaButton(activity, key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 0));
        assertEquals("a second deliberate press 600 ms later sends a second skip frame",
                2, transport.skipCount());
    }

    @Test
    public void mediaNextRepeatStillSkipsThroughMediaSessionOutsideRoom() throws Exception {
        int[] nextClicks = {0};
        PlaybackActivity activity = startPlaybackOutsideRoom(nextClicks);

        deliverMediaButton(activity, key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 0));
        deliverMediaButton(activity, key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 1));

        assertEquals("outside a room, MediaSession KEYCODE_MEDIA_NEXT repeats keep upstream behavior",
                2, nextClicks[0]);
    }

    private PlaybackActivity startPlaybackOutsideRoom(int[] nextClicks) {
        controller = Robolectric.buildActivity(PlaybackActivity.class).setup();
        JukeboxMode.setNextPressListener(() -> nextClicks[0]++);
        assertFalse(JukeboxMode.isRoomActive());
        return controller.get();
    }

    private PlaybackActivity startHostingPlayback() {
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
        return activity;
    }

    private static void deliverMediaButton(PlaybackActivity activity, KeyEvent event) throws Exception {
        PlaybackFragment fragment = (PlaybackFragment) activity.getPlaybackView();
        MediaSessionCompat session = (MediaSessionCompat) readField(PlaybackFragment.class, fragment, "mMediaSession");
        MediaSessionConnector connector = (MediaSessionConnector) readField(PlaybackFragment.class, fragment, "mMediaSessionConnector");
        connector.invalidateMediaSessionPlaybackState();
        MediaSession fwkSession = (MediaSession) session.getMediaSession();
        Object sessionImpl = readField(MediaSessionCompat.class, session, "mImpl");
        PlaybackStateCompat state = (PlaybackStateCompat) readField(sessionImpl.getClass(), sessionImpl, "mPlaybackState");
        MediaSessionCompat.Callback compatCallback = (MediaSessionCompat.Callback) readField(MediaSessionConnector.class, connector, "componentListener");
        MediaSession.Callback fwkCallback = (MediaSession.Callback) readField(MediaSessionCompat.Callback.class, compatCallback, "mCallbackFwk");
        Class<?> handlerClass = Class.forName("android.media.session.MediaSession$CallbackMessageHandler");
        java.lang.reflect.Constructor<?> handlerCtor = handlerClass.getDeclaredConstructor(
                MediaSession.class, Looper.class, MediaSession.Callback.class);
        handlerCtor.setAccessible(true);
        writeField(MediaSession.class, fwkSession, "mPlaybackState", state.getPlaybackState());
        writeField(MediaSession.Callback.class, fwkCallback, "mSession", fwkSession);
        writeField(MediaSession.Callback.class, fwkCallback, "mHandler",
                handlerCtor.newInstance(fwkSession, Looper.getMainLooper(), fwkCallback));
        Intent intent = new Intent(Intent.ACTION_MEDIA_BUTTON);
        intent.putExtra(Intent.EXTRA_KEY_EVENT, event);
        fwkCallback.onMediaButtonEvent(intent);
    }

    private static KeyEvent key(int keyCode, int action, int repeatCount) {
        return new KeyEvent(0L, 0L, action, keyCode, repeatCount);
    }

    private static void clearProcessSingletons() throws Exception {
        setStatic(PlaybackPresenter.class, "sInstance", null);
        setStatic(JukeboxRoom.class, "sInstance", null);
        JukeboxMode.setNextPressListener(null);
        JukeboxMode.setSongSet(false);
        JukeboxMode.setRoomActive(false);
        JukeboxForeground.resetForTests();
        JukeboxForeground.setTestOverride(null);
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null);
    }

    private static Object readField(Class<?> owner, Object target, String name) throws Exception {
        return findField(owner, name).get(target);
    }

    private static void writeField(Class<?> owner, Object target, String name, Object value) throws Exception {
        findField(owner, name).set(target, value);
    }

    private static java.lang.reflect.Field findField(Class<?> owner, String name) throws Exception {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    private static void setStatic(Class<?> owner, String name, Object value) throws Exception {
        writeField(owner, null, name, value);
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
