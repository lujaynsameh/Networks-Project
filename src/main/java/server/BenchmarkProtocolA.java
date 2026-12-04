
package server;

import com.google.gson.Gson;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/**
 * Measures Protocol A over TCP. Start ProtocolAServer first, then run this.
 * Latency = time from sending a CHAT until the receiving client gets it.
 * Also compares message SIZE: Protocol A text vs the same message as JSON (Protocol B).
 */
public class BenchmarkProtocolA {

    static final int N = 200;
    static final int WARMUP = 20;

    public static void main(String[] args) throws Exception {
        ProtocolA proto = new ProtocolA();
        try (Conn a = new Conn("bench_a", proto); Conn b = new Conn("bench_b", proto)) {

            for (int i = 0; i < WARMUP; i++) {          // warm-up so the JVM is not cold
                roundTrip(a, b, proto, i);
            }

            long[] lat = new long[N];
            long startAll = System.nanoTime();
            for (int i = 0; i < N; i++) {
                lat[i] = roundTrip(a, b, proto, i);
            }
            long total = System.nanoTime() - startAll;

            Arrays.sort(lat);
            double avg = Arrays.stream(lat).average().orElse(0) / 1e6;
            double median = lat[N / 2] / 1e6;
            double p95 = lat[(int) Math.ceil(0.95 * N) - 1] / 1e6;
            double throughput = N / (total / 1e9);

            Message sample = chat("bench_a", "bench_b", "message 100");
            sample.id = 100;
            sample.timestamp = System.currentTimeMillis();
            int sizeA = proto.encode(sample).getBytes(StandardCharsets.UTF_8).length + 1;   // +1 for newline
            int sizeJson = new Gson().toJson(sample).getBytes(StandardCharsets.UTF_8).length;

            System.out.println("=== Protocol A (text over TCP) ===");
            System.out.printf("Messages:         %d%n", N);
            System.out.printf("Average latency:  %.3f ms%n", avg);
            System.out.printf("Median latency:   %.3f ms%n", median);
            System.out.printf("95th percentile:  %.3f ms%n", p95);
            System.out.printf("Throughput:       %.1f messages/sec%n", throughput);
            System.out.printf("Message size A:   %d bytes%n", sizeA);
            System.out.printf("Same message as JSON: %d bytes%n", sizeJson);
        }
    }

    /** Sends one message from a to b and returns how long it took, in nanoseconds. */
    private static long roundTrip(Conn a, Conn b, ProtocolA proto, int i) throws IOException {
        Message m = chat("bench_a", "bench_b", "message " + i);
        long t0 = System.nanoTime();
        a.send(m);
        a.read();      // ACK from the server
        b.read();      // the CHAT delivered to b
        return System.nanoTime() - t0;
    }

    private static Message chat(String from, String to, String text) {
        Message m = new Message();
        m.type = Message.Type.CHAT;
        m.clientMsgId = UUID.randomUUID().toString();
        m.sender = from;
        m.target = to;
        m.text = text;
        return m;
    }

    /** A connected, logged-in client. */
    static class Conn implements AutoCloseable {
        final Socket socket;
        final BufferedReader in;
        final PrintWriter out;
        final ProtocolA proto;

        Conn(String user, ProtocolA proto) throws IOException {
            this.proto = proto;
            socket = new Socket("127.0.0.1", ProtocolAServer.PORT);
            socket.setSoTimeout(5000);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            send(auth(Message.Type.REGISTER, user));
            read();                                       // ACK, or ERROR if already registered (fine)
            send(auth(Message.Type.LOGIN, user));
            read();
        }

        private static Message auth(Message.Type type, String user) {
            Message m = new Message();
            m.type = type;
            m.sender = user;
            m.text = "pw123";
            return m;
        }

        void send(Message m) {
            out.print(proto.encode(m) + "\n");
            out.flush();
        }

        Message read() throws IOException {
            String line = in.readLine();
            if (line == null) {
                throw new IOException("server closed the connection");
            }
            return proto.decode(line);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}