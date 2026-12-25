package net.tfour.jukebox.room;

import android.content.Context;
import android.os.Looper;
import android.os.Handler;
import android.os.HandlerThread;

import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowLog;

import static org.junit.Assert.*;

/**
 * A NEXT press on the TV's remote while the TV hosts its own room asks the server
 * to skip the song. The press runs the real chain — {@link PlaybackPresenter#onNextClicked()},
 * its controllers, the {@link JukeboxMode} hook, the real {@link JukeboxRoom} and
 * {@link JukeboxRoomClient} — and one {@code {"t":"skip","token":T}} frame leaves on
 * the socket the room said bridge-hello on (fake transport, no network).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class JukeboxRemoteSkipTest {
    static final String V1 = "dQw4w9WgXcQ";
    static final String V2 = "9bZkp7q19f0";
    static final String JOINED_ROOM = "joinedroomid1234567890";
    /** Joined from parts so no token-shaped literal is ever in the tree. */
    static final String TOKEN = "unit" + "-test" + "-bridge";

    JukeboxRoomClientTest.FakeTransport socket;
    JukeboxRoomClientTest.FakeHttp http;
    JukeboxRoom room;
    PlaybackPresenter presenter;
    private final List<HandlerThread> roomThreads = new ArrayList<>();

    @Before
    public void hostAnEmptyRoom() throws Exception {
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        JukeboxMode.setNextPressListener(null);
        JukeboxForeground.resetForTests();
        JukeboxForeground.setTestOverride(true);
        ShadowLog.clear();
        dropSingletons();
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null);

        socket = new JukeboxRoomClientTest.FakeTransport();
        http = new JukeboxRoomClientTest.FakeHttp();
        room = new JukeboxRoom(app(), this::buildClient, Runnable::run);
        setStatic(JukeboxRoom.class, "sInstance", room);

        presenter = PlaybackPresenter.instance(app());
        presenter.getController(JukeboxRoomController.class).onInit();

        room.start();
        socket.open();
        idleMainLooper();
    }

    @After
    public void stopTheRoom() throws Exception {
        JukeboxForeground.setTestOverride(null);
        JukeboxForeground.resetForTests();
        JukeboxMode.setNextPressListener(null);
        if (room != null) {
            room.stop();
        }
        for (HandlerThread thread : roomThreads) {
            thread.quitSafely();
        }
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        dropSingletons();
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null);
    }

    @Test
    public void nextOnTheHostingTvSendsOneSkipFramePerPress() throws Exception {
        play("s1", V1);

        pressNext();

        JSONObject skip = socket.only("skip");
        assertEquals("skip", skip.getString("t"));
        assertEquals("the type and the bridge token, nothing else", 2, skip.length());
        assertEquals("the token the socket said bridge-hello with",
                socket.only("bridge-hello").getString("token"), skip.getString("token"));

        pressNext();

        assertEquals("a second press is a second, single frame", 2, socket.count("skip"));
    }

    @Test
    public void nextWithoutARoomSongSendsNothing() throws Exception {
        assertTrue(room.isActive());
        assertFalse(JukeboxMode.isSongSet());

        pressNext();

        assertEquals(0, socket.count("skip"));
    }

    @Test
    public void nextAfterTheRoomStoppedSendsNothing() throws Exception {
        room.stop();

        pressNext();

        assertEquals(0, socket.count("skip"));
    }

    @Test
    public void nextInAJoinedRoomSendsNothingUntilBackInTheOwnRoom() throws Exception {
        play("s1", V1);
        joinByCode("TAUGHT");
        assertTrue(room.isJoinedRoom());
        play("s2", V2);

        pressNext();

        assertEquals("a joined room is hosted by another TV: " + socket.sent, 0, socket.count("skip"));

        http.stateResponse = "{\"room\":\"room1\",\"queue\":[]}";
        room.backToOwnRoom();
        socket.open();
        play("s3", V2);

        pressNext();

        socket.only("skip");
    }

    @Test
    public void nextWithTheSocketDownSendsNothingAndLogsIt() throws Exception {
        play("s1", V1);
        socket.drop();

        pressNext();

        assertEquals(0, socket.count("skip"));
        assertTrue(logged("skip not sent: socket down"));
    }

    @Test
    public void previousSendsNothing() throws Exception {
        play("s1", V1);

        assertTrue(presenter.onPreviousClicked());
        assertTokenNeverLogged();

        assertEquals(0, socket.count("skip"));
    }

    private JukeboxRoomClient buildClient(HandlerThread thread, JukeboxRoomClient.Listener listener) {
        roomThreads.add(thread);
        return new JukeboxRoomClient(JukeboxRoomClientTest.ORIGIN, socket, http,
                new JukeboxRoomClientTest.FakeScheduler(), new JukeboxRoomClientTest.MapStore(),
                listener, TOKEN);
    }

    private void pressNext() {
        assertTrue(presenter.onNextClicked());
        assertTokenNeverLogged();
    }

    /** A server "play" for {@code videoId}: the room opens it through the real presenter. */
    private void play(String songId, String videoId) {
        socket.msg(JukeboxRoomClientTest.play(songId, videoId));
        idleMainLooper();
        assertEquals(videoId, room.getCurrentVideoId());
    }

    private void joinByCode(String code) {
        http.stateResponse = "{\"room\":\"" + JOINED_ROOM + "\",\"queue\":[]}";
        room.joinByCode(code, new JukeboxRoom.JoinCallback() {
            @Override
            public void onJoined() {
            }

            @Override
            public void onJoinFailed(JukeboxRoomClient.JoinError error) {
                fail("join failed: " + error);
            }
        });
        socket.open();
        idleMainLooper();
    }

    private void assertTokenNeverLogged() {
        assertFalse("the bridge token must never be logged", logged(TOKEN));
    }

    private static boolean logged(String fragment) {
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            String text = item.msg != null ? item.msg : String.valueOf(item.throwable);
            if (text.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    private static void idleMainLooper() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static Context app() {
        return RuntimeEnvironment.getApplication();
    }

    /** Forgets the process-wide singletons a previous test left behind. */
    private static void dropSingletons() throws Exception {
        for (Class<?> owner : new Class<?>[]{PlaybackPresenter.class, JukeboxRoom.class}) {
            setStatic(owner, "sInstance", null);
        }
    }

    private static void setStatic(Class<?> owner, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
