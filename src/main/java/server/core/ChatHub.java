package server;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Coordinates storing, live delivery (direct and room), and reconnect sync.
 * One lock guards both "store + deliver" and "sync + register",
 * so a live message can never slip between a client's sync and its registration.
 *
 * Because every send happens inside the lock, in id order, each connection
 * receives message ids in increasing order. The client can therefore keep
 * lastSeenId = the biggest id it has received.
 */
public class ChatHub {

    /** How the hub sends a message to one connection. The server code implements this. */
    public interface Client {
        void send(Message m);
    }

    private final MessageStore store;
    private final Rooms rooms;
    // username -> every connection (device) that user has open right now
    private final Map<String, Set<Client>> online = new HashMap<>();
    private final Object lock = new Object();

    public ChatHub(MessageStore store, Rooms rooms) {
        this.store = store;
        this.rooms = rooms;
    }

    // Keeps the old one-argument constructor so HubTest still compiles
    public ChatHub(MessageStore store) {
        this(store, new Rooms());
    }

    private static boolean isRoom(String target) {
        return target != null && target.startsWith("#");
    }

    /**
     * Called when a client sends a CHAT. Stores, ACKs the sending connection, delivers.
     * @param from the connection the message came from (gets the ACK or ERROR)
     */
    public void onChat(Message incoming, Client from) {
        synchronized (lock) {
            boolean room = isRoom(incoming.target);

            // Rule 1: only members may post to a room. Reject BEFORE storing.
            if (room && !rooms.isMember(incoming.target, incoming.sender)) {
                from.send(error(incoming.sender, "You are not in " + incoming.target));
                return;
            }

            Message stored = store.add(incoming);
            from.send(Acks.makeAck(stored));                 // always ACK, even for duplicates

            if (stored != incoming) {
                return;                                      // duplicate: never deliver twice
            }

            // Who should see it: the room's members (or the one target user),
            // plus the sender's OTHER devices so all of their phones show the same chat.
            Set<String> users = new LinkedHashSet<>();
            if (room) {
                users.addAll(rooms.members(stored.target));
            } else {
                users.add(stored.target);
            }
            users.add(stored.sender);

            for (String user : users) {
                for (Client c : online.getOrDefault(user, Set.of())) {
                    if (c != from) {                         // the sending phone already shows it
                        c.send(stored);
                    }
                }
            }
        }
    }

    /** Called on HELLO. Sends everything missed, then registers for live messages. */
    public void onHello(String username, long lastSeenId, Client conn) {
        synchronized (lock) {
            for (Message m : store.getAfter(lastSeenId)) {
                if (concerns(username, m)) {
                    conn.send(m);
                }
            }
            // register AFTER syncing, inside the lock
            online.computeIfAbsent(username, u -> new HashSet<>()).add(conn);
        }
    }

    /** Called on JOIN. */
    public void onJoin(String username, String room) {
        synchronized (lock) {
            rooms.join(room, username);
        }
    }

    /** Called on LEAVE. */
    public void onLeave(String username, String room) {
        synchronized (lock) {
            rooms.leave(room, username);
        }
    }

    /** Called when one connection closes. The user's other devices stay online. Room membership is kept. */
    public void onDisconnect(String username, Client conn) {
        synchronized (lock) {
            Set<Client> conns = online.get(username);
            if (conns != null) {
                conns.remove(conn);
                if (conns.isEmpty()) {
                    online.remove(username);
                }
            }
        }
    }

    /** True if the user has at least one open connection (used by tests and metrics). */
    public boolean isOnline(String username) {
        synchronized (lock) {
            return online.containsKey(username);
        }
    }

    /** Number of distinct users online right now. */
    public int onlineUsers() {
        synchronized (lock) {
            return online.size();
        }
    }

    private static Message error(String to, String text) {
        Message e = new Message();
        e.type = Message.Type.ERROR;
        e.sender = "server";
        e.target = to;
        e.text = text;
        e.timestamp = System.currentTimeMillis();
        return e;
    }

    // Rule 3 in action: a user gets messages they sent, messages to them,
    // and messages to any room they are a member of.
    private boolean concerns(String username, Message m) {
        if (username.equals(m.sender) || username.equals(m.target)) {
            return true;
        }
        return isRoom(m.target) && rooms.isMember(m.target, username);
    }
}
