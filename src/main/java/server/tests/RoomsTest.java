package server;

public class RoomsTest {

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS: " : "FAIL: ") + name);
    }

    public static void main(String[] args) {
        Rooms rooms = new Rooms();

        rooms.join("#general", "jana");
        rooms.join("#general", "halas");
        check("room has 2 members", rooms.members("#general").size() == 2);
        check("jana is a member", rooms.isMember("#general", "jana"));

        rooms.join("#general", "jana");   // joining twice must not duplicate
        check("joining twice keeps 2 members", rooms.members("#general").size() == 2);

        rooms.leave("#general", "halas");
        check("halas left the room", !rooms.isMember("#general", "halas"));
        check("jana is still a member", rooms.isMember("#general", "jana"));

        check("unknown room is empty", rooms.members("#nothing").isEmpty());
        rooms.leave("#nothing", "jana");  // must not crash
        check("leaving an unknown room does not crash", true);

        rooms.join("#study", "jana");
        check("roomsOf returns both rooms", rooms.roomsOf("jana").size() == 2);
    }
}