(() => {
  const WS_PORT = 8081;
  const RECONNECT_DELAY_MS = 2000;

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

  const state = {
    socket: null,
    connected: false,
    protocol: els.protocolSelect ? els.protocolSelect.value : "B",
    username: "",
    activeTarget: "#general",
    targets: new Set(["#general"]),
    unread: new Map([["#general", 0]]),
    lastSeenId: 0,
    seenServerIds: new Set(),
    seenClientIds: new Set(),
    pendingByClientId: new Map(),
    offlineQueue: [],
    reconnectTimer: null,
    manualClose: false
  };

  function makeClientMsgId() {
    return `${Date.now()}-${Math.random().toString(36).slice(2, 9)}`;
  }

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

  function encodeMessage(msg, proto = state.protocol) {
    const payload = {
      id: Number(msg.id || 0),
      clientMsgId: msg.clientMsgId || "",
      type: String(msg.type || "CHAT").toUpperCase(),
      sender: msg.sender || state.username || "guest",
      target: msg.target || state.activeTarget || "#general",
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

  function updateQueueLabel() {
    if (els.queuedCount) {
      els.queuedCount.textContent = String(state.offlineQueue.length);
    }
  }

  function setFeedback(text, isError = false) {
    if (!els.authFeedback) return;
    els.authFeedback.textContent = text;
    els.authFeedback.style.color = isError ? "#fca5a5" : "#38bdf8";
  }

  function ensureTarget(target) {
    const clean = (target || "").trim();
    if (!clean) return;
    if (!state.targets.has(clean)) {
      state.targets.add(clean);
      state.unread.set(clean, 0);
      renderTargetList();
    }
  }

  function selectTarget(target) {
    ensureTarget(target);
    state.activeTarget = target;
    state.unread.set(target, 0);
    if (els.activeTargetLabel) {
      els.activeTargetLabel.textContent = target;
    }
    renderTargetList();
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

  function formatMetaText({ sender, target, timestamp, id = 0 }) {
    const timeStr = new Date(timestamp || Date.now()).toLocaleTimeString([], {
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit"
    });
    const idPart = id > 0 ? ` · #${id}` : "";
    const targetPart = target ? ` → ${target}` : "";
    return `${sender || "server"}${targetPart} · ${timeStr}${idPart}`;
  }

  function appendFeedItem({ sender, target, text, timestamp, outgoing = false, id = 0 }) {
    if (!els.messageFeed) return null;
    const card = document.createElement("div");
    card.className = "msg-card" + (outgoing ? " outgoing" : "");

    const meta = document.createElement("div");
    meta.className = "msg-meta";
    meta.textContent = formatMetaText({ sender, target, timestamp, id });

    const body = document.createElement("div");
    body.className = "msg-text";
    body.textContent = text ?? "";

    card.appendChild(meta);
    card.appendChild(body);
    els.messageFeed.appendChild(card);
    els.messageFeed.scrollTop = els.messageFeed.scrollHeight;
    return { card, meta, body };
  }

  function updatePendingCard(pendingEntry, msg) {
    if (!pendingEntry) return;
    if (pendingEntry.meta) {
      pendingEntry.meta.textContent = formatMetaText({
        sender: msg.sender || pendingEntry.sender,
        target: msg.target || pendingEntry.target,
        timestamp: msg.timestamp || pendingEntry.timestamp,
        id: msg.id
      });
    }
    if (pendingEntry.body && typeof msg.text === "string") {
      pendingEntry.body.textContent = msg.text;
    }
  }

  function sendRawOrQueue(msg, queueIfOffline = false) {
    const wire = encodeMessage(msg);
    if (state.connected && state.socket && state.socket.readyState === WebSocket.OPEN) {
      state.socket.send(wire);
      return true;
    }
    if (queueIfOffline) {
      state.offlineQueue.push(msg);
      updateQueueLabel();
      setFeedback("Offline: message queued and will send on reconnect.");
    }
    return false;
  }

  function flushOfflineQueue() {
    if (!state.connected || !state.socket || state.socket.readyState !== WebSocket.OPEN) return;
    while (state.offlineQueue.length > 0) {
      const nextMsg = state.offlineQueue.shift();
      updateQueueLabel();
      state.socket.send(encodeMessage(nextMsg));
    }
  }

  function sendHelloSync() {
    const helloMsg = {
      id: state.lastSeenId,
      clientMsgId: makeClientMsgId(),
      type: "HELLO",
      sender: state.username || "",
      target: "",
      timestamp: Date.now(),
      text: String(state.lastSeenId)
    };
    sendRawOrQueue(helloMsg, false);
  }

  function sendAuth(type) {
    const username = (els.usernameInput?.value || "").trim();
    const password = els.passwordInput?.value || "";
    if (!username) {
      setFeedback("Enter a username first.", true);
      return;
    }
    state.username = username;
    if (els.currentUserLabel) {
      els.currentUserLabel.textContent = username;
    }

    const authMsg = {
      id: 0,
      clientMsgId: makeClientMsgId(),
      type,
      sender: username,
      target: "",
      timestamp: Date.now(),
      text: password
    };
    sendRawOrQueue(authMsg, false);
    setFeedback(`Sent ${type} for ${username}...`);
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
        if (msg.clientMsgId && state.pendingByClientId.has(msg.clientMsgId)) {
          const pending = state.pendingByClientId.get(msg.clientMsgId);
          updatePendingCard(pending, msg);
          state.pendingByClientId.delete(msg.clientMsgId);
          state.seenClientIds.add(msg.clientMsgId);
        }
        if (msg.text && /login|register|auth/i.test(msg.text)) {
          setFeedback(msg.text, false);
        }
        break;
      }
      case "ERROR": {
        setFeedback(msg.text || "Server returned an error.", true);
        appendFeedItem({
          sender: msg.sender || "server",
          target: msg.target || state.activeTarget,
          text: `[ERROR] ${msg.text || "Unknown error"}`,
          timestamp: msg.timestamp,
          outgoing: false,
          id: msg.id
        });
        break;
      }
      case "CHAT": {
        if (msg.clientMsgId && state.pendingByClientId.has(msg.clientMsgId)) {
          const pending = state.pendingByClientId.get(msg.clientMsgId);
          updatePendingCard(pending, msg);
          state.pendingByClientId.delete(msg.clientMsgId);
          state.seenClientIds.add(msg.clientMsgId);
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
          : (isSelf ? msg.target : msg.sender) || state.activeTarget;

        ensureTarget(bucket);
        if (!isSelf && bucket !== state.activeTarget) {
          state.unread.set(bucket, (state.unread.get(bucket) || 0) + 1);
          renderTargetList();
        }

        appendFeedItem({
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

  function scheduleReconnect() {
    if (state.manualClose || state.reconnectTimer) return;
    state.reconnectTimer = setTimeout(() => {
      state.reconnectTimer = null;
      connect();
    }, RECONNECT_DELAY_MS);
  }

  function connect() {
    const host = window.location.hostname || "localhost";
    const url = `ws://${host}:${WS_PORT}`;
    setStatus("connecting", "Connecting...");

    try {
      const ws = new WebSocket(url);
      state.socket = ws;

      ws.onopen = () => {
        state.connected = true;
        setStatus("online", `Connected (${host}:${WS_PORT})`);
        if (state.username) {
          sendHelloSync();
        }
        flushOfflineQueue();
      };

      ws.onmessage = (event) => {
        const lines = String(event.data || "").split(/\r?\n/);
        for (const line of lines) {
          const decoded = decodeIncoming(line);
          if (decoded) handleDecodedMessage(decoded);
        }
      };

      ws.onclose = () => {
        state.connected = false;
        setStatus("offline", "Disconnected");
        scheduleReconnect();
      };

      ws.onerror = () => {
        state.connected = false;
        setStatus("offline", "Connection error");
      };
    } catch (_) {
      state.connected = false;
      setStatus("offline", "Disconnected");
      scheduleReconnect();
    }
  }

  els.protocolSelect?.addEventListener("change", (e) => {
    state.protocol = e.target.value === "A" ? "A" : "B";
    setFeedback(`Switched outbound protocol to Protocol ${state.protocol}.`);
  });

  els.loginBtn?.addEventListener("click", () => sendAuth("LOGIN"));
  els.registerBtn?.addEventListener("click", () => sendAuth("REGISTER"));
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

    selectTarget(normalized);
    if (normalized.startsWith("#")) {
      sendRawOrQueue({
        id: 0,
        clientMsgId: makeClientMsgId(),
        type: "JOIN",
        sender: state.username || "guest",
        target: normalized,
        timestamp: Date.now(),
        text: ""
      }, false);
    }
    if (els.roomInput) els.roomInput.value = "";
  });

  els.messageForm?.addEventListener("submit", (e) => {
    e.preventDefault();
    const text = els.messageInput?.value || "";
    if (!text.trim()) return;

    const clientMsgId = makeClientMsgId();
    const timestamp = Date.now();
    const sender = state.username || "guest";
    const target = state.activeTarget;

    const msg = {
      id: 0,
      clientMsgId,
      type: "CHAT",
      sender,
      target,
      timestamp,
      text
    };

    const created = appendFeedItem({
      sender,
      target,
      text,
      timestamp,
      outgoing: true,
      id: 0
    });

    if (created) {
      state.pendingByClientId.set(clientMsgId, {
        ...created,
        sender,
        target,
        timestamp
      });
    }

    sendRawOrQueue(msg, true);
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

  els.flushQueueBtn?.addEventListener("click", flushOfflineQueue);
  els.toggleRoomsBtn?.addEventListener("click", () => els.roomSidebar?.classList.add("open"));
  els.closeRoomsBtn?.addEventListener("click", () => els.roomSidebar?.classList.remove("open"));

  updateSyncLabel();
  updateQueueLabel();
  renderTargetList();
  connect();
})();