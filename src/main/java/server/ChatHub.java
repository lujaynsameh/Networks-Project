package server;

import java.util.HashMap;
import java.util.Map;

/**
 * Coordinates storing, live delivery (direct and room), and reconnect sync.
 * One lock guards both "store + deliver" and "sync + register",
 * so a live message can never slip between a client's sync and its registration.
 */
public class ChatHub {

    /** How the hub sends a message to one client. The connection code implements this. */
    public interface Client {
        void send(Message m);
    }

    private final MessageStore store;
    private final Rooms rooms;
    private final Map<String, Client> online = new HashMap<>();   // username -> connection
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

    /** Called when a client sends a CHAT. Stores, ACKs the sender, delivers. */
    public void onChat(Message incoming) {
        synchronized (lock) {
            boolean room = isRoom(incoming.target);

            // Rule 1: only members may post to a room. Reject BEFORE storing.
            if (room && !rooms.isMember(incoming.target, incoming.sender)) {
                send(incoming.sender, error(incoming.sender, "You are not in " + incoming.target));
                return;
            }

            Message stored = store.add(incoming);
            send(stored.sender, Acks.makeAck(stored));       // always ACK, even for duplicates

            if (stored != incoming) {
                return;                                      // duplicate: never deliver twice
            }

            if (room) {
                // Rule 2: every member except the sender
                for (String member : rooms.members(stored.target)) {
                    if (!member.equals(stored.sender)) {
                        send(member, stored);
                    }
                }
            } else {
                send(stored.target, stored);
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
            online.put(username, conn);                      // register AFTER syncing, inside the lock
        }
    }

    /** Called on JOIN. */
    public void onJoin(String username, String room) {
        synchronized (lock) {
            rooms.join(room, username);
        }
    }

    /** Called when a user leaves a room. */
    public void onLeave(String username, String room) {
        synchronized (lock) {
            rooms.leave(room, username);
        }
    }

    /** Called when a socket closes. Room membership is deliberately kept. */
    public void onDisconnect(String username) {
        synchronized (lock) {
            online.remove(username);
        }
    }

    // Sends to a user if they are online; offline users get it via sync later
    private void send(String username, Message m) {
        Client c = online.get(username);
        if (c != null) {
            c.send(m);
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