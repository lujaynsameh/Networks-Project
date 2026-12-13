package server;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Room membership that survives a server restart.
 * Extends Person 2's in-memory Rooms: every JOIN/LEAVE is written to the
 * room_members table first, then applied in memory. On startup the table is
 * loaded back into memory, so reads (members, isMember) stay fast.
 *
 * Same idea as SqliteMessageStore vs InMemoryMessageStore: the rest of the
 * server only sees a Rooms object and does not know where it is saved.
 */
public class SqliteRooms extends Rooms {

    private final Database db;

    public SqliteRooms(Database db) {
        this.db = db;
        synchronized (db) {
            try (PreparedStatement ps = db.connection().prepareStatement(
                    "SELECT room, username FROM room_members");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    super.join(rs.getString("room"), rs.getString("username"));  // memory only
                }
            } catch (SQLException e) {
                throw new RuntimeException("Cannot load rooms", e);
            }
        }
    }

    @Override
    public void join(String room, String user) {
        // INSERT OR IGNORE: joining a room you are already in is not an error
        update("INSERT OR IGNORE INTO room_members (room, username) VALUES (?, ?)", room, user);
        super.join(room, user);
    }

    @Override
    public void leave(String room, String user) {
        update("DELETE FROM room_members WHERE room = ? AND username = ?", room, user);
        super.leave(room, user);
    }

    private void update(String sql, String room, String user) {
        synchronized (db) {   // one shared SQLite connection, same lock as SqliteMessageStore
            try (PreparedStatement ps = db.connection().prepareStatement(sql)) {
                ps.setString(1, room);
                ps.setString(2, user);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
