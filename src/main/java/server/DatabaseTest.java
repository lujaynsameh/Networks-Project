package server;

import java.io.File;
import java.util.List;

/**
 * Tests for the database feature (registration + persistent storage).
 * Uses a throwaway file, test.db, which is deleted at the start and the end.
 * "Restart" is simulated by opening the same file again with a new Database object.
 */
public class DatabaseTest {

    static int failures = 0;
    static final String FILE = "test.db";

    static void check(String name, boolean ok) {
        if (!ok) failures++;
        System.out.println((ok ? "PASS: " : "FAIL: ") + name);
    }

    static Message chat(String clientId, String from, String to, String text) {
        Message m = new Message();
        m.type = Message.Type.CHAT;
        m.clientMsgId = clientId;
        m.sender = from;
        m.target = to;
        m.text = text;
        m.timestamp = System.currentTimeMillis();
        return m;
    }

    public static void main(String[] args) {
        new File(FILE).delete();

        // ---- Registration and login (rubric: registration check 1) ----
        Database db = new Database(FILE);
        check("register works", db.register("lujayn", "secret1") == null);
        check("duplicate username rejected", db.register("lujayn", "other") != null);
        check("bad username rejected", db.register("a", "secret1") != null);
        check("correct password accepted", db.checkLogin("lujayn", "secret1"));
        check("wrong password rejected", !db.checkLogin("lujayn", "wrong"));
        check("unknown user rejected", !db.checkLogin("nobody", "secret1"));

        // ---- Messages: ids, dedup ----
        SqliteMessageStore store = new SqliteMessageStore(db);
        Message a = store.add(chat("c1", "lujayn", "jana", "one"));
        Message b = store.add(chat("c2", "lujayn", "jana", "two | with pipe"));
        Message dup = store.add(chat("c1", "lujayn", "jana", "one"));
        check("ids increase", b.id == a.id + 1);
        check("duplicate returns the original id", dup.id == a.id);
        check("duplicate is a different object (ChatHub uses this to skip delivery)", dup != a);
        check("duplicate not stored twice", store.getAfter(0).size() == 2);

        // ---- Rooms ----
        Rooms rooms = new SqliteRooms(db);
        rooms.join("#team", "lujayn");
        rooms.join("#team", "jana");
        rooms.join("#team", "jana");          // twice: must not fail
        rooms.join("#team", "jessy");
        rooms.leave("#team", "jessy");

        // ---- "Restart": open the same file again (rubric: registration check 3) ----
        Database db2 = new Database(FILE);
        SqliteMessageStore store2 = new SqliteMessageStore(db2);
        Rooms rooms2 = new SqliteRooms(db2);
        List<Message> all = store2.getAfter(0);
        check("messages survive restart", all.size() == 2);
        check("text survives exactly", "two | with pipe".equals(all.get(1).text));
        check("login still works after restart", db2.checkLogin("lujayn", "secret1"));
        check("room members survive restart", rooms2.isMember("#team", "lujayn")
                && rooms2.isMember("#team", "jana"));
        check("a member who left stays out after restart", !rooms2.isMember("#team", "jessy"));
        Message c = store2.add(chat("c3", "jana", "lujayn", "three"));
        check("new ids continue after restart (never reused)", c.id == b.id + 1);
        check("dedup still works after restart", store2.add(chat("c2", "lujayn", "jana", "x")).id == b.id);

        // ---- Passwords are not stored in plain text ----
        try (var ps = db2.connection().prepareStatement("SELECT password_hash FROM users WHERE username='lujayn'");
             var rs = ps.executeQuery()) {
            rs.next();
            check("stored hash is not the plain password", !rs.getString(1).contains("secret1"));
        } catch (Exception e) {
            check("read password hash", false);
        }

        new File(FILE).delete();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
    }
}
