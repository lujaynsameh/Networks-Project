package server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Regenerates the three tables in the design report (Section 4) from the real classes:
 *   M1  Protocol A vs B: frame size and encode+decode time
 *   M2  ChatHub scalability (N in-process senders, in-memory store, no network)
 *   M3  Password hashing cost (same PBKDF2 parameters as Database.java)
 * Run: mvn -q compile exec:java -Dexec.mainClass=server.ReportBenchmark
 * Runs everything twice and prints the second (JIT-warm) pass.
 */
public class ReportBenchmark {
    static Message chat(String text) {
        Message m = new Message();
        m.type = Message.Type.CHAT; m.id = 100000; m.clientMsgId = "1765432109876-k3j9x2a";
        m.sender = "alice"; m.target = "bob"; m.timestamp = 1765432109876L; m.text = text;
        return m;
    }
    static double median(double[] a) { double[] b = a.clone(); Arrays.sort(b); return b[b.length/2]; }

    public static void main(String[] args) throws Exception {
        java.io.PrintStream real = System.out; System.setOut(new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
        run(); System.setOut(real); run();
    }
    static void run() throws Exception {
        ProtocolA A = new ProtocolA(); ProtocolB B = new ProtocolB();
        // ---------- correctness on the rubric's special-character message
        String special = "مرحبا \"quotes\" {braces} a|b|c back\\slash literal \\n and \\t\nline2\n\tline3";
        for (Protocol p : List.of(A, B)) {
            Message back = p.decode(p.encode(chat(special)));
            System.out.println("ROUNDTRIP " + p.getClass().getSimpleName() + " exact=" + special.equals(back.text)
                + " one-frame=" + (p.encode(chat(special)).chars().filter(c -> c=='\n').count()==0));
        }
        // ---------- M1: size + codec time
        String[][] samples = {{"short (11 chars)", "hello world"}, {"medium (120 chars)", "x".repeat(120)},
            {"long (500 chars)", "y".repeat(500)}, {"Arabic (20 chars)", "مرحبا بالعالم كيف حالك"}};
        System.out.println("M1 label | sizeA | sizeB | A us/msg | B us/msg");
        for (String[] s : samples) {
            Message m = chat(s[1]);
            int sa = A.encode(m).getBytes(StandardCharsets.UTF_8).length + 1; // +newline
            int sb = B.encode(m).getBytes(StandardCharsets.UTF_8).length;
            double[] ta = new double[21], tb = new double[21];
            for (int r = 0; r < 21; r++) {            // first run = JIT warm-up, discarded below
                int n = 20000; long t0 = System.nanoTime();
                for (int i = 0; i < n; i++) A.decode(A.encode(m));
                ta[r] = (System.nanoTime() - t0) / 1e3 / n;
                t0 = System.nanoTime();
                for (int i = 0; i < n; i++) B.decode(B.encode(m));
                tb[r] = (System.nanoTime() - t0) / 1e3 / n;
            }
            System.out.printf("M1 %s | %d | %d | %.2f | %.2f%n", s[0], sa, sb,
                median(Arrays.copyOfRange(ta,1,21)), median(Arrays.copyOfRange(tb,1,21)));
        }
        // ---------- M2: ChatHub scalability, in-process, in-memory store
        System.out.println("M2 N | msgs | avg us | p95 us | max us | msg/s | lost | dup");
        for (int n : new int[]{1, 2, 5, 10, 50}) {
            double[] avgs = new double[5], p95s = new double[5], thr = new double[5], maxs = new double[5];
            long lost = 0, dup = 0; int total = 0;
            for (int rep = 0; rep < 5; rep++) {
                int per = 200; total = n * per;
                ChatHub hub = new ChatHub(new InMemoryMessageStore(), new Rooms());
                Map<String, Map<String,Integer>> got = new ConcurrentHashMap<>();
                List<ChatHub.Client> clients = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    String u = "u" + i; got.put(u, new ConcurrentHashMap<>());
                    ChatHub.Client c = msg -> { String w = A.encode(msg);       // same encode the server does
                        if (msg.type == Message.Type.CHAT) got.get(u).merge(msg.clientMsgId, 1, Integer::sum); };
                    clients.add(c); hub.onHello(u, Long.MAX_VALUE, c);
                }
                long[] lat = new long[total]; CountDownLatch go = new CountDownLatch(1);
                List<Thread> ts = new ArrayList<>(); long[] t0 = new long[1];
                for (int i = 0; i < n; i++) {
                    final int me = i; Thread t = new Thread(() -> {
                        try { go.await(); } catch (Exception e) {}
                        for (int k = 0; k < per; k++) {
                            Message m = chat("hello " + k); m.id = 0; m.sender = "u" + me;
                            m.target = "u" + ((me + 1) % n); m.clientMsgId = "r" + me + "-" + k;
                            long s = System.nanoTime(); hub.onChat(m, clients.get(me));
                            lat[me * per + k] = System.nanoTime() - s;
                        }});
                    ts.add(t); t.start();
                }
                long start = System.nanoTime(); go.countDown(); for (Thread t : ts) t.join();
                double secs = (System.nanoTime() - start) / 1e9;
                long l = 0, d = 0;
                for (int i = 0; i < n; i++) for (int k = 0; k < per; k++) {
                    if (n == 1) continue;  // to itself: only ACKed
                    Integer c = got.get("u" + ((i + 1) % n)).get("r" + i + "-" + k);
                    if (c == null) l++; else if (c > 1) d += c - 1;
                }
                lost += l; dup += d;
                Arrays.sort(lat);
                avgs[rep] = Arrays.stream(lat).average().orElse(0) / 1e3;
                p95s[rep] = lat[(int) Math.ceil(0.95 * lat.length) - 1] / 1e3;
                maxs[rep] = lat[lat.length - 1] / 1e3; thr[rep] = total / secs;
            }
            System.out.printf("M2 %d | %d | %.1f | %.1f | %.0f | %.0f | %d | %d%n", n, total,
                median(avgs), median(p95s), median(maxs), median(thr), lost, dup);
        }
        // ---------- M3: password hashing cost
        System.out.println("M3 scheme | ms/hash (median of 30) | guesses/s/core");
        byte[] salt = new byte[16]; new SecureRandom().nextBytes(salt);
        for (int it : new int[]{1, 10_000, 100_000}) {
            double[] ms = new double[30];
            for (int r = 0; r < 33; r++) {
                long t0 = System.nanoTime();
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec("secret1".toCharArray(), salt, it, 256));
                if (r >= 3) ms[r - 3] = (System.nanoTime() - t0) / 1e6;
            }
            double md = median(ms);
            System.out.printf("M3 PBKDF2-%d | %.3f | %.0f%n", it, md, 1000 / md);
        }
        MessageDigest sha = MessageDigest.getInstance("SHA-256"); double[] us = new double[30];
        for (int r = 0; r < 60; r++) { long t0 = System.nanoTime();
            for (int i = 0; i < 1000; i++) sha.digest(("secret1" + i).getBytes());
            if (r >= 30) us[r - 30] = (System.nanoTime() - t0) / 1e6 / 1000; }
        double md = median(us); System.out.printf("M3 SHA-256 | %.5f | %.0f%n", md, 1000 / md);
    }
}
