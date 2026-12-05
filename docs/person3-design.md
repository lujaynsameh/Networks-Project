## Person 3: Protocol A, SQLite Database and User Registration

### Protocol A: custom text protocol (Application Layer)
- One message = one line of UTF-8 text, ended by `\n`.
- Seven fields separated by `|`: `TYPE|id|clientMsgId|sender|target|timestamp|text`
- Example: `CHAT|1|c1|bob|alice|1796416196072|hello alice`
- Message types: `REGISTER`, `LOGIN`, `HELLO` (sync request), `CHAT`, `ACK`, `ERROR`.
- Escaping, so the text can contain anything: `\` becomes `\\`, `|` becomes `\|`, newline becomes `\n`. The parser splits only on unescaped `|`.
- Invalid lines (wrong field count, unknown type, bad number) are rejected with an `ERROR` reply. They do not crash the server.
- `ProtocolA` implements the team's shared `Protocol` interface (`encode` / `decode`), so it can be swapped with Protocol B (WebSocket + JSON).
- Why this design: human-readable, easy to debug with `nc`, and small on the wire.

### Transport Layer: TCP sockets
- `ProtocolAServer` uses a `ServerSocket` and starts one thread per client.
- A client that disconnects or crashes ends only its own thread. Its entry is removed from the `online` map, and other clients are not affected.
- `online` is a `ConcurrentHashMap` (username -> client). Each client's `send()` is `synchronized`, so two threads never write to the same socket at once.
- Test server port: 5050 (port 5000 is used by AirPlay on macOS).

### Database (SQLite)
- `users` table: `username` (unique), random 16-byte `salt`, `password_hash`, `created_at`.
- `messages` table: `id` (server-assigned, auto-increment), `client_msg_id`, `type`, `sender`, `target`, `text`, `timestamp`.
- Passwords are never stored in plain text: PBKDF2-HMAC-SHA256 with 100,000 iterations and a per-user salt. Login compares hashes with `MessageDigest.isEqual`.
- Usernames: 3-20 letters, digits or `_`. Duplicate usernames are rejected.
- `SqliteMessageStore` implements the team's `MessageStore` interface (`add`, `getAfter`) plus `getAfterFor`, `find`.

### Reliability: no loss, no duplicates, offline sync
- **No loss:** every `CHAT` is saved to SQLite before the sender gets its `ACK`, and the `ACK` carries the server id.
- **No duplicates:** the client creates a unique `clientMsgId`. The server first looks up (sender, `clientMsgId`). A repeat gets the same `ACK` and is not stored or delivered again. A unique SQL index on (sender, `client_msg_id`) backs this up.
- **Offline sync:** a client sends `HELLO` with the last message id it has. The server replies with every newer message for that user, in order, then `ACK "synced"`.
- The server overwrites the `sender` field with the logged-in user, so a client cannot pretend to be someone else.

### Performance: Protocol A (localhost, 200 messages after 20 warm-up)
| Metric | Protocol A (text/TCP) | Protocol B (WebSocket/JSON) |
|---|---|---|
| Average latency | 0.725 ms | TODO (Person 4) |
| Median latency | 0.552 ms | TODO |
| 95th percentile | 1.318 ms | TODO |
| Throughput | 1339.6 msg/s | TODO |
| Message size | 88 bytes | 162 bytes as JSON (without WebSocket framing) |

- Latency = time from sending a `CHAT` until the receiving client reads it. The sender's `ACK` is read first, so this is a conservative measure.
- Measured on one laptop with no Wi-Fi, so these are best-case numbers.
- Difference between A and B: TODO after Person 4's numbers (WebSocket adds a handshake and framing, and JSON is larger).

### Limitations
- Passwords travel unencrypted over TCP (no TLS). In the report, say this is out of scope or covered by the encryption feature.
- One shared SQLite connection, so database access is serialized with `synchronized`.