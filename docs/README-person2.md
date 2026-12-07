## Transport: reliable sync (no loss, no duplicates)

**Message identity**
- Each message has two ids: `clientMsgId` (made by the client, used to recognize a resend) and `id` (assigned by the server, increasing from 1, used for ordering and sync).
- `InMemoryMessageStore` assigns ids inside a `synchronized` method, so only one thread at a time can take the next id. The duplicate check, the id and the insert happen together, which an `AtomicLong` alone would not guarantee.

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