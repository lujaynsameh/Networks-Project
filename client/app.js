(() => {
  const WS_PORT = 8081;
  const RECONNECT_DELAY_MS = 2000;
  const HEARTBEAT_MS = 5000;     // while connected, send HELLO this often (the server answers "synced")
  const DEAD_AFTER_MS = 12000;   // nothing at all received for this long => the connection is dead
  const CONNECT_TIMEOUT_MS = 8000;

  const els = {
    protocolSelect: document.getElementById("protocolSelect"),
    connStatus: document.getElementById("connStatus"),
    syncStatus: document.getElementById("syncStatus"),
    usernameInput: document.getElementById("usernameInput"),
    passwordInput: document.getElementById("passwordInput"),
    loginBtn: document.getElementById("loginBtn"),
    registerBtn: document.getElementById("registerBtn"),
    helloSyncBtn: document.getElementById("helloSyncBtn"),
    authFeedback: document.getElementById("authFeedback"),
    roomSidebar: document.getElementById("roomSidebar"),
    toggleRoomsBtn: document.getElementById("toggleRoomsBtn"),
    closeRoomsBtn: document.getElementById("closeRoomsBtn"),
    joinRoomForm: document.getElementById("joinRoomForm"),
    roomInput: document.getElementById("roomInput"),
    targetList: document.getElementById("targetList"),
    queuedCount: document.getElementById("queuedCount"),
    flushQueueBtn: document.getElementById("flushQueueBtn"),
    activeTargetLabel: document.getElementById("activeTargetLabel"),
    currentUserLabel: document.getElementById("currentUserLabel"),
    messageFeed: document.getElementById("messageFeed"),
    messageForm: document.getElementById("messageForm"),
    messageInput: document.getElementById("messageInput")
  };

  /*
   * Connection life cycle (the server starts every WebSocket connection logged out):
   *   open  ->  LOGIN (automatic if we already know the credentials)
   *         ->  "logged in" ACK  ->  HELLO(lastSeenId)  (registers us for live messages + catch-up)
   *         ->  "synced" ACK     ->  send chat messages that have no ACK yet
   * `connected`, `loggedIn` and `synced` track how far the CURRENT connection got.
   */
  const state = {
    socket: null,
    connId: 0,                 // increases with every new socket
    connected: false,          // socket is open
    loggedIn: false,           // the server accepted LOGIN on this connection
    synced: false,             // the server finished the HELLO catch-up on this connection
    protocol: els.protocolSelect ? els.protocolSelect.value : "B",
    connProtocol: "B",         // protocol of the current connection (fixed by ?proto= when it opened)
    username: "",              // set only after the server says "logged in"
    creds: null,               // {username, password} of the logged-in user, kept in memory only
    auth: null,                // LOGIN / REGISTER being attempted: {type, username, password}
    awaitingAuth: false,
    activeTarget: "",          // "" until the user picks a chat
    targets: new Set(),
    chats: new Map(),          // target ("alice" or "#room") -> [entries]: one separate log per chat
    unread: new Map(),
    lastSeenId: 0,             // in memory only, so a fresh page always asks for the full history
    seenServerIds: new Set(),
    seenClientIds: new Set(),
    pending: new Map(),        // clientMsgId -> chat entry still waiting for its ACK
    unacked: new Map(),        // clientMsgId -> wire message with no ACK yet (resent after a reconnect)
    reconnectTimer: null,
    lastFrameAt: Date.now(),
    connectStartedAt: 0,
    manualClose: false
  };

  function makeClientMsgId() {
    return `${Date.now()}-${Math.random().toString(36).slice(2, 9)}`;
  }

  /* ---------------- Protocol A / B codecs ---------------- */

  function escapeProtoA(str) {
    if (str === null || str === undefined) return "";
    return String(str)
      .replace(/\\/g, "\\\\")
      .replace(/\|/g, "\\|")
      .replace(/\r/g, "")
      .replace(/\n/g, "\\n");
  }

  function unescapeProtoA(str) {
    if (!str) return "";
    let out = "";
    for (let i = 0; i < str.length; i++) {
      if (str[i] === "\\" && i + 1 < str.length) {
        const next = str[i + 1];
        if (next === "n") out += "\n";
        else out += next;
        i++;
      } else {
        out += str[i];
      }
    }
    return out;
  }

  function splitUnescapedPipes(line) {
    const fields = [];
    let current = "";
    for (let i = 0; i < line.length; i++) {
      if (line[i] === "\\" && i + 1 < line.length) {
        current += line[i] + line[i + 1];
        i++;
      } else if (line[i] === "|") {
        fields.push(current);
        current = "";
      } else {
        current += line[i];
      }
    }
    fields.push(current);
    return fields;
  }

  function encodeMessage(msg, proto = state.connProtocol) {
    const payload = {
      id: Number(msg.id || 0),
      clientMsgId: msg.clientMsgId || "",
      type: String(msg.type || "CHAT").toUpperCase(),
      sender: msg.sender || state.username || "",
      target: msg.target || "",
      timestamp: Number(msg.timestamp || Date.now()),
      text: msg.text ?? ""
    };

    if (proto === "A") {
      return [
        escapeProtoA(payload.type),
        payload.id,
        escapeProtoA(payload.clientMsgId),
        escapeProtoA(payload.sender),
        escapeProtoA(payload.target),
        payload.timestamp,
        escapeProtoA(payload.text)
      ].join("|") + "\n";
    }

    return JSON.stringify(payload);
  }

  function decodeIncoming(raw) {
    if (typeof raw !== "string") return null;
    const trimmed = raw.trim();
    if (!trimmed) return null;

    if (trimmed.startsWith("{")) {
      try {
        const obj = JSON.parse(trimmed);
        return {
          id: Number(obj.id || 0),
          clientMsgId: obj.clientMsgId || "",
          type: String(obj.type || "").toUpperCase(),
          sender: obj.sender || "",
          target: obj.target || "",
          timestamp: Number(obj.timestamp || Date.now()),
          text: obj.text ?? ""
        };
      } catch (_) {
        return null;
      }
    }

    const clean = raw.replace(/[\r\n]+$/, "");
    const parts = splitUnescapedPipes(clean);
    if (parts.length < 7) return null;

    return {
      type: unescapeProtoA(parts[0] || "").toUpperCase(),
      id: Number(parts[1]) || 0,
      clientMsgId: unescapeProtoA(parts[2] || ""),
      sender: unescapeProtoA(parts[3] || ""),
      target: unescapeProtoA(parts[4] || ""),
      timestamp: Number(parts[5]) || Date.now(),
      text: unescapeProtoA(parts.slice(6).join("|"))
    };
  }

  /* ---------------- Small UI helpers ---------------- */

  function setStatus(mode, label) {
    if (!els.connStatus) return;
    els.connStatus.textContent = label;
    els.connStatus.classList.remove("status-online", "status-connecting", "status-offline");
    if (mode === "online") els.connStatus.classList.add("status-online");
    else if (mode === "connecting") els.connStatus.classList.add("status-connecting");
    else els.connStatus.classList.add("status-offline");
  }

  function updateSyncLabel() {
    if (els.syncStatus) {
      els.syncStatus.textContent = `lastSeenId: ${state.lastSeenId}`;
    }
  }

  function isOpen() {
    return Boolean(state.socket && state.socket.readyState === WebSocket.OPEN);
  }

  // A chat message may only go out once this connection is logged in AND has finished its catch-up.
  // (A message sent earlier would get ACK id 7 while ids 5-6 are still missing, and lastSeenId would skip them.)
  function readyForChat() {
    return state.connected && isOpen() && state.loggedIn && state.synced;
  }

  function updateQueueLabel() {
    if (!els.queuedCount) return;
    let waiting = 0;
    for (const m of state.unacked.values()) {
      if (m.sentConn !== state.connId || !readyForChat()) waiting++;
    }
    els.queuedCount.textContent = String(waiting);
  }

  function setFeedback(text, isError = false) {
    if (!els.authFeedback) return;
    els.authFeedback.textContent = text;
    els.authFeedback.style.color = isError ? "#fca5a5" : "#38bdf8";
  }

  function setUserLabel() {
    if (els.currentUserLabel) {
      els.currentUserLabel.textContent = state.username ? `Logged in as ${state.username}` : "Not logged in";
    }
  }

  /* ---------------- Chats: one separate log per target ---------------- */

  function ensureTarget(target) {
    const clean = (target || "").trim();
    if (!clean) return;
    if (!state.targets.has(clean)) {
      state.targets.add(clean);
      state.unread.set(clean, 0);
      state.chats.set(clean, []);
      renderTargetList();
    }
  }

  function selectTarget(target) {
    ensureTarget(target);
    state.activeTarget = target;
    state.unread.set(target, 0);
    if (els.activeTargetLabel) {
      els.activeTargetLabel.textContent = target || "(pick a chat)";
    }
    renderTargetList();
    renderFeed();
    if (els.roomSidebar) {
      els.roomSidebar.classList.remove("open");
    }
  }

  function renderTargetList() {
    if (!els.targetList) return;
    els.targetList.innerHTML = "";
    for (const target of state.targets) {
      const li = document.createElement("li");
      li.className = "target-item" + (target === state.activeTarget ? " active" : "");
      li.dataset.target = target;

      const nameSpan = document.createElement("span");
      nameSpan.className = "target-name";
      nameSpan.textContent = target;

      const badge = document.createElement("span");
      badge.className = "badge";
      const count = state.unread.get(target) || 0;
      badge.textContent = String(count);
      if (count <= 0) badge.classList.add("hidden");

      li.appendChild(nameSpan);
      li.appendChild(badge);
      li.addEventListener("click", () => selectTarget(target));
      els.targetList.appendChild(li);
    }
  }

  function formatMetaText({ sender, target, timestamp, id = 0, pending = false, failed = false }) {
    const timeStr = new Date(timestamp || Date.now()).toLocaleTimeString([], {
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit"
    });
    let idPart = "";
    if (failed) idPart = " · not sent";
    else if (pending) idPart = " · sending…";
    else if (id > 0) idPart = ` · #${id}`;
    const targetPart = target ? ` → ${target}` : "";
    return `${sender || "server"}${targetPart} · ${timeStr}${idPart}`;
  }

  let renderQueued = false;

  // Draws ONLY the active chat's messages.
  function renderFeed() {
    renderQueued = false;
    if (!els.messageFeed) return;
    els.messageFeed.innerHTML = "";
    const list = state.chats.get(state.activeTarget) || [];
    for (const e of list) {
      const card = document.createElement("div");
      card.className = "msg-card" + (e.outgoing ? " outgoing" : "") + (e.system ? " system" : "");

      const meta = document.createElement("div");
      meta.className = "msg-meta";
      meta.textContent = formatMetaText(e);

      const body = document.createElement("div");
      body.className = "msg-text";
      body.textContent = e.text ?? "";

      card.appendChild(meta);
      card.appendChild(body);
      els.messageFeed.appendChild(card);
    }
    els.messageFeed.scrollTop = els.messageFeed.scrollHeight;
  }

  function queueRender() {
    if (renderQueued) return;
    renderQueued = true;
    Promise.resolve().then(renderFeed);   // many messages in a row (history sync) are drawn once
  }

  function addEntry(bucket, entry) {
    ensureTarget(bucket);
    state.chats.get(bucket).push(entry);
    if (bucket === state.activeTarget) {
      queueRender();
    } else if (!entry.outgoing && !entry.system) {
      state.unread.set(bucket, (state.unread.get(bucket) || 0) + 1);
      renderTargetList();
    }
  }

  function showInActiveChat(text, sender = "server") {
    if (!state.activeTarget) return;
    addEntry(state.activeTarget, {
      system: true, sender, target: "", text, timestamp: Date.now(), id: 0
    });
  }

  // Forget everything that belongs to the previous user (a different user logged in on this page).
  function resetSessionData() {
    state.targets.clear();
    state.chats.clear();
    state.unread.clear();
    state.seenServerIds.clear();
    state.seenClientIds.clear();
    state.pending.clear();
    state.unacked.clear();
    state.lastSeenId = 0;
    state.activeTarget = "";
    if (els.activeTargetLabel) els.activeTargetLabel.textContent = "(pick a chat)";
    renderTargetList();
    renderFeed();
    updateSyncLabel();
    updateQueueLabel();
  }

  /* ---------------- Sending ---------------- */

  // Writes one frame to the socket. Returns false if the socket is not open.
  function sendFrame(msg) {
    if (!isOpen()) return false;
    try {
      state.socket.send(encodeMessage(msg));
      return true;
    } catch (_) {
      return false;
    }
  }

  function sendHelloSync() {
    sendFrame({
      id: state.lastSeenId,
      clientMsgId: makeClientMsgId(),
      type: "HELLO",
      sender: state.username || "",
      target: "",
      timestamp: Date.now(),
      text: String(state.lastSeenId)
    });
  }

  // Sends every chat message that has no ACK yet and was not yet written to THIS connection.
  // Same clientMsgId every time, so the server's dedup protects against duplicates.
  function flushOutbox() {
    if (readyForChat()) {
      for (const m of state.unacked.values()) {
        if (m.sentConn !== state.connId && sendFrame(m)) {
          m.sentConn = state.connId;
        }
      }
    }
    updateQueueLabel();
  }

  function sendAuthFrame() {
    const a = state.auth || (state.creds ? { type: "LOGIN", ...state.creds } : null);
    if (!a || !isOpen()) return;
    state.auth = a;
    state.awaitingAuth = true;
    sendFrame({
      id: 0,
      clientMsgId: makeClientMsgId(),
      type: a.type,
      sender: a.username,
      target: "",
      timestamp: Date.now(),
      text: a.password
    });
    setFeedback(`Sent ${a.type} for ${a.username}...`);
  }

  function startAuth(type) {
    const username = (els.usernameInput?.value || "").trim();
    const password = els.passwordInput?.value || "";
    if (!username) {
      setFeedback("Enter a username first.", true);
      return;
    }
    state.auth = { type, username, password };
    if (state.loggedIn) {
      // The server accepts LOGIN / REGISTER only on a fresh connection.
      resetConnection();
    } else if (isOpen()) {
      sendAuthFrame();
    } else {
      setFeedback("Not connected yet. It will be sent as soon as the connection is up.");
    }
  }

  /* ---------------- Incoming ---------------- */

  function markOldestSentAsFailed() {
    for (const [id, m] of state.unacked) {
      if (m.sentConn === state.connId) {
        state.unacked.delete(id);
        const entry = state.pending.get(id);
        if (entry) {
          entry.failed = true;
          entry.pending = false;
          state.pending.delete(id);
        }
        return;
      }
    }
  }

  function handleDecodedMessage(msg) {
    if (!msg || !msg.type) return;

    if (msg.id > 0) {
      if (state.seenServerIds.has(msg.id)) {
        return;
      }
      state.seenServerIds.add(msg.id);
      if (msg.id > state.lastSeenId) {
        state.lastSeenId = msg.id;
        updateSyncLabel();
      }
    }

    switch (msg.type) {
      case "ACK": {
        if (msg.clientMsgId && state.unacked.has(msg.clientMsgId)) {
          state.unacked.delete(msg.clientMsgId);
        }
        if (msg.clientMsgId && state.pending.has(msg.clientMsgId)) {
          const entry = state.pending.get(msg.clientMsgId);
          entry.id = msg.id;
          entry.pending = false;
          state.pending.delete(msg.clientMsgId);
          state.seenClientIds.add(msg.clientMsgId);
          queueRender();
        }
        if (msg.text === "logged in") {
          onLoggedIn();
        } else if (msg.text === "registered") {
          onRegistered();
        } else if (msg.text === "synced") {
          state.synced = true;
          flushOutbox();
        } else if (msg.text === "joined" || msg.text === "left") {
          setFeedback(`${msg.text} ${msg.target || ""}`.trim());
        }
        updateQueueLabel();
        break;
      }
      case "ERROR": {
        const text = msg.text || "Unknown error";
        if (state.awaitingAuth) {
          // LOGIN / REGISTER was refused. Forget the credentials so we do not retry a wrong password forever.
          state.awaitingAuth = false;
          state.auth = null;
          state.creds = null;
          setFeedback(text, true);
        } else {
          setFeedback(text, true);
          if (/^(You are not in|no such user|clientMsgId is required)/.test(text)) {
            markOldestSentAsFailed();   // the server refused this chat message and will not ACK it
            queueRender();
            updateQueueLabel();
          }
        }
        showInActiveChat(`[ERROR] ${text}`, msg.sender || "server");
        break;
      }
      case "CHAT": {
        if (msg.clientMsgId && state.pending.has(msg.clientMsgId)) {
          // our own message came back (e.g. through the reconnect sync) before its ACK
          const entry = state.pending.get(msg.clientMsgId);
          entry.id = msg.id;
          entry.pending = false;
          state.pending.delete(msg.clientMsgId);
          state.unacked.delete(msg.clientMsgId);
          state.seenClientIds.add(msg.clientMsgId);
          queueRender();
          updateQueueLabel();
          return;
        }

        if (msg.clientMsgId && state.seenClientIds.has(msg.clientMsgId)) {
          return;
        }
        if (msg.clientMsgId) {
          state.seenClientIds.add(msg.clientMsgId);
        }

        const isSelf = Boolean(state.username && msg.sender === state.username);
        const bucket = msg.target && msg.target.startsWith("#")
          ? msg.target
          : (isSelf ? msg.target : msg.sender);
        if (!bucket) return;

        addEntry(bucket, {
          sender: msg.sender,
          target: msg.target,
          text: msg.text,
          timestamp: msg.timestamp,
          outgoing: isSelf,
          id: msg.id
        });
        break;
      }
      default:
        break;
    }
  }

  function onLoggedIn() {
    const a = state.auth;
    if (!a) return;
    state.awaitingAuth = false;
    if (state.username && state.username !== a.username) {
      resetSessionData();          // different user on the same page: start clean, ask for full history
    }
    state.username = a.username;
    state.creds = { username: a.username, password: a.password };
    state.auth = null;
    state.loggedIn = true;
    state.synced = false;
    setUserLabel();
    setFeedback(`Logged in as ${a.username}.`);
    sendHelloSync();               // registers this phone for live messages and sends what we missed
  }

  function onRegistered() {
    const a = state.auth;
    if (!a || a.type !== "REGISTER") return;
    state.awaitingAuth = false;
    setFeedback(`Registered ${a.username}. Logging in...`);
    state.auth = { type: "LOGIN", username: a.username, password: a.password };
    sendAuthFrame();
  }

  /* ---------------- Connection ---------------- */

  function scheduleReconnect(delay = RECONNECT_DELAY_MS) {
    if (state.manualClose || state.reconnectTimer) return;
    state.reconnectTimer = setTimeout(() => {
      state.reconnectTimer = null;
      connect();
    }, delay);
  }

  // Drops the current socket (even if the browser still thinks it is open) and opens a new one now.
  function resetConnection() {
    if (state.reconnectTimer) {
      clearTimeout(state.reconnectTimer);
      state.reconnectTimer = null;
    }
    const old = state.socket;
    state.socket = null;
    if (old) {
      old.onopen = old.onmessage = old.onclose = old.onerror = null;
      try { old.close(); } catch (_) { /* already dead */ }
    }
    state.connected = false;
    state.loggedIn = false;
    state.synced = false;
    state.awaitingAuth = false;
    updateQueueLabel();
    connect();
  }

  function connect() {
    const host = window.location.hostname || "localhost";
    // The server decides how to read every message from this URL (A = text, B = JSON).
    // Without ?proto= it assumes A, so the URL must always say which protocol we speak.
    const proto = state.protocol === "A" ? "A" : "B";
    const url = `ws://${host}:${WS_PORT}/?proto=${proto}`;
    state.connProtocol = proto;
    state.connectStartedAt = Date.now();
    setStatus("connecting", "Connecting...");

    try {
      const ws = new WebSocket(url);
      state.socket = ws;

      ws.onopen = () => {
        if (state.socket !== ws) return;
        state.connId++;
        state.connected = true;
        state.loggedIn = false;
        state.synced = false;
        state.lastFrameAt = Date.now();
        setStatus("online", `Connected (${host}:${WS_PORT}, Protocol ${proto})`);
        sendAuthFrame();               // automatic login after a reconnect; HELLO follows the "logged in" ACK
        updateQueueLabel();
      };

      ws.onmessage = (event) => {
        if (state.socket !== ws) return;
        state.lastFrameAt = Date.now();
        const lines = String(event.data || "").split(/\r?\n/);
        for (const line of lines) {
          const decoded = decodeIncoming(line);
          if (decoded) handleDecodedMessage(decoded);
        }
      };

      ws.onclose = () => {
        if (state.socket !== ws) return;
        state.connected = false;
        state.loggedIn = false;
        state.synced = false;
        state.awaitingAuth = false;
        setStatus("offline", "Disconnected, reconnecting...");
        updateQueueLabel();
        scheduleReconnect();
      };

      ws.onerror = () => {
        if (state.socket !== ws) return;
        setStatus("offline", "Connection error");
      };
    } catch (_) {
      state.connected = false;
      setStatus("offline", "Disconnected");
      scheduleReconnect();
    }
  }

  // Runs every few seconds. Finds connections the browser has not noticed are dead
  // (typical after airplane mode) and keeps the server's view of us fresh.
  function watchdogTick() {
    if (state.manualClose) return;
    const ws = state.socket;
    if (!ws || ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
      scheduleReconnect();
      return;
    }
    if (ws.readyState === WebSocket.CONNECTING) {
      if (Date.now() - state.connectStartedAt > CONNECT_TIMEOUT_MS) resetConnection();
      return;
    }
    if (!state.synced) {
      // Before login the server says nothing, so silence is normal. Once we have asked for something
      // (LOGIN or HELLO) an answer must come back.
      if ((state.awaitingAuth || state.loggedIn) && Date.now() - state.lastFrameAt > DEAD_AFTER_MS) {
        resetConnection();
      }
      return;
    }
    if (Date.now() - state.lastFrameAt > DEAD_AFTER_MS) {
      resetConnection();           // we asked (HELLO) and got no answer: the connection is dead
      return;
    }
    sendHelloSync();               // the server answers with ACK "synced", which proves the connection works
  }

  window.addEventListener("online", () => {
    setFeedback("Network is back. Reconnecting...");
    resetConnection();
  });
  window.addEventListener("offline", () => {
    setStatus("offline", "Offline (no network)");
  });
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) watchdogTick();
  });
  setInterval(watchdogTick, HEARTBEAT_MS);

  /* ---------------- UI events ---------------- */

  els.protocolSelect?.addEventListener("change", (e) => {
    state.protocol = e.target.value === "A" ? "A" : "B";
    setFeedback(`Switching to Protocol ${state.protocol}...`);
    resetConnection();             // the protocol is fixed per connection, so open a new one
  });

  els.loginBtn?.addEventListener("click", () => startAuth("LOGIN"));
  els.registerBtn?.addEventListener("click", () => startAuth("REGISTER"));
  els.helloSyncBtn?.addEventListener("click", () => {
    sendHelloSync();
    setFeedback(`Requested sync from lastSeenId ${state.lastSeenId}.`);
  });

  els.joinRoomForm?.addEventListener("submit", (e) => {
    e.preventDefault();
    const rawTarget = (els.roomInput?.value || "").trim();
    if (!rawTarget) return;
    const normalized = rawTarget.startsWith("#") || !rawTarget.includes(" ")
      ? rawTarget
      : `#${rawTarget.replace(/\s+/g, "-")}`;

    if (normalized.startsWith("#")) {
      if (!state.loggedIn) {
        setFeedback("Log in first, then join a room.", true);
        return;
      }
      sendFrame({
        id: 0,
        clientMsgId: makeClientMsgId(),
        type: "JOIN",
        sender: state.username,
        target: normalized,
        timestamp: Date.now(),
        text: ""
      });
    }
    selectTarget(normalized);
    if (els.roomInput) els.roomInput.value = "";
  });

  els.messageForm?.addEventListener("submit", (e) => {
    e.preventDefault();
    const text = els.messageInput?.value || "";
    if (!text.trim()) return;

    if (!state.activeTarget) {
      setFeedback("Pick a user or #room first (type it in the box in the sidebar).", true);
      return;
    }
    if (!state.creds) {
      setFeedback("Log in first.", true);
      return;
    }

    const clientMsgId = makeClientMsgId();
    const timestamp = Date.now();
    const sender = state.username;
    const target = state.activeTarget;

    const msg = { id: 0, clientMsgId, type: "CHAT", sender, target, timestamp, text, sentConn: 0 };
    const entry = { clientMsgId, sender, target, text, timestamp, outgoing: true, pending: true, id: 0 };

    state.pending.set(clientMsgId, entry);
    state.unacked.set(clientMsgId, msg);     // stays here until the server ACKs it
    addEntry(target, entry);
    flushOutbox();                           // sends now if connected and synced, otherwise it waits
    if (!readyForChat()) {
      setFeedback("Offline: message queued and will send on reconnect.");
    }

    if (els.messageInput) {
      els.messageInput.value = "";
      els.messageInput.focus();
    }
  });

  els.messageInput?.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      els.messageForm?.requestSubmit();
    }
  });

  els.flushQueueBtn?.addEventListener("click", flushOutbox);
  els.toggleRoomsBtn?.addEventListener("click", () => els.roomSidebar?.classList.add("open"));
  els.closeRoomsBtn?.addEventListener("click", () => els.roomSidebar?.classList.remove("open"));

  updateSyncLabel();
  updateQueueLabel();
  setUserLabel();
  renderTargetList();
  if (els.activeTargetLabel) els.activeTargetLabel.textContent = "(pick a chat)";
  connect();
})();
