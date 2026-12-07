package server;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Entry point: wires every part together and starts both servers.
 *
 *   Database (SQLite file) -> SqliteMessageStore + SqliteRooms -> ChatHub
 *   HubChatServer  :8081  WebSocket chat, Protocol A or B per connection
 *   WebFileServer  :8080  HTTP: the client/ web page and /api/metrics
 *
 * Optional argument: the database file (default chat.db), e.g. use
 * "loadtest.db" for LoadTest so test users do not mix with the demo data.
 */
public class Main {
    public static final int HTTP_PORT = 8080;
    public static final int WS_PORT = 8081;

    public static void main(String[] args) throws Exception {
        String dbFile = args.length > 0 ? args[0] : "chat.db";

        Metrics metrics = new Metrics();
        metrics.start();

        // Persistent storage (Person 3): messages, users and room members survive a restart
        Database db = new Database(dbFile);
        MessageStore store = new SqliteMessageStore(db);
        Rooms rooms = new SqliteRooms(db);

        // Routing, ACKs, rooms and reconnect sync (Person 2)
        ChatHub hub = new ChatHub(store, rooms);
        metrics.setOnlineUsers(hub::onlineUsers);

        // Application-layer protocols, chosen per connection with ?proto=A / ?proto=B
        Map<String, Protocol> protocols = new LinkedHashMap<>();
        protocols.put("A", new ProtocolA());       // Person 3: custom pipe-separated text
        // protocols.put("B", new ProtocolB());    // Person 4: JSON, add when ProtocolB exists

        HubChatServer chat = new HubChatServer(WS_PORT, metrics, hub, db, protocols, "A");
        chat.start();

        WebFileServer web = new WebFileServer(HTTP_PORT, Path.of("client"), metrics);
        web.start();

        String ip = InetAddress.getLocalHost().getHostAddress();
        System.out.println("Database: " + dbFile + "   Protocols: " + protocols.keySet());
        System.out.println("Open on phones: http://" + ip + ":" + HTTP_PORT
                + "  (if wrong, use the Wi-Fi IPv4 from ipconfig / hostname -I)");
        System.out.println("Metrics page:   http://" + ip + ":" + HTTP_PORT + "/metrics.html");
    }
}
