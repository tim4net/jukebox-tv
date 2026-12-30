package net.tfour.jukebox.room;

import android.app.Application;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;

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

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link JukeboxRoom#start()} self-healing: a live room is reused, a dead client or
 * socket is rebuilt/reconnected (issue tim4net/jukebox-tv#2). Plus the host skip a
 * NEXT press on the TV's remote sends while the TV hosts its own room: the press runs
 * the real {@link PlaybackPresenter#onNextClicked()} chain into this room and its
 * client, and one {@code {"t":"skip","token":T}} frame leaves on the fake socket.
 * Uses the package-private client-factory/executor seams with fake
 * transport/http/scheduler so no network is involved and everything runs synchronously.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class JukeboxRoomTest {
    static final String ORIGIN = "https://jukebox.example";
    static final String JOINED_ROOM = "joinedroomid1234567890";
    /** Joined from parts so no token-shaped literal is ever in the tree. */
    static final String TOKEN = "unit" + "-test" + "-bridge";
    /** Android's default key repeat: first repeat after 400 ms, then one every ~50 ms. */
    static final long KEY_REPEAT_DELAY_MS = 400L;
    static final long KEY_REPEAT_PERIOD_MS = 50L;
    static final long FIRST_PRESS_AT_MS = 10_000L;

    JukeboxRoomClientTest.FakeTransport t;
    JukeboxRoomClientTest.FakeHttp http;
    JukeboxRoomClientTest.FakeScheduler sch;
    JukeboxRoomClientTest.MapStore store;
    JukeboxRoom room;
    JukeboxRoomClient client;
    /** The client's monotonic clock while a test presses NEXT. */
    long nowMs = FIRST_PRESS_AT_MS;
    /** Bridge token the next client is built with; the host-skip tests set theirs. */
    String token = "";
    final List<HandlerThread> threads = new ArrayList<>();
    int clientsBuilt;

    @Before
    public void setUp() {
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        t = new JukeboxRoomClientTest.FakeTransport();
        http = new JukeboxRoomClientTest.FakeHttp();
        sch = new JukeboxRoomClientTest.FakeScheduler();
        store = new JukeboxRoomClientTest.MapStore();
        clientsBuilt = 0;
        Application app = RuntimeEnvironment.getApplication();
        room = new JukeboxRoom(app, (thread, listener) -> {
            threads.add(thread);
            clientsBuilt++;
            client = new JukeboxRoomClient(ORIGIN, t, http, sch, store, listener, token);
            return client;
        }, Runnable::run);
    }

    @After
    public void tearDown() throws Exception {
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        if (room != null) {
            room.stop();
        }
        for (HandlerThread thread : threads) {
            thread.quitSafely();
        }
        JukeboxMode.setNextPressListener(null);
        JukeboxForeground.resetForTests();
        JukeboxForeground.setTestOverride(null);
        setStatic(JukeboxRoom.class, "sInstance", null);
        setStatic(PlaybackPresenter.class, "sInstance", null);
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null);
    }

    @Test
    public void startTwiceWithLiveConnectionReusesIt() {
        room.start();
        assertEquals(1, clientsBuilt);
        assertEquals(1, http.posts.size());
        t.open();
        assertTrue(room.isActive());

        room.start(); // re-entry: keep the live socket and client
        assertEquals(1, clientsBuilt); // no rebuild
        assertEquals(1, t.urls.size()); // no reconnect
        assertEquals(1, http.posts.size()); // no new room created
        assertTrue(JukeboxMode.isRoomActive());
    }

    @Test
    public void startAfterSocketDiedReconnectsImmediately() {
        room.start();
        t.open();
        t.drop(); // socket dead
        assertEquals(1, t.urls.size());

        room.start(); // re-entry heals: same client, immediate reconnect
        assertEquals(1, clientsBuilt);
        assertEquals(2, t.urls.size());
    }

    @Test
    public void startAfterStopRebuildsClientAndReconnects() {
        room.start();
        t.open();
        assertEquals(1, clientsBuilt);

        room.stop();
        assertFalse(room.isActive());
        assertFalse(JukeboxMode.isRoomActive());
        room.start(); // dead client: rebuild it and connect again
        assertEquals(2, clientsBuilt);
        assertEquals(2, t.urls.size());
        assertTrue(room.isActive());
        assertTrue(JukeboxMode.isRoomActive());
    }

    @Test
    public void flagMirrorsCurrentSongAcrossStart() {
        assertFalse(JukeboxMode.isSongSet());
        room.start();
        t.open();
        t.msg(JukeboxRoomClientTest.play("s1", "dQw4w9WgXcQ"));
        assertEquals("dQw4w9WgXcQ", room.getCurrentVideoId());
        room.start(); // re-entry must not clear the current song
        assertEquals("dQw4w9WgXcQ", room.getCurrentVideoId());
    }

    @Test
    public void songFromStateFlagMirrorsClient() {
        room.start();
        t.open();
        assertFalse(room.isSongFromState());
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"nowPlaying\":{\"songId\":\"s1\",\"videoId\":\"dQw4w9WgXcQ\",\"title\":\"Hey\"},\"queue\":[],\"listeners\":1}");
        assertTrue(room.isSongFromState()); // snapshot id adopted, play still awaited
        t.msg(JukeboxRoomClientTest.play("s1", "dQw4w9WgXcQ"));
        assertFalse(room.isSongFromState()); // the play went through
    }

    @Test
    public void backToBackStartWithAsyncExecutorReusesClientAndSingleStart() {
        // Async executor: posted work runs only when flushed, like the real
        // HandlerThread (onCreate/onStart race their client::start posts).
        final List<Runnable> queued = new ArrayList<>();
        final int[] built = {0};
        JukeboxRoom asyncRoom = new JukeboxRoom(RuntimeEnvironment.getApplication(),
                (thread, listener) -> {
                    threads.add(thread);
                    built[0]++;
                    return new JukeboxRoomClient(ORIGIN, t, http, sch, store, listener, "");
                },
                queued::add);

        asyncRoom.start(); // cold start: client built, start queued (not yet run)
        asyncRoom.start(); // re-entry before the queued start ran
        assertEquals(1, built[0]); // must NOT tear down and rebuild the client
        assertEquals(1, queued.size()); // and must NOT post a duplicate start

        runAll(queued); // the room thread finally runs client.start()
        assertEquals(1, http.posts.size()); // exactly one room was created
        assertEquals(1, t.urls.size()); // exactly one socket attempt (handshake in flight)

        asyncRoom.start(); // re-entry while the handshake is still in flight
        runAll(queued);
        assertEquals(1, t.urls.size()); // the in-flight handshake was not cancelled

        t.open();
        assertTrue(asyncRoom.isActive());
        assertTrue(JukeboxMode.isRoomActive());
        asyncRoom.stop();
    }

    @Test
    public void joinByCodeSwitchesRoomAndCallsBack() {
        room.start();
        t.open();
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        final List<String> joined = new ArrayList<>();
        final List<JukeboxRoomClient.JoinError> failed = new ArrayList<>();
        room.joinByCode("taught", new JukeboxRoom.JoinCallback() {
            @Override
            public void onJoined() {
                joined.add("yes");
            }

            @Override
            public void onJoinFailed(JukeboxRoomClient.JoinError error) {
                failed.add(error);
            }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle(); // the callback posts to the main handler
        assertEquals(Arrays.asList("yes"), joined);
        assertTrue(failed.isEmpty());
        assertEquals("joinedroomid1234567890", store.get("room"));
        assertEquals("TAUGHT", store.get("code"));
        assertEquals("room1", store.get("own_room"));
        assertTrue(room.isJoinedRoom());
        assertEquals("joinedroomid1234567890", room.getRoom());
    }

    @Test
    public void joinByCodeUnknownCodeCallsBackWithNotFound() {
        room.start();
        t.open();
        http.joinFails404 = true;
        final List<JukeboxRoomClient.JoinError> failed = new ArrayList<>();
        room.joinByCode("TAUGHT", new JukeboxRoom.JoinCallback() {
            @Override
            public void onJoined() {
                fail("unknown code must fail");
            }

            @Override
            public void onJoinFailed(JukeboxRoomClient.JoinError error) {
                failed.add(error);
            }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(Arrays.asList(JukeboxRoomClient.JoinError.NOT_FOUND), failed);
        assertEquals("room1", store.get("room"));
        assertFalse(room.isJoinedRoom());
    }

    @Test
    public void backToOwnRoomSwitchesBack() {
        room.start();
        t.open();
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        room.joinByCode("TAUGHT", new JukeboxRoom.JoinCallback() {
            @Override
            public void onJoined() {
            }

            @Override
            public void onJoinFailed(JukeboxRoomClient.JoinError error) {
                fail("join must succeed: " + error);
            }
        });
        assertTrue(room.isJoinedRoom());
        http.stateResponse = "{\"room\":\"room1\",\"queue\":[]}";
        room.backToOwnRoom();
        assertEquals("room1", store.get("room"));
        assertFalse(room.isJoinedRoom());
    }

    @Test
    public void nextOnTheHostingTvSendsOneSkipFramePerPress() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);

        pressNext(presenter);

        assertTrue("a sent skip is logged (never with the token)", logged("skip sent"));
        JSONObject skip = t.only("skip");
        assertEquals("skip", skip.getString("t"));
        assertEquals("the type and the bridge token, nothing else", 2, skip.length());
        assertEquals("the token the socket said bridge-hello with",
                t.only("bridge-hello").getString("token"), skip.getString("token"));

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS;
        pressNext(presenter);

        assertEquals("a second press is a second, single frame", 2, t.count("skip"));
    }

    @Test
    public void heldNextKeySendsOneSkipFrameHoweverLongItIsHeld() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        pressNext(presenter);

        for (long heldMs = KEY_REPEAT_DELAY_MS; heldMs <= 8_000L; heldMs += KEY_REPEAT_PERIOD_MS) {
            nowMs = FIRST_PRESS_AT_MS + heldMs;
            pressNext(presenter);
        }

        assertEquals("8 s of key repeats are still one press: " + t.count("skip") + " frames",
                1, t.count("skip"));
        assertTrue(logged("skip not sent: key repeat"));

        nowMs = FIRST_PRESS_AT_MS + 8_000L + JukeboxRoomClient.SKIP_PRESS_WINDOW_MS;
        pressNext(presenter);
        nowMs += 450L;
        pressNext(presenter);
        assertEquals("a repeat within the ~400-500 ms initial key-repeat delay sends no second frame",
                2, t.count("skip"));
    }

    @Test
    public void twoNextPresses600MsApartSendTwoFrames() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);

        pressNext(presenter);
        nowMs += 600L;
        pressNext(presenter);

        assertEquals("two deliberate presses 600 ms apart send two skip frames", 2, t.count("skip"));
    }

    @Test
    public void nextPressedAgainAfterTheWindowSendsASecondFrame() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        pressNext(presenter);

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS - 1;
        pressNext(presenter);
        assertEquals("1 ms before the window ends this is still the same press", 1, t.count("skip"));

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS - 1;
        pressNext(presenter);
        assertEquals("the swallowed press re-armed the window", 1, t.count("skip"));

        nowMs += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS + 1;
        pressNext(presenter);
        assertEquals("a whole window after the last press: a new press", 2, t.count("skip"));
    }

    @Test
    public void nextOnALiveRoomSongBehindTheLiveEdgeSkipsInsteadOfSeeking() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        List<String> playerCalls = new ArrayList<>();
        presenter.setView(liveEdgePlayer(playerCalls));
        Video liveSong = Video.from(JukeboxRoomClientTest.V1);
        liveSong.isLive = true;
        currentVideoIs(presenter, liveSong);
        playerCalls.clear();

        pressNext(presenter);

        assertTrue("a live room song is never seeked to the live edge: " + playerCalls,
                playerCalls.isEmpty());
        t.only("skip");
    }

    @Test
    public void hostSkipWithoutAClientIsHarmless() throws Exception {
        ShadowLog.clear();
        room.hostSkip();

        assertEquals(0, t.count("skip"));
        assertTrue(logged("skip not sent: room inactive"));

        ShadowLog.clear();
        setField(room, "mActive", true);
        room.hostSkip();

        assertEquals(0, t.count("skip"));
        assertTrue(logged("skip not sent: room inactive"));
    }

    @Test
    public void hostSkipOnInactiveRoomWithLiveClientSendsNothing() throws Exception {
        hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        setField(room, "mActive", false);
        ShadowLog.clear();

        room.hostSkip();

        assertEquals(0, t.count("skip"));
        assertTrue(logged("skip not sent: room inactive"));
    }

    @Test
    public void nextWithoutARoomSongSendsNothing() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        assertTrue(room.isActive());
        assertFalse(JukeboxMode.isSongSet());

        pressNext(presenter);

        assertEquals(0, t.count("skip"));
        assertTrue(logged("skip not sent: no room song"));
    }

    @Test
    public void nextAfterTheRoomStoppedSendsNothing() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        room.stop();
        ShadowLog.clear();

        presenter.onNextClicked();

        assertEquals(0, t.count("skip"));
        assertFalse("a stopped room is no longer asked to skip", logged("skip not sent"));
    }

    @Test
    public void nextInAJoinedRoomSendsNothingUntilBackInTheOwnRoom() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        joinByCode("TAUGHT");
        assertTrue(room.isJoinedRoom());
        play("s2", JukeboxRoomClientTest.V2);

        pressNext(presenter);

        assertEquals("a joined room is hosted by another TV: " + t.sent, 0, t.count("skip"));
        assertTrue(logged("skip not sent: joined room"));

        http.stateResponse = "{\"room\":\"room1\",\"queue\":[]}";
        room.backToOwnRoom();
        t.open();
        play("s3", JukeboxRoomClientTest.V2);

        pressNext(presenter);

        t.only("skip");
    }

    @Test
    public void nextWithTheSocketDownSendsNothingAndLogsIt() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        t.drop();
        t.up = true; // the fake would take a frame: the client must not even try its dead socket

        pressNext(presenter);

        assertEquals(0, t.count("skip"));
        assertTrue(logged("skip not sent: socket down"));
    }

    @Test
    public void nextWhenTheSocketRefusesTheFrameLogsIt() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);
        t.up = false; // the client still believes the socket is live

        pressNext(presenter);

        assertEquals(0, t.count("skip"));
        assertTrue(logged("skip not sent: socket down"));
    }

    @Test
    public void previousSendsNothing() throws Exception {
        PlaybackPresenter presenter = hostingTv();
        play("s1", JukeboxRoomClientTest.V1);

        assertTrue(presenter.onPreviousClicked());
        assertFalse("the bridge token must never be logged", logged(TOKEN));

        assertEquals(0, t.count("skip"));
    }

    /**
     * Makes this room the process-wide one in front of the real playback chain,
     * the way the join screen leaves it: the room controller listens, the socket
     * is open, the app is in the foreground.
     */
    private PlaybackPresenter hostingTv() throws Exception {
        token = TOKEN;
        ShadowLog.clear();
        setStatic(JukeboxRoom.class, "sInstance", room);
        setStatic(PlaybackPresenter.class, "sInstance", null);
        JukeboxForeground.setTestOverride(true);
        PlaybackPresenter presenter = PlaybackPresenter.instance(RuntimeEnvironment.getApplication());
        presenter.getController(JukeboxRoomController.class).onInit();
        room.start();
        t.open();
        client.setClockForTests(() -> nowMs);
        idleMainLooper();
        return presenter;
    }

    private void pressNext(PlaybackPresenter presenter) {
        assertTrue(presenter.onNextClicked());
        assertFalse("the bridge token must never be logged", logged(TOKEN));
    }

    /** A server "play" for {@code videoId}: the room opens it through the real presenter. */
    private void play(String songId, String videoId) {
        t.msg(JukeboxRoomClientTest.play(songId, videoId));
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
        t.open();
        idleMainLooper();
    }

    /** A player 60 s behind the live edge of its live song; records every other call. */
    private static PlaybackView liveEdgePlayer(List<String> calls) {
        return (PlaybackView) Proxy.newProxyInstance(PlaybackView.class.getClassLoader(),
                new Class<?>[]{PlaybackView.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getDurationMs".equals(name)) {
                        return 120_000L;
                    }
                    if ("getPositionMs".equals(name)) {
                        return 60_000L;
                    }
                    Class<?> type = method.getReturnType();
                    if (type == int.class) {
                        return 0;
                    }
                    if (type == boolean.class) {
                        return false;
                    }
                    if (type == float.class) {
                        return 1f;
                    }
                    calls.add(name);
                    return null;
                });
    }

    private static void currentVideoIs(PlaybackPresenter presenter, Video video) throws Exception {
        Field videoField = PlaybackPresenter.class.getDeclaredField("mVideo");
        videoField.setAccessible(true);
        videoField.set(presenter, new WeakReference<>(video));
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

    private static Application app() {
        return RuntimeEnvironment.getApplication();
    }

    private static void setStatic(Class<?> owner, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void runAll(List<Runnable> queue) {
        List<Runnable> copy = new ArrayList<>(queue);
        queue.clear();
        for (Runnable r : copy) {
            r.run();
        }
    }
}
