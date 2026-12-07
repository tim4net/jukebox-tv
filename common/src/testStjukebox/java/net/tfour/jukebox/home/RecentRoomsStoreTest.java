package net.tfour.jukebox.home;

import net.tfour.jukebox.room.JukeboxRoomClient;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link RecentRoomsStore}: last-5 most-recent-first list over the
 * {@link JukeboxRoomClient.Store} seam. Pure JVM — no Robolectric, no
 * Android framework calls.
 */
public class RecentRoomsStoreTest {
    /** In-memory {@link JukeboxRoomClient.Store}, like JukeboxRoomClientTest.MapStore. */
    static final class MapStore implements JukeboxRoomClient.Store {
        final Map<String, String> values = new HashMap<>();

        @Override
        public String get(String key) {
            return values.get(key);
        }

        @Override
        public void put(String key, String value) {
            if (value == null) {
                values.remove(key);
            } else {
                values.put(key, value);
            }
        }
    }

    @Test
    public void emptyStoreHasNoRooms() {
        RecentRoomsStore store = new RecentRoomsStore(new MapStore());
        assertTrue(store.rooms().isEmpty());
    }

    @Test
    public void addPutsRoomFirst() {
        RecentRoomsStore store = new RecentRoomsStore(new MapStore());
        store.add("room-one", "TAUGHT");
        store.add("room-two", "COOKED");
        assertEquals(
                Arrays.asList(
                        new RecentRoomsStore.Room("room-two", "COOKED"),
                        new RecentRoomsStore.Room("room-one", "TAUGHT")),
                store.rooms());
    }

    @Test
    public void reAddingMovesToFrontWithLatestCode() {
        RecentRoomsStore store = new RecentRoomsStore(new MapStore());
        store.add("room-one", "TAUGHT");
        store.add("room-two", "COOKED");
        store.add("room-one", "GUMBO1");
        assertEquals(
                Arrays.asList(
                        new RecentRoomsStore.Room("room-one", "GUMBO1"),
                        new RecentRoomsStore.Room("room-two", "COOKED")),
                store.rooms());
    }

    @Test
    public void keepsOnlyFiveMostRecent() {
        RecentRoomsStore store = new RecentRoomsStore(new MapStore());
        for (int i = 1; i <= 6; i++) {
            store.add("room-" + i, "CODE" + i + "X");
        }
        List<RecentRoomsStore.Room> rooms = store.rooms();
        assertEquals(5, rooms.size());
        assertEquals(new RecentRoomsStore.Room("room-6", "CODE6X"), rooms.get(0));
        assertEquals(new RecentRoomsStore.Room("room-2", "CODE2X"), rooms.get(4));
    }

    @Test
    public void blankRoomOrCodeIsIgnored() {
        RecentRoomsStore store = new RecentRoomsStore(new MapStore());
        store.add(null, "TAUGHT");
        store.add("room-one", null);
        store.add("  ", "TAUGHT");
        store.add("room-one", "   ");
        assertTrue(store.rooms().isEmpty());
    }

    @Test
    public void malformedStoredLinesAreSkipped() {
        MapStore backing = new MapStore();
        backing.put(RecentRoomsStore.KEY,
                "room-one\tTAUGHT\n"
                        + "no-tab-here\n"
                        + "room-two\t\n"
                        + "\tCOOKED\n"
                        + "room-three\tGUMBO1");
        RecentRoomsStore store = new RecentRoomsStore(backing);
        assertEquals(
                Arrays.asList(
                        new RecentRoomsStore.Room("room-one", "TAUGHT"),
                        new RecentRoomsStore.Room("room-three", "GUMBO1")),
                store.rooms());
    }

    @Test
    public void roundTripThroughTheStoredString() {
        MapStore backing = new MapStore();
        RecentRoomsStore store = new RecentRoomsStore(backing);
        store.add("room-one", "TAUGHT");
        store.add("room-two", "COOKED");
        assertEquals("room-two\tCOOKED\nroom-one\tTAUGHT", backing.get(RecentRoomsStore.KEY));
        // A fresh store over the same backing reads the same rooms back.
        assertEquals(store.rooms(), new RecentRoomsStore(backing).rooms());
    }
}
