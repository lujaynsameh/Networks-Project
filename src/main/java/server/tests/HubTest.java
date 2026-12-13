package server;

import java.util.ArrayList;
import java.util.List;

public class HubTest {

    static int failures = 0;

    static void check(String name, boolean ok) {
        if (!ok) failures++;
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

    static long count(List<Message> got, Message.Type type) {
        return got.stream().filter(m -> m.type == type).count();
    }

    public static void main(String[] args) {
        ChatHub hub = new ChatHub(new InMemoryMessageStore());

        // Each "phone" is a list that collects what the hub sends to it.
        // We keep ONE Client object per phone, exactly like the server does per connection.
        List<Message> janaGot = new ArrayList<>();
        ChatHub.Client janaPhone = janaGot::add;

        // jana sends 3 messages to halas while halas is OFFLINE
        hub.onChat(chat("a", "jana", "halas", "one"), janaPhone);
        hub.onChat(chat("b", "jana", "halas", "two"), janaPhone);
        hub.onChat(chat("c", "jana", "halas", "three"), janaPhone);
        check("sender's phone got 3 ACKs", count(janaGot, Message.Type.ACK) == 3);

        // halas connects with lastSeenId = 1, so he should get ids 2 and 3 only
        List<Message> got = new ArrayList<>();
        ChatHub.Client halasPhone = got::add;
        hub.onHello("halas", 1, halasPhone);
        check("reconnect sync sends 2 missed messages", got.size() == 2);
        check("first synced message is id 2", got.get(0).id == 2);

        // a live message now reaches halas exactly once
        hub.onChat(chat("d", "jana", "halas", "four"), janaPhone);
        check("live message delivered (3 total)", got.size() == 3);

        // resending the same clientMsgId must not deliver again, but is still ACKed
        int acksBefore = (int) count(janaGot, Message.Type.ACK);
        hub.onChat(chat("d", "jana", "halas", "four"), janaPhone);
        check("duplicate not delivered again (still 3)", got.size() == 3);
        check("duplicate still gets an ACK", count(janaGot, Message.Type.ACK) == acksBefore + 1);

        // ---- multi-device ----
        // halas logs in on a SECOND phone: it gets the full history
        List<Message> got2 = new ArrayList<>();
        ChatHub.Client halasPhone2 = got2::add;
        hub.onHello("halas", 0, halasPhone2);
        check("second device gets full history (4 messages)", got2.size() == 4);

        // a new live message reaches BOTH of halas's phones
        hub.onChat(chat("e", "jana", "halas", "five"), janaPhone);
        check("live message reaches phone 1", got.size() == 4);
        check("live message reaches phone 2", got2.size() == 5);

        // halas replies from phone 1: phone 1 gets the ACK, phone 2 gets a copy, no ACK
        hub.onChat(chat("f", "halas", "jana", "reply"), halasPhone);
        check("ACK goes only to the sending phone", got.get(got.size() - 1).type == Message.Type.ACK);
        Message last2 = got2.get(got2.size() - 1);
        check("other phone of the sender shows the sent message",
                last2.type == Message.Type.CHAT && "reply".equals(last2.text));

        // phone 1 disconnects: phone 2 keeps receiving
        hub.onDisconnect("halas", halasPhone);
        check("halas is still online on phone 2", hub.isOnline("halas"));
        int before1 = got.size();
        hub.onChat(chat("g", "jana", "halas", "six"), janaPhone);
        check("closed phone gets nothing", got.size() == before1);
        check("phone 2 still gets live messages", "six".equals(got2.get(got2.size() - 1).text));

        hub.onDisconnect("halas", halasPhone2);
        check("halas offline after both phones close", !hub.isOnline("halas"));

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
    }
}
