package net.tfour.jukebox.room;

import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Jukebox room state machine, independent of any concrete networking stack (see
 * {@link Transport}, {@link Http}) or timing facility (see {@link Scheduler}), so it can
 * be driven synchronously from unit tests.
 *
 * Room order is strict: the TV opens each song itself whenever the server sends "play";
 * a "play" for the songId that is already current never re-opens the video.
 */
public class JukeboxRoomClient {
    private static final String LOG_TAG = "JukeboxRoom";

    public interface Transport {
        void connect(String url, Callbacks cb);
        boolean send(String text);
        void close();

        interface Callbacks {
            void onOpen();
            void onMessage(String text);
            void onClosed();
            void onFailure(Throwable error);
        }
    }

    public interface Http {
        String postJson(String url, String body) throws IOException;
        String get(String url) throws IOException;
    }

    public interface Scheduler {
        void schedule(Runnable r, long delayMs);
        void cancelAll();
    }

    /** Tiny key/value persistence. A null value removes the key. */
    public interface Store {
        String get(String key);
        void put(String key, String value);
    }

    /** Monotonic time; {@link SystemClock#elapsedRealtime()} outside tests. */
    public interface Clock {
        long elapsedRealtime();
    }

    public interface Listener {
        void onRoomReady(String room, String code, String joinUrl);
        void onPlay(String songId, String videoId, String title);
        void onStatus(String status);
        void onState(String nowPlayingTitle, int listeners);

        /** Host popups setting carried by the latest "state" message (strict boolean, default off). */
        default void onPopups(boolean enabled) {
        }
    }

    /** Thrown by {@link Http} implementations for non-2xx HTTP responses. */
    public static class HttpStatusException extends IOException {
        public final int code;

        public HttpStatusException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    /** Outcome of a join-by-code attempt that is not a plain network failure. */
    public enum JoinError {
        /** The entered text is not a 6-char join code (checked before any HTTP). */
        INVALID_CODE,
        /** The server has no room for this code (HTTP 404). */
        NOT_FOUND,
        /** Too many wrong codes from this IP (HTTP 429): wait before retrying. */
        RATE_LIMITED,
        /** The request failed without a verdict from the server. */
        NETWORK
    }

    /** Thrown by {@link #joinRoomByCode(String)} when the join does not happen. */
    public static class JoinException extends IOException {
        public final JoinError error;

        public JoinException(JoinError error) {
            super("join failed: " + error);
            this.error = error;
        }
    }

    private static final String KEY_ROOM = "room";
    private static final String KEY_CODE = "code";
    /**
     * The TV's own room (the one it created), remembered across joins so
     * "back to my room" can return to it (issue #41). Saved whenever a room
     * is created, and on the first join-by-code when an older install has a
     * room but no own-room keys yet. Never overwritten by a join.
     */
    private static final String KEY_OWN_ROOM = "own_room";
    private static final String KEY_OWN_CODE = "own_code";
    private static final long PING_INTERVAL_MS = 25_000;
    private static final long INITIAL_BACKOFF_MS = 1_000;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final int MAX_REMEMBERED_SONGS = 64;
    /**
     * A position this close to {@code durationMs} (or past it) is unknown.
     * Callers must not seek to the end. Same 2s as the web listen-along
     * drift tolerance. The only end margin: {@link #isAtEnd} is what the
     * room estimate, play-end, and the pending-seek fallback all use.
     */
    private static final long END_MARGIN_MS = 2_000L;
    /**
     * NEXT presses closer together than this are one press (backstop for routes that
     * carry no key repeat count; {@code VideoPlayerGlue} and {@code PlaybackActivity}
     * drop repeats directly). Android's default initial key-repeat delay is 400 ms and
     * repeats then arrive about every 50 ms, so each swallowed repeat re-arms this 500 ms
     * sliding window: a held key sends one skip however long it is held, while deliberate
     * presses 600 ms apart each send a frame.
     */
    static final long SKIP_PRESS_WINDOW_MS = 500L;

    /**
     * True when {@code posMs} is inside the last {@link #END_MARGIN_MS} of a
     * known duration, or past it. A duration {@code <= 0} is unknown and is
     * not the end.
     */
    static boolean isAtEnd(long posMs, long durationMs) {
        return durationMs > 0L && posMs >= durationMs - END_MARGIN_MS;
    }

    private final String mOrigin;
    private final Transport mTransport;
    private final Http mHttp;
    private final Scheduler mScheduler;
    private final Store mStore;
    private final Listener mListener;
    private final String mToken;

    private final Runnable mPingRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (JukeboxRoomClient.this) {
                if (mRunning && mConnected && mTransport.send(JukeboxProtocol.ping(System.currentTimeMillis()))) {
                    mScheduler.schedule(this, PING_INTERVAL_MS);
                }
            }
        }
    };
    private final Runnable mReconnectRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (JukeboxRoomClient.this) {
                if (mRunning) {
                    connectSocket();
                }
            }
        }
    };
    private final Runnable mSetupRetryRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (JukeboxRoomClient.this) {
                if (!mRunning || mSetupInProgress) {
                    return;
                }
            }
            // setupRoom() does blocking HTTP: run it without holding the lock.
            setupRoom();
        }
    };

    // mRunning/mConnected/mCurrentVideoId/mSongFromState are volatile and read
    // without the lock so main-thread getters never block on the setup HTTP done
    // under the lock below.
    private volatile boolean mRunning;
    private volatile boolean mConnected;
    private volatile String mCurrentVideoId;
    private boolean mConnecting;
    private boolean mSetupInProgress;
    private boolean mSocketDone;
    private int mGeneration;
    private long mBackoffMs = INITIAL_BACKOFF_MS;
    private String mRoom;
    private String mCode;
    private String mLastStatus;
    private String mCurrentSongId;
    /** Server startedAt (epoch ms) of {@link #mCurrentSongId}; 0 when unknown. */
    private long mCurrentSongStartedAtMs;
    /** True while the current song id came from a "state" snapshot, not a "play". */
    private volatile boolean mSongFromState;
    /**
     * Room position of the song the latest "state" snapshot names (issue #6).
     * One immutable record behind one volatile: a reader on the Android main
     * thread never sees one snapshot's video id with another's startedAt or
     * pausedAt. {@link RoomPosition#NONE} means unknown/idle.
     */
    private volatile RoomPosition mPosition = RoomPosition.NONE;
    /**
     * Test-only. Runs while a position record is being published, before that
     * record is stored. Null in production. A reader here still sees the
     * previous complete snapshot (the new video id is not yet visible). Not
     * invoked on the clear path. Per instance, so one client's hook cannot
     * change what another client publishes.
     */
    private volatile Runnable mDuringPositionPublishForTests;
    /** Song ids for which "ended" was already accepted by the socket. */
    private final Set<String> mEndedSentSongIds = new LinkedHashSet<>();
    private String mPendingEndSongId;
    /** Playhead passed with the pending "ended", so a reconnect retry logs it. */
    private long mPendingEndPositionMs = -1L;
    private boolean mAwaitPlayAfterReconnect;
    /** elapsedRealtime() of the NEXT press that last sent a skip or re-armed its window. */
    private long mLastNextPressAtMs = -SKIP_PRESS_WINDOW_MS;
    private Clock mClock = SystemClock::elapsedRealtime;

    public JukeboxRoomClient(String origin, Transport transport, Http http, Scheduler scheduler,
                             Store store, Listener listener, String token) {
        mOrigin = origin;
        mTransport = transport;
        mHttp = http;
        mScheduler = scheduler;
        mStore = store;
        mListener = listener;
        mToken = token;
    }

    /**
     * Idempotent and self-healing. Reuses the saved room when its state check
     * succeeds, otherwise creates (and saves) a new room, then connects the
     * WebSocket. When called again while already running, a live connection is kept
     * as is; an in-flight room setup or WebSocket handshake is never interrupted; a
     * dead socket (room known) is reconnected immediately (no backoff wait); a
     * missing room (initial setup failed or the room was closed) is set up again
     * right away so the client can never end up wedged with nothing scheduled.
     * Network calls run on the caller's thread; do not call this on the Android
     * main thread.
     */
    public void start() {
        boolean setupNow = false;
        synchronized (this) {
            if (mRunning) {
                if (mConnected) {
                    JukeboxLog.i(LOG_TAG, "start: reusing live connection room=" + mRoom);
                    if (mRoom != null) {
                        notifyRoomReadyLocked();
                    }
                    notifyStatusLocked("Connected");
                    return;
                }
                if (mSetupInProgress) {
                    // Room setup (blocking HTTP) is already running; let it finish.
                    JukeboxLog.i(LOG_TAG, "start: room setup already in progress, waiting");
                    return;
                }
                if (mConnecting) {
                    // A WebSocket handshake is in flight; don't cancel and restart it.
                    JukeboxLog.i(LOG_TAG, "start: websocket handshake in flight, waiting room=" + mRoom);
                    return;
                }
                mBackoffMs = INITIAL_BACKOFF_MS;
                mScheduler.cancelAll();
                if (mRoom == null) {
                    // Initial setup failed (retry pending or nothing scheduled) or the
                    // room was closed: connectSocket() would be a no-op, so run the
                    // room setup again instead of wedging the client.
                    JukeboxLog.i(LOG_TAG, "start: no room, (re)running setup now");
                    setupNow = true;
                } else {
                    JukeboxLog.i(LOG_TAG, "start: socket not live, reconnecting now room=" + mRoom);
                    connectSocket();
                    return;
                }
            } else {
                mRunning = true;
                mBackoffMs = INITIAL_BACKOFF_MS;
                mLastStatus = "Connecting…";
                mScheduler.cancelAll();
                setupNow = true;
            }
        }
        // setupRoom() does blocking HTTP: never hold the lock across it, or
        // main-thread getters would block on network timeouts.
        if (setupNow) {
            setupRoom();
        }
    }

    /** Closes everything; no reconnects are scheduled afterwards. */
    public synchronized void stop() {
        mRunning = false;
        mGeneration++;
        mSocketDone = true;
        mConnected = false;
        mConnecting = false;
        mScheduler.cancelAll();
        mTransport.close();
        clearSongLocked();
        mPendingEndSongId = null;
        mPendingEndPositionMs = -1L;
        mAwaitPlayAfterReconnect = false;
        notifyStatusLocked("Stopped");
    }

    /**
     * Joins the room a 6-char code names (issue #41): POST /api/join resolves
     * the code to a room id — the machine-checked API (GET /:code only
     * redirects a browser to /r/&lt;id&gt;) — the joined room is saved like an
     * own room, and the client reconnects to it as a screen: playback plus
     * pop-up bubbles, driven by the same bridge token as an own room, so no
     * server change is needed to join a room the TV did not create. The TV's
     * previous room is remembered as its own room, so {@link #backToOwnRoom()}
     * can return to it. A joined room is remembered across restarts exactly
     * like an own room (setupRoom reuses the saved room while its state check
     * succeeds). Blocking HTTP: never call on the Android main thread.
     *
     * @throws JoinException INVALID_CODE (not a 6-char code), NOT_FOUND (no
     *         room for the code), RATE_LIMITED (too many wrong codes),
     *         NETWORK (no verdict from the server).
     */
    public void joinRoomByCode(String rawCode) throws JoinException {
        String code = JukeboxProtocol.normalizeJoinCode(rawCode);
        if (code == null || !JukeboxProtocol.isValidJoinCode(code)) {
            throw new JoinException(JoinError.INVALID_CODE);
        }
        String room;
        try {
            // Blocking HTTP: no lock held, like setupRoom().
            String joined = mHttp.postJson(mOrigin + "/api/join",
                    "{\"code\":\"" + code + "\"}");
            room = JukeboxProtocol.parseJoinRoom(joined);
            if (room == null) {
                throw new IOException("Malformed join response");
            }
        } catch (HttpStatusException e) {
            if (e.code == 404) {
                throw new JoinException(JoinError.NOT_FOUND);
            }
            if (e.code == 429) {
                throw new JoinException(JoinError.RATE_LIMITED);
            }
            throw new JoinException(JoinError.NETWORK);
        } catch (IOException e) {
            throw new JoinException(JoinError.NETWORK);
        }
        synchronized (this) {
            rememberOwnRoomLocked();
            mStore.put(KEY_ROOM, room);
            mStore.put(KEY_CODE, code);
        }
        if (isRunning()) {
            // stop() then start(): the client re-runs setupRoom, which reads
            // the joined room from the store, checks its state, and connects
            // the socket to it.
            stop();
            start();
        }
    }

    /**
     * Returns to the TV's own room after a join-by-code (issue #41): the saved
     * own room becomes the current room and the client reconnects to it. A
     * no-op returning false when no own room is saved or the TV is already on
     * it. Blocking HTTP (the state check in setupRoom): never call on the
     * Android main thread.
     */
    public boolean backToOwnRoom() {
        synchronized (this) {
            String ownRoom = mStore.get(KEY_OWN_ROOM);
            String ownCode = mStore.get(KEY_OWN_CODE);
            if (ownRoom == null || ownRoom.trim().isEmpty()) {
                return false;
            }
            if (ownRoom.equals(mRoom)) {
                return false; // already on the own room
            }
            mStore.put(KEY_ROOM, ownRoom);
            mStore.put(KEY_CODE, ownCode);
        }
        if (isRunning()) {
            stop();
            start();
        }
        return true;
    }

    /** True while the current room is a joined room, not the TV's own room. */
    public synchronized boolean isJoinedRoom() {
        String ownRoom = mStore.get(KEY_OWN_ROOM);
        return mRoom != null && ownRoom != null && !mRoom.equals(ownRoom);
    }

    /**
     * Saves the current room as the TV's own room, unless one is already
     * saved. Runs before a join-by-code switches rooms: an install that
     * predates own-room keys has its (own) room in KEY_ROOM, and a TV
     * already joined keeps its original own room instead of adopting the
     * room it is leaving. Callers hold the instance lock.
     */
    private void rememberOwnRoomLocked() {
        String ownRoom = mStore.get(KEY_OWN_ROOM);
        if (ownRoom != null && !ownRoom.trim().isEmpty()) {
            return;
        }
        String currentRoom = mRoom != null ? mRoom : mStore.get(KEY_ROOM);
        String currentCode = mCode != null ? mCode : mStore.get(KEY_CODE);
        if (currentRoom == null || currentRoom.trim().isEmpty()) {
            return; // no room yet: the first create saves the own room
        }
        mStore.put(KEY_OWN_ROOM, currentRoom);
        if (currentCode != null && !currentCode.trim().isEmpty()) {
            mStore.put(KEY_OWN_CODE, currentCode);
        }
    }

    /** Forgets the current song without tearing the socket down. */
    public synchronized void clearCurrentSong() {
        clearSongLocked();
    }

    /**
     * Reports that the current song ended. Only acts when videoId matches the current
     * song's videoId and "ended" hasn't been sent for it yet. If the socket is down, the
     * ended songId is remembered and "ended" is sent after reconnect when the server's
     * post-ack "play" is still for that same songId. Never sends "ended" twice per songId.
     * {@code positionMs} is the playhead logged with the send ({@code -1} when unknown).
     */
    public synchronized void songEnded(String videoId) {
        songEnded(videoId, -1L);
    }

    public synchronized void songEnded(String videoId, long positionMs) {
        if (!mRunning || mCurrentSongId == null) {
            return;
        }
        if (videoId == null || !videoId.equals(mCurrentVideoId)) {
            return;
        }
        if (mEndedSentSongIds.contains(mCurrentSongId)) {
            return;
        }
        if (!sendEndedLocked(mCurrentSongId, mCurrentVideoId, positionMs)) {
            mPendingEndSongId = mCurrentSongId;
            mPendingEndPositionMs = positionMs;
        }
    }

    /**
     * Asks the server to advance past the current song (the host's skip), for a NEXT
     * press on the hosting TV's remote. Decided and sent under this lock: a concurrent
     * stop, join or state change cannot let a frame through. Sent only while this client
     * is running with a current song, in a room the TV created, on a live socket, and
     * only once per press burst (see {@link #SKIP_PRESS_WINDOW_MS}). Every refusal is
     * logged, never with the token.
     */
    public synchronized void skip() {
        long now = mClock.elapsedRealtime();
        if (now - mLastNextPressAtMs < SKIP_PRESS_WINDOW_MS) {
            mLastNextPressAtMs = now;
            JukeboxLog.i(LOG_TAG, "skip not sent: key repeat");
            return;
        }
        if (!mRunning || mCurrentSongId == null) {
            JukeboxLog.i(LOG_TAG, "skip not sent: no room song");
            return;
        }
        if (isJoinedRoom()) {
            JukeboxLog.i(LOG_TAG, "skip not sent: joined room (this TV is not its host)");
            return;
        }
        if (!mConnected || !mTransport.send(JukeboxProtocol.skip(mToken))) {
            JukeboxLog.i(LOG_TAG, "skip not sent: socket down");
            return;
        }
        mLastNextPressAtMs = now;
        JukeboxLog.i(LOG_TAG, "skip sent");
    }

    /** Reports playback state on load/play/pause; ignored unless videoId is the current song. */
    public synchronized void reportPlaying(String videoId, Integer durationSec, Integer positionSec, String state) {
        if (!isCurrentSongLocked(videoId)) {
            return;
        }
        mTransport.send(JukeboxProtocol.playing(
                mToken, mCurrentSongId, mCurrentVideoId, durationSec, positionSec, state));
    }

    /** ~5s position heartbeat; ignored unless videoId is the current song. */
    public synchronized void reportProgress(String videoId, Integer durationSec, Integer positionSec) {
        if (!isCurrentSongLocked(videoId)) {
            return;
        }
        mTransport.send(JukeboxProtocol.progress(
                mToken, mCurrentSongId, mCurrentVideoId, durationSec, positionSec));
    }

    // Lock-free volatile reads: these are called from the Android main thread while
    // the room thread may be setting up the room (blocking HTTP) or connecting.
    public boolean isConnected() {
        return mConnected;
    }

    /** True between {@link #start()} and {@link #stop()} (the socket may still be down). */
    public boolean isRunning() {
        return mRunning;
    }

    /** Video id of the song the room currently wants playing, or null. */
    public String getCurrentVideoId() {
        return mCurrentVideoId;
    }

    /** Song id of the room's current song (play- or snapshot-sourced), or null when none. */
    public String getCurrentSongId() {
        return mCurrentSongId;
    }

    /**
     * Test-only. Invoked on this client while a position record is published,
     * before that record is stored. Pass null when the test is done. Package
     * private and per instance: there is no static test state.
     */
    void setDuringPositionPublishForTests(Runnable hook) {
        mDuringPositionPublishForTests = hook;
    }

    /** Test-only, per instance: the monotonic clock the skip window is measured on. */
    synchronized void setClockForTests(Clock clock) {
        mClock = clock;
    }

    /** True while the current song id came from a "state" snapshot, not a "play" (lock-free). */
    public boolean isSongFromState() {
        return mSongFromState;
    }

    /**
     * Estimated room playback position of {@code videoId} — the song the latest
     * "state" snapshot names. A playing room is {@code serverNow - startedAt},
     * and that server clock advances by {@link SystemClock#elapsedRealtime()}
     * since the snapshot arrived, so a wall-clock step does not move the song.
     * A paused room with {@code pausedAt} stays frozen at {@code pausedAt -
     * startedAt}. A paused room with no {@code pausedAt} freezes at the
     * snapshot's own {@code serverNow} and does not advance as time passes.
     *
     * <p>{@code -1} (unknown; callers keep their usual behavior) when there is
     * no snapshot, the room is idle, the video id does not match, the snapshot
     * omitted {@code now}, the estimate is negative, or it is at or past
     * {@code durationMs} minus {@link #END_MARGIN_MS}. Lock-free: one volatile
     * read, safe from the Android main thread.
     */
    public long roomPositionMs(String videoId) {
        RoomPosition snap = mPosition;
        if (snap.videoId == null || videoId == null || !snap.videoId.equals(videoId)) {
            return -1L;
        }
        if (snap.startedAtMs <= 0L || snap.serverNowMs <= 0L) {
            return -1L; // no startedAt, or the server sent no "now"
        }
        long elapsedMs = SystemClock.elapsedRealtime() - snap.receivedAtElapsedMs;
        if (elapsedMs < 0L) {
            elapsedMs = 0L;
        }
        // Paused with no pausedAt: freeze at the snapshot's own serverNow.
        // Elapsed time must not move a paused room.
        long endMs = !snap.paused ? snap.serverNowMs + elapsedMs
                : (snap.pausedAtMs > 0L ? snap.pausedAtMs : snap.serverNowMs);
        long posMs = endMs - snap.startedAtMs;
        if (posMs < 0L) {
            return -1L;
        }
        if (isAtEnd(posMs, snap.durationMs)) {
            return -1L; // at or past the end: do not seek there
        }
        return posMs;
    }

    /**
     * Duration of the latest position snapshot for {@code videoId}, or
     * {@code -1} when this video has no snapshot or the snapshot omitted
     * duration. Lock-free, same record as {@link #roomPositionMs}.
     */
    public long snapshotDurationMs(String videoId) {
        RoomPosition snap = mPosition;
        if (videoId == null || !videoId.equals(snap.videoId) || snap.durationMs <= 0L) {
            return -1L;
        }
        return snap.durationMs;
    }

    /**
     * True when the latest position snapshot names {@code videoId} and that
     * song is paused. A later snapshot that is not paused answers false, so a
     * view-resume can unpause. Lock-free, same record as {@link #roomPositionMs}.
     */
    public boolean isSnapshotPaused(String videoId) {
        RoomPosition snap = mPosition;
        return videoId != null && videoId.equals(snap.videoId) && snap.paused;
    }

    // Internal machinery. The *Locked helpers below expect the instance lock to be
    // held; setupRoom() must run WITHOUT the lock (it does blocking HTTP).

    private void setupRoom() {
        String room;
        String code;
        synchronized (this) {
            if (!mRunning || mSetupInProgress) {
                return;
            }
            mSetupInProgress = true;
            room = mStore.get(KEY_ROOM);
            code = mStore.get(KEY_CODE);
        }
        if (room != null && room.trim().isEmpty()) {
            room = null;
        }
        if (room != null) {
            try {
                // Blocking HTTP: no lock held, so main-thread getters never block.
                String state = mHttp.get(mOrigin + "/api/r/" + room + "/state");
                if (JukeboxProtocol.isClosedState(state)) {
                    room = null;
                }
            } catch (HttpStatusException e) {
                if (e.code == 404 || e.code == 410) {
                    room = null; // the server proved the room is gone
                }
            } catch (IOException e) {
                // Network failure without a verdict: keep the saved room and let the
                // WebSocket connection (and its backoff reconnects) sort it out.
            }
        }
        if (room == null) {
            try {
                // Blocking HTTP: no lock held, so main-thread getters never block.
                String created = mHttp.postJson(mOrigin + "/api/rooms", "{}");
                String[] roomAndCode = JukeboxProtocol.parseRoomCreated(created);
                if (roomAndCode == null) {
                    throw new IOException("Malformed create-room response");
                }
                room = roomAndCode[0];
                code = roomAndCode[1];
                mStore.put(KEY_ROOM, room);
                mStore.put(KEY_CODE, code);
                // A room this client created is its own room: remember it, so
                // a later join-by-code can return to it (issue #41). A joined
                // room that closed also lands here — the fresh room is own.
                mStore.put(KEY_OWN_ROOM, room);
                mStore.put(KEY_OWN_CODE, code);
            } catch (IOException | RuntimeException e) {
                synchronized (this) {
                    mSetupInProgress = false;
                    scheduleRetryLocked(mSetupRetryRunnable);
                }
                return;
            }
        }
        synchronized (this) {
            mSetupInProgress = false;
            if (!mRunning) {
                return; // stop() raced the setup: discard its result
            }
            mRoom = room;
            mCode = code;
            notifyRoomReadyLocked();
            connectSocket();
        }
    }

    private void connectSocket() {
        if (!mRunning || mRoom == null) {
            return;
        }
        if (mConnected || mConnecting) {
            return; // the socket is already live or a handshake is already in flight
        }
        final int generation = ++mGeneration;
        mSocketDone = false;
        mConnected = false;
        mConnecting = true;
        notifyStatusLocked("Connecting…");
        String url = webSocketUrlLocked();
        JukeboxLog.i(LOG_TAG, "ws connect url=" + url + " room=" + mRoom);
        mTransport.connect(url, new Transport.Callbacks() {
            @Override
            public void onOpen() {
                synchronized (JukeboxRoomClient.this) {
                    if (generation == mGeneration) {
                        socketOpenedLocked();
                    }
                }
            }

            @Override
            public void onMessage(String text) {
                synchronized (JukeboxRoomClient.this) {
                    if (generation == mGeneration) {
                        handleMessageLocked(text);
                    }
                }
            }

            @Override
            public void onClosed() {
                socketClosed(generation);
            }

            @Override
            public void onFailure(Throwable error) {
                socketClosed(generation);
            }
        });
    }

    private void socketOpenedLocked() {
        mConnecting = false;
        mConnected = true;
        mBackoffMs = INITIAL_BACKOFF_MS;
        notifyStatusLocked("Connected");
        mTransport.send(JukeboxProtocol.bridgeHello(mToken));
        mScheduler.cancelAll();
        mScheduler.schedule(mPingRunnable, PING_INTERVAL_MS);
        if (mPendingEndSongId != null) {
            mAwaitPlayAfterReconnect = true;
        }
    }

    private void socketClosed(int generation) {
        synchronized (JukeboxRoomClient.this) {
            if (generation != mGeneration || mSocketDone) {
                return;
            }
            mSocketDone = true;
            mConnected = false;
            mConnecting = false;
            scheduleRetryLocked(mReconnectRunnable);
        }
    }

    private void scheduleRetryLocked(Runnable retry) {
        if (!mRunning) {
            return;
        }
        notifyStatusLocked("Reconnecting…");
        JukeboxLog.i(LOG_TAG, "reconnect backoff=" + mBackoffMs + "ms");
        mScheduler.cancelAll();
        mScheduler.schedule(retry, mBackoffMs);
        mBackoffMs = Math.min(mBackoffMs * 2, MAX_BACKOFF_MS);
    }

    private void handleMessageLocked(String text) {
        JukeboxProtocol.Message message = JukeboxProtocol.parse(text);
        String type = message.getType();
        if (JukeboxProtocol.TYPE_PLAY.equals(type)) {
            JukeboxLog.i(LOG_TAG, "play vid=" + message.getVideoId() + " song=" + message.getSongId());
            handlePlayLocked(message);
        } else if (JukeboxProtocol.TYPE_STATE.equals(type)) {
            logStateMessage(text, message);
            if (isLaggingStateLocked(message)) {
                JukeboxLog.i(LOG_TAG, "lagging snapshot ignored: song=" + message.getNowPlayingSongId()
                        + " vid=" + message.getNowPlayingVideoId()
                        + " startedAt=" + message.getNowPlayingStartedAtMs()
                        + " < current song=" + mCurrentSongId
                        + " startedAt=" + mCurrentSongStartedAtMs);
                return;
            }
            captureRoomPositionLocked(message);
            if (message.isNowPlayingNull()) {
                clearSongLocked();
            } else {
                adoptStateSongLocked(message);
            }
            mListener.onState(message.getNowPlayingTitle(), message.getListeners());
            mListener.onPopups(message.isPopupsEnabled());
        } else if (JukeboxProtocol.TYPE_BRIDGE_ACK.equals(type)) {
            JukeboxLog.i(LOG_TAG, "bridge-ack");
        } else if (JukeboxProtocol.TYPE_CLOSED.equals(type)) {
            handleClosedLocked();
        }
        // pong, error and unknown messages need no action.
    }

    /**
     * Logs a "state" message: popups flag, displayMode when present (parsed here for
     * logging only) and the nowPlaying videoId. Never logs the bridge token.
     */
    private static void logStateMessage(String text, JukeboxProtocol.Message message) {
        String nowPlaying = nowPlayingVideoId(text);
        StringBuilder line = new StringBuilder("state: popups=").append(message.isPopupsEnabled());
        String displayMode = optStateString(text, "displayMode");
        if (displayMode != null) {
            line.append(" displayMode=").append(displayMode);
        }
        line.append(" nowPlaying=").append(nowPlaying != null ? nowPlaying : "none");
        JukeboxLog.i(LOG_TAG, line.toString());
    }

    /** Top-level or settings.{key} string value of a "state" message, or null (logging only). */
    private static String optStateString(String text, String key) {
        try {
            JSONObject json = new JSONObject(text);
            Object value = json.opt(key);
            JSONObject settings = json.optJSONObject("settings");
            if (value == null && settings != null) {
                value = settings.opt(key);
            }
            return value == null || value == JSONObject.NULL ? null : String.valueOf(value);
        } catch (JSONException e) {
            return null;
        }
    }

    private static String nowPlayingVideoId(String text) {
        try {
            JSONObject nowPlaying = new JSONObject(text).optJSONObject("nowPlaying");
            if (nowPlaying == null) {
                return null;
            }
            Object videoId = nowPlaying.opt("videoId");
            return videoId == null || videoId == JSONObject.NULL ? null : String.valueOf(videoId);
        } catch (JSONException e) {
            return null;
        }
    }

    /**
     * Records the room position of the song a "state" snapshot names (issue #6):
     * nowPlaying startedAt/paused/pausedAt/durationMs plus the snapshot's own
     * server clock. A snapshot without position data (or an idle room) clears
     * the record — {@link #roomPositionMs(String)} then answers -1 and callers
     * keep their usual behavior. The test hook runs before the new record is
     * visible and is not used on this clear path.
     */
    private void captureRoomPositionLocked(JukeboxProtocol.Message message) {
        if (message.isNowPlayingNull()
                || !JukeboxProtocol.isValidVideoId(message.getNowPlayingVideoId())
                || message.getNowPlayingStartedAtMs() == null) {
            clearRoomPositionLocked();
            return;
        }
        RoomPosition next = new RoomPosition(
                message.getNowPlayingVideoId(),
                message.isNowPlayingPaused(),
                message.getNowPlayingStartedAtMs(),
                message.getNowPlayingPausedAtMs() != null ? message.getNowPlayingPausedAtMs() : 0L,
                message.getNowPlayingDurationMs() != null ? message.getNowPlayingDurationMs() : 0L,
                message.getServerNowMs() != null ? message.getServerNowMs() : 0L,
                SystemClock.elapsedRealtime());
        Runnable duringPublish = mDuringPositionPublishForTests;
        if (duringPublish != null) {
            duringPublish.run();
        }
        mPosition = next;
    }

    /** Drops the position record in one store. No test hook. */
    private void clearRoomPositionLocked() {
        mPosition = RoomPosition.NONE;
    }

    private void handlePlayLocked(JukeboxProtocol.Message message) {
        String songId = message.getSongId();
        if (songId == null || !JukeboxProtocol.isValidVideoId(message.getVideoId())) {
            return; // ignore malformed play messages
        }
        if (mAwaitPlayAfterReconnect) {
            mAwaitPlayAfterReconnect = false;
            String endedSongId = mPendingEndSongId;
            long endedPositionMs = mPendingEndPositionMs;
            mPendingEndSongId = null;
            mPendingEndPositionMs = -1L;
            if (songId.equals(endedSongId)) {
                // The server never saw our "ended" (socket was down): advance now.
                sendEndedLocked(songId, message.getVideoId(), endedPositionMs);
                return;
            }
            // Otherwise the server already advanced on its own; drop the pending end.
        }
        boolean sameSong = songId.equals(mCurrentSongId);
        if (sameSong) {
            if (!mSongFromState) {
                return; // deduplicate: never re-open the song that is already current
            }
            // The id was adopted from a "state" snapshot, not from a "play":
            // let this play through so the TV actually opens the song.
        }
        mSongFromState = false; // an accepted "play" always makes the song play-sourced
        mCurrentSongId = songId;
        mCurrentVideoId = message.getVideoId();
        if (!sameSong) {
            mCurrentSongStartedAtMs = 0L;
        }
        mListener.onPlay(songId, message.getVideoId(), message.getTitle());
    }

    /**
     * True when a "state" snapshot names a different song whose {@code startedAt}
     * is older than the song this client already holds. The protocol carries no
     * sequence number; {@code startedAt} is its ordering field, and songs only
     * move forward. Same song, a newer song, idle room ({@code nowPlaying: null}),
     * or an unknown {@code startedAt} on either side all return false.
     */
    private boolean isLaggingStateLocked(JukeboxProtocol.Message message) {
        Long startedAtMs = message.getNowPlayingStartedAtMs();
        if (startedAtMs == null || startedAtMs <= 0L || startedAtMs >= mCurrentSongStartedAtMs) {
            return false;
        }
        return !mCurrentSongId.equals(message.getNowPlayingSongId());
    }

    private void recordCurrentSongStartedAtLocked(boolean sameSong, Long startedAtMs) {
        if (!sameSong) {
            mCurrentSongStartedAtMs = 0L;
        }
        if (startedAtMs != null && startedAtMs > 0L) {
            mCurrentSongStartedAtMs = startedAtMs;
        }
    }

    /**
     * A "state" snapshot can arrive before "play" (or the "play" can be deduplicated
     * on reconnect): while no song is current — or the current song already ended and
     * was reported — record nowPlaying's videoId/songId so popups/overlay wiring sees
     * the live videoId right away. A "play" message stays the only instruction to
     * open a video: while a play-sourced, un-ended song is current the snapshot is
     * ignored (play is authoritative), and the first play for a state-sourced song
     * still opens the video. A snapshot for a song that already ended (and was
     * reported) is never adopted, so it can never be replayed.
     */
    private void adoptStateSongLocked(JukeboxProtocol.Message message) {
        String songId = message.getNowPlayingSongId();
        if (mCurrentSongId != null && !mSongFromState
                && !mEndedSentSongIds.contains(mCurrentSongId)) {
            if (mCurrentSongId.equals(songId)) {
                recordCurrentSongStartedAtLocked(true, message.getNowPlayingStartedAtMs());
            }
            return; // "play" is authoritative while a play-sourced song hasn't ended
        }
        if (songId == null || songId.trim().isEmpty()) {
            return; // without a songId there is nothing to adopt
        }
        if (mEndedSentSongIds.contains(songId)) {
            return; // never re-adopt a song that already ended and was reported
        }
        String videoId = message.getNowPlayingVideoId();
        if (!JukeboxProtocol.isValidVideoId(videoId)) {
            return; // without the room's exact videoId there is nothing to adopt
        }
        boolean sameSong = songId.equals(mCurrentSongId);
        mCurrentVideoId = videoId;
        mCurrentSongId = songId;
        mSongFromState = true;
        recordCurrentSongStartedAtLocked(sameSong, message.getNowPlayingStartedAtMs());
    }

    private void handleClosedLocked() {
        mGeneration++; // ignore any further callbacks of the dying socket
        mSocketDone = true;
        mConnected = false;
        mConnecting = false;
        mScheduler.cancelAll();
        mTransport.close();
        mStore.put(KEY_ROOM, null);
        mStore.put(KEY_CODE, null);
        // Forget the in-memory ids too: start()/retry must set up a NEW room,
        // not reconnect the stale closed one (connectSocket() with a dead mRoom).
        mRoom = null;
        mCode = null;
        clearSongLocked();
        mPendingEndSongId = null;
        mPendingEndPositionMs = -1L;
        mAwaitPlayAfterReconnect = false;
        if (mRunning) {
            notifyStatusLocked("Reconnecting…");
            // We are on the WebSocket thread holding the lock; setupRoom() does blocking
            // HTTP, so hop to the scheduler thread instead of running it inline.
            mScheduler.schedule(mSetupRetryRunnable, 0);
        }
    }

    private void clearSongLocked() {
        mCurrentSongId = null;
        mCurrentVideoId = null;
        mCurrentSongStartedAtMs = 0L;
        mSongFromState = false;
        // The song (and with it any recorded room position) is gone: a later
        // snapshot re-records it. Covers stop()/closed/song-clear paths.
        clearRoomPositionLocked();
    }

    private boolean isCurrentSongLocked(String videoId) {
        return mRunning && mCurrentSongId != null && videoId != null && videoId.equals(mCurrentVideoId);
    }

    /**
     * @return false when the socket did not accept the message (caller may retry).
     *         true when the send was accepted, already sent, or refused because
     *         {@code videoId} is null or not a real video id — a refused id is
     *         never retried and never put on the wire.
     */
    private boolean sendEndedLocked(String songId, String videoId, long positionMs) {
        if (mEndedSentSongIds.contains(songId)) {
            return true; // never send ended twice for one songId
        }
        if (!JukeboxProtocol.isValidVideoId(videoId)) {
            return true; // never send "ended" with a null or malformed video id
        }
        if (!mTransport.send(JukeboxProtocol.ended(mToken, songId, videoId))) {
            return false;
        }
        mEndedSentSongIds.add(songId);
        while (mEndedSentSongIds.size() > MAX_REMEMBERED_SONGS) {
            Iterator<String> it = mEndedSentSongIds.iterator();
            it.next();
            it.remove();
        }
        JukeboxLog.i(LOG_TAG, "ended sent videoId=" + videoId + " positionMs=" + positionMs);
        return true;
    }

    private String webSocketUrlLocked() {
        String url = mOrigin;
        if (url.startsWith("https:")) {
            url = "wss:" + url.substring("https:".length());
        } else if (url.startsWith("http:")) {
            url = "ws:" + url.substring("http:".length());
        }
        return url + "/api/r/" + mRoom + "/ws";
    }

    private void notifyRoomReadyLocked() {
        mListener.onRoomReady(mRoom, mCode, mOrigin + "/r/" + mRoom);
    }

    private void notifyStatusLocked(String status) {
        mLastStatus = status;
        mListener.onStatus(status);
    }

    /**
     * One "state" snapshot's position fields. Immutable; published by a single
     * volatile write so readers cannot mix two snapshots.
     */
    private static final class RoomPosition {
        static final RoomPosition NONE = new RoomPosition(null, false, 0L, 0L, 0L, 0L, 0L);

        final String videoId;
        final boolean paused;
        final long startedAtMs;
        final long pausedAtMs;
        final long durationMs;
        /** Epoch ms from the snapshot's {@code now}. 0 when the server omitted it. */
        final long serverNowMs;
        /** {@link SystemClock#elapsedRealtime()} when this snapshot was received. */
        final long receivedAtElapsedMs;

        RoomPosition(String videoId, boolean paused, long startedAtMs, long pausedAtMs,
                     long durationMs, long serverNowMs, long receivedAtElapsedMs) {
            this.videoId = videoId;
            this.paused = paused;
            this.startedAtMs = startedAtMs;
            this.pausedAtMs = pausedAtMs;
            this.durationMs = durationMs;
            this.serverNowMs = serverNowMs;
            this.receivedAtElapsedMs = receivedAtElapsedMs;
        }
    }
}
