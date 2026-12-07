package server;

/**
 * Tests for Protocol A. Run it: every line should say PASS.
 * Covers the TA's encapsulation test (special characters) and garbage input.
 */
public class ProtocolATest {

    static int failures = 0;

    static void check(String name, boolean ok) {
        if (!ok) failures++;
        System.out.println((ok ? "PASS: " : "FAIL: ") + name);
    }

    static Message chat(String text) {
        Message m = new Message();
        m.type = Message.Type.CHAT;
        m.id = 42;
        m.clientMsgId = "c-1733-123";
        m.sender = "lujayn";
        m.target = "jana";
        m.timestamp = 1733360000000L;
        m.text = text;
        return m;
    }

    /** Encodes then decodes, and checks every field survived unchanged. */
    static boolean roundTrip(Protocol p, String text) {
        Message in = chat(text);
        Message out = p.decode(p.encode(in));
        return out.type == in.type && out.id == in.id && out.timestamp == in.timestamp
                && in.clientMsgId.equals(out.clientMsgId) && in.sender.equals(out.sender)
                && in.target.equals(out.target) && in.text.equals(out.text);
    }

    public static void main(String[] args) {
        Protocol p = new ProtocolA();

        // 1. The TA's test message: Arabic, quotes, braces, pipe, backslash,
        //    \n and \t typed as two characters, and real multiple lines.
        String ta = "مرحبا يا جماعة \"quoted\" 'single' {braces} [x] a|b|c back\\slash "
                + "literal\\n literal\\t\nsecond line\n\nfourth line";
        check("TA special-character message arrives exactly as typed", roundTrip(p, ta));
        check("pipe only", roundTrip(p, "|||"));
        check("backslash at the very end", roundTrip(p, "ends with \\"));
        check("backslash before n stays two characters", roundTrip(p, "\\n"));
        check("real tab character", roundTrip(p, "a\tb"));
        check("empty text", roundTrip(p, ""));
        check("emoji", roundTrip(p, "hi 😀👍"));
        check("encoded line has no real newline (one message = one line)",
                !p.encode(chat("a\nb")).contains("\n"));

        // 2. HELLO carries lastSeenId in the id field
        Message hello = p.decode("HELLO|57||||0|");
        check("HELLO decodes with lastSeenId 57", hello.type == Message.Type.HELLO && hello.id == 57);

        // 3. Garbage never throws; it comes back as an ERROR message
        String[] garbage = {
                null, "", "hello", "CHAT|1|2", "NOPE|0||a|b|0|x", "CHAT|abc|c|a|b|0|x",
                "CHAT|1|c|a|b|notanumber|x", "||||||", "CHAT|1|c|a|b|0|x|extra", "\\\\\\|"
        };
        for (String g : garbage) {
            Message m;
            try {
                m = p.decode(g);
            } catch (RuntimeException e) {
                m = null;
            }
            check("garbage " + (g == null ? "null" : "\"" + g + "\"") + " -> ERROR, no exception",
                    m != null && m.type == Message.Type.ERROR && m.text != null);
        }

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
    }
}
