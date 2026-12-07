package net.tfour.jukebox.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.BasePlayerController;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;
import com.liskovsoft.smartyoutubetv2.common.app.views.ViewManager;
import net.tfour.jukebox.JukeboxApp;
import net.tfour.jukebox.update.JukeboxUpdate;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.lang.reflect.Field;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Build 2504 froze on the gazebo (Nina, 2026-11-28 8:35:22 PM CT): one song
 * played, then the player stopped — media session state=1 (STOPPED), position
 * frozen at 267005 ms, speed 0, black video — and never recovered while the
 * room kept advancing. The logcat shows the "state" snapshots for the next
 * songs arriving and NOT ONE reopen line: the #46 format-error path never ran
 * because nothing errored. The song simply ended (267005 ms is the end of a
 * 4:27 video) and the client's 2466 rule ("a song id that came from a state
 * snapshot is never opened before its own play") deferred every following
 * snapshot — and a non-bridge TV (the gazebo: empty bridge token) never
 * receives a "play" at all (the server sends "play" to bridges only).
 *
 * <p>What this pins down:
 * <ul>
 * <li>STOPPED then nowPlaying change: a real end, then the server's next
 * "state" snapshot (no "play") loads the new song into the stopped player —
 * exactly once, and its late "play" does not open it twice;</li>
 * <li>STOPPED with no error: the player stops with no event whatsoever (no
 * onPlayEnd, no format error, nothing reported) while a room song is set —
 * the watchdog reopens the room song within one tick and reports nothing;</li>
 * <li>a frozen playhead (player claims to play, position never moves for
 * 10 s) is reopened too; an advancing playhead is left alone;</li>
 * <li>the host's pause is never fought;</li>
 * <li>watchdog reopens are bounded: two per room song, then a single
 * "budget exhausted" line and silence;</li>
 * <li>a lagging snapshot naming the previous song (skipped past, never
 * ended) does not cut the song already playing, while a snapshot for a
 * newer song still opens at once (Bob's post-merge review of #62).</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class JukeboxStoppedPlayerRecoveryTest {
    static final String V1 = "dQw4w9WgXcQ", V2 = "9bZkp7q19f0";
    /** Where V1 plays when the tests start. */
    static final long V1_POS_MS = 42_000L;
    /** Nina's frozen playhead / the end of a 4:27 video. */
    static final long END_POS_MS = 267_005L;
    static final long V1_DURATION_MS = 267_500L;

    /** Watchdog period (JukeboxRoomController.WATCHDOG_PERIOD_MS). */
    static final long TICK_MS = 5_000L;

    JukeboxRoomClientTest.FakeTransport t;
    JukeboxRoomClientTest.FakeHttp http;
    JukeboxRoomClientTest.FakeScheduler sch;
    JukeboxRoomClientTest.MapStore store;
    JukeboxRoom room;
    PlaybackPresenter presenter;
    JukeboxRoomController wired;
    ViewManager viewManager;
    /** Strong reference: the presenter holds its view only weakly. */
    PlaybackView playerProxy;
    /** Every openVideo the presenter dispatches (exactly-once guard). */
    final List<String> opened = new ArrayList<>();
    /**
     * Strong reference to the last opened video: the presenter keeps only a
     * WeakReference, and with the format loader off the event bus (see setUp)
     * nothing else would hold the Video — it would be collected mid-test and
     * every "is this the room song" check would see a null video id.
     */
    Video openedVideo;
    /** Stateful proxy player. */
    final boolean[] engineInit = {true};
    final boolean[] playWhenReady = {false};
    /** ExoPlayer's isPlaying(): READY and playWhenReady — false once STOPPED/ENDED. */
    final boolean[] playing = {false};
    final boolean[] buffering = {false};
    final long[] positionMs = {V1_POS_MS};
    final long[] durationMs = {V1_DURATION_MS};
    /** When true, getPositionMs() advances with the clock like real playback. */
    final boolean[] advanceWithClock = {false};
    final long[] clockBase = {0L};
    final List<HandlerThread> threads = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        JukeboxForeground.resetForTests();
        JukeboxForeground.setTestOverride(true); // foreground, like every other room harness
        ShadowLog.clear();
        resetSingleton(PlaybackPresenter.class, "sInstance");
        resetSingleton(ViewManager.class, "sInstance");

        PlaybackView player = (PlaybackView) Proxy.newProxyInstance(
                PlaybackView.class.getClassLoader(),
                new Class<?>[]{PlaybackView.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("isEngineInitialized".equals(name)) {
                            return engineInit[0];
                        }
                        if ("getPlayWhenReady".equals(name)) {
                            return playWhenReady[0];
                        }
                        if ("setPlayWhenReady".equals(name) && args != null && args.length == 1) {
                            playWhenReady[0] = (Boolean) args[0];
                        }
                        if ("isPlaying".equals(name)) {
                            return playing[0];
                        }
                        if ("isBuffering".equals(name)) {
                            return buffering[0];
                        }
                        if ("getPositionMs".equals(name)) {
                            if (advanceWithClock[0]) {
                                return positionMs[0] + (SystemClock.elapsedRealtime() - clockBase[0]);
                            }
                            return positionMs[0];
                        }
                        if ("getDurationMs".equals(name)) {
                            return durationMs[0];
                        }
                        Class<?> type = method.getReturnType();
                        if (type == boolean.class) return false;
                        if (type == int.class) return 0;
                        if (type == long.class) return 0L;
                        if (type == float.class) return 0f;
                        return null;
                    }
                });
        presenter = PlaybackPresenter.instance(app());
        playerProxy = player;
        presenter.setView(player);
        setPresenterVideo(null);
        opened.clear();
        openedVideo = null;
        BasePlayerController recorder = new BasePlayerController() {
            @Override
            public void onNewVideo(Video item) {
                if (item != null) {
                    openedVideo = item;
                    opened.add(item.videoId);
                }
            }
        };
        Field listenersField = PlaybackPresenter.class.getDeclaredField("mEventListeners");
        listenersField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Object> listeners = (List<Object>) listenersField.get(presenter);
        // Keep ONLY the controller under test (plus the recorder below) on the
        // presenter's event bus. With a live engine (isEngineInitialized=true,
        // which the controller's "loaded in a live player" logic needs) the
        // stock VideoLoaderController fetches real YouTube format info for
        // every open on Rx's bounded IO pool; once that pool saturates, its
        // CallerRunsPolicy runs the fetch on the Robolectric main thread,
        // which blocks on the format lock held by a stuck fetch — and the
        // whole suite hangs (Tim's review of #57; reproduced with a thread
        // dump). The format loader is not what these tests exercise.
        listeners.removeIf(listener -> !(listener instanceof JukeboxRoomController));
        listeners.add(recorder);

        t = new JukeboxRoomClientTest.FakeTransport();
        http = new JukeboxRoomClientTest.FakeHttp();
        sch = new JukeboxRoomClientTest.FakeScheduler();
        store = new JukeboxRoomClientTest.MapStore();
        room = new JukeboxRoom(app(), (thread, listener) -> {
            threads.add(thread);
            return new JukeboxRoomClient(JukeboxRoomClientTest.ORIGIN, t, http, sch, store, listener, "");
        }, Runnable::run);
        setSingleton(JukeboxRoom.class, "sInstance", room);

        // Production wiring: lifecycle tracker + caller-aware launch gate. The
        // update checker gets a no-network driver: the real one fetches
        // latest.json on the first activity start, which has no place in a
        // unit test (and is one more way for the suite to stall).
        JukeboxUpdate.overrideForTests(new JukeboxUpdate(app()) {
            @Override
            protected void startCheck() {
                // no manifest fetch from a unit test
            }
        });
        JukeboxApp.init(app());
        viewManager = ViewManager.instance(app());
        viewManager.register(PlaybackView.class, Activity.class);
        viewManager.setRoot(Activity.class);

        wired = presenter.getController(JukeboxRoomController.class);
        assertTrue("the controller must be reflectively registered", wired != null);
        wired.onInit(); // attach to the room like the real playback flow

        room.start();
        t.open();
        // The room song plays (play message -> foreground open -> loaded, live, audible).
        t.msg(JukeboxRoomClientTest.play("s1", V1));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(V1, room.getCurrentVideoId());
        assertFalse(room.isSongFromState());
        playing[0] = true; // ExoPlayer is READY with playWhenReady as soon as the load lands: audible
        wired.onVideoLoaded(Video.from(V1)); // loaded
        assertTrue(playWhenReady[0]);
        // Drain the legitimate setUp opens so every test asserts only what IT opens.
        while (Shadows.shadowOf(app()).getNextStartedActivity() != null) { }
        opened.clear();
    }

    @After
    public void tearDown() throws Exception {
        // Airtight: stop the heartbeat and the watchdog loop, then drop every
        // pending main-looper callback (resume checks, join-screen retries), so
        // nothing scheduled by this test survives into the next one.
        if (wired != null) {
            wired.onEngineReleased();
        }
        new Handler(Looper.getMainLooper()).removeCallbacksAndMessages(null);
        JukeboxMode.setRoomActive(false);
        JukeboxMode.setSongSet(false);
        if (room != null) {
            room.stop();
        }
        for (HandlerThread thread : threads) {
            thread.quitSafely();
        }
        JukeboxForeground.resetForTests();
        JukeboxForeground.setTestOverride(null);
        JukeboxUpdate.resetForTests();
        resetSingleton(JukeboxRoom.class, "sInstance");
        resetSingleton(PlaybackPresenter.class, "sInstance");
        resetSingleton(ViewManager.class, "sInstance");
    }

    // ---- (b) STOPPED, then the room's nowPlaying changes: the new song loads ----

    /**
     * Nina's exact sequence: the song ends (media session STOPPED, playhead at
     * the end), "ended" goes out, the server advances and the next song arrives
     * as a "state" snapshot only (non-bridge TV). The stopped player must load
     * it — not wait for a "play" that never comes.
     */
    @Test
    public void stoppedThenNowPlayingChangeLoadsTheNewSongOnce() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        songEnds();
        assertEquals("the real end must be reported", 1, t.count("ended"));
        assertTrue("the end itself opens nothing", opened.isEmpty());

        // The server advances: a state snapshot for s2 — no "play" follows on
        // a TV that is not a bridge.
        t.msg(JukeboxRoomClientTest.state("s2", V2));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("the new room song must load into the STOPPED player", Arrays.asList(V2), opened);
        assertEquals(V2, presenter.getVideo().videoId);
        assertTrue("the exact-videoId open must be logged",
                logged("JukeboxPopup", "opening exact room videoId " + V2));
        assertTrue("the decision must say the player was stopped",
                logged("JukeboxPopup", "player stopped/ended/released"));
        assertFalse("no snapshot-wait line may keep the room silent",
                logged("JukeboxPopup", "waiting for its own play"));

        // A late "play" for that same song (bridge order: state, then play)
        // must not open it a second time, and the settled load stays single.
        t.msg(JukeboxRoomClientTest.play("s2", V2));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        wired.onVideoLoaded(Video.from(V2));
        playing[0] = true;
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("exactly one open", Arrays.asList(V2), opened);
        assertEquals("nothing else may be reported ended", 1, t.count("ended"));

        // And the watchdog stays quiet while the new song really plays.
        advanceWithClock[0] = true;
        clockBase[0] = SystemClock.elapsedRealtime();
        runFor(30_000L);
        assertEquals("a playing song is never reopened", Arrays.asList(V2), opened);

        join.pause().stop().destroy();
    }

    @Test
    public void skipSnapshotWhilePlayingOpensTheNewRoomSongAtOnce() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"nowPlaying\":null,\"queue\":[],\"listeners\":1}");
        t.msg(JukeboxRoomClientTest.state("s1", V1));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(V1, room.getCurrentVideoId());
        assertTrue(room.isSongFromState());
        assertTrue("re-sourcing the playing song opens nothing", opened.isEmpty());
        assertTrue("V1 is still the audible song", playing[0]);

        t.msg(JukeboxRoomClientTest.state("s2", V2));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(V2, room.getCurrentVideoId());
        assertTrue(room.isSongFromState());

        assertEquals("a host skip must switch the TV to the new room song at once",
                Arrays.asList(V2), opened);
        assertEquals(V2, presenter.getVideo().videoId);
        assertFalse("the old song is paused for the new load", playWhenReady[0]);
        assertTrue("the exact-videoId open must be logged",
                logged("JukeboxPopup", "opening exact room videoId " + V2));
        assertTrue("the decision must be logged",
                logged("JukeboxPopup", "while the previous song was playing, opening snapshot-sourced room song " + V2));
        assertFalse("the previous song was playing, not stopped",
                logged("JukeboxPopup", "player stopped/ended/released"));
        assertFalse("no snapshot-wait line may keep the TV on the old song",
                logged("JukeboxPopup", "waiting for its own play"));

        playing[0] = false;
        wired.onPlayEnd();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("the old song's late stop is never reported as an end", 0, t.count("ended"));
        assertEquals("the old song's late stop must not reopen anything", Arrays.asList(V2), opened);

        t.msg(JukeboxRoomClientTest.state("s2", V2));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("a repeat snapshot while the load is in flight must not open it again",
                Arrays.asList(V2), opened);

        t.msg(JukeboxRoomClientTest.play("s2", V2));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("a late play must not open the song twice", Arrays.asList(V2), opened);
        assertEquals(V2, presenter.getVideo().videoId);

        wired.onVideoLoaded(Video.from(V2));
        playing[0] = true;
        advanceWithClock[0] = true;
        clockBase[0] = SystemClock.elapsedRealtime();
        runFor(30_000L);
        assertEquals("the new song plays: nothing else opens", Arrays.asList(V2), opened);
        assertEquals("nothing is reported ended", 0, t.count("ended"));
        assertFalse("no snapshot-wait line was logged at any point",
                logged("JukeboxPopup", "waiting for its own play"));

        join.pause().stop().destroy();
    }

    /**
     * Bob's post-merge review of #62 (2507): dropping the audible deferral
     * removed the only mid-play brake on a stale snapshot. A late "state"
     * naming the PREVIOUS song — skipped past, never ended, so the client's
     * ended-song guard does not cover it — must not reopen that song and cut
     * the one already playing. The protocol carries no sequence number; the
     * snapshot's startedAt is older than the playing song's. A snapshot for a
     * NEWER song still cuts at once: that is the skip, unchanged.
     */
    @Test
    public void laggingSnapshotOfThePreviousSongDoesNotCutTheCurrentSong() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        long base = System.currentTimeMillis();
        long s1StartedAt = base - 180_000L;
        long s2StartedAt = base - 30_000L;

        // Non-bridge TV: s1 is re-sourced from a snapshot (as in the skip test),
        // then the host skips to s2. The skip snapshot opens V2 at once.
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"nowPlaying\":null,\"queue\":[],\"listeners\":1}");
        t.msg(stateAt("s1", V1, s1StartedAt, base));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(V1, room.getCurrentVideoId());
        assertTrue(room.isSongFromState());
        assertTrue("re-sourcing the playing song opens nothing", opened.isEmpty());

        t.msg(stateAt("s2", V2, s2StartedAt, base + 1_000L));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("a host skip must switch the TV to the new room song at once",
                Arrays.asList(V2), opened);

        // V2's load settles and it really plays.
        wired.onVideoLoaded(Video.from(V2));
        playing[0] = true;
        positionMs[0] = 5_000L;
        advanceWithClock[0] = true;
        clockBase[0] = SystemClock.elapsedRealtime();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(V2, presenter.getVideo().videoId);

        // The lagging snapshot: generated while s1 was still current (its own
        // server clock predates s2), delivered late. s1 never ended — it was
        // skipped past — so nothing else rejects this snapshot.
        t.msg(stateAt("s1", V1, s1StartedAt, s1StartedAt + 10_000L));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("a lagging snapshot of the previous song must not cut the current song",
                Arrays.asList(V2), opened);
        assertEquals("V2 keeps playing", V2, presenter.getVideo().videoId);
        assertTrue("V2 is still audible", playing[0]);
        assertTrue("the lagging snapshot must be logged as ignored",
                logged("JukeboxPopup", "lagging snapshot"));
        assertEquals("nothing is reported ended", 0, t.count("ended"));

        // The room's genuine next snapshot (s2 again) re-adopts the playing
        // song and still opens nothing.
        t.msg(stateAt("s2", V2, s2StartedAt, base + 10_000L));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(V2, room.getCurrentVideoId());
        assertEquals("the playing song's own snapshot opens nothing", Arrays.asList(V2), opened);

        // 30 s of playback with the watchdog running: nothing reopens.
        runFor(30_000L);
        assertEquals("the current song plays on undisturbed", Arrays.asList(V2), opened);
        assertEquals("nothing is reported ended", 0, t.count("ended"));

        // And a snapshot for a NEWER song still cuts at once (the skip).
        String v3 = "aqz-KE-bpKQ";
        t.msg(stateAt("s3", v3, base + 40_000L, base + 41_000L));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("a newer snapshot must still open the new room song at once",
                Arrays.asList(V2, v3), opened);
        assertEquals(v3, presenter.getVideo().videoId);

        join.pause().stop().destroy();
    }

    // ---- (a) STOPPED with no error: the watchdog reopens ----

    /**
     * The player stops with NO event at all — no onPlayEnd, no format error,
     * nothing reported (the black-video case if ExoPlayer had gone idle
     * without dispatching an end). While a room song is set the watchdog
     * notices and reopens the room song on its second silent tick (10 s): the
     * view interface has no buffering signal, so one tick confirms the stop.
     */
    @Test
    public void stoppedWithNoErrorIsReopenedByTheWatchdogWithinTenSeconds() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        playing[0] = false; // media session: state=1 STOPPED, speed 0
        playWhenReady[0] = true; // ExoPlayer keeps playWhenReady through ENDED/stop()
        positionMs[0] = 120_000L;

        runFor(TICK_MS);
        assertTrue("one silent tick is not a stop yet (it could be a buffer)", opened.isEmpty());
        runFor(TICK_MS);
        assertEquals("the watchdog must reopen the room song by its second silent tick",
                Arrays.asList(V1), opened);
        assertTrue("the watchdog must say why",
                logged("JukeboxPopup", "watchdog: player stopped"));
        assertTrue("the exact-videoId reopen must be logged",
                logged("JukeboxPopup", "opening exact room videoId " + V1));
        assertEquals("a watchdog reopen reports nothing", 0, t.count("ended"));

        // The reopen's load settles and the song really plays: silence after.
        wired.onVideoLoaded(Video.from(V1));
        playing[0] = true;
        advanceWithClock[0] = true;
        clockBase[0] = SystemClock.elapsedRealtime();
        runFor(30_000L);
        assertEquals("a recovered song is not reopened again", Arrays.asList(V1), opened);

        join.pause().stop().destroy();
    }

    /** A playhead that never moves while the player claims to play: reopened after 10 s, not before. */
    @Test
    public void frozenPlayheadIsReopenedAfterTenSeconds() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        runFor(TICK_MS);
        assertTrue("one unchanged sample is not a freeze yet", opened.isEmpty());

        runFor(TICK_MS);
        assertEquals("10 s without a moving playhead must reopen the room song",
                Arrays.asList(V1), opened);
        assertTrue("the watchdog must name the frozen position",
                logged("JukeboxPopup", "watchdog: position frozen at " + V1_POS_MS + "ms"));

        join.pause().stop().destroy();
    }

    /** Control: a playhead that advances with the clock is left alone, and nothing is reported. */
    @Test
    public void advancingPlayheadIsLeftAlone() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        advanceWithClock[0] = true;
        clockBase[0] = SystemClock.elapsedRealtime();
        runFor(30_000L);

        assertTrue("a playing song must never be reopened: " + opened, opened.isEmpty());
        assertEquals("nothing is reported ended while it plays", 0, t.count("ended"));
        assertFalse("no watchdog line without a stall", logged("JukeboxPopup", "watchdog:"));

        join.pause().stop().destroy();
    }

    /** The host's pause is the host's business: a paused snapshot with a stopped player is not a stall. */
    @Test
    public void hostPauseIsNotFought() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        long serverNow = System.currentTimeMillis();
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"now\":" + serverNow + ",\"nowPlaying\":{\"songId\":\"s1\",\"videoId\":\""
                + V1 + "\",\"title\":\"T s1\",\"startedAt\":" + (serverNow - 60_000L)
                + ",\"paused\":true,\"pausedAt\":" + (serverNow - 30_000L) + "},\"queue\":[],\"listeners\":1}");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("the snapshot must read as the host's pause", room.isSnapshotPaused(V1));

        playing[0] = false; // paused on purpose
        playWhenReady[0] = false;
        runFor(30_000L);

        assertTrue("the host's pause must not be reopened: " + opened, opened.isEmpty());
        assertFalse("no stall may be declared on a host pause", logged("JukeboxPopup", "watchdog: player stopped"));

        join.pause().stop().destroy();
    }

    /**
     * Control: the TV's own pause key (loaded song, playWhenReady false, no
     * host pause in the snapshot) is a pause, not a stall. ExoPlayer keeps
     * playWhenReady true through ENDED/stop(), so only a real pause reads this
     * way — and the watchdog must not cancel it.
     */
    @Test
    public void userPauseIsNotFought() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        playing[0] = false;
        playWhenReady[0] = false; // the remote's pause key
        runFor(30_000L);

        assertTrue("a user pause must not be reopened: " + opened, opened.isEmpty());
        assertFalse("no stall may be declared on a user pause", logged("JukeboxPopup", "watchdog: player stopped"));

        join.pause().stop().destroy();
    }

    /**
     * Watchdog reopens are bounded per room song: a load that settles but
     * never plays (the player stops again at once) gets two reopens, then one
     * "budget exhausted" line and silence — never an endless reopen loop.
     */
    @Test
    public void watchdogReopensAreCappedAtTwoPerSong() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        playing[0] = false;
        playWhenReady[0] = true; // stopped, not paused

        runFor(2 * TICK_MS); // reopen 1 (two silent ticks)
        assertEquals(Arrays.asList(V1), opened);
        wired.onVideoLoaded(Video.from(V1)); // the load settled; the player still does not play
        playing[0] = false;

        runFor(2 * TICK_MS); // reopen 2
        assertEquals(Arrays.asList(V1, V1), opened);
        wired.onVideoLoaded(Video.from(V1));
        playing[0] = false;

        runFor(30_000L);
        assertEquals("two watchdog reopens per song, then nothing", Arrays.asList(V1, V1), opened);
        assertTrue("the exhausted budget must be logged",
                logged("JukeboxPopup", "watchdog: reopen budget exhausted for " + V1));
        assertEquals("a stall is never reported as an end", 0, t.count("ended"));

        join.pause().stop().destroy();
    }

    /**
     * A host may queue the same video again as a NEW song. On a TV that is not
     * a bridge the snapshot is the only instruction, so the "already ended"
     * guard must be scoped by song id: the replay opens, while the ended song
     * itself (same song id) is never reopened.
     */
    @Test
    public void sameVideoQueuedAgainAsANewSongOpens() throws Exception {
        ActivityController<Activity> join = joinScreenOnTop();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        songEnds(); // s1/V1 ended and reported
        assertEquals("ended reported once", 1, t.count("ended"));

        runFor(2 * TICK_MS);
        assertEquals("the ended song itself is never reopened by the watchdog",
                java.util.Collections.emptyList(), opened);

        t.msg(JukeboxRoomClientTest.state("s9", V1)); // the same video, a new song
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(V1, room.getCurrentVideoId());
        assertEquals("s9", room.getCurrentSongId());
        assertEquals("the replay must open into the stopped player", Arrays.asList(V1), opened);
        assertTrue("the decision must be logged",
                logged("JukeboxPopup", "player stopped/ended/released, opening snapshot-sourced room song " + V1));

        join.pause().stop().destroy();
    }

    // ---- helpers ----

    private static android.app.Application app() {
        return org.robolectric.RuntimeEnvironment.getApplication();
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

    private static boolean logged(String tag, String fragment) {
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (tag.equals(item.tag) && item.msg != null && item.msg.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    /** An own activity of ours in the started+resumed state (the join screen). */
    private static ActivityController<Activity> joinScreenOnTop() {
        return Robolectric.buildActivity(Activity.class).setup();
    }

    /**
     * The song ends for real: the playhead sits at the end of a known
     * duration, ExoPlayer is ENDED (isPlaying false), onPlayEnd is dispatched.
     */
    private void songEnds() {
        positionMs[0] = END_POS_MS;
        durationMs[0] = V1_DURATION_MS;
        playing[0] = false;
        wired.onPlayEnd();
    }

    /** A "state" snapshot with the position fields the living server sends (now + startedAt). */
    private static String stateAt(String songId, String videoId, long startedAtMs, long serverNowMs) {
        return "{\"t\":\"state\",\"room\":\"room1\",\"now\":" + serverNowMs
                + ",\"nowPlaying\":{\"songId\":\"" + songId + "\",\"videoId\":\"" + videoId
                + "\",\"title\":\"T " + songId + "\",\"startedAt\":" + startedAtMs
                + ",\"paused\":false,\"durationMs\":267500},\"queue\":[],\"listeners\":1}";
    }

    /** Runs the main looper (and the clock) forward by {@code ms}. */
    private static void runFor(long ms) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
