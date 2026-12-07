package server;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * The integrated chat server (task 1.9). Builds on Person 1's ChatServer
 * (connections, safe sending, metrics) and plugs in:
 *   - Person 3's Database for REGISTER / LOGIN,
 *   - Person 2's ChatHub for storing, routing, ACKs, rooms and reconnect sync,
 *   - Person 3's / Person 4's Protocol, chosen per connection.
 *
 * Protocol choice: the client connects to ws://host:8081/?proto=A or ?proto=B.
 * Every message on that connection is decoded and encoded with that protocol,
 * so a phone on Protocol A can chat with a phone on Protocol B: the hub only
 * ever sees Message objects.
 *
 * Rules enforced here (the "rules" part of both application protocols):
 *   1. Before LOGIN only REGISTER and LOGIN are accepted.
 *   2. The sender is always the logged-in user of the connection, never the client's field.
 *   3. CHAT needs a clientMsgId (for dedup) and an existing user or a #room as target.
 *   4. Bad input gets an ERROR reply; the connection stays open.
 */
public class HubChatServer extends ChatServer {

    private static final Pattern ROOM_NAME = Pattern.compile("#[A-Za-z0-9_-]{1,30}");

    private final ChatHub hub;
    private final Database db;
    private final Map<String, Protocol> protocols;   // "A" -> ProtocolA, "B" -> ProtocolB
    private final String defaultProtocol;
    private final Metrics metrics;

    /** Everything the server remembers about one open connection. */
    private static class Session {
        final Protocol protocol;
        final String protocolName;
        volatile String user;            // null until LOGIN succeeds
        volatile ChatHub.Client client;  // one fixed object per connection (the hub uses it as an identity)

        Session(Protocol protocol, String protocolName) {
            this.protocol = protocol;
            this.protocolName = protocolName;
        }
    }

    public HubChatServer(int port, Metrics metrics, ChatHub hub, Database db,
                         Map<String, Protocol> protocols, String defaultProtocol) {
        super(port, metrics);
        this.hub = hub;
        this.db = db;
        this.protocols = protocols;
        this.defaultProtocol = defaultProtocol;
        this.metrics = metrics;
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        super.onOpen(conn, handshake);
        String name = protocolFromUrl(handshake.getResourceDescriptor());   // e.g. "/?proto=B"
        Session s = new Session(protocols.get(name), name);
        s.client = msg -> safeSend(conn, s.protocol.encode(msg));
        conn.setAttachment(s);
        System.out.println("[ws] " + getClients().get(conn) + " uses Protocol " + name);
    }

    /** Reads ?proto=X from the URL; unknown or missing -> the default protocol. */
    private String protocolFromUrl(String resource) {
        if (resource != null) {
            int i = resource.indexOf("proto=");
            if (i >= 0) {
                String name = resource.substring(i + 6).split("&")[0].toUpperCase();
                if (protocols.containsKey(name)) {
                    return name;
                }
            }
        }
        return defaultProtocol;
    }

    @Override
    protected void handleMessage(WebSocket conn, String raw) {
        Session s = conn.getAttachment();
        if (s == null) return;
        Message m = s.protocol.decode(raw);

        if (m.type == Message.Type.ERROR) {          // decode() reports bad input as ERROR
            s.client.send(m);
            return;
        }

        // Rule 1: before login, only REGISTER and LOGIN
        if (s.user == null) {
            switch (m.type) {
                case REGISTER -> register(s, m);
                case LOGIN -> login(conn, s, m);
                default -> s.client.send(reply(Message.Type.ERROR, "login first"));
            }
            return;
        }

        switch (m.type) {
            case HELLO -> {
                hub.onHello(s.user, m.id, s.client);             // m.id carries lastSeenId
                s.client.send(reply(Message.Type.ACK, "synced")); // tells the client the catch-up is done
            }
            case CHAT -> chat(s, m);
            case JOIN, LEAVE -> joinOrLeave(s, m);
            case REGISTER, LOGIN -> s.client.send(reply(Message.Type.ERROR, "already logged in as " + s.user));
            default -> s.client.send(reply(Message.Type.ERROR, "unsupported type " + m.type));
        }
    }

    private void register(Session s, Message m) {
        String err = db.register(m.sender, m.text);          // password travels in the text field
        s.client.send(err == null ? reply(Message.Type.ACK, "registered")
                                  : reply(Message.Type.ERROR, err));
    }

    private void login(WebSocket conn, Session s, Message m) {
        if (!db.checkLogin(m.sender, m.text)) {
            s.client.send(reply(Message.Type.ERROR, "wrong username or password"));
            return;
        }
        s.user = m.sender;
        getClients().put(conn, s.user);                      // show the real name in logs
        Message ok = reply(Message.Type.ACK, "logged in");
        ok.target = s.user;
        s.client.send(ok);
        System.out.println("[ws] logged in: " + s.user + " (Protocol " + s.protocolName + ")");
    }

    private void chat(Session s, Message m) {
        if (m.clientMsgId == null || m.clientMsgId.isBlank()) {
            s.client.send(reply(Message.Type.ERROR, "clientMsgId is required"));
            return;
        }
        boolean room = m.target != null && m.target.startsWith("#");
        if (!room && !db.userExists(m.target)) {
            s.client.send(reply(Message.Type.ERROR, "no such user: " + m.target));
            return;
        }
        m.sender = s.user;                                   // Rule 2: never trust the client
        m.id = 0;                                            // the store assigns the real id
        m.timestamp = System.currentTimeMillis();            // server time, one clock for everyone
        if (m.text == null) m.text = "";
        metrics.chatMessage();
        hub.onChat(m, s.client);
    }

    private void joinOrLeave(Session s, Message m) {
        if (m.target == null || !ROOM_NAME.matcher(m.target).matches()) {
            s.client.send(reply(Message.Type.ERROR, "room names look like #team (letters, digits, _ or -)"));
            return;
        }
        if (m.type == Message.Type.JOIN) {
            hub.onJoin(s.user, m.target);
        } else {
            hub.onLeave(s.user, m.target);
        }
        Message ok = reply(Message.Type.ACK, m.type == Message.Type.JOIN ? "joined" : "left");
        ok.target = m.target;                                // tells the client which room
        s.client.send(ok);
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        super.onClose(conn, code, reason, remote);
        disconnect(conn);
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        super.onError(conn, ex);
        if (conn != null) disconnect(conn);
    }

    // Removes only THIS connection from the hub; the user's other devices stay online.
    // Safe to call twice (onError and onClose can both fire).
    private void disconnect(WebSocket conn) {
        Session s = conn.getAttachment();
        if (s != null && s.user != null) {
            hub.onDisconnect(s.user, s.client);
        }
    }

    private static Message reply(Message.Type type, String text) {
        Message r = new Message();
        r.type = type;
        r.sender = "server";
        r.text = text;
        r.timestamp = System.currentTimeMillis();
        return r;
    }
}
