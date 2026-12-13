package server;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scalability test (task 1.10), speaking the real protocol.
 *
 * For each N: N bots register, log in and send HELLO. Each bot sends
 * MSGS_PER_CLIENT chat messages to the next bot (bot i -> bot i+1).
 * Latency = round trip from sending a CHAT to receiving its ACK, measured on the
 * sender's own clock (no clock mismatch between machines), divided by 2.
 * We also count what each receiver got, to check no loss and no duplicates.
 *
 * Run (server must be running; use a separate database so test users stay out of the demo):
 *   terminal 1: mvn -q compile exec:java -Dexec.mainClass=server.Main -Dexec.args="loadtest.db"
 *   terminal 2: mvn -q compile exec:java -Dexec.mainClass=server.LoadTest [-Dexec.args="<server-ip>"]
 */
public class LoadTest {
    static final int[] SIZES = {1, 2, 5, 10, 50};
    static final int MSGS_PER_CLIENT = 20;
    static final int INTERVAL_MS = 50;
    static final String PASSWORD = "loadtest";
 // Which protocol the test speaks: "A" or "B". Change this ONE value.
 //Set PROTO_NAME below to "A" or "B" to choose the protocol
    static final String PROTO_NAME = "A";
    
    static final Protocol PROTO = PROTO_NAME.equals("B") ? new ProtocolB() : new ProtocolA();
    static class Bot extends WebSocketClient {
        final String name;
        final LinkedBlockingQueue<Message> replies = new LinkedBlockingQueue<>();  // ACK / ERROR
        final Map<String, Long> sentAt = new ConcurrentHashMap<>();              // clientMsgId -> send time
        final List<Long> rttNs = java.util.Collections.synchronizedList(new ArrayList<>());
        final Map<String, AtomicInteger> receivedCount = new ConcurrentHashMap<>(); // clientMsgId -> times received
        final CountDownLatch opened = new CountDownLatch(1);

        Bot(URI uri, String name) {
            super(uri);
            this.name = name;
            setTcpNoDelay(true);
        }

        @Override public void onOpen(ServerHandshake h) { opened.countDown(); }

        @Override public void onMessage(String raw) {
            Message m = PROTO.decode(raw);
            if (m.type == Message.Type.ACK && m.clientMsgId != null) {
                Long t0 = sentAt.remove(m.clientMsgId);
                if (t0 != null) rttNs.add(System.nanoTime() - t0);
            } else if (m.type == Message.Type.CHAT) {
                receivedCount.computeIfAbsent(m.clientMsgId, k -> new AtomicInteger()).incrementAndGet();
            } else {
                replies.add(m);                         // login / register replies
            }
        }

        @Override public void onClose(int c, String r, boolean remote) {}
        @Override public void onError(Exception e) {}

        Message request(Message.Type type, String text) throws InterruptedException {
            Message m = new Message();
            m.type = type;
            m.sender = name;
            m.text = text;
            send(PROTO.encode(m));
            return replies.poll(10, TimeUnit.SECONDS);
        }

        void chat(String target, String clientMsgId, String text) {
            Message m = new Message();
            m.type = Message.Type.CHAT;
            m.clientMsgId = clientMsgId;
            m.target = target;
            m.text = text;
            sentAt.put(clientMsgId, System.nanoTime());
            send(PROTO.encode(m));
        }
    }

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "localhost";
        //selects which protcol based on the  PROTO_NAME variable
       URI uri = new URI("ws://" + host + ":8081/?proto=" + PROTO_NAME);

        StringBuilder table = new StringBuilder();
        table.append("| Clients (N) | Messages | Avg one-way (ms) | Median (ms) | p95 (ms) | Max (ms) | Lost | Duplicated |\n");
        table.append("|---|---|---|---|---|---|---|---|\n");

        for (int n : SIZES) {
            List<Bot> bots = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Bot b = new Bot(uri, "lt" + n + "_" + i);
                b.connect();
                bots.add(b);
            }
            for (Bot b : bots) {
                if (!b.opened.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(b.name + " failed to connect");
                }
                b.request(Message.Type.REGISTER, PASSWORD);           // "username already taken" on reruns is fine
                Message login = b.request(Message.Type.LOGIN, PASSWORD);
                if (login == null || login.type != Message.Type.ACK) {
                    throw new IllegalStateException(b.name + " could not log in: " + (login == null ? "timeout" : login.text));
                }
                Message hello = new Message();
                hello.type = Message.Type.HELLO;
                hello.id = Long.MAX_VALUE;                            // "I have everything": no history sync
                b.send(PROTO.encode(hello));
                Message synced = b.replies.poll(10, TimeUnit.SECONDS); // wait until the server registered us
                if (synced == null || !"synced".equals(synced.text)) {
                    throw new IllegalStateException(b.name + " HELLO not confirmed");
                }
            }

            String run = Long.toString(System.nanoTime(), 36);         // makes clientMsgIds unique per run
            List<Thread> senders = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Bot b = bots.get(i);
                String target = bots.get((i + 1) % n).name;           // n = 1: sends to itself
                Thread t = new Thread(() -> {
                    try {
                        for (int m = 0; m < MSGS_PER_CLIENT; m++) {
                            b.chat(target, run + "-" + b.name + "-" + m, "load test message " + m);
                            Thread.sleep(INTERVAL_MS);
                        }
                    } catch (Exception ignored) {}
                });
                senders.add(t);
                t.start();
            }
            for (Thread t : senders) t.join();
            Thread.sleep(1500);                                        // let in-flight messages arrive

            List<Long> all = new ArrayList<>();
            long lost = 0, duplicated = 0;
            for (int i = 0; i < n; i++) {
                Bot sender = bots.get(i);
                Bot receiver = bots.get((i + 1) % n);
                all.addAll(sender.rttNs);
                for (int m = 0; m < MSGS_PER_CLIENT; m++) {
                    AtomicInteger c = receiver.receivedCount.get(run + "-" + sender.name + "-" + m);
                    int times = c == null ? 0 : c.get();
                    if (n == 1) times = 1;   // a message to yourself is only ACKed (your phone already shows it)
                    if (times == 0) lost++;
                    if (times > 1) duplicated += times - 1;
                }
            }
            bots.forEach(WebSocketClient::close);

            long[] ns = all.stream().mapToLong(Long::longValue).sorted().toArray();
            double avg = Arrays.stream(ns).average().orElse(Double.NaN) / 2 / 1e6;
            double med = ns.length == 0 ? Double.NaN : ns[ns.length / 2] / 2 / 1e6;
            double p95 = ns.length == 0 ? Double.NaN : ns[(int) Math.ceil(0.95 * ns.length) - 1] / 2 / 1e6;
            double max = ns.length == 0 ? Double.NaN : ns[ns.length - 1] / 2 / 1e6;
            long sent = (long) n * MSGS_PER_CLIENT;
            table.append(String.format("| %d | %d | %.2f | %.2f | %.2f | %.2f | %d | %d |%n",
                    n, sent, avg, med, p95, max, lost, duplicated));
            System.out.printf("N=%d done: avg %.2f ms, ACKs %d/%d, lost %d, duplicated %d%n",
                    n, avg, ns.length, sent, lost, duplicated);
            Thread.sleep(500);
        }
        System.out.println();
        System.out.println(table);
    }
}
