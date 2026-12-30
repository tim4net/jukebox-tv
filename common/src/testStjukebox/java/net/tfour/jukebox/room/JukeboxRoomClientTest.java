package net.tfour.jukebox.room;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class JukeboxRoomClientTest {
    static final String ORIGIN = "https://jukebox.example";
    static final String V1 = "dQw4w9WgXcQ", V2 = "9bZkp7q19f0";

    static class FakeTransport implements JukeboxRoomClient.Transport {
        final List<String> sent = new ArrayList<>();
        final List<String> urls = new ArrayList<>();
        Callbacks cb;
        boolean up;
        public void connect(String url, Callbacks c) { urls.add(url); cb = c; }
        public boolean send(String text) { if (!up) return false; sent.add(text); return true; }
        public void close() { up = false; }
        void open() { up = true; cb.onOpen(); }
        void drop() { up = false; cb.onFailure(new IOException("x")); }
        void msg(String s) { cb.onMessage(s); }
        int count(String type) throws Exception {
            int n = 0;
            for (String s : sent) if (type.equals(new JSONObject(s).getString("t"))) n++;
            return n;
        }
        JSONObject only(String type) throws Exception {
            JSONObject found = null;
            int n = 0;
            for (String s : sent) {
                JSONObject o = new JSONObject(s);
                if (type.equals(o.getString("t"))) { found = o; n++; }
            }
            assertEquals(1, n);
            return found;
        }
    }

    static class FakeHttp implements JukeboxRoomClient.Http {
        final List<String> posts = new ArrayList<>();
        final List<String> joinPosts = new ArrayList<>();
        String stateResponse; boolean stateFails; boolean stateTransient; boolean createFails;
        String joinResponse; boolean joinFails404; boolean joinFails429; boolean joinFailsNetwork;
        int created;
        public String postJson(String url, String body) throws IOException {
            if (url.endsWith("/api/join")) {
                joinPosts.add(body);
                if (joinFails404) throw new JukeboxRoomClient.HttpStatusException(404);
                if (joinFails429) throw new JukeboxRoomClient.HttpStatusException(429);
                if (joinFailsNetwork) throw new IOException("offline");
                return joinResponse != null ? joinResponse : "{\"room\":\"joinedroomid1234567890\"}";
            }
            if (createFails) {
                throw new IOException("offline");
            }
            posts.add(url);
            created++;
            return "{\"room\":\"room" + created + "\",\"code\":\"CODE" + created + "\"}";
        }
        public String get(String url) throws IOException {
            if (stateFails) throw new JukeboxRoomClient.HttpStatusException(404);
            if (stateTransient) throw new IOException("offline");
            return stateResponse;
        }
    }

    static class FakeScheduler implements JukeboxRoomClient.Scheduler {
        final List<Runnable> tasks = new ArrayList<>();
        final List<Long> delays = new ArrayList<>();
        public void schedule(Runnable r, long d) { tasks.add(r); delays.add(d); }
        public void cancelAll() { tasks.clear(); }
        void runAll() { List<Runnable> t = new ArrayList<>(tasks); tasks.clear(); for (Runnable r : t) r.run(); }
    }

    static class MapStore implements JukeboxRoomClient.Store {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { if (v == null) m.remove(k); else m.put(k, v); }
    }

    static class Rec implements JukeboxRoomClient.Listener {
        final List<String> plays = new ArrayList<>();
        String room, code, joinUrl, status, np; int listeners;
        public void onRoomReady(String r, String c, String j) { room = r; code = c; joinUrl = j; }
        public void onPlay(String s, String v, String t) { plays.add(v); }
        public void onStatus(String s) { status = s; }
        public void onState(String n, int l) { np = n; listeners = l; }
    }

    FakeTransport t; FakeHttp http; FakeScheduler sch; MapStore store; Rec rec; JukeboxRoomClient c;

    static String play(String songId, String videoId) {
        return "{\"t\":\"play\",\"song\":{\"songId\":\"" + songId + "\",\"videoId\":\"" + videoId + "\",\"title\":\"T " + songId + "\",\"durationMs\":null}}";
    }

    static String state(String songId, String videoId) {
        return "{\"t\":\"state\",\"room\":\"room1\",\"nowPlaying\":{\"songId\":\"" + songId
                + "\",\"videoId\":\"" + videoId + "\",\"title\":\"T " + songId
                + "\"},\"queue\":[],\"listeners\":1}";
    }

    @Before
    public void setUp() {
        t = new FakeTransport(); http = new FakeHttp(); sch = new FakeScheduler(); store = new MapStore(); rec = new Rec();
        c = new JukeboxRoomClient(ORIGIN, t, http, sch, store, rec, "");
    }

    @Test
    public void secondStartReusesLiveConnection() throws Exception {
        c.start();
        t.open();
        assertEquals("Connected", rec.status);
        c.start(); // re-entry with a live socket: keep it, no reconnect
        assertEquals(1, t.urls.size());
        assertEquals(1, t.count("bridge-hello"));
        assertEquals("Connected", rec.status);
        assertTrue(c.isRunning());
    }

    @Test
    public void startAfterSocketDiedReconnectsImmediately() {
        c.start();
        t.open();
        t.drop(); // socket dead; reconnect scheduled with backoff
        assertEquals(1, t.urls.size());
        c.start(); // re-entry heals: reconnect now, without waiting for the backoff
        assertEquals(2, t.urls.size());
        t.open();
        assertEquals("Connected", rec.status);
    }

    @Test
    public void secondStartWhileHandshakeInFlightDoesNotCancelIt() {
        c.start(); // socket connect initiated, handshake not yet complete
        assertEquals(1, t.urls.size());
        c.start(); // re-entry while the handshake is in flight: must be a no-op
        assertEquals(1, t.urls.size()); // no cancel+reconnect of the in-flight attempt
        t.open(); // the original handshake completes normally
        assertEquals("Connected", rec.status);
        assertEquals(1, t.urls.size());
        assertTrue(c.isConnected());
    }

    @Test
    public void startAfterFailedInitialSetupHealsInsteadOfWedging() {
        http.createFails = true;
        c.start(); // room creation fails: setup retry scheduled, no room yet
        assertEquals(0, t.urls.size());
        assertEquals(1, sch.tasks.size());
        http.createFails = false;
        c.start(); // re-entry must re-run the setup, not the no-op connectSocket()
        assertEquals(1, t.urls.size()); // room created and socket connect started
        assertEquals("wss://jukebox.example/api/r/room1/ws", t.urls.get(0));
        assertTrue(sch.tasks.isEmpty()); // stale retry cancelled, nothing wedged
        t.open();
        assertEquals("Connected", rec.status);
        assertEquals("room1", store.get("room"));
    }

    @Test
    public void startAfterClosedSetupsNewRoomInsteadOfStaleConnect() {
        c.start(); t.open();
        t.msg("{\"t\":\"closed\",\"room\":\"room1\"}");
        c.start(); // heal before the scheduled retry fires: must not connect room1
        assertEquals(2, http.posts.size()); // a NEW room was created
        assertEquals("wss://jukebox.example/api/r/room2/ws", t.urls.get(1));
    }

    @Test
    public void popupWiringTracksRoomAndVideoIdAcrossReconnect() {
        c.start();
        t.open();
        assertEquals("room1", rec.room);
        t.msg(play("s1", V1));
        assertEquals(V1, c.getCurrentVideoId());
        t.drop();
        sch.runAll(); // reconnect
        t.open();
        assertEquals("room1", rec.room); // room id survives the reconnect
        t.msg(play("s2", V2)); // server re-delivers the current song after the ack
        assertEquals(V2, c.getCurrentVideoId());
        assertEquals("room1", rec.room);
    }

    @Test
    public void createsRoomConnectsAndSaysHello() throws Exception {
        c.start();
        assertEquals(ORIGIN + "/api/rooms", http.posts.get(0));
        assertEquals("room1", rec.room);
        assertEquals("CODE1", rec.code);
        assertEquals(ORIGIN + "/r/room1", rec.joinUrl);
        assertEquals("wss://jukebox.example/api/r/room1/ws", t.urls.get(0));
        assertEquals("room1", store.get("room"));
        t.open();
        assertEquals(1, t.count("bridge-hello"));
        assertEquals("Connected", rec.status);
    }

    @Test
    public void reusesLiveSavedRoomAndReplacesDeadOne() {
        store.put("room", "saved"); store.put("code", "SAVED1");
        http.stateResponse = "{\"room\":\"saved\",\"queue\":[]}";
        c.start();
        assertTrue(http.posts.isEmpty());
        assertEquals("SAVED1", rec.code);

        setUp();
        store.put("room", "saved"); store.put("code", "SAVED1");
        http.stateFails = true;
        c.start();
        assertEquals(1, http.posts.size());
        assertEquals("CODE1", rec.code);
    }

    @Test
    public void transientStateCheckErrorKeepsSavedRoom() {
        store.put("room", "saved"); store.put("code", "SAVED1");
        http.stateTransient = true;
        c.start();
        assertTrue(http.posts.isEmpty());
        assertEquals("SAVED1", rec.code);
        assertEquals("wss://jukebox.example/api/r/saved/ws", t.urls.get(0));
    }

    @Test
    public void opensEachSongInRoomOrderAndDedupes() {
        c.start(); t.open();
        t.msg(play("s1", V1));
        t.msg(play("s1", V1)); // repeat (e.g. after state churn) must not reopen
        t.msg(play("s2", V2));
        assertEquals(java.util.Arrays.asList(V1, V2), rec.plays);
    }

    @Test
    public void ignoresInvalidVideoId() {
        c.start(); t.open();
        t.msg(play("s1", "bad<id>"));
        assertTrue(rec.plays.isEmpty());
    }

    @Test
    public void songEndSendsEndedExactlyOnceAndOnlyForCurrentSong() throws Exception {
        c.start(); t.open();
        t.msg(play("s1", V1));
        c.songEnded(V2); // some other (non-room) video ended
        assertEquals(0, t.count("ended"));
        c.songEnded(V1);
        c.songEnded(V1);
        JSONObject ended = t.only("ended");
        assertEquals("s1", ended.getString("songId"));
        assertEquals(V1, ended.getString("videoId"));
    }

    @Test
    public void offlineEndIsSentAfterReconnectIfServerStillOnThatSong() throws Exception {
        c.start(); t.open();
        t.msg(play("s1", V1));
        t.drop();
        c.songEnded(V1);
        assertEquals(0, t.count("ended"));
        sch.runAll(); // reconnect
        t.open();
        t.msg(play("s1", V1)); // server's post-ack play: still s1
        JSONObject ended = t.only("ended");
        assertEquals("s1", ended.getString("songId"));
        assertEquals(V1, ended.getString("videoId"));
        assertEquals(1, rec.plays.size()); // not reopened
    }

    @Test
    public void offlineEndIsDroppedIfServerAlreadyAdvanced() throws Exception {
        c.start(); t.open();
        t.msg(play("s1", V1));
        t.drop();
        c.songEnded(V1);
        sch.runAll(); t.open();
        t.msg(play("s2", V2)); // server auto-advanced while we were away
        assertEquals(0, t.count("ended"));
        assertEquals(java.util.Arrays.asList(V1, V2), rec.plays);
    }

    @Test
    public void reconnectBacksOffExponentiallyCappedAt30s() {
        c.start();
        for (int i = 0; i < 8; i++) { t.drop(); sch.runAll(); }
        assertEquals(Long.valueOf(1000), sch.delays.get(0));
        assertEquals(Long.valueOf(2000), sch.delays.get(1));
        assertEquals(Long.valueOf(4000), sch.delays.get(2));
        assertEquals(Long.valueOf(30000), sch.delays.get(7));
    }

    @Test
    public void reportPlayingOnlyForCurrentSong() throws Exception {
        c.start(); t.open();
        t.msg(play("s1", V1));
        c.reportPlaying(V2, 100, null, "playing");
        assertEquals(0, t.count("playing"));
        c.reportPlaying(V1, 213, null, "paused");
        JSONObject p = t.only("playing");
        assertEquals("s1", p.getString("songId"));
        assertEquals(V1, p.getString("videoId"));
        assertEquals(213, p.getInt("durationSec"));
        assertFalse(p.has("positionSec"));
        assertEquals("paused", p.getString("state"));
    }

    @Test
    public void reportProgressOnlyForCurrentSong() throws Exception {
        c.start(); t.open();
        t.msg(play("s1", V1));
        c.reportProgress(V2, 100, 5);
        assertEquals(0, t.count("progress"));
        c.reportProgress(V1, 213, 40);
        JSONObject p = t.only("progress");
        assertEquals("s1", p.getString("songId"));
        assertEquals(V1, p.getString("videoId"));
        assertEquals(213, p.getInt("durationSec"));
        assertEquals(40, p.getInt("positionSec"));
        assertFalse(p.has("state"));
    }

    @Test
    public void bridgeTokenIsAttachedToPlaybackMessages() throws Exception {
        c = new JukeboxRoomClient(ORIGIN, t, http, sch, store, rec, "bridge-tok");
        c.start(); t.open();
        t.msg(play("s1", V1));
        c.reportPlaying(V1, 10, 1, "playing");
        c.reportProgress(V1, 10, 2);
        c.songEnded(V1);
        for (String type : new String[]{"bridge-hello", "playing", "progress", "ended"}) {
            JSONObject m = t.only(type);
            assertEquals("bridge-tok", m.getString("token"));
            if (!"bridge-hello".equals(type)) {
                assertEquals("s1", m.getString("songId"));
                assertEquals(V1, m.getString("videoId"));
            }
        }
    }

    @Test
    public void closedRoomIsForgottenAndReplaced() {
        c.start(); t.open();
        t.msg("{\"t\":\"closed\",\"room\":\"room1\"}");
        assertNull(store.get("room")); // forgotten immediately, no HTTP on the socket thread
        assertEquals(1, http.posts.size());
        sch.runAll(); // scheduled setup creates the new room
        assertEquals("room2", store.get("room"));
        assertEquals("CODE2", rec.code);
    }

    @Test
    public void stopPreventsReconnect() {
        c.start(); t.open();
        c.stop();
        assertTrue(sch.tasks.isEmpty());
        assertEquals("Stopped", rec.status);
    }

    // Join existing room (issue #41): POST /api/join resolves the code, the
    // TV screens the joined room, and its own room is remembered for the way back.

    @Test
    public void joinByCodeSwitchesRoomAndRemembersOwnRoom() throws Exception {
        c.start(); t.open();
        assertEquals("room1", rec.room);
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        c.joinRoomByCode("taught"); // lowercase: normalized like the server matches it
        assertEquals(1, http.joinPosts.size());
        assertTrue(http.joinPosts.get(0).contains("\"TAUGHT\""));
        assertEquals("joinedroomid1234567890", rec.room);
        assertEquals("TAUGHT", rec.code);
        assertEquals(ORIGIN + "/r/joinedroomid1234567890", rec.joinUrl);
        assertEquals("wss://jukebox.example/api/r/joinedroomid1234567890/ws", t.urls.get(1));
        assertEquals("joinedroomid1234567890", store.get("room"));
        assertEquals("TAUGHT", store.get("code"));
        assertEquals("room1", store.get("own_room"));
        assertEquals("CODE1", store.get("own_code"));
        assertTrue(c.isJoinedRoom());
        t.open();
        assertEquals("Connected", rec.status);
        assertEquals(2, t.count("bridge-hello")); // the joined room got its own hello
    }

    @Test
    public void joinByCodeUnknownCodeKeepsCurrentRoom() {
        c.start(); t.open();
        http.joinFails404 = true;
        try {
            c.joinRoomByCode("TAUGHT");
            fail("unknown code must fail");
        } catch (JukeboxRoomClient.JoinException e) {
            assertEquals(JukeboxRoomClient.JoinError.NOT_FOUND, e.error);
        }
        assertEquals("room1", rec.room);
        assertEquals("room1", store.get("room"));
        assertEquals(1, t.urls.size()); // no reconnect
        assertFalse(c.isJoinedRoom());
    }

    @Test
    public void joinByCodeRateLimitedKeepsCurrentRoom() {
        c.start(); t.open();
        http.joinFails429 = true;
        try {
            c.joinRoomByCode("TAUGHT");
            fail("rate-limited join must fail");
        } catch (JukeboxRoomClient.JoinException e) {
            assertEquals(JukeboxRoomClient.JoinError.RATE_LIMITED, e.error);
        }
        assertEquals("room1", rec.room);
        assertEquals(1, t.urls.size());
    }

    @Test
    public void joinByCodeInvalidCodeDoesNoHttp() {
        c.start(); t.open();
        for (String bad : new String[]{"ABC", "TAUGHT1", "TAUGH0", "", "   ", null}) {
            try {
                c.joinRoomByCode(bad);
                fail("invalid code must fail: " + bad);
            } catch (JukeboxRoomClient.JoinException e) {
                assertEquals(JukeboxRoomClient.JoinError.INVALID_CODE, e.error);
            }
        }
        assertTrue(http.joinPosts.isEmpty());
        assertEquals("room1", rec.room);
    }

    @Test
    public void joinByCodeNetworkFailureKeepsCurrentRoom() {
        c.start(); t.open();
        http.joinFailsNetwork = true;
        try {
            c.joinRoomByCode("TAUGHT");
            fail("offline join must fail");
        } catch (JukeboxRoomClient.JoinException e) {
            assertEquals(JukeboxRoomClient.JoinError.NETWORK, e.error);
        }
        assertEquals("room1", rec.room);
        assertEquals(1, t.urls.size());
    }

    @Test
    public void joinByCodeMalformedResponseIsNetworkError() {
        c.start(); t.open();
        http.joinResponse = "{}";
        try {
            c.joinRoomByCode("TAUGHT");
            fail("malformed join response must fail");
        } catch (JukeboxRoomClient.JoinException e) {
            assertEquals(JukeboxRoomClient.JoinError.NETWORK, e.error);
        }
        assertEquals("room1", rec.room);
    }

    @Test
    public void backToOwnRoomReturnsToOwnRoom() throws Exception {
        c.start(); t.open();
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        c.joinRoomByCode("TAUGHT");
        assertTrue(c.isJoinedRoom());
        http.stateResponse = "{\"room\":\"room1\",\"queue\":[]}";
        assertTrue(c.backToOwnRoom());
        assertEquals("room1", rec.room);
        assertEquals("CODE1", rec.code);
        assertEquals("room1", store.get("room"));
        assertEquals("wss://jukebox.example/api/r/room1/ws", t.urls.get(2));
        assertFalse(c.isJoinedRoom());
        t.open();
        assertEquals("Connected", rec.status);
    }

    @Test
    public void backToOwnRoomWhenNotJoinedIsNoop() {
        c.start(); t.open();
        assertFalse(c.backToOwnRoom());
        assertEquals(1, http.posts.size());
        assertEquals(1, t.urls.size());
    }

    @Test
    public void restartRemembersJoinedRoom() {
        c.start(); t.open();
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        try {
            c.joinRoomByCode("TAUGHT");
        } catch (JukeboxRoomClient.JoinException e) {
            fail("join must succeed: " + e.error);
        }
        // Fresh client, same store: the joined room is reused, not recreated.
        setUp();
        store.put("room", "joinedroomid1234567890");
        store.put("code", "TAUGHT");
        store.put("own_room", "room1");
        store.put("own_code", "CODE1");
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        c.start();
        assertTrue(http.posts.isEmpty()); // no new room created
        assertEquals("joinedroomid1234567890", rec.room);
        assertEquals("TAUGHT", rec.code);
        assertTrue(c.isJoinedRoom());
        assertTrue(c.backToOwnRoom()); // the way back still works after a restart
        assertEquals("room1", rec.room);
    }

    @Test
    public void joinKeepsOriginalOwnRoomWhenJoiningAgain() throws Exception {
        c.start(); t.open();
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        c.joinRoomByCode("TAUGHT");
        http.joinResponse = "{\"room\":\"secondroomid1234567890\"}";
        http.stateResponse = "{\"room\":\"secondroomid1234567890\",\"queue\":[]}";
        c.joinRoomByCode("SECOND");
        assertEquals("secondroomid1234567890", rec.room);
        assertEquals("room1", store.get("own_room")); // still the first room, not TAUGHT's
        assertEquals("CODE1", store.get("own_code"));
        assertTrue(c.isJoinedRoom());
    }

    @Test
    public void joinedRoomClosedCreatesFreshOwnRoom() throws Exception {
        c.start(); t.open();
        http.stateResponse = "{\"room\":\"joinedroomid1234567890\",\"queue\":[]}";
        c.joinRoomByCode("TAUGHT");
        assertTrue(c.isJoinedRoom());
        t.msg("{\"t\":\"closed\",\"room\":\"joinedroomid1234567890\"}");
        assertNull(store.get("room")); // forgotten immediately, like an own room
        sch.runAll(); // scheduled setup creates the replacement room
        assertEquals(2, http.posts.size());
        assertEquals("room2", store.get("room"));
        assertEquals("room2", store.get("own_room")); // the fresh room is own now
        assertEquals("CODE2", rec.code);
        assertFalse(c.isJoinedRoom());
    }

    @Test
    public void createRoomSavesOwnRoom() {
        c.start();
        assertEquals("room1", store.get("own_room"));
        assertEquals("CODE1", store.get("own_code"));
        assertFalse(c.isJoinedRoom());
    }

    @Test
    public void stateUpdatesListener() {
        c.start(); t.open();
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"nowPlaying\":{\"title\":\"Hey\"},\"queue\":[],\"listeners\":4}");
        assertEquals("Hey", rec.np);
        assertEquals(4, rec.listeners);
    }

    @Test
    public void stateNowPlayingGivesLiveVideoIdAndFirstPlayStillOpens() {
        c.start(); t.open();
        // "state" with popups:true arrives BEFORE any "play": popups wiring must
        // already see the live videoId instead of skipping with vid=null.
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"popups\":true,\"nowPlaying\":{\"songId\":\"s1\",\"videoId\":\""
                + V1 + "\",\"title\":\"Hey\"},\"queue\":[],\"listeners\":2}");
        assertEquals(V1, c.getCurrentVideoId());
        t.msg(play("s1", V1)); // the id came from the snapshot: the play still opens it
        assertEquals(java.util.Arrays.asList(V1), rec.plays);
        t.msg(play("s1", V1)); // now it was seen via "play": deduplicated
        assertEquals(1, rec.plays.size());
    }

    @Test
    public void stateNowPlayingDoesNotOverrideCurrentPlaySong() {
        c.start(); t.open();
        t.msg(play("s1", V1));
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"nowPlaying\":{\"songId\":\"s2\",\"videoId\":\""
                + V2 + "\",\"title\":\"x\"},\"queue\":[],\"listeners\":1}");
        assertEquals(V1, c.getCurrentVideoId()); // "play" stays authoritative
        t.msg(play("s2", V2));
        assertEquals(V2, c.getCurrentVideoId());
        assertEquals(java.util.Arrays.asList(V1, V2), rec.plays);
    }

    @Test
    public void reconnectStateKeepsLiveVideoIdWhilePlayIsDeduplicated() {
        c.start(); t.open();
        t.msg(play("s1", V1));
        t.drop();
        sch.runAll(); // reconnect
        t.open();
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"popups\":true,\"nowPlaying\":{\"songId\":\"s1\",\"videoId\":\""
                + V1 + "\",\"title\":\"Hey\"},\"queue\":[],\"listeners\":1}");
        t.msg(play("s1", V1)); // re-delivered current song: deduplicated, not reopened
        assertEquals(1, rec.plays.size());
        assertEquals(V1, c.getCurrentVideoId()); // popups still see the live id
    }

    @Test
    public void adoptedStateSongIsFlaggedUntilItsPlayArrives() {
        c.start(); t.open();
        assertFalse(c.isSongFromState());
        t.msg("{\"t\":\"state\",\"room\":\"room1\",\"nowPlaying\":{\"songId\":\"s1\",\"videoId\":\""
                + V1 + "\",\"title\":\"Hey\"},\"queue\":[],\"listeners\":1}");
        assertTrue("snapshot id must be flagged as not-yet-played", c.isSongFromState());
        t.msg(play("s1", V1));
        assertFalse("the play cleared the flag", c.isSongFromState());
        assertEquals(java.util.Arrays.asList(V1), rec.plays);
    }

    @Test
    public void stateAfterEndedAdoptsNextSongAndItsPlayStillOpensIt() {
        c.start(); t.open();
        t.msg(play("s1", V1));
        c.songEnded(V1); // "ended" sent for s1; the songId stays current until the next "play"
        t.msg(state("s2", V2));
        assertEquals("an ended song must not block the snapshot's live id", V2, c.getCurrentVideoId());
        assertTrue(c.isSongFromState());
        t.msg(play("s2", V2));
        assertEquals("the state-sourced song's play still opens it", java.util.Arrays.asList(V1, V2), rec.plays);
        assertFalse(c.isSongFromState());
    }

    @Test
    public void songFromStateFieldIsVolatileForLockFreeMainThreadReads() throws Exception {
        // isSongFromState() is read without the lock from the Android main thread
        // (JukeboxRoomController.maybeResumeRoomSong) while the room thread writes
        // the flag: without volatile the read has no happens-before visibility.
        assertTrue("mSongFromState must be declared volatile",
                (JukeboxRoomClient.class.getDeclaredField("mSongFromState").getModifiers()
                        & Modifier.VOLATILE) != 0);
    }

    @Test
    public void playForDifferentSongClearsStateFlagAndThenDeduplicates() {
        c.start(); t.open();
        t.msg(state("s1", V1)); // snapshot adopts s1 before its play arrives
        assertTrue(c.isSongFromState());
        t.msg(play("s2", V2)); // s1 was skipped/replaced: the play is for a DIFFERENT song
        assertFalse("any accepted play makes the current song play-sourced", c.isSongFromState());
        assertEquals(java.util.Arrays.asList(V2), rec.plays);
        t.msg(play("s2", V2)); // reconnect re-delivery of s2: must deduplicate, not restart
        assertEquals(1, rec.plays.size());
        assertFalse(c.isSongFromState());
    }

    @Test
    public void staleStateAfterEndedDoesNotReadoptEndedSongOrReplayIt() {
        c.start(); t.open();
        t.msg(play("s1", V1));
        c.songEnded(V1); // "ended" sent for s1; the songId stays current until the server advances
        t.msg(state("s1", V1)); // stale snapshot (in flight before "ended") still on s1
        assertFalse("a snapshot must never re-flag an already-ended song", c.isSongFromState());
        t.msg(play("s1", V1)); // re-delivered play for the ended song: must not replay it
        assertEquals("the ended song must not be reopened", java.util.Arrays.asList(V1), rec.plays);
    }

    @Test
    public void skipOnlyLeavesAStartedRoomThatHasASongItHostsOnALiveSocket() throws Exception {
        long[] now = {0L};
        c.setClockForTests(() -> now[0]);

        c.skip();
        assertEquals("not started", 0, t.count("skip"));
        c.start();
        t.open();
        c.skip();
        assertEquals("connected but idle", 0, t.count("skip"));
        t.msg(play("s1", V1));
        store.put("own_room", "anotherroom000000000000");
        c.skip();
        assertEquals("a joined room", 0, t.count("skip"));
        store.put("own_room", "room1");
        c.skip();
        assertEquals("own room, song set, live socket", 1, t.count("skip"));
        now[0] += JukeboxRoomClient.SKIP_PRESS_WINDOW_MS;
        c.stop();
        c.skip();
        assertEquals("stopped", 1, t.count("skip"));
    }

    @Test
    public void newerSnapshotUpdatesStateAdoptedSongBeforeItsPlay() {
        c.start(); t.open();
        t.msg(state("s1", V1)); // snapshot #1 adopts s1
        t.msg(state("s2", V2)); // s1 was skipped before its play: snapshot #2 must win
        assertEquals("a state-sourced song must not block a newer snapshot", V2, c.getCurrentVideoId());
        assertTrue(c.isSongFromState());
        t.msg(play("s2", V2)); // the updated snapshot's song still opens on its own play
        assertEquals(java.util.Arrays.asList(V2), rec.plays);
        assertFalse(c.isSongFromState());
    }

    static String stateAt(String songId, String videoId, long startedAtMs, long serverNowMs) {
        return "{\"t\":\"state\",\"room\":\"room1\",\"now\":" + serverNowMs
                + ",\"nowPlaying\":{\"songId\":\"" + songId + "\",\"videoId\":\"" + videoId
                + "\",\"title\":\"T " + songId + "\",\"startedAt\":" + startedAtMs
                + ",\"paused\":false,\"durationMs\":267500},\"queue\":[],\"listeners\":1}";
    }

    @Test
    public void laggingSnapshotIsRejectedWithoutAdoptingSongOrClobberingPosition() {
        ShadowLog.clear();
        c.start(); t.open();
        long t1 = 1_700_000_000_000L;
        long t2 = t1 + 150_000L;
        t.msg(stateAt("s1", V1, t1, t1 + 5_000L));
        t.msg(stateAt("s2", V2, t2, t2 + 5_000L));
        assertEquals(V2, c.getCurrentVideoId());

        // Older different song: rejected before position capture, adoption, or listener update.
        t.msg(stateAt("s1", V1, t1, t1 + 10_000L));
        assertEquals(V2, c.getCurrentVideoId());
        assertEquals("s2", c.getCurrentSongId());
        assertEquals("T s2", rec.np);
        assertTrue("current song position survives lagging snapshot", c.roomPositionMs(V2) >= 0L);
        assertEquals("lagging snapshot position is not recorded", -1L, c.roomPositionMs(V1));
        boolean sawLog = false;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if ("JukeboxRoom".equals(item.tag) && item.msg != null && item.msg.contains("lagging snapshot")) {
                sawLog = true;
                break;
            }
        }
        assertTrue("rejection must be logged under JukeboxRoom", sawLog);

        // Same song (equal or smaller startedAt) and non-positive startedAt keep existing behavior.
        t.msg(stateAt("s2", V2, t2, t2 + 10_000L));
        assertEquals(V2, c.getCurrentVideoId());
        t.msg(stateAt("s2", V2, t1, t2 + 11_000L)); // same songId, older startedAt -> accepted & updates position
        assertTrue("same-song snapshot updates room position", c.roomPositionMs(V2) >= 150_000L);
        // Restore t2, then verify zero startedAt on same song neither rejects nor clears t2.
        t.msg(stateAt("s2", V2, t2, t2 + 12_000L));
        t.msg(stateAt("s2", V2, 0L, t2 + 13_000L));
        t.msg(stateAt("s1", V1, t1, t1 + 10_000L)); // still rejected against t2
        assertEquals(V2, c.getCurrentVideoId());

        // Equal startedAt for a different song is not older -> accepted.
        t.msg(stateAt("s2b", V1, t2, t2 + 13_500L));
        assertEquals("s2b", c.getCurrentSongId());

        // Different song with zero or missing startedAt is unknown -> accepted and resets startedAt.
        t.msg(stateAt("s3", V1, 0L, t2 + 14_000L));
        assertEquals("s3", c.getCurrentSongId());
        t.msg(stateAt("s1", V1, t1, t1 + 20_000L)); // s3 had unknown startedAt, so s1 is accepted
        assertEquals("s1", c.getCurrentSongId());
    }

    @Test
    public void playSongLearnsStartedAtFromOwnSnapshotAndResetsOnNewPlay() {
        c.start(); t.open();
        long t1 = 1_700_000_000_000L;
        long t2 = t1 + 150_000L;
        long t3 = t2 + 150_000L;

        // Play-sourced s2 ignores a different song's snapshot startedAt, learns its own, then rejects older s1.
        t.msg(play("s2", V2));
        t.msg(stateAt("s3", V1, t3, t3 + 5_000L)); // different song while play-sourced: must not set s2's startedAt to t3
        assertEquals("s2", c.getCurrentSongId());
        t.msg(stateAt("s2", V2, t2, t2 + 5_000L)); // own snapshot: accepted and learns t2
        assertTrue(c.roomPositionMs(V2) >= 0L);
        t.msg(stateAt("s1", V1, t1, t1 + 5_000L)); // lagging s1 rejected: V2 position preserved
        assertEquals("s2", c.getCurrentSongId());
        assertTrue(c.roomPositionMs(V2) >= 0L);
        assertEquals(-1L, c.roomPositionMs(V1));

        // Authoritative play for a new song resets startedAt so a subsequent snapshot after it ends is not blocked.
        t.msg(play("s3", V1));
        c.songEnded(V1);
        t.msg(stateAt("s4", V2, t1, t1 + 5_000L));
        assertEquals("s4", c.getCurrentSongId());
    }
}
