package server;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests group chat, following the three rubric checks:
 *   1. a group with 3+ members: every member gets the message
 *   2. an offline member gets all missed group messages, each exactly once
 *   3. group messages never appear in one-to-one chats
 */
public class GroupTest {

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

    /** Only the CHAT messages a phone received (ignores ACKs and ERRORs). */
    static List<Message> chats(List<Message> got) {
        List<Message> out = new ArrayList<>();
        for (Message m : got) {
            if (m.type == Message.Type.CHAT) out.add(m);
        }
        return out;
    }

    public static void main(String[] args) {
        ChatHub hub = new ChatHub(new InMemoryMessageStore(), new Rooms());

        List<Message> lujayn = new ArrayList<>(), jana = new ArrayList<>(),
                jessy = new ArrayList<>(), hala = new ArrayList<>();
        ChatHub.Client lujaynPhone = lujayn::add, janaPhone = jana::add,
                jessyPhone = jessy::add, halaPhone = hala::add;

        hub.onHello("lujayn", 0, lujaynPhone);
        hub.onHello("jana", 0, janaPhone);
        hub.onHello("jessy", 0, jessyPhone);
        hub.onHello("hala", 0, halaPhone);       // online, but NOT in the room

        hub.onJoin("lujayn", "#team");
        hub.onJoin("jana", "#team");
        hub.onJoin("jessy", "#team");

        // ---- Check 1: every member gets the message ----
        hub.onChat(chat("g1", "lujayn", "#team", "hello team"), lujaynPhone);
        check("jana (member) got the group message", chats(jana).size() == 1);
        check("jessy (member) got the group message", chats(jessy).size() == 1);
        check("sender got an ACK, not a copy", chats(lujayn).isEmpty()
                && lujayn.get(lujayn.size() - 1).type == Message.Type.ACK);
        check("hala (not a member) got nothing", chats(hala).isEmpty());

        // non-members cannot post
        hub.onChat(chat("x1", "hala", "#team", "let me in"), halaPhone);
        check("non-member gets an ERROR", hala.get(hala.size() - 1).type == Message.Type.ERROR);
        check("non-member message was not delivered", chats(jana).size() == 1);

        // ---- Check 2: offline member gets missed group messages exactly once ----
        long jessyLastSeen = chats(jessy).get(0).id;
        hub.onDisconnect("jessy", jessyPhone);                       // airplane mode
        hub.onChat(chat("g2", "jana", "#team", "msg 2"), janaPhone);
        hub.onChat(chat("g3", "lujayn", "#team", "msg 3"), lujaynPhone);
        hub.onChat(chat("g3", "lujayn", "#team", "msg 3"), lujaynPhone);  // a resend (duplicate)

        List<Message> jessy2 = new ArrayList<>();
        hub.onHello("jessy", jessyLastSeen, jessy2::add);            // back online
        check("offline member got exactly the 2 missed group messages", chats(jessy2).size() == 2);
        check("missed messages arrive in order",
                "msg 2".equals(chats(jessy2).get(0).text) && "msg 3".equals(chats(jessy2).get(1).text));

        // ---- Check 3: group messages never appear in one-to-one chats ----
        hub.onChat(chat("d1", "jana", "lujayn", "private hi"), janaPhone);
        boolean allTargetsCorrect = true;
        for (Message m : chats(lujayn)) {
            if (m.text.startsWith("private")) {
                allTargetsCorrect &= "lujayn".equals(m.target);    // direct: target is the user
            } else {
                allTargetsCorrect &= "#team".equals(m.target);     // group: target is the room
            }
        }
        check("every message keeps its own target (client can file it in the right chat)", allTargetsCorrect);
        check("jessy did not get jana's private message to lujayn",
                chats(jessy2).stream().noneMatch(m -> m.text.startsWith("private")));

        // ---- LEAVE ----
        hub.onLeave("jana", "#team");
        int janaBefore = chats(jana).size();
        hub.onChat(chat("g4", "lujayn", "#team", "after leave"), lujaynPhone);
        check("member who left gets nothing new", chats(jana).size() == janaBefore);

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
    }
}
