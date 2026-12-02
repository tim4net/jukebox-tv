package net.tfour.jukebox.home;

import net.tfour.jukebox.room.JukeboxRoomClient;

import java.util.ArrayList;
import java.util.List;

/**
 * Last rooms the TV used, most-recent first, in local preferences (stjukebox
 * flavor only). The home screen offers them as one-tap rejoins; the room
 * itself records every room that becomes ready (see {@code JukeboxRoom}), so
 * joins from the home screen and from the join screen are both covered.
 *
 * <p>Pure JVM logic over the {@link JukeboxRoomClient.Store} seam (the
 * {@code PrefsStore} in production, a map in tests) — no Android framework
 * calls, so plain JUnit covers it. One string value: one room per line,
 * {@code roomId TAB code}. Room ids and codes never contain tabs or newlines;
 * malformed lines are skipped on load instead of failing the whole list.
 */
public final class RecentRoomsStore {
    /** How many recent rooms the home screen offers. */
    public static final int MAX_ROOMS = 5;

    static final String KEY = "recent_rooms";

    /** One recent room: the id the server knows and the 6-letter code shown to users. */
    public static final class Room {
        public final String roomId;
        public final String code;

        public Room(String roomId, String code) {
            this.roomId = roomId;
            this.code = code;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Room)) {
                return false;
            }
            Room other = (Room) o;
            return roomId.equals(other.roomId) && code.equals(other.code);
        }

        @Override
        public int hashCode() {
            return 31 * roomId.hashCode() + code.hashCode();
        }

        @Override
        public String toString() {
            return "Room{roomId='" + roomId + "', code='" + code + "'}";
        }
    }

    private final JukeboxRoomClient.Store mStore;

    public RecentRoomsStore(JukeboxRoomClient.Store store) {
        mStore = store;
    }

    /** Rooms most-recent first, at most {@link #MAX_ROOMS}. Never null. */
    public List<Room> rooms() {
        return parse(mStore.get(KEY));
    }

    /**
     * Records a room as the most recent. A room already listed moves to the
     * front (with its latest code); the list is trimmed to {@link #MAX_ROOMS}.
     * Blank ids or codes are ignored.
     */
    public void add(String roomId, String code) {
        if (isBlank(roomId) || isBlank(code)) {
            return;
        }
        List<Room> rooms = rooms();
        for (int i = 0; i < rooms.size(); i++) {
            if (rooms.get(i).roomId.equals(roomId)) {
                rooms.remove(i);
                break;
            }
        }
        rooms.add(0, new Room(roomId, code));
        while (rooms.size() > MAX_ROOMS) {
            rooms.remove(rooms.size() - 1);
        }
        mStore.put(KEY, serialize(rooms));
    }

    /** Parses the stored value. Malformed lines are skipped, never fatal. */
    static List<Room> parse(String raw) {
        List<Room> rooms = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return rooms;
        }
        for (String line : raw.split("\n")) {
            String[] fields = line.split("\t", -1);
            if (fields.length != 2 || isBlank(fields[0]) || isBlank(fields[1])) {
                continue;
            }
            rooms.add(new Room(fields[0], fields[1]));
            if (rooms.size() >= MAX_ROOMS) {
                break;
            }
        }
        return rooms;
    }

    /** Serializes rooms most-recent first, one per line. */
    static String serialize(List<Room> rooms) {
        StringBuilder out = new StringBuilder();
        for (Room room : rooms) {
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(room.roomId).append('\t').append(room.code);
        }
        return out.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
