package server;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Pre-demo check: plays several "phones" against the RUNNING server and repeats
 * the TA's rubric steps. Every line should say PASS.
 *
 *   terminal 1: mvn -q compile exec:java -Dexec.mainClass=server.Main -Dexec.args="rubric.db"
 *   terminal 2: mvn -q compile exec:java -Dexec.mainClass=server.RubricTest
 *
 * Restart check: run it once, note the "restart check" line it prints, restart the
 * server, then run it again with that line's arguments.
 */
public class RubricTest {

    static final Protocol PROTO = new ProtocolA();
    static int failures = 0;
    static String host = "localhost";

    static void check(String name, boolean ok) {
        if (!ok) failures++;
        System.out.println((ok ? "PASS: " : "FAIL: ") + name);
    }

    /** One fake phone. Collects everything the server sends. */
    static class Phone extends WebSocketClient {
        final String user;
        final LinkedBlockingQueue<Message> inbox = new LinkedBlockingQueue<>();
        final CountDownLatch opened = new CountDownLatch(1);
        long lastSeenId = 0;
        int counter = 0;

        Phone(String user) throws Exception {
            super(new URI("ws://" + host + ":8081/?proto=A"));
            this.user = user;
            setTcpNoDelay(true);
        }

        @Override public void onOpen(ServerHandshake h) { opened.countDown(); }
        @Override public void onMessage(String raw) { inbox.add(PROTO.decode(raw)); }

        /**
         * Client rule: lastSeenId = highest id from received CHATs AND from ACKs of our own
         * messages. Each connection receives ids in increasing order, so this never skips anything.
         */
        void track(Message m) {
            if (m == null || m.id <= lastSeenId) return;
            boolean ownAck = m.type == Message.Type.ACK && m.clientMsgId != null;
            if (m.type == Message.Type.CHAT || ownAck) lastSeenId = m.id;
        }
        @Override public void onClose(int c, String r, boolean remote) {}
        @Override public void onError(Exception e) {}

        Phone open() throws Exception {
            connect();
            opened.await(5, TimeUnit.SECONDS);
            return this;
        }

        void sendRaw(Message m) { send(PROTO.encode(m)); }

        Message next() throws InterruptedException {
            Message m = inbox.poll(3, TimeUnit.SECONDS);
            track(m);
            return m;
        }

        Message request(Message.Type type, String target, String text) throws InterruptedException {
            Message m = new Message();
            m.type = type;
            m.sender = user;
            m.target = target;
            m.text = text;
            sendRaw(m);
            return next();
        }

        boolean registerAndLogin() throws InterruptedException {
            request(Message.Type.REGISTER, null, "pw1234");
            Message r = request(Message.Type.LOGIN, null, "pw1234");
            return r != null && r.type == Message.Type.ACK;
        }

        /** Sends HELLO and returns the CHAT messages synced before the "synced" ACK. */
        List<Message> hello() throws InterruptedException {
            Message h = new Message();
            h.type = Message.Type.HELLO;
            h.id = lastSeenId;
            sendRaw(h);
            List<Message> synced = new ArrayList<>();
            Message m;
            while ((m = next()) != null && !(m.type == Message.Type.ACK && "synced".equals(m.text))) {
                if (m.type == Message.Type.CHAT) synced.add(m);
            }
            return synced;
        }

        String chat(String target, String text) {
            // Like the web client must: timestamp + random, never a counter that restarts at 0
            // after a reload (a reused id would be treated as a resend and NOT stored).
            String id = System.currentTimeMillis() + "-" + (long) (Math.random() * 1e9) + "-" + (counter++);
            chatWithId(target, text, id);
            return id;
        }

        void chatWithId(String target, String text, String clientMsgId) {
            Message m = new Message();
            m.type = Message.Type.CHAT;
            m.clientMsgId = clientMsgId;
            m.target = target;
            m.text = text;
            sendRaw(m);
        }

        /** Drains everything that arrives within the wait and returns the CHAT messages. */
        List<Message> chats(long waitMs) throws InterruptedException {
            Thread.sleep(waitMs);
            List<Message> out = new ArrayList<>();
            Message m;
            while ((m = inbox.poll()) != null) {
                track(m);
                if (m.type == Message.Type.CHAT) out.add(m);
            }
            return out;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 3 && args[0].equals("restart")) {
            restartCheck(args[1], Integer.parseInt(args[2]));
            return;
        }
        if (args.length > 0) host = args[0];
        String run = Long.toString(System.currentTimeMillis() % 1_000_000, 36);
        String a = "a_" + run, b = "b_" + run, c = "c_" + run, d = "d_" + run;

        // ---------- Registration ----------
        Phone pa = new Phone(a).open();
        check("not logged in: CHAT is refused", pa.request(Message.Type.CHAT, b, "x").type == Message.Type.ERROR);
        pa.request(Message.Type.REGISTER, null, "pw1234");
        check("duplicate username is rejected",
                pa.request(Message.Type.REGISTER, null, "pw1234").type == Message.Type.ERROR);
        check("wrong password is rejected",
                pa.request(Message.Type.LOGIN, null, "nope").type == Message.Type.ERROR);
        check("correct password logs in", pa.request(Message.Type.LOGIN, null, "pw1234").type == Message.Type.ACK);
        pa.hello();

        Phone pb = new Phone(b).open(), pc = new Phone(c).open(), pd = new Phone(d).open();
        for (Phone p : List.of(pb, pc, pd)) {
            p.registerAndLogin();
            p.hello();
        }
        check("bad input gets an ERROR and the connection stays usable", sendGarbage(pa));

        // ---------- Bi-directional: message around the circle ----------
        pa.chat(b, "circle 1");
        pb.chat(c, "circle 2");
        pc.chat(d, "circle 3");
        pd.chat(a, "circle 4");
        check("A received exactly circle 4 from D", onlyText(pa.chats(400), "circle 4"));
        check("B received exactly circle 1", onlyText(pb.chats(0), "circle 1"));
        check("C received exactly circle 2", onlyText(pc.chats(0), "circle 2"));
        check("D received exactly circle 3", onlyText(pd.chats(0), "circle 3"));

        // ---------- Privacy: a back-and-forth between A and B never shows on C ----------
        pa.chat(b, "private 1");
        pb.chat(a, "private 2");
        pa.chat(b, "private 3");
        check("A got B's reply", onlyText(pa.chats(400), "private 2"));
        check("B got both of A's messages", pb.chats(0).size() == 2);
        check("C saw none of the private conversation", pc.chats(0).isEmpty());

        // ---------- Encapsulation ----------
        String ta = "مرحبا \"quotes\" 'single' {braces} a|b back\\slash literal\\n literal\\t\nline 2\nline 3";
        pa.chat(b, ta);
        List<Message> got = pb.chats(400);
        check("special-character message arrives exactly as typed", got.size() == 1 && ta.equals(got.get(0).text));

        for (int i = 1; i <= 20; i++) pa.chat(b, Integer.toString(i));
        got = pb.chats(800);
        boolean inOrder = got.size() == 20;
        for (int i = 0; inOrder && i < 20; i++) inOrder = Integer.toString(i + 1).equals(got.get(i).text);
        check("20 quick messages arrive separately, in order, none merged or split", inOrder);

        // ---------- Simultaneous sends ----------
        Thread t1 = new Thread(() -> pa.chat(c, "same moment from A"));
        Thread t2 = new Thread(() -> pb.chat(c, "same moment from B"));
        t1.start(); t2.start(); t1.join(); t2.join();
        check("two phones sending at the same moment: both arrive", pc.chats(400).size() == 2);

        // ---------- Airplane mode: no loss, no duplicates ----------
        pb.chats(0);
        pb.closeBlocking();                                    // B goes offline
        Thread.sleep(200);
        pa.chat(b, "offline 1");
        String resendId = pa.chat(b, "offline 2");
        pa.chatWithId(b, "offline 2", resendId);               // A's phone resends (lost ACK)
        pa.chat(b, "offline 3");
        Thread.sleep(300);
        Phone pb2 = new Phone(b).open();                       // B is back
        pb2.lastSeenId = pb.lastSeenId;
        pb2.registerAndLogin();
        List<Message> missed = pb2.hello();
        check("offline phone gets the 3 missed messages after reconnect",
                missed.size() == 3 && missed.get(0).text.equals("offline 1") && missed.get(2).text.equals("offline 3"));

        pa.chats(0);
        pa.chat(b, "live after reconnect");
        check("live messages flow again after reconnect", onlyText(pb2.chats(400), "live after reconnect"));

        // ---------- Group chat ----------
        for (Phone p : List.of(pa, pb2, pc)) {
            check(p.user + " joins #team" + run, p.request(Message.Type.JOIN, "#team" + run, null).type == Message.Type.ACK);
        }
        pa.chats(0); pb2.chats(0); pc.chats(0); pd.chats(0);
        pa.chat("#team" + run, "group hello");
        check("group check 1: every member gets it",
                onlyText(pb2.chats(400), "group hello") && onlyText(pc.chats(0), "group hello"));
        check("non-member D does not get group messages", pd.chats(0).isEmpty());
        check("non-member cannot post", pd.request(Message.Type.CHAT, "#team" + run, "hi").type == Message.Type.ERROR);

        pc.closeBlocking();                                    // C offline
        Thread.sleep(200);
        pa.chat("#team" + run, "group missed 1");
        pb2.chat("#team" + run, "group missed 2");
        Thread.sleep(300);
        Phone pc2 = new Phone(c).open();
        pc2.lastSeenId = pc.lastSeenId;
        pc2.registerAndLogin();
        missed = pc2.hello();
        check("group check 2: offline member gets missed group messages exactly once",
                missed.size() == 2 && missed.stream().allMatch(m -> m.target.equals("#team" + run)));

        // ---------- Second device: full history ----------
        Phone pa2 = new Phone(a).open();
        pa2.registerAndLogin();
        List<Message> history = pa2.hello();                   // lastSeenId = 0
        check("second device gets A's full history (" + history.size() + " messages)", history.size() >= 30);
        boolean targetsOk = history.stream().allMatch(m -> m.target.startsWith("#") || m.target.equals(a)
                || m.sender.equals(a));
        check("group check 3: every history message is A's own or to A or to A's room", targetsOk);

        pa.chats(0);
        pa.chat(b, "sent from phone 1");
        check("A's second phone also shows what phone 1 sent", onlyText(pa2.chats(400), "sent from phone 1"));

        for (Phone p : List.of(pa, pa2, pb2, pc2, pd)) p.close();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.out.println("restart check: restart " + a + " " + history.size());
    }

    static boolean sendGarbage(Phone p) throws Exception {
        p.send("this is not protocol A");
        Message m = p.next();
        return m != null && m.type == Message.Type.ERROR && p.isOpen();
    }

    static boolean onlyText(List<Message> got, String text) {
        return got.size() == 1 && text.equals(got.get(0).text);
    }

    /** After a server restart: the same user logs in on a fresh device and must see the same history. */
    static void restartCheck(String user, int expected) throws Exception {
        Phone p = new Phone(user).open();
        p.registerAndLogin();
        List<Message> history = p.hello();
        // the second-device test happened before 1 more message ("sent from phone 1") was sent
        check("after restart: history still has all " + (expected + 1) + " messages",
                history.size() == expected + 1);
        p.close();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
    }
}
