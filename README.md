# Real-Time Client-Server Messaging System (CSEN 503)

A chat app where one laptop is the server and phones on the same Wi-Fi are the clients, using a mobile web page. Written in Java 17 with a plain HTML/CSS/JavaScript client.

- One-to-one and group chat
- Registration and login, with history stored in SQLite
- Two application-layer protocols (A: custom text, B: JSON), usable at the same time
- Offline queue and automatic sync on reconnect, without duplicates
- Live server metrics page

**Report:** [Design & Performance Evaluation (PDF)](./report/Project_Report.pdf) · 

## How to run

Requirements: JDK 17 or newer, Maven, and an internet connection for the first build.

1. Connect the laptop and the phones to the same Wi-Fi or hotspot (client isolation must be off).
2. Find the laptop's Wi-Fi IPv4 address:
   - Windows: `ipconfig`
   - macOS: `ipconfig getifaddr en0`
   - Linux: `hostname -I`
3. Allow inbound TCP **8080** and **8081** through the firewall (Linux with ufw: `sudo ufw allow 8080/tcp && sudo ufw allow 8081/tcp`; Windows: allow Java when asked).
4. From the project root (so `client/` is found):
   ```
   mvn compile exec:java "-Dexec.mainClass=server.Main"
   ```
5. On each phone open `http://<laptop-ip>:8080`.
6. Metrics page: `http://<laptop-ip>:8080/metrics.html`.

Data is saved in `chat.db`. To use a different file, add `"-Dexec.args=test.db"`.

## Using the app

1. **Register** (first time) or **Login**. Usernames: 3-20 letters, digits or `_`. Passwords: at least 3 characters.
2. Open **Rooms**, type a username (private chat) or `#room` (group), and press **JOIN**. Every group member must join the room.
3. Type and send. `sending…` changes to `#<id>` once the server has saved the message.
4. The **Protocol** menu switches between A and B. The app reconnects and logs in again by itself.

| Screen item | Meaning |
|---|---|
| `lastSeenId` | Highest server message id this page has received |
| **Sync (HELLO)** | Asks the server for anything newer than `lastSeenId` (also done automatically every 5 s) |
| **Queued offline** | Messages waiting to be sent |
| **Flush** | Sends the queue now, if connected and synced (also done automatically on reconnect) |

## Project structure

```
client/                      web page: index.html, app.js, style.css, metrics.html
src/main/java/server/
  Main.java                  start-up
  net/                       connections, web server, metrics
  protocol/                  Protocol A, Protocol B, Message, Acks
  core/                      routing, sync, groups
  storage/                   SQLite and in-memory stores
  tools/                     load test, benchmarks, demo rehearsal
  tests/                     unit tests
report/                      design document (PDF)
```

The folders under `src/main/java/server/` organize source files by responsibility.
All Java files declare `package server;`, so executable classes use names such as
`server.Main` and `server.LoadTest`, not `server.tools.LoadTest`.

| Part | Folder | Files |
|---|---|---|
| Start-up | `server/` | `Main` |
| Connections and metrics | `net/` | `ChatServer`, `HubChatServer`, `WebFileServer`, `Metrics` |
| Protocols | `protocol/` | `Protocol`, `ProtocolA`, `ProtocolB`, `Message`, `Acks` |
| Routing, sync, groups | `core/` | `ChatHub`, `Rooms` |
| Storage | `storage/` | `Database`, `SqliteMessageStore`, `SqliteRooms`, `MessageStore`, `InMemoryMessageStore` |
| Benchmarks and demo rehearsal | `tools/` | `LoadTest`, `ReportBenchmark`, `BenchmarkProtocolA`, `ProtocolAServer`, `RubricTest` |
| Unit tests | `tests/` | `HubTest`, `StoreTest`, `RoomsTest`, `GroupTest`, `ProtocolATest`, `DatabaseTest` |

## Tests and benchmarks

Run from the project root. `LoadTest` and `RubricTest` need the server running with a separate database, so test users stay out of the demo data:

```
mvn compile exec:java "-Dexec.mainClass=server.Main" "-Dexec.args=loadtest.db"
```

| What | Class (`-Dexec.mainClass=...`) |
|---|---|
| Unit tests | `server.HubTest`, `server.StoreTest`, `server.RoomsTest`, `server.GroupTest`, `server.ProtocolATest`, `server.DatabaseTest` |
| Demo rehearsal (needs the server) | `server.RubricTest` |
| Load test (needs the server) | `server.LoadTest`; set `PROTO_NAME` to `"A"` or `"B"` in the file |
| Report tables: size, codec time, hashing | `server.ReportBenchmark` |
| Protocol A over raw TCP | start `server.ProtocolAServer` (port 5050, uses `chat.db`), then run `server.BenchmarkProtocolA` |

Example: `mvn -q compile exec:java "-Dexec.mainClass=server.LoadTest"`

## Design

### Network and link layer
- Clients reach the laptop by its IPv4 address on the same subnet; no DNS.
- The server listens on all interfaces: port **8080** (HTTP: web page and `/api/metrics`) and **8081** (WebSocket chat).

### Transport layer
- Everything runs over TCP. Each phone keeps one long-lived WebSocket connection; the server handles many at once, and a silent or joining client never blocks the others.
- The server pings clients every 3 s and drops one that stops answering after about 5 s; only that connection is removed and the active-connection count goes down by 1.
- The page sends HELLO every 5 s and reconnects if nothing has arrived for 12 s.

### Application layer
Both protocols carry the same seven fields: `type`, `id`, `clientMsgId`, `sender`, `target`, `timestamp`, `text`.

| Type | Meaning | Reply |
|---|---|---|
| `REGISTER` / `LOGIN` | Create an account / authenticate (username in `sender`, password in `text`) | `ACK "registered"` / `"logged in"`, or `ERROR` |
| `HELLO` | "Send what I missed"; `id` carries `lastSeenId` | Newer messages, then `ACK "synced"` |
| `JOIN` / `LEAVE` | Enter or leave a room (`target` = `#room`) | `ACK "joined"` / `"left"` |
| `CHAT` | Message to a user or `#room`; needs `clientMsgId` | `ACK` (echoes `clientMsgId`, carries the server `id`) |
| `ACK` / `ERROR` | Confirmation / reason in `text`; the connection stays open | none |

| Field | Meaning |
|---|---|
| `type` | One of the types above |
| `id` | Message id given by the server; in `HELLO` it carries `lastSeenId` |
| `clientMsgId` | Unique id made by the client, used to match ACKs and detect resends |
| `sender` | Username (the server overwrites it with the logged-in user) |
| `target` | Username or `#room` |
| `timestamp` | Milliseconds; the server sets it for chat messages |
| `text` | Message text, password (register/login), or reply text |

Session: `LOGIN` -> `ACK "logged in"` -> `HELLO(lastSeenId)` -> missed messages -> `ACK "synced"` -> live chat.

**Protocol A (custom text):** `TYPE|id|clientMsgId|sender|target|timestamp|text`
- `\` is sent as `\\`, `|` as `\|`, newline as `\n`; carriage returns are dropped.
- Example: `CHAT|0|c1|bob|alice|0|hello alice`
- A wrong field count, type or number gets `ERROR "bad format"`.

**Protocol B (JSON, using Gson on the server):**
- One JSON object per WebSocket text frame.
- Example: `{"type":"CHAT","id":0,"clientMsgId":"c1","sender":"bob","target":"alice","timestamp":0,"text":"hello alice"}`

| | A | B |
|---|---|---|
| Format | Fields identified by position | Fields identified by name |
| Escaping | Our own rules | Standard JSON |
| Size | Smaller | Larger (field names repeated) |
| Parser | Written by us | Gson and the browser's `JSON` |

**Choosing a protocol:** the client connects to `ws://<laptop-ip>:8081/?proto=A` or `?proto=B` (A if omitted; the web page starts on B). Both protocols run over WebSocket on the same port. The server converts every frame to a `Message` object, so users on different protocols can chat with each other.

**Rules:** only `REGISTER` and `LOGIN` are accepted before login. Bad input gets an `ERROR` reply and the connection stays open.

### Reliability: no loss, no duplicates
- A message is saved to SQLite before the sender gets its ACK.
- Messages without an ACK are sent again after a reconnect, with the same `clientMsgId`.
- A repeated (sender, `clientMsgId`) is ACKed again but not stored or delivered twice (unique index in SQLite).
- On `HELLO` the server sends every newer message for that user, then `ACK "synced"`.
- One lock in `ChatHub` covers saving, delivery and sync, so a message cannot slip between them.

### Metrics
- `Metrics` counts active connections, online users, total connections, chat messages, messages per second, frames, bytes in and out, and uptime.
- `metrics.html` polls `/api/metrics` every second, so the values update without a reload.

## Additional features

### Registration and persistent storage
- Users, messages and room members survive a server restart.
- Passwords are stored as PBKDF2-HMAC-SHA256 hashes (100,000 iterations, random 16-byte salt).
- Logging in on another device brings the full history.
- Limits: traffic uses `ws://` (no TLS); one shared database connection serializes writes.

### Group chat
- Room names look like `#team`. Only members can post.
- One copy of each message is stored and delivered to all members.
- Offline members receive missed messages when they reconnect.
- Limits: rooms are open (no invites or admins); every member must join the room themselves.

## Performance

Latency, scalability, protocol comparison and password-hashing results, with their setups, are in Section 4 of the [report](./report/Project_Report.pdf). Re-run them with the commands in "Tests and benchmarks" above.

## Team

| Member | Responsibility |
|---|---|
| P1) Lujayn Sameh | Server core, networking, metrics, integration |
| P2) Jana Khaled | Message store, sync, group chat |
| P3) Jassen Malak | Protocol A, database, registration |
| P4) Hala Maged | Protocol B, web client |