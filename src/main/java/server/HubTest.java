package server;

import java.util.ArrayList;
import java.util.List;

public class HubTest {

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS: " : "FAIL: ") + name);
    }

    static Message chat(String clientId, String from, String to, String text) {
        Message m = new Message();
        m.type = Message.Type.CHAT;
        m.sender = from;
        m.target = to;
        m.text = text;
        m.clientMsgId = clientId;
        m.timestamp = System.currentTimeMillis();
        return m;
    }

    public static void main(String[] args) {
        ChatHub hub = new ChatHub(new InMemoryMessageStore());

        // jana sends 3 messages to halas while halas is OFFLINE
        hub.onChat(chat("a", "jana", "halas", "one"));
        hub.onChat(chat("b", "jana", "halas", "two"));
        hub.onChat(chat("c", "jana", "halas", "three"));

        // halas connects with lastSeenId = 1, so he should get ids 2 and 3 only
        List<Message> got = new ArrayList<>();
        hub.onHello("halas", 1, got::add);
        check("reconnect sync sends 2 missed messages", got.size() == 2);
        check("first synced message is id 2", got.get(0).id == 2);

        // a live message now reaches halas exactly once
        hub.onChat(chat("d", "jana", "halas", "four"));
        check("live message delivered (3 total)", got.size() == 3);

        // resending the same clientMsgId must not deliver again
        hub.onChat(chat("d", "jana", "halas", "four"));
        check("duplicate not delivered again (still 3)", got.size() == 3);

        // an ACK comes back to the sender
        List<Message> janaGot = new ArrayList<>();
        hub.onHello("jana", 100, janaGot::add);        // 100 = already caught up, nothing to sync
        hub.onChat(chat("e", "jana", "halas", "five"));
        check("sender receives an ACK", janaGot.size() == 1 && janaGot.get(0).type == Message.Type.ACK);
    }
}