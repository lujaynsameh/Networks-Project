
package server;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * SQLite database: user registration/login and the tables used by SqliteMessageStore.
 * All methods are synchronized because many client threads use one shared connection.
 *
 * Passwords are never stored in plain text: we store a random salt plus a PBKDF2-SHA256 hash.
 */
public class Database {

    private static final Pattern USERNAME_OK = Pattern.compile("[A-Za-z0-9_]{3,20}");
    private final Connection conn;

    public Database(String file) {
        try {
            conn = DriverManager.getConnection("jdbc:sqlite:" + file);
            try (Statement st = conn.createStatement()) {
                // WAL mode: commits append to a log instead of rewriting the database file.
                // Measured: ~1 ms -> ~0.05 ms per insert. With synchronous=NORMAL a committed
                // message survives the server process crashing or restarting; only a sudden
                // power loss could lose the last few commits.
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS users ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "username TEXT UNIQUE NOT NULL, "
                        + "salt TEXT NOT NULL, "
                        + "password_hash TEXT NOT NULL, "
                        + "created_at INTEGER NOT NULL)");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS messages ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "   // server-assigned order number
                        + "client_msg_id TEXT, "                      // made by the client
                        + "type TEXT NOT NULL, "
                        + "sender TEXT, "
                        + "target TEXT, "
                        + "text TEXT, "
                        + "timestamp INTEGER NOT NULL)");
                // Safety net against duplicates: same sender + same clientMsgId can only exist once.
                st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_no_duplicates "
                        + "ON messages(sender, client_msg_id)");
                // Group chat membership, so rooms survive a server restart (used by SqliteRooms).
                st.executeUpdate("CREATE TABLE IF NOT EXISTS room_members ("
                        + "room TEXT NOT NULL, "
                        + "username TEXT NOT NULL, "
                        + "PRIMARY KEY (room, username))");
            }
        } catch (SQLException e) {
            throw new RuntimeException("Cannot open database " + file, e);
        }
    }

    public Connection connection() {
        return conn;
    }

    /** Returns null if registration worked, otherwise the reason it failed. */
    public synchronized String register(String username, String password) {
        if (username == null || !USERNAME_OK.matcher(username).matches()) {
            return "username must be 3-20 letters, numbers or _";
        }
        if (password == null || password.length() < 3) {
            return "password must be at least 3 characters";
        }
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String sql = "INSERT INTO users (username, salt, password_hash, created_at) VALUES (?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            ps.setString(2, Base64.getEncoder().encodeToString(salt));
            ps.setString(3, hash(password, salt));
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
            return null;
        } catch (SQLException e) {
            if (userExists(username)) {
                return "username already taken";
            }
            return "database error: " + e.getMessage();
        }
    }

    public synchronized boolean checkLogin(String username, String password) {
        if (username == null || password == null) {
            return false;
        }
        String sql = "SELECT salt, password_hash FROM users WHERE username = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                byte[] salt = Base64.getDecoder().decode(rs.getString("salt"));
                String expected = rs.getString("password_hash");
                return MessageDigest.isEqual(expected.getBytes(), hash(password, salt).getBytes());
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public synchronized boolean userExists(String username) {
        if (username == null) {
            return false;
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private static String hash(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 100_000, 256);
            byte[] h = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return Base64.getEncoder().encodeToString(h);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}