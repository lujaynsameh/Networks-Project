package server;

import org.java_websocket.WebSocket;

/**
 * Plugs Person 2's ChatHub into Person 1's ChatServer without editing it.
 * Overrides handleMessage (the hook she left for integration) and the close/error events.
 */
public class HubChatServer extends ChatServer {

    private final ChatHub hub;
    private final Protocol protocol;

    public HubChatServer(int port, Metrics metrics, ChatHub hub, Protocol protocol) {
        super(port, metrics);
        this.hub = hub;
        this.protocol = protocol;
    }

    @Override
    protected void handleMessage(WebSocket sender, String raw) {
        Message m = protocol.decode(raw);
        if (m == null) return;

        // Bad input: the protocol returns an ERROR message, so send it back
        if (m.type == Message.Type.ERROR) {
            safeSend(sender, protocol.encode(m));
            return;
        }

        String user = getClients().get(sender);       // "guest-N" until HELLO
        if (user == null) return;

        switch (m.type) {
            case HELLO:
                getClients().put(sender, m.sender);   // real username from now on
                hub.onHello(m.sender, m.id, msg -> safeSend(sender, protocol.encode(msg)));
                break;
            case CHAT:
                if (user.startsWith("guest-")) return;   // must HELLO first
                m.sender = user;                         // never trust the client's sender field
                hub.onChat(m);
                break;
            case JOIN:
                if (user.startsWith("guest-")) return;
                hub.onJoin(user, m.target);
                break;
            default:
                break;   // REGISTER / LOGIN belong to Person 3
        }
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        String user = getClients().get(conn);         // read BEFORE super removes it
        super.onClose(conn, code, reason, remote);
        notifyHub(user);
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        String user = (conn == null) ? null : getClients().get(conn);
        super.onError(conn, ex);
        notifyHub(user);
    }

    // Only tell the hub if the user has no other live connection.
    // This protects a phone that reconnected before the old socket's close event arrived.
    private void notifyHub(String user) {
        if (user != null && !user.startsWith("guest-") && !getClients().containsValue(user)) {
            hub.onDisconnect(user);
        }
    }
}