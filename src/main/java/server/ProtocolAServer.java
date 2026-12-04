
package server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Standalone TCP server that speaks Protocol A (one thread per client).
 * A client that disconnects or crashes only ends its own thread; other clients are not affected.
 *
 * Conversation:
 *   REGISTER (sender=user, text=password)  -> ACK "registered" or ERROR reason
 *   LOGIN    (sender=user, text=password)  -> ACK "logged in"  or ERROR reason
 *   HELLO    (id = last message id the client has) -> server resends everything newer, then ACK "synced"
 *   CHAT     (target=user, clientMsgId, text) -> ACK (with the server id); forwarded if target is online
 */
public class ProtocolAServer {

    static final int PORT = 5050;

    private final Protocol protocol = new ProtocolA();
    private final Database db = new Database("chat.db");
    private final SqliteMessageStore store = new SqliteMessageStore(db);
    private final Map<String, Client> online = new ConcurrentHashMap<>();

    /** One connected client. send() is synchronized so two threads never write at the same time. */
    private static class Client {
        final PrintWriter out;

        Client(PrintWriter out) {
            this.out = out;
        }

        synchronized void send(String line) {
            out.print(line + "\n");
            out.flush();
        }
    }

    public static void main(String[] args) throws IOException {
        new ProtocolAServer().run();
    }

    private void run() throws IOException {
        try (ServerSocket server = new ServerSocket(PORT)) {
            System.out.println("Protocol A server listening on port " + PORT);
            while (true) {
                Socket socket = server.accept();
                new Thread(() -> handle(socket)).start();
            }
        }
    }

    private void handle(Socket socket) {
        String user = null;
        Client client = null;
        try (socket;
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            client = new Client(new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)));
            System.out.println("connected: " + socket.getRemoteSocketAddress());

            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                Message m;
                try {
                    m = protocol.decode(line);
                } catch (IllegalArgumentException e) {
                    client.send(enc(reply(Message.Type.ERROR, "bad format: " + e.getMessage())));
                    continue;
                }

                if (m.type == Message.Type.REGISTER) {
                    String err = db.register(m.sender, m.text);
                    client.send(enc(err == null ? reply(Message.Type.ACK, "registered")
                                                : reply(Message.Type.ERROR, err)));

                } else if (m.type == Message.Type.LOGIN) {
                    if (db.checkLogin(m.sender, m.text)) {
                        user = m.sender;
                        online.put(user, client);
                        client.send(enc(reply(Message.Type.ACK, "logged in")));
                    } else {
                        client.send(enc(reply(Message.Type.ERROR, "wrong username or password")));
                    }

                } else if (user == null) {
                    client.send(enc(reply(Message.Type.ERROR, "login first")));

                } else if (m.type == Message.Type.HELLO) {
                    for (Message old : store.getAfterFor(user, m.id)) {
                        client.send(enc(old));
                    }
                    client.send(enc(reply(Message.Type.ACK, "synced")));

                } else if (m.type == Message.Type.CHAT) {
                    if (m.clientMsgId == null) {
                        client.send(enc(reply(Message.Type.ERROR, "clientMsgId is required")));
                    } else if (m.target == null || !db.userExists(m.target)) {
                        client.send(enc(reply(Message.Type.ERROR, "no such user")));
                    } else {
                        Message existing = store.find(user, m.clientMsgId);
                        if (existing != null) {
                            client.send(enc(ackFor(existing)));      // duplicate: ACK only, no second delivery
                        } else {
                            m.sender = user;                          // never trust the sender field from the client
                            Message saved = store.add(m);
                            client.send(enc(ackFor(saved)));
                            Client target = online.get(saved.target);
                            if (target != null) {
                                target.send(enc(saved));
                            }
                        }
                    }

                } else {
                    client.send(enc(reply(Message.Type.ERROR, "unsupported type " + m.type)));
                }
            }
        } catch (IOException e) {
            System.out.println("connection error: " + e.getMessage());
        } finally {
            if (user != null && client != null) {
                online.remove(user, client);
            }
            System.out.println("disconnected: " + (user == null ? "(not logged in)" : user));
        }
    }

    private String enc(Message m) {
        return protocol.encode(m);
    }

    private Message reply(Message.Type type, String text) {
        Message r = new Message();
        r.type = type;
        r.sender = "server";
        r.text = text;
        r.timestamp = System.currentTimeMillis();
        return r;
    }

    private Message ackFor(Message saved) {
        Message a = reply(Message.Type.ACK, "stored");
        a.clientMsgId = saved.clientMsgId;
        a.id = saved.id;
        return a;
    }
}