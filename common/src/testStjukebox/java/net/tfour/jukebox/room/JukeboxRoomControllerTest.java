package net.tfour.jukebox.room;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.BasePlayerController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers.ErrorFixerController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers.VideoLoaderController;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;
import com.liskovsoft.smartyoutubetv2.common.app.views.ViewManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Exact-videoId enforcement of {@link JukeboxRoomController} against a real
 * {@link JukeboxRoom} driven by the fake transport/http/scheduler (no network):
 * a mismatched video is reopened as the room's exact id (bounded), a mismatch is
 * never allowed to keep playing once the cap is reached (it is paused), and an
 * idle player while a song is active reopens the song — triggered by a room
 * event or by the engine release itself — except after "ended", which must never
 * replay. Each song is opened exactly once: a "play" message's resume check
 * never duplicates the load it just started, and a "state" snapshot alone never
 * opens a video (its "play" does). A room song whose format info fails to load
 * gets at most two fresh reopens (finish the player, engine release, posted
 * resume check) and is reported ended on the third failure; the count survives
 * engine releases and resets on a successful load. The player view is a
 * recording dynamic proxy.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class JukeboxRoomControllerTest {
    static final String V1 = "dQw4w9WgXcQ", V2 = "9bZkp7q19f0";

    JukeboxRoomClientTest.FakeTransport t;
    JukeboxRoomClientTest.FakeHttp http;
    JukeboxRoomClientTest.FakeScheduler sch;
    JukeboxRoomClientTest.MapStore store;
    JukeboxRoom room;
    PlaybackPresenter presenter;
    JukeboxRoomController controller;
    List<String> playerCalls;
    final List<HandlerThread> threads = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        resetSingleton(PlaybackPresenter.class, "sInstance");
        resetSingleton(ViewManager.class, "sInstance");

        playerCalls = new ArrayList<>();
        PlaybackView player = (PlaybackView) Proxy.newProxyInstance(
                PlaybackView.class.getClassLoader(),
                new Class<?>[]{PlaybackView.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        playerCalls.add(args == null || args.length == 0 ? method.getName()
                                : method.getName() + ":" + java.util.Arrays.toString(args));
                        // onPlayEnd reports "ended" only once the playhead is within
                        // 2s of a known duration. These stand in for a real end so
                        // the existing end-of-song cases stay ends.
                        if ("getPositionMs".equals(method.getName())) return 179_000L;
                        if ("getDurationMs".equals(method.getName())) return 180_000L;
                        Class<?> type = method.getReturnType();
                        if (type == boolean.class) return false;
                        if (type == int.class) return 0;
                        if (type == long.class) return 0L;
                        if (type == float.class) return 0f;
                        return null;
                    }
                });

        presenter = PlaybackPresenter.instance(RuntimeEnvironment.getApplication());
        presenter.setView(player);

        t = new JukeboxRoomClientTest.FakeTransport();
        http = new JukeboxRoomClientTest.FakeHttp();
        sch = new JukeboxRoomClientTest.FakeScheduler();
        store = new JukeboxRoomClientTest.MapStore();
        room = new JukeboxRoom(RuntimeEnvironment.getApplication(), (thread, listener) -> {
            threads.add(thread);
            return new JukeboxRoomClient(JukeboxRoomClientTest.ORIGIN, t, http, sch, store, listener, "");
        }, Runnable::run);
        setSingleton(JukeboxRoom.class, "sInstance", room);

        controller = new JukeboxRoomController();
        controller.setMainController(presenter);

        room.start();
        t.open();
        // The client listener posts the "play" side effects to the (paused) main
        // looper; the current-song state is what the controller reads directly.
        t.msg(JukeboxRoomClientTest.play("s1", V1));
        assertEquals(V1, room.getCurrentVideoId());
        setPresenterVideo(null);
        playerCalls.clear();
    }

    @After
    public void tearDown() throws Exception {
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null);
        if (room != null) {
            room.stop();
        }
        for (HandlerThread thread : threads) {
            thread.quitSafely();
        }
        resetSingleton(JukeboxRoom.class, "sInstance");
        resetSingleton(PlaybackPresenter.class, "sInstance");
        resetSingleton(ViewManager.class, "sInstance");
    }

    private static void resetSingleton(Class<?> clazz, String fieldName) throws Exception {
        setSingleton(clazz, fieldName, null);
    }

    private static void setSingleton(Class<?> clazz, String fieldName, Object value) throws Exception {
        Field field = clazz.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(null, value);
    }

    private void setPresenterVideo(Video video) throws Exception {
        Field field = PlaybackPresenter.class.getDeclaredField("mVideo");
        field.setAccessible(true);
        field.set(presenter, new WeakReference<>(video));
    }

    @Test
    public void mismatchedVideoReopensExactRoomIdTwiceThenPausesAtCap() throws Exception {
        controller.onVideoLoaded(Video.from(V2)); // mismatch -> reopen attempt 1
        assertEquals(V1, presenter.getVideo().videoId);
        controller.onVideoLoaded(Video.from(V2)); // mismatch -> reopen attempt 2
        assertEquals(V1, presenter.getVideo().videoId);

        setPresenterVideo(Video.from(V2)); // a stale non-room video is "current"
        playerCalls.clear();
        controller.onVideoLoaded(Video.from(V2)); // cap reached: no reopen, must pause
        assertEquals("cap must not reopen the video", V2, presenter.getVideo().videoId);
        assertTrue("non-room playback must be paused: " + playerCalls,
                playerCalls.contains("setPlayWhenReady:[false]"));
    }

    @Test
    public void matchingLoadReportsPlayingAndClearsEndedGuard() throws Exception {
        setPresenterVideo(Video.from(V1));
        controller.onPlayEnd();
        assertEquals(1, t.count("ended"));
        assertEquals(0, t.count("playing"));

        controller.onVideoLoaded(Video.from(V1)); // the room video (re)loads
        assertEquals(1, t.count("playing"));       // reported to the room again
        assertTrue(playerCalls.contains("setPlayWhenReady:[true]"));
    }

    @Test
    public void idlePlayerWhileSongActiveReopensRoomSong() throws Exception {
        // Like production after a mid-song engine release: neither the player view
        // nor the presenter clears its video, so both still hold the released
        // song V1 itself — and V1 must still be reopened (not treated as "on its
        // way": only an in-flight openVideo, tracked via onNewVideo, is). The
        // pause-then-open marker proves the reopen actually ran.
        setPresenterVideo(Video.from(V1));
        playerCalls.clear();
        controller.onEngineReleased(); // player released mid-song (e.g. join screen)
        controller.onStateChanged("Hey"); // any room event triggers the resume check
        assertEquals("the exact room videoId must be reopened", V1, presenter.getVideo().videoId);
        assertTrue("the reopen must pause the player first: " + playerCalls,
                playerCalls.contains("setPlayWhenReady:[false]"));
    }

    @Test
    public void engineReleaseAloneSchedulesTheRoomSongResume() throws Exception {
        // Entering the join screen mid-song: its onStart() notifications run
        // BEFORE PlaybackActivity.onStop() dispatches onEngineReleased(), so no
        // room event follows the release. The release itself must schedule the
        // resume check.
        setPresenterVideo(Video.from(V1)); // the released view still holds V1
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null); // drop the setUp "play" posting
        controller.onEngineReleased();
        Shadows.shadowOf(Looper.getMainLooper()).idle(); // run the posted resume check
        assertEquals("engine release alone must reopen the room song", V1, presenter.getVideo().videoId);
        assertTrue("the reopen must pause the released player first: " + playerCalls,
                playerCalls.contains("setPlayWhenReady:[false]"));
    }

    @Test
    public void playForNextSongAfterEndedOpensItExactlyOnce() throws Exception {
        JukeboxRoomController wired = presenter.getController(JukeboxRoomController.class);
        assertNotNull("the presenter must have registered the jukebox controller", wired);
        wired.onInit(); // attach to the room like the real playback flow
        Shadows.shadowOf(Looper.getMainLooper()).idle(); // settle the setUp postings (room/status/play s1)

        setPresenterVideo(Video.from(V1)); // V1 was playing
        wired.onPlayEnd(); // V1 ended: "ended" sent, loaded and in-flight ids cleared
        List<String> opened = new ArrayList<>();
        registerOpenRecorder(opened);

        t.msg(JukeboxRoomClientTest.play("s2", V2)); // the next song's "play"
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(V2, presenter.getVideo().videoId); // the next song opened...
        assertEquals(java.util.Arrays.asList(V2), opened); // ...exactly once (no back-to-back duplicate load)
    }

    /**
     * 2505 (the 2504 gazebo failure): the song ends and the next song arrives as
     * a "state" snapshot — before its "play" (bridge order) or with no play at
     * all (a TV that is not a bridge). The snapshot opens it into the stopped
     * player at once, and the later "play" must not open it a second time.
     */
    @Test
    public void stateForNextSongAfterEndedOpensAtOnceAndItsPlayDoesNotDuplicate() throws Exception {
        JukeboxRoomController wired = presenter.getController(JukeboxRoomController.class);
        assertNotNull(wired);
        wired.onInit();
        Shadows.shadowOf(Looper.getMainLooper()).idle(); // settle the setUp postings

        setPresenterVideo(Video.from(V1));
        wired.onPlayEnd(); // s1/V1 ended
        List<String> opened = new ArrayList<>();
        registerOpenRecorder(opened);

        // The next song's "state" snapshot arrives before its "play".
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"popups\":true,\"nowPlaying\":{\"songId\":\"s2\",\"videoId\":\""
                + V2 + "\",\"title\":\"Hey\"},\"queue\":[],\"listeners\":1}");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("the ended song must not block the snapshot's live id", V2, room.getCurrentVideoId());
        assertTrue(room.isSongFromState());
        assertEquals("the snapshot must open into the stopped player", V2, presenter.getVideo().videoId);
        assertEquals(java.util.Arrays.asList(V2), opened);

        t.msg(JukeboxRoomClientTest.play("s2", V2)); // the song's own "play" message
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(V2, presenter.getVideo().videoId);
        assertEquals("exactly one open, whichever came first", java.util.Arrays.asList(V2), opened);
    }

    /**
     * Registers a listener that records every videoId the presenter dispatches via
     * onNewVideo — i.e. every openVideo call, which is exactly what duplicate-open
     * regressions inflate. The list's add() hook requires a BasePlayerController.
     */
    private void registerOpenRecorder(final List<String> opened) throws Exception {
        BasePlayerController recorder = new BasePlayerController() {
            @Override
            public void onNewVideo(Video item) {
                if (item != null) {
                    opened.add(item.videoId);
                }
            }
        };
        Field field = PlaybackPresenter.class.getDeclaredField("mEventListeners");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Object> listeners = (List<Object>) field.get(presenter);
        listeners.add(recorder);
    }

    @Test
    public void endedSongIsNeverReopenedByTheResumeCheck() throws Exception {
        setPresenterVideo(Video.from(V1));
        controller.onPlayEnd(); // "ended" sent for V1
        assertEquals(1, t.count("ended"));
        setPresenterVideo(null);
        controller.onStateChanged("Hey"); // resume check must not replay V1
        assertNull("an ended song must not be reopened", presenter.getVideo());
    }

    /**
     * Format-info failure for the room song: the first failure must finish the
     * player (fresh reopen - the Back key's recovery), not report the song
     * ended and not reload in the same engine.
     */
    @Test
    public void formatErrorOnRoomSongFinishesPlayerForFreshReopen() throws Exception {
        playerCalls.clear();
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertTrue("the player must be finished for a fresh reopen: " + playerCalls,
                playerCalls.contains("finishReally"));
        assertEquals("a single failure must not skip the song", 0, t.count("ended"));
    }

    /**
     * Two failed fresh reopens, then skip: the 1st and 2nd failures finish the
     * player, the 3rd reports the room song ended so the server advances the
     * queue instead of leaving the TV silent forever.
     */
    @Test
    public void formatErrorTwiceThenSkipsRoomSong() throws Exception {
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("two failures must not skip the song yet", 0, t.count("ended"));

        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("after two failed reopens the song must be reported ended",
                1, t.count("ended"));
        assertEquals("the player must be finished on every failure",
                3, countCalls("finishReally"));
    }

    /**
     * A format failure for a non-room video still gets a fresh reopen (which
     * loads the room song), but must never report the room song ended.
     */
    @Test
    public void formatErrorOnNonRoomVideoNeverReportsEnded() throws Exception {
        controller.onFormatInfoError(Video.from(V2),
                new IllegalStateException("fromNullable result is null"));
        controller.onFormatInfoError(Video.from(V2),
                new IllegalStateException("fromNullable result is null"));
        controller.onFormatInfoError(Video.from(V2),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("a non-room video must never skip the room song", 0, t.count("ended"));
        assertTrue("a non-room failure must still reopen the player: " + playerCalls,
                playerCalls.contains("finishReally"));
    }

    @Test
    public void formatErrorWithNoRoomSongIsIgnored() throws Exception {
        // Idle room (active, no song): JukeboxRoom.isRoomActive() is still true,
        // so the song-set flag is what must gate recovery.
        JukeboxMode.setSongSet(false);
        playerCalls.clear();
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("no room song: nothing must be finished", 0, countCalls("finishReally"));
        assertEquals("no room song: nothing must be reported", 0, t.count("ended"));
    }

    /**
     * A load that finished is a recovery: two failures, then a successful
     * load of the room song, must reset the counter, so the next two failures
     * reopen again instead of skipping.
     */
    @Test
    public void successfulLoadResetsFormatErrorCounter() throws Exception {
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        controller.onVideoLoaded(Video.from(V1)); // the room song loads: recovered

        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("the counter must have reset on the successful load",
                0, t.count("ended"));
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("only the third failure after the reset skips the song",
                1, t.count("ended"));
    }

    /**
     * The format-error counter lives on this process-lifetime controller, not
     * on the engine: the reopen between two failures releases the engine and
     * starts a new load, and neither may reset the count — or the song would
     * be reopened forever and never skipped. One failure, then the engine
     * release plus its fresh reopen (a new in-flight load), then a second
     * failure must still not skip; the same once more, and only the third
     * failure does.
     */
    @Test
    public void formatErrorCounterSurvivesEngineRelease() throws Exception {
        Shadows.shadowOf(Looper.getMainLooper()).idle(); // settle the setUp "play" posting (its openVideo)
        List<String> opened = new ArrayList<>();
        registerOpenRecorder(opened); // every openVideo from here on is a reopen

        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("a single failure must not skip the song", 0, t.count("ended"));

        // The fresh reopen: finishing the player releases the engine, whose
        // posted resume check opens the room song again (new activity/engine).
        controller.onEngineReleased();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("the release must reopen the room song exactly once",
                java.util.Arrays.asList(V1), opened);
        controller.onNewVideo(Video.from(V1)); // that reopen's load is in flight
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("the counter must survive the engine release and the in-flight load",
                0, t.count("ended"));

        controller.onEngineReleased();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("the second release must reopen the room song exactly once more",
                java.util.Arrays.asList(V1, V1), opened);
        controller.onNewVideo(Video.from(V1));
        controller.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("only the third failure - across engine generations - must skip the song",
                1, t.count("ended"));
        assertEquals("every failure must finish the player", 3, countCalls("finishReally"));
    }

    /**
     * The original silent loop: ErrorFixer's stock recovery for a format-info
     * failure reloads the same video in the same engine, which replays the
     * same deterministic failure forever (gazebo 2026-11-20, every ~3s until
     * Back). While a room song is set, ErrorFixer must stand down — never a
     * same-engine reloadVideo() — and the room controller's fresh reopen must
     * still run. Driven through the presenter's event bus, exactly like
     * VideoLoaderController's loadFormatInfo error path does. A trailing
     * control (no room song set) proves the recorder is live: the stock path
     * does reload.
     */
    @Test
    public void formatErrorWhileRoomSongSetDoesNotReloadInSameEngine() throws Exception {
        ErrorFixerController errorFixer = presenter.getController(ErrorFixerController.class);
        assertNotNull("the presenter must have the stock error fixer", errorFixer);
        // Every same-engine reload ErrorFixer asks the loader for. The real
        // reloadVideo() is a no-op unless getPlayer().isEngineInitialized()
        // (false for the proxy view) and otherwise only posts a delayed
        // onNewVideo(getVideo()) (then loadFormatInfo, i.e. network): the call
        // itself is unobservable there, so a recording subclass stands in for
        // it. Set by reflection because onInit() never runs in this harness
        // (the field is null) and would resolve the presenter's real loader,
        // not this one.
        final List<String> reloads = new ArrayList<>();
        VideoLoaderController loader = new VideoLoaderController() {
            @Override
            public void reloadVideo() {
                reloads.add("reloadVideo");
            }
        };
        loader.setMainController(presenter);
        Field loaderField = ErrorFixerController.class.getDeclaredField("mVideoLoaderController");
        loaderField.setAccessible(true);
        loaderField.set(errorFixer, loader);

        // Realism only: the engine was loading the room song (neither path
        // under test reads getVideo()).
        setPresenterVideo(Video.from(V1));
        assertTrue("precondition: a room song is set", JukeboxMode.isSongSet());
        playerCalls.clear();

        // The exact call VideoLoaderController.loadFormatInfo's error path makes.
        presenter.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));

        assertEquals("a same-engine reload must never be requested while a room song is set",
                0, reloads.size());
        assertTrue("the room controller must still finish the player for a fresh reopen: " + playerCalls,
                playerCalls.contains("finishReally"));
        assertEquals("a single failure must not skip the song", 0, t.count("ended"));

        // Control: the recorder is live — the same failure with no room song
        // set does go through the stock same-engine reload.
        JukeboxMode.setSongSet(false);
        presenter.onFormatInfoError(Video.from(V1),
                new IllegalStateException("fromNullable result is null"));
        assertEquals("without a room song the stock recovery must reload", 1, reloads.size());
    }

    private int countCalls(String name) {
        int count = 0;
        for (String call : playerCalls) {
            if (name.equals(call)) {
                count++;
            }
        }
        return count;
    }

    @Test
    public void onInitRegistersAsRoomListener() throws Exception {
        // onInit()/onViewResumed() must attach the controller to the room even when
        // the presenter was constructed before JukeboxRoom.start() ran.
        controller.onInit();
        Field field = JukeboxRoom.class.getDeclaredField("mListeners");
        field.setAccessible(true);
        java.util.concurrent.CopyOnWriteArrayList<?> listeners =
                (java.util.concurrent.CopyOnWriteArrayList<?>) field.get(room);
        assertTrue("controller must listen to the room", listeners.contains(controller));
    }
}
