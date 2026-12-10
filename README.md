# Networks-Project 

## Design & Evaluation Report
- **[CSEN 503 Design & Performance Evaluation Report (PDF)](./report/CSEN503_Design_Document.pdf)** — Full 3-page architecture, Protocol A vs. B specification, additional features, and benchmark report.

# Person 1: Lujayn Sameh 

### Server Core (Network, Transport, Metrics)

## How to run (Linux)
1. `hostname -I` -> note the Wi-Fi **IPv4 address** (e.g. `192.168.1.23`).
2. If the firewall is active (`sudo ufw status`): `sudo ufw allow 8080/tcp` and `sudo ufw allow 8081/tcp`.
3. From the project root (so `client/` is found):
   `mvn org.codehaus.mojo:exec-maven-plugin:3.3.0:java -Dexec.mainClass=server.Main`
4. Phones on the same Wi-Fi open `http://<laptop-ip>:8080`; metrics at `http://<laptop-ip>:8080/metrics.html`.
5. Scalability test (server running, second terminal):
   `mvn org.codehaus.mojo:exec-maven-plugin:3.3.0:java -Dexec.mainClass=server.LoadTest`

## Network / Link Layer
- Server = one laptop; clients = phones on the same Wi-Fi (same subnet, IEEE 802.11 link).
- Clients reach the laptop by its **IPv4 address** (found with `hostname -I`); no DNS needed.
- Server binds to `0.0.0.0`, so it listens on every interface, including Wi-Fi.
- Ports: **8080** (HTTP: client files + `/metrics`), **8081** (WebSocket chat).
- Firewall (`ufw`) must allow inbound TCP 8080 and 8081, otherwise phones time out.
- Verification: a phone browser loading `http://<ip>:8080` proves L2/L3 reachability.

## Transport Layer
- Both services use **TCP** (reliable, ordered byte stream). WebSocket runs over one long-lived TCP connection per client.
- **Thread model:**
  - Java-WebSocket accepts connections on a selector thread and handles each client's frames on a worker pool, so clients are served simultaneously.
  - `com.sun.net.httpserver` uses a fixed pool of 8 threads for HTTP.
  - A daemon `metrics` thread samples messages/sec each second and prints stats every 5 s.
- **Shared state:** `ConcurrentHashMap<WebSocket, String>` of connected clients; all counters are `AtomicInteger`/`AtomicLong`. No explicit locks.
- **Broadcast:** iterate over the map and send to every open connection, each send wrapped in try/catch.
- **Disconnect handling:**
  - `onClose` and `onError` both call an idempotent `removeClient()` (a `remove()` that only decrements the active counter once).
  - A failed send removes that client only; the loop continues for the others.
  - Result: closing one client's browser does not affect the rest.

## Metrics (server monitoring)
- Tracked: active connections, total connections, total messages, messages/second, bytes received/sent, uptime.
- Console line every 5 s; JSON at `/api/metrics`; `metrics.html` polls it every second.

## Performance: Scalability
Latency = round trip from a client sending a message to receiving the server's broadcast of that same message (20 messages per client, 50 ms apart). Clients and server ran on the same laptop (localhost), so there is no Wi-Fi delay in these numbers.

| Clients (N) | Messages sent | Avg latency (ms) | Delivered own echoes |
|---|---|---|---|
| 1 | 20 | 3.37 | 20 |
| 2 | 40 | 22.58 | 40 |
| 5 | 100 | 25.84 | 100 |
| 10 | 200 | 33.04 | 200 |
| 50 | 1000 | 41.66 | 1000 |

- No messages were lost at any N (echoes delivered = messages sent).
- Latency rises with N because each message is broadcast to all N clients (N sends per message).
- Growth is gradual: 10 to 50 clients added about 9 ms.
- Localhost only; real Wi-Fi latency will be higher.

## Integration points (for P2, P3, P4)
- `ChatServer.handleMessage(WebSocket sender, String message)` is the single hook. Replace the default `broadcastToAll(message)` with your protocol parsing, storage and room logic.
- `ChatServer.safeSend(conn, text)` sends to one client safely; `getClients()` exposes the connection map.
- `client/index.html` is a placeholder test client; P4 replaces it.

---

# Person 2: Jana Khaled 


## Transport: reliable sync (no loss, no duplicates)

**Message identity**
- Each message has two ids: `clientMsgId` (made by the client, used to recognize a resend) and `id` (assigned by the server, increasing from 1, used for ordering and sync).
- `InMemoryMessageStore` assigns ids with an `AtomicLong`, so two threads can never get the same id.

**No loss: ACKs and retries**
- The server stores a message first, then sends the sender an ACK containing `clientMsgId` and the new `id`.
- If the client gets no ACK, it resends with the same `clientMsgId`.
- Messages sent while offline are queued and sent on reconnect.

**No duplication: dedup on the server**
- The store keeps the set of `clientMsgId`s it has seen. A repeat returns the original message and is not stored again.
- A duplicate is still ACKed (so the client stops retrying) but is never delivered again.
- Clients also ignore server ids they have already seen.

**Reconnect sync**
- On HELLO the client sends `lastSeenId`. The server replies with every message after that id (`getAfter(lastSeenId)`), in order.
- One lock in `ChatHub` covers both "store + deliver" and "sync + register for live messages".
- Without the lock, a message arriving between the sync and the registration would be lost, or delivered twice. With it, each message arrives either in the sync or live, never both and never neither.

**Known trade-offs**
- Sending inside the lock is simple, but a slow socket could delay others. This is acceptable at class-project scale.
- Sync sends everything after `lastSeenId` at once, which would need paging for very long histories.

**Testing**
- `StoreTest`, `HubTest`, `RoomsTest` and `GroupTest` check ids, dedup, ACKs, reconnect sync and room routing without sockets.

## Group chat

**Rooms**
- Room names start with `#`. `Rooms` maps each room name to a set of usernames and supports JOIN and LEAVE.
- It uses thread-safe collections, because many client threads join and leave at the same time.

**Routing**
- If `target` starts with `#`, the message goes only to that room's members, except the sender (who gets an ACK).
- Only members can post. A non-member gets an ERROR, and the message is not stored.
- Direct messages (target is a username) work as before.

**Membership and offline users**
- Membership is kept when a user disconnects, so offline members receive room messages on reconnect.
- Reconnect sync includes messages sent to the user's rooms.
- Room history reaches a newly joined user through the next sync from their `lastSeenId`.

## Latency (fill in after integration)

Method: round trip measured on the sender's own clock (send time to ACK time), divided by 2, so clock differences between phone and laptop never matter.

| Clients | Messages per client | Avg (ms) | Min (ms) | p95 (ms) | Max (ms) |
|---|---|---|---|---|---|
| 1 | 50 | | | | |
| 2 | 50 | | | | |
| 5 | 50 | | | | |

---

# Person 3: Jassen Malak: 

### Protocol A, SQLite Database and User Registration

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

--- 

# Person 4
### Hala Maged:
## Protocol B (JSON), Mobile Web UI & Comparison

## Protocol B: JSON over WebSocket (Application Layer)
- Implemented in `ProtocolB.java` using **Gson** (`new Gson()`), fulfilling the shared `Protocol` interface (`encode(Message)` / `decode(String)`).
- Serializes and deserializes `Message` objects directly to and from UTF-8 JSON strings over WebSocket on port `8081` (`ws://<laptop-ip>:8081`), automatically detected by `HubChatServer` whenever an incoming frame starts with `{` (while `|`-delimited frames route to `ProtocolA`).
- Preserves the full 7-field `Message` schema (`id`, `clientMsgId`, `type`, `sender`, `target`, `timestamp`, `text`) across `REGISTER`, `LOGIN`, `HELLO`, `JOIN`, `LEAVE`, `CHAT`, `ACK`, and `ERROR` frames.
- **Why this design:** Eliminates manual delimiter escaping (`\\`, `\|`, `\n`) for arbitrary message bodies, maps natively to browser `JSON.parse()` / `JSON.stringify()`, and runs concurrently alongside Protocol A on the same server.

## Mobile Web UI (`client/index.html`, `client/style.css`, `client/app.js`)
- Served statically over HTTP on port `8080` (`http://<laptop-ip>:8080`) via `WebFileServer`, built with a responsive `100dvh` flexbox layout (`style.css`) featuring a collapsible room/target drawer (`#navDrawer`) for phones on the same Wi-Fi subnet and `white-space: pre-wrap` message rendering.
- **Dual-protocol support & URL overrides:** Allows live toggling between **Protocol B (JSON)** and **Protocol A (7-field `|` text)** via the header selector (`#protocolSelect`) or `?proto=A` / `?proto=B` query parameter, while automatically decoding inbound messages in either format (`decodeIncoming`).
- **Authentication & session persistence:** Supports `REGISTER` and `LOGIN` flows and caches credentials, active target, room list, per-chat logs, and `lastSeenId` in `localStorage` so sessions survive page reloads.
- **Reliable delivery, deduplication & offline queue:**
  - Generates unique `clientMsgId`s (`c-<timestamp>-<counter>`) and retries unacknowledged `CHAT` messages every **3 seconds** (`RETRY_INTERVAL_MS = 3000`) until a matching server `ACK` arrives.
  - Queues messages composed while disconnected in `offlineQueue` and flushes them automatically upon reconnect.
  - Tracks `lastSeenId` and a `seenServerIds` set, sending `LOGIN` followed by `HELLO` (with `lastSeenId`) on every WebSocket open/reconnect (`online` event + exponential-backoff reconnect timer) to recover missed messages without duplicates.
- **Rooms, direct messages & unread indicators:** Supports `#room` channels (`JOIN` / `LEAVE` via sidebar or `/join` and `/leave` slash commands) and 1-to-1 direct targets, tracking per-conversation message logs and unread badges (`unreadCounts`) for background chats.

## Performance Comparison: Protocol A vs. Protocol B
Method: round-trip latency and throughput measured on the sender's clock (send time to ACK/echo), comparing Protocol A (TCP text) with Protocol B (WebSocket JSON).

| Metric | Protocol A (text/TCP) | Protocol B (WebSocket/JSON) | Notes |
| :--- | :--- | :--- | :--- |
| Average latency | 0.725 ms | 22.210 ms | localhost browser WS test; WS framing + JSON parsing |
| Median latency | 0.552 ms | 11.500 ms | 20 measured messages after 3 warm-up messages |
| 95th percentile | 1.318 ms | 113.400 ms | 25 ms send interval; tail spike on initial/broadcast bursts |
| Throughput | 1339.6 msg/s | 34.7 msg/s | Throttled by 25 ms send timer in browser benchmark |
| Message size | 88 bytes | 162 bytes (JSON, excl. WS frame) | JSON adds field names/braces over `|`-delimited text |

- **Trade-offs:** Protocol A is more compact on the wire (88 bytes vs. 162 bytes) and achieves sub-millisecond raw TCP latency, whereas Protocol B provides self-describing JSON payloads, native browser parsing without manual character escaping, and automatic fallback compatibility on the shared WebSocket hub[cite: 3].


