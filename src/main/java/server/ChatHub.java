package server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Coordinates storing, live delivery, and reconnect sync.
 * One lock guards both "store + deliver" and "sync + register",
 * so a live message can never slip between a client's sync and its registration.
 */
public class ChatHub {

    /** How the hub sends a message to one client. The connection code implements this. */
    public interface Client {
        void send(Message m);
    }

    private final MessageStore store;
    private final Map<String, Client> online = new HashMap<>();   // username -> connection
    private final Object lock = new Object();

    public ChatHub(MessageStore store) {
        this.store = store;
    }

    /** Called when a client sends a CHAT. Stores, ACKs the sender, delivers. */
    public void onChat(Message incoming) {
        synchronized (lock) {
            Message stored = store.add(incoming);

            Client sender = online.get(stored.sender);
            if (sender != null) {
                sender.send(Acks.makeAck(stored));          // always ACK, even for duplicates
            }

            Client receiver = online.get(stored.target);
            if (receiver != null && stored == incoming) {   // skip re-delivery of duplicates
                receiver.send(stored);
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
            online.put(username, conn);                     // register AFTER syncing, inside the lock
        }
    }

    /** Called when a socket closes. */
    public void onDisconnect(String username) {
        synchronized (lock) {
            online.remove(username);
        }
    }

    // A user should get messages they sent or that were sent to them (rooms come in step 2.8)
    private boolean concerns(String username, Message m) {
        return username.equals(m.sender) || username.equals(m.target);
    }
}