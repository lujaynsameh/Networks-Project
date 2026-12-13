package server;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Tracks which usernames are in which room. Room names start with '#'. */
public class Rooms {

    // room name -> set of usernames
    private final Map<String, Set<String>> rooms = new ConcurrentHashMap<>();

    /** Adds the user to the room, creating the room if needed. */
    public void join(String room, String user) {
        rooms.computeIfAbsent(room, r -> ConcurrentHashMap.newKeySet()).add(user);
    }

    /** Removes the user from the room. Does nothing if they weren't in it. */
    public void leave(String room, String user) {
        Set<String> members = rooms.get(room);
        if (members != null) {
            members.remove(user);
        }
    }

    /** Returns a copy of the room's members (empty set if the room doesn't exist). */
    public Set<String> members(String room) {
        Set<String> members = rooms.get(room);
        if (members == null) {
            return Collections.emptySet();
        }
        return new HashSet<>(members);
    }

    /** Returns true if the user is in the room. */
    public boolean isMember(String room, String user) {
        Set<String> members = rooms.get(room);
        return members != null && members.contains(user);
    }

    /** Returns every room the user is in. Needed for reconnect sync in 2.8. */
    public Set<String> roomsOf(String user) {
        Set<String> result = new HashSet<>();
        for (Map.Entry<String, Set<String>> e : rooms.entrySet()) {
            if (e.getValue().contains(user)) {
                result.add(e.getKey());
            }
        }
        return result;
    }
}