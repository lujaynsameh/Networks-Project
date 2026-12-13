package server;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Stores every message in SQLite, so history survives restarts and clients can sync after being offline.
 * Implements the team's MessageStore interface.
 *
 * Duplicate protection: if a message with the same (sender, clientMsgId) already exists,
 * add() returns the existing one instead of inserting a second copy.
 */
public class SqliteMessageStore implements MessageStore {

    private final Database db;

    public SqliteMessageStore(Database db) {
        this.db = db;
    }

    @Override
    public Message add(Message m) {
        synchronized (db) {
            Message existing = find(m.sender, m.clientMsgId);
            if (existing != null) {
                return existing;
            }
            if (m.timestamp == 0) {
                m.timestamp = System.currentTimeMillis();
            }
            String sql = "INSERT INTO messages (client_msg_id, type, sender, target, text, timestamp) "
                    + "VALUES (?,?,?,?,?,?)";
            try (PreparedStatement ps = db.connection().prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, m.clientMsgId);
                ps.setString(2, m.type == null ? Message.Type.CHAT.name() : m.type.name());
                ps.setString(3, m.sender);
                ps.setString(4, m.target);
                ps.setString(5, m.text);
                ps.setLong(6, m.timestamp);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (keys.next()) {
                        m.id = keys.getLong(1);     // the server-assigned id
                    }
                }
                return m;
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }
    }

    /** All messages with id greater than lastId, oldest first. */
    @Override
    public List<Message> getAfter(long lastId) {
        return query("SELECT * FROM messages WHERE id > ? ORDER BY id", lastId);
    }

    /** Same as getAfter, but only messages sent or received by this user (used for offline sync). */
    public List<Message> getAfterFor(String user, long lastId) {
        return query("SELECT * FROM messages WHERE id > ? AND (sender = ? OR target = ?) ORDER BY id",
                lastId, user, user);
    }

    /** Finds an already-stored message by sender + clientMsgId, or null. */
    public Message find(String sender, String clientMsgId) {
        if (sender == null || clientMsgId == null) {
            return null;
        }
        List<Message> r = query("SELECT * FROM messages WHERE sender = ? AND client_msg_id = ?",
                sender, clientMsgId);
        return r.isEmpty() ? null : r.get(0);
    }

    private List<Message> query(String sql, Object... params) {
        synchronized (db) {
            List<Message> out = new ArrayList<>();
            try (PreparedStatement ps = db.connection().prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(fromRow(rs));
                    }
                }
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
            return out;
        }
    }

    private static Message fromRow(ResultSet rs) throws SQLException {
        Message m = new Message();
        m.id = rs.getLong("id");
        m.clientMsgId = rs.getString("client_msg_id");
        m.type = Message.Type.valueOf(rs.getString("type"));
        m.sender = rs.getString("sender");
        m.target = rs.getString("target");
        m.text = rs.getString("text");
        m.timestamp = rs.getLong("timestamp");
        return m;
    }
}
