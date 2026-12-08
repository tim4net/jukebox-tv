package net.tfour.jukebox.room;

import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;

import java.util.concurrent.CopyOnWriteArrayList;

import okhttp3.OkHttpClient;

/**
 * Process-wide jukebox room (stjukebox flavor only). Owns the {@link JukeboxRoomClient}
 * wired to OkHttp, a background {@link HandlerThread} for room setup/reconnect work and
 * SharedPreferences persistence. "play" messages open the video through the regular
 * {@link PlaybackPresenter} on the main thread. The room keeps running when activities
 * come and go.
 *
 * {@link #start()} is idempotent and self-healing: a live connection is reused, a dead
 * client/thread/socket is rebuilt/reconnected, so re-entering the join screen can never
 * leave the room stalled. The {@link ClientFactory}/{@link Executor} seams exist for
 * unit tests only.
 */
public final class JukeboxRoom {
    private static final String LOG_TAG = "JukeboxRoom";

    public interface Listener {
        /** room/code/joinUrl changed (or became known). */
        void onRoomUpdated();
        void onStatusChanged(String status);
        void onStateChanged(String nowPlaying);

        /** Host popups setting changed (last "state" message). */
        default void onPopupsChanged(boolean enabled) {
        }
    }

    /** Builds the room client (transport stack included) running on {@code thread}. */
    interface ClientFactory {
        JukeboxRoomClient build(HandlerThread thread, JukeboxRoomClient.Listener listener);
    }

    /** Runs room setup/reconnect work off the main thread. */
    interface Executor {
        void post(Runnable r);
    }

    private static volatile JukeboxRoom sInstance;

    private final Context mAppContext;
    private final String mOrigin;
    private final String mToken;
    private final ClientFactory mClientFactory;
    private final Executor mExecutor;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final JukeboxRoomClient.Listener mClientListener = new JukeboxRoomClient.Listener() {
        @Override
        public void onRoomReady(final String room, final String code, final String joinUrl) {
            mMainHandler.post(() -> {
                mRoom = room;
                mCode = code;
                mJoinUrl = joinUrl;
                for (Listener listener : mListeners) {
                    listener.onRoomUpdated();
                }
            });
        }

        @Override
        public void onPlay(String songId, final String videoId, final String title) {
            // Play means a room song is set. Do this before openVideo so autoplay
            // suppression is already on when the player loads that song.
            JukeboxMode.setSongSet(songId != null && videoId != null);
            mMainHandler.post(() -> {
                mNowPlaying = title;
                if (!JukeboxForeground.isAppInForeground()) {
                    // Never take over the TV (issue #3): another app is in use, so
                    // only update state (song flags above, now-playing here). The
                    // song opens when the user returns: re-entering the join screen
                    // or resuming the player re-runs the controller's resume check
                    // in the foreground.
                    JukeboxLog.i(LOG_TAG, "play " + videoId + " while backgrounded: deferred"
                            + " (state updated, no openVideo)");
                } else {
                    // Open the video BEFORE notifying the listeners: onStateChanged
                    // runs the controller's resume check, which must already see this
                    // load in flight (onNewVideo) — or it would open the same video a
                    // second time, cancelling this load. Issue #6 (cold start): seek
                    // to the room's current position computed from the state snapshot
                    // (song startedAt + server time elapsed); -1 (unknown) keeps the
                    // plain start-at-0 open. The marker is only dropped here when that
                    // open did not start a player (app backgrounded between the check
                    // above and the launch). A player that has not attached yet is
                    // still a normal pending load.
                    PlaybackPresenter presenter = PlaybackPresenter.instance(mAppContext);
                    JukeboxRoomController controller = presenter.getController(JukeboxRoomController.class);
                    // 2505: the song's "state" snapshot (which the server sends
                    // before the bridge's "play") already opens it when the player
                    // is stopped. Opening the same video again would cancel that
                    // load — exactly once, whichever came first.
                    if (controller != null && controller.isRoomSongOnItsWay(videoId)) {
                        JukeboxLog.i(LOG_TAG, "play " + videoId
                                + ": already loading/loaded from its state snapshot (no second openVideo)");
                    } else {
                        long posMs = getRoomPositionMs(videoId);
                        if (posMs >= 0) {
                            JukeboxLog.i(LOG_TAG, "play " + videoId + ": opening at the room position "
                                    + posMs + "ms (snapshot startedAt + server time elapsed)");
                            presenter.openVideo(videoId, false, posMs, false);
                        } else {
                            presenter.openVideo(videoId);
                        }
                    }
                    if (!JukeboxForeground.isAppInForeground()) {
                        if (controller != null) {
                            controller.clearLoadThatNeverStarted();
                        }
                    }
                }
                for (Listener listener : mListeners) {
                    listener.onStateChanged(title);
                }
            });
        }

        @Override
        public void onStatus(final String status) {
            // Closed/stopped/idle paths clear the client song before this runs.
            syncSongFlag();
            mMainHandler.post(() -> {
                mStatus = status;
                for (Listener listener : mListeners) {
                    listener.onStatusChanged(status);
                }
            });
        }

        @Override
        public void onState(final String nowPlayingTitle, final int listeners) {
            // A state with no current song (nowPlaying null) clears the client song first.
            syncSongFlag();
            mMainHandler.post(() -> {
                mNowPlaying = nowPlayingTitle;
                for (Listener listener : mListeners) {
                    listener.onStateChanged(nowPlayingTitle);
                }
            });
        }

        @Override
        public void onPopups(final boolean enabled) {
            mMainHandler.post(() -> {
                mPopupsEnabled = enabled;
                for (Listener listener : mListeners) {
                    listener.onPopupsChanged(enabled);
                }
            });
        }
    };

    private HandlerThread mThread;
    private Handler mThreadHandler;
    private JukeboxRoomClient mClient;
    /** True while a client.start() is posted but hasn't run yet (async executor). */
    private volatile boolean mStartPending;
    private volatile boolean mActive;
    private volatile String mRoom;
    private volatile String mCode;
    private volatile String mJoinUrl;
    private volatile String mStatus;
    private volatile String mNowPlaying;
    private volatile boolean mPopupsEnabled;

    public static JukeboxRoom instance(Context context) {
        JukeboxRoom room = sInstance;
        if (room == null) {
            synchronized (JukeboxRoom.class) {
                room = sInstance;
                if (room == null) {
                    room = new JukeboxRoom(context.getApplicationContext(), null, null);
                    sInstance = room;
                }
            }
        }
        return room;
    }

    /** Inert check that never instantiates the room (used by the playback controller). */
    public static boolean isRoomActive() {
        JukeboxRoom room = sInstance;
        return room != null && room.mActive;
    }

    JukeboxRoom(Context appContext, ClientFactory clientFactory, Executor executor) {
        mAppContext = appContext;
        mOrigin = appContext.getString(R.string.jukebox_origin);
        String token = appContext.getString(R.string.jukebox_bridge_token);
        mToken = token == null ? "" : token;
        mClientFactory = clientFactory != null ? clientFactory : this::buildRealClient;
        mExecutor = executor != null ? executor : this::postToThreadHandler;
    }

    private JukeboxRoomClient buildRealClient(HandlerThread thread, JukeboxRoomClient.Listener listener) {
        OkHttpClient httpClient = new OkHttpClient.Builder().build();
        JukeboxRoomClient client = new JukeboxRoomClient(
                mOrigin,
                new OkHttpTransport(httpClient),
                new OkHttpHttp(httpClient),
                new HandlerScheduler(thread.getLooper()),
                new PrefsStore(mAppContext),
                listener,
                mToken);
        // Phone volume control (slice 2): any room member's Vol-/Mute/Vol+
        // steps the TV volume, with the on-screen volume bar (FLAG_SHOW_UI).
        client.setVolumeControl(new AudioManagerVolumeControl(mAppContext));
        return client;
    }

    /**
     * {@link JukeboxRoomClient.VolumeControl} backed by the system AudioManager:
     * the music stream, one step at a time, always showing the on-screen
     * volume bar. A null AudioManager (no audio service) is a no-op, never a crash.
     */
    private static final class AudioManagerVolumeControl implements JukeboxRoomClient.VolumeControl {
        private final Context mAppContext;

        AudioManagerVolumeControl(Context appContext) {
            mAppContext = appContext;
        }

        @Override
        public void raise() {
            adjust(AudioManager.ADJUST_RAISE);
        }

        @Override
        public void lower() {
            adjust(AudioManager.ADJUST_LOWER);
        }

        @Override
        public void toggleMute() {
            adjust(AudioManager.ADJUST_TOGGLE_MUTE);
        }

        private void adjust(int direction) {
            AudioManager audioManager =
                    (AudioManager) mAppContext.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                audioManager.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
            }
        }
    }

    private void postToThreadHandler(Runnable r) {
        Handler handler = mThreadHandler;
        if (handler != null) {
            handler.post(r);
        }
    }

    /**
     * Starts (or re-attaches to) the room. Idempotent and self-healing: keeps a live
     * client/connection, rebuilds the client (and its thread) when it is dead, and
     * reconnects a dead socket immediately (see {@link JukeboxRoomClient#start()}).
     * A {@code client.start()} that is still queued on the room thread (e.g. onStart
     * racing onCreate) is never posted twice and never mistaken for a dead client.
     * Listeners are re-notified with the current room state afterwards.
     */
    public synchronized void start() {
        String reason = rebuildReason();
        if (reason != null) {
            JukeboxLog.i(LOG_TAG, "start origin=" + mOrigin + ": " + reason + ", rebuilding room client");
            final JukeboxRoomClient old = mClient;
            if (old != null) {
                old.clearCurrentSong();
                old.stop();
            }
            if (mThread != null) {
                mThread.quitSafely();
                mThread = null;
            }
            mThreadHandler = null;
            mClient = null;
            // Any pending start belonged to the old thread/client; they're gone.
            mStartPending = false;
            mThread = new HandlerThread("JukeboxRoom");
            mThread.start();
            mThreadHandler = new Handler(mThread.getLooper());
            mClient = mClientFactory.build(mThread, mClientListener);
        } else {
            JukeboxLog.i(LOG_TAG, "start origin=" + mOrigin
                    + ": client alive (connected=" + mClient.isConnected() + "), reusing"
                    + (mClient.isConnected() ? " live connection" : " (reconnect if socket died)"));
        }
        mActive = true;
        JukeboxMode.setRoomActive(true);
        // Flag tracks the current song, not the socket. A fresh room is idle until "play".
        syncSongFlag();
        final JukeboxRoomClient client = mClient;
        if (mStartPending) {
            // A client.start() is still queued on the room thread (e.g. onStart raced
            // onCreate): posting another could cancel its in-flight handshake or run
            // a redundant room setup. The queued start does the healing.
            JukeboxLog.i(LOG_TAG, "start: client start already pending, skipping duplicate start");
        } else {
            mStartPending = true;
            // Room setup does blocking HTTP: keep it off the main thread.
            mExecutor.post(() -> {
                try {
                    client.start();
                } finally {
                    mStartPending = false;
                }
            });
        }
        // Rebind listeners/UI to the current room state (join screen, badge, overlay).
        mMainHandler.post(this::notifyRebind);
    }

    /** @return why the client/thread must be rebuilt, or null when it is alive. */
    private String rebuildReason() {
        if (mThread == null || !mThread.isAlive()) {
            return "room thread dead";
        }
        if (mClient == null) {
            return "no client";
        }
        if (mStartPending) {
            // start() was posted but hasn't run yet: don't mistake the not-yet-running
            // client for a dead one and rebuild (which would cancel the pending
            // start's handshake or create a duplicate room).
            return null;
        }
        if (!mClient.isRunning()) {
            return "client stopped";
        }
        return null;
    }

    private void notifyRebind() {
        String room = mRoom;
        String code = mCode;
        String joinUrl = mJoinUrl;
        String status = mStatus;
        String nowPlaying = mNowPlaying;
        boolean popups = mPopupsEnabled;
        for (Listener listener : mListeners) {
            listener.onRoomUpdated();
            listener.onStatusChanged(status);
            listener.onStateChanged(nowPlaying);
            listener.onPopupsChanged(popups);
        }
    }

    public synchronized void stop() {
        JukeboxLog.i(LOG_TAG, "stop");
        mActive = false;
        JukeboxMode.setRoomActive(false);
        final JukeboxRoomClient client = mClient;
        if (client != null) {
            // Drop the song before the async stop, so a restart doesn't look "now playing".
            client.clearCurrentSong();
            mExecutor.post(client::stop);
        }
        JukeboxMode.setSongSet(false);
        if (mPopupsEnabled) {
            mPopupsEnabled = false;
            mMainHandler.post(() -> {
                for (Listener listener : mListeners) {
                    listener.onPopupsChanged(false);
                }
            });
        }
    }

    public boolean isActive() {
        return mActive;
    }

    /** Result callback for {@link #joinByCode(String, JoinCallback)} (main thread). */
    public interface JoinCallback {
        void onJoined();

        void onJoinFailed(JukeboxRoomClient.JoinError error);
    }

    /**
     * Joins the room a 6-char code names (issue #41), on the room thread.
     * The callback runs on the main thread. See
     * {@link JukeboxRoomClient#joinRoomByCode(String)}.
     */
    public void joinByCode(String code, JoinCallback callback) {
        mExecutor.post(() -> {
            JukeboxRoomClient client = mClient;
            if (client == null) {
                // No client yet: the join screen always starts the room before
                // the user can tap anything, so this is a programming error —
                // fail as a network error rather than crashing.
                mMainHandler.post(() -> callback.onJoinFailed(JukeboxRoomClient.JoinError.NETWORK));
                return;
            }
            try {
                client.joinRoomByCode(code);
                mMainHandler.post(callback::onJoined);
            } catch (JukeboxRoomClient.JoinException e) {
                mMainHandler.post(() -> callback.onJoinFailed(e.error));
            }
        });
    }

    /** Returns to the TV's own room after a join-by-code (issue #41), on the room thread. */
    public void backToOwnRoom() {
        mExecutor.post(() -> {
            JukeboxRoomClient client = mClient;
            if (client != null) {
                client.backToOwnRoom();
            }
        });
    }

    /** True while the current room is a joined room, not the TV's own room. */
    public boolean isJoinedRoom() {
        JukeboxRoomClient client = mClient;
        return client != null && client.isJoinedRoom();
    }

    public void addListener(Listener listener) {
        mListeners.addIfAbsent(listener);
    }

    public void removeListener(Listener listener) {
        mListeners.remove(listener);
    }

    public String getOrigin() {
        return mOrigin;
    }

    public String getRoom() {
        return mRoom;
    }

    public String getCode() {
        return mCode;
    }

    public String getJoinUrl() {
        return mJoinUrl;
    }

    public String getStatus() {
        return mStatus;
    }

    public String getNowPlaying() {
        return mNowPlaying;
    }

    /** True while the host enabled pop-ups in the latest room "state" (default off). */
    public boolean isPopupsEnabled() {
        return mPopupsEnabled;
    }

    /** Mirrors {@link JukeboxRoomClient}'s current song onto {@link JukeboxMode}. */
    private void syncSongFlag() {
        JukeboxMode.setSongSet(getCurrentVideoId() != null);
    }

    /** Video id of the song the room currently wants playing, or null when none. */
    public String getCurrentVideoId() {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive) {
            return null;
        }
        return client.getCurrentVideoId();
    }

    /** Song id of the song the room currently wants playing, or null when none. */
    public String getCurrentSongId() {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive) {
            return null;
        }
        return client.getCurrentSongId();
    }

    /**
     * True while the current song id came from a "state" snapshot, not from a
     * "play" message: the song's own "play" is still awaited and stays the only
     * instruction to open its video.
     */
    public boolean isSongFromState() {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive) {
            return false;
        }
        return client.isSongFromState();
    }

    /**
     * Estimated room playback position of {@code videoId} (the current room
     * song), computed from the latest "state" snapshot (song startedAt/paused
     * plus the server clock, advancing with elapsed time) — see
     * {@link JukeboxRoomClient#roomPositionMs(String)}. {@code -1} when
     * unknown: callers then keep their usual behavior.
     */
    public long getRoomPositionMs(String videoId) {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive || videoId == null) {
            return -1L;
        }
        return client.roomPositionMs(videoId);
    }

    /**
     * Duration of the latest position snapshot for {@code videoId}, or
     * {@code -1} when unknown. See {@link JukeboxRoomClient#snapshotDurationMs}.
     */
    public long getSnapshotDurationMs(String videoId) {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive || videoId == null) {
            return -1L;
        }
        return client.snapshotDurationMs(videoId);
    }

    /**
     * True when the latest position snapshot names {@code videoId} and the
     * host has that song paused. False when unknown, so callers keep forcing
     * playback. See {@link JukeboxRoomClient#isSnapshotPaused(String)}.
     */
    public boolean isSnapshotPaused(String videoId) {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive || videoId == null) {
            return false;
        }
        return client.isSnapshotPaused(videoId);
    }

    /** See {@link JukeboxRoomClient#songEnded(String)}. */
    public void songEnded(String videoId) {
        songEnded(videoId, -1L);
    }

    /** See {@link JukeboxRoomClient#songEnded(String, long)}. {@code positionMs} is logged with the send. */
    public void songEnded(String videoId, long positionMs) {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive) {
            return;
        }
        client.songEnded(videoId, positionMs);
    }

    /** See {@link JukeboxRoomClient#reportPlaying(String, Integer, Integer, String)}. */
    public void reportPlaying(String videoId, Integer durationSec, Integer positionSec, String state) {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive) {
            return;
        }
        client.reportPlaying(videoId, durationSec, positionSec, state);
    }

    /** See {@link JukeboxRoomClient#reportProgress(String, Integer, Integer)}. */
    public void reportProgress(String videoId, Integer durationSec, Integer positionSec) {
        JukeboxRoomClient client = mClient;
        if (client == null || !mActive) {
            return;
        }
        client.reportProgress(videoId, durationSec, positionSec);
    }
}
