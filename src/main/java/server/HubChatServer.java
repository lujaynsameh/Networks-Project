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

    /** One fixed hub Client per connection, so the hub can tell exactly which device closed. */
    private ChatHub.Client clientFor(WebSocket conn) {
        ChatHub.Client c = conn.getAttachment();
        if (c == null) {
            c = msg -> safeSend(conn, protocol.encode(msg));
            conn.setAttachment(c);
        }
        return c;
    }

    @Override
    protected void handleMessage(WebSocket sender, String raw) {
        Message m = protocol.decode(raw);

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
                hub.onHello(m.sender, m.id, clientFor(sender));
                break;
            case CHAT:
                if (user.startsWith("guest-")) return;   // must HELLO first
                m.sender = user;                         // never trust the client's sender field
                hub.onChat(m, clientFor(sender));
                break;
            case JOIN:
                if (user.startsWith("guest-")) return;
                hub.onJoin(user, m.target);
                break;
            case LEAVE:
                if (user.startsWith("guest-")) return;
                hub.onLeave(user, m.target);
                break;
            default:
                break;   // REGISTER / LOGIN belong to Person 3
        }
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        String user = getClients().get(conn);         // read BEFORE super removes it
        super.onClose(conn, code, reason, remote);
        notifyHub(user, conn);
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        String user = (conn == null) ? null : getClients().get(conn);
        super.onError(conn, ex);
        notifyHub(user, conn);
    }

    // Removes only THIS connection from the hub; the user's other devices stay online.
    private void notifyHub(String user, WebSocket conn) {
        if (user != null && !user.startsWith("guest-") && conn.getAttachment() != null) {
            hub.onDisconnect(user, conn.getAttachment());
        }
    }
}
