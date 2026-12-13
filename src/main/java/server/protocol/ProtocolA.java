package server;


import java.util.ArrayList;
import java.util.List;

/**
 * Protocol A: a custom, human-readable, line-based text protocol (sent over TCP).
 *
 * One message = one line. Seven fields separated by '|':
 *   TYPE|id|clientMsgId|sender|target|timestamp|text
 *
 * Escaping (so text can contain anything):
 *   '\'  ->  \\        '|'  ->  \|        newline  ->  \n
 *
 * Examples:
 *   CHAT|0|c1|bob|alice|0|hello alice
 *   REGISTER|0||alice||0|mypassword
 *
 * encode() does NOT add the final newline; the sender adds "\n" when writing to the socket.
 */
public class ProtocolA implements Protocol {

    private static final int FIELD_COUNT = 7;

    @Override
    public String encode(Message m) {
        return (m.type == null ? "" : m.type.name()) + "|"
                + m.id + "|"
                + escape(m.clientMsgId) + "|"
                + escape(m.sender) + "|"
                + escape(m.target) + "|"
                + m.timestamp + "|"
                + escape(m.text);
    }

    /**
     * Turns one received line back into a Message.
     * Never throws: if the line is invalid, it returns a Message of type ERROR
     * whose text explains the problem (team rule: bad input = ERROR reply, never a crash).
     */
    @Override
    public Message decode(String raw) {
        try {
            return parse(raw);
        } catch (IllegalArgumentException e) {   // also covers NumberFormatException
            return error("bad format: " + e.getMessage());
        }
    }

    /** Builds an ERROR message from the server. */
    public static Message error(String reason) {
        Message m = new Message();
        m.type = Message.Type.ERROR;
        m.sender = "server";
        m.text = reason;
        m.timestamp = System.currentTimeMillis();
        return m;
    }

    /** The real parser. Throws IllegalArgumentException on invalid input; decode() catches it. */
    private Message parse(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("empty message");
        }
        String line = raw.replaceAll("[\\r\\n]+$", "");   // remove trailing line ending only
        List<String> f = split(line);
        if (f.size() != FIELD_COUNT) {
            throw new IllegalArgumentException("expected " + FIELD_COUNT + " fields but got " + f.size());
        }

        Message m = new Message();
        try {
            m.type = Message.Type.valueOf(f.get(0).trim().toUpperCase());
            m.id = parseLong(f.get(1));
            m.timestamp = parseLong(f.get(5));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("bad type or number: " + e.getMessage());
        }
        m.clientMsgId = emptyToNull(f.get(2));
        m.sender = emptyToNull(f.get(3));
        m.target = emptyToNull(f.get(4));
        m.text = f.get(6);
        return m;
    }

    /** Splits on '|' that are NOT escaped, and removes the escaping while doing so. */
    private static List<String> split(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                char next = line.charAt(++i);
                cur.append(next == 'n' ? '\n' : next);
            } else if (c == '|') {
                fields.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        fields.add(cur.toString());
        return fields;
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '|' -> sb.append("\\|");
                case '\n' -> sb.append("\\n");
                case '\r' -> { }                       // drop carriage returns
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static long parseLong(String s) {
        return s.isBlank() ? 0 : Long.parseLong(s.trim());
    }

    private static String emptyToNull(String s) {
        return s.isEmpty() ? null : s;
    }
}