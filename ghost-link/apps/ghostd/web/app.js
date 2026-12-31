import {
  FrameKind,
  FrameStream,
  ProtocolError,
  advanceCursor,
  cursorFromSyncHeader,
  discoverRequest,
  encodeDataFrames,
  encodeEmptyFrame,
  encodeJsonFrame,
  encodeResizeFrame,
  isTakeoverError,
  isValidSessionId,
  parseSessionList,
  parseSyncHeader,
  randomShellId,
  reconnectDecision,
  resetReconnectBackoff,
  resizeCursor,
  shouldSendKeepalive,
  syncRequest,
  TAKEOVER_ERROR_MESSAGE,
  utf8Decode,
  utf8Encode,
} from "./protocol.js";

const PING_INTERVAL_MS = 6000;
const DISCOVER_TIMEOUT_MS = 10000;
const MIN_COLS = 2;
const MAX_COLS = 300;
const MIN_ROWS = 2;
const MAX_ROWS = 150;
const TERM_THEME = {
  background: "#101214",
  foreground: "#F2F3F4",
  cursor: "#F5D6A6",
  cursorAccent: "#101214",
  selectionBackground: "#5A4A30",
  selectionForeground: "#F2F3F4",
  black: "#1B1E22",
  red: "#E58F8F",
  green: "#A7D8A0",
  yellow: "#F5D6A6",
  blue: "#8FB7E8",
  magenta: "#C9A7E0",
  cyan: "#8FD6D2",
  white: "#D7DBDF",
  brightBlack: "#7A828B",
  brightRed: "#F0A3A3",
  brightGreen: "#C0E8BA",
  brightYellow: "#FBE3BC",
  brightBlue: "#B0CCF2",
  brightMagenta: "#DEC2F0",
  brightCyan: "#B0E8E4",
  brightWhite: "#F2F3F4",
};

const state = {
  paired: false,
  peer: null,
  sessions: [],
  activeSessionId: null,
  mode: "idle",
  cursor: null,
  generation: null,
  hostHead: null,
  ws: null,
  stream: null,
  handshakeDone: false,
  receivedSyncFrame: false,
  connectCreate: false,
  epoch: 0,
  verifyToken: 0,
  reconnectToken: 0,
  backoffIndex: 0,
  reconnectTimer: null,
  pingTimer: null,
  bannerError: null,
  reconnectMessage: null,
  takeover: false,
  takeoverMessage: null,
  termFailed: false,
};

let termBundle = null;
let termInitPromise = null;
let pairController = null;
let pairAttempt = 0;

const refs = {
  pairing: document.getElementById("pairing"),
  pairForm: document.getElementById("pair-form"),
  inviteInput: document.getElementById("invite-input"),
  pairSubmit: document.getElementById("pair-submit"),
  pairCancel: document.getElementById("pair-cancel"),
  pairProgress: document.getElementById("pair-progress"),
  pairPeer: document.getElementById("pair-peer"),
  pairHint: document.getElementById("pair-hint"),
  pairStatusLine: document.getElementById("pair-status-line"),
  pairStatus: document.getElementById("pair-status"),
  pairError: document.getElementById("pair-error"),
  app: document.getElementById("app"),
  peerId: document.getElementById("peer-id"),
  activeSession: document.getElementById("active-session"),
  connectionStatus: document.getElementById("connection-status"),
  detachButton: document.getElementById("detach-button"),
  refreshSessions: document.getElementById("refresh-sessions"),
  newShellForm: document.getElementById("new-shell-form"),
  newShellName: document.getElementById("new-shell-name"),
  newShellButton: document.getElementById("new-shell-button"),
  sidebarError: document.getElementById("sidebar-error"),
  sessionList: document.getElementById("session-list"),
  sessionEmpty: document.getElementById("session-empty"),
  banner: document.getElementById("banner"),
  terminalWrap: document.getElementById("terminal-wrap"),
  terminal: document.getElementById("terminal"),
  terminalOverlay: document.getElementById("terminal-overlay"),
  overlayTitle: document.getElementById("terminal-overlay-title"),
  overlayText: document.getElementById("terminal-overlay-text"),
  overlayActions: document.getElementById("terminal-overlay-actions"),
  reattachButton: document.getElementById("reattach-button"),
  backToShellsButton: document.getElementById("back-to-shells-button"),
};

function wsUrl() {
  const url = new URL("/ws", window.location.href);
  url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
  return url.href;
}

function openWebSocket() {
  return new WebSocket(wsUrl());
}

function toHex(bytes) {
  let out = "";
  for (const byte of bytes) out += byte.toString(16).padStart(2, "0");
  return out;
}

async function sha256HexOfText(text) {
  const digest = await crypto.subtle.digest("SHA-256", utf8Encode(text));
  return toHex(new Uint8Array(digest));
}

function clampDimensions(cols, rows) {
  const safeCols = Number.isFinite(cols) ? Math.trunc(cols) : 80;
  const safeRows = Number.isFinite(rows) ? Math.trunc(rows) : 24;
  return {
    cols: Math.min(MAX_COLS, Math.max(MIN_COLS, safeCols)),
    rows: Math.min(MAX_ROWS, Math.max(MIN_ROWS, safeRows)),
  };
}

function wsMessageBytes(data) {
  if (data instanceof ArrayBuffer) return new Uint8Array(data);
  if (ArrayBuffer.isView(data)) {
    return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
  }
  if (data instanceof Blob) return null;
  return null;
}

// ---------------------------------------------------------------------------
// Pairing
// ---------------------------------------------------------------------------

async function readHttpError(res) {
  const text = await res.text().catch(() => "");
  if (!text) return "";
  try {
    const data = JSON.parse(text);
    if (data && typeof data.error === "string") return data.error;
    if (data && typeof data.message === "string") return data.message;
  } catch {
    // Not JSON; fall through to plain text.
  }
  return text.trim().slice(0, 300);
}

function pairErrorMessage(status, detail) {
  if (detail) return detail;
  switch (status) {
    case 400:
      return "The pairing request was invalid. Paste the full ghost1 invitation.";
    case 403:
      return "Invitation is invalid or expired, or this origin is not allowed.";
    case 408:
      return "Approval timed out. Run ghostctl invite for a fresh invitation.";
    case 409:
      return "Another pairing is already pending. Finish or cancel it, then try again.";
    case 413:
      return "The pairing request body is too large.";
    case 429:
      return "Too many pairing requests are in progress. Wait a moment and try again.";
    default:
      return `Pairing failed (HTTP ${status}).`;
  }
}

function showPairError(message) {
  refs.pairError.textContent = message;
  refs.pairError.hidden = false;
  refs.pairStatus.hidden = true;
}

function showPairStatus(message) {
  refs.pairError.hidden = true;
  refs.pairStatus.textContent = message;
  refs.pairStatus.hidden = false;
}

function hidePairMessages() {
  refs.pairError.hidden = true;
  refs.pairStatus.hidden = true;
}

function hidePairProgress() {
  refs.pairProgress.hidden = true;
  refs.pairPeer.textContent = "";
  refs.pairHint.textContent = "";
}

function setPairingBusy(busy) {
  refs.pairSubmit.disabled = busy;
  refs.pairSubmit.textContent = busy ? "Waiting…" : "Pair";
  refs.pairCancel.hidden = !busy;
  refs.pairCancel.disabled = false;
  refs.inviteInput.disabled = busy;
  refs.pairing.dataset.state = busy ? "pending" : "unpaired";
}

function cancelPairing() {
  if (!pairController) return;
  refs.pairCancel.disabled = true;
  pairController.abort();
}

async function submitPairing(event) {
  event.preventDefault();
  if (pairController) return;
  const invite = refs.inviteInput.value.trim();
  if (!invite) {
    hidePairProgress();
    showPairError("Paste a ghost1 invitation from ghostctl invite.");
    refs.inviteInput.focus();
    return;
  }
  if (!globalThis.crypto?.subtle || !globalThis.crypto?.getRandomValues) {
    showPairError("Web Crypto is unavailable. Open Ghost Web over localhost or HTTPS.");
    return;
  }

  hidePairMessages();
  const secretBytes = new Uint8Array(32);
  crypto.getRandomValues(secretBytes);
  const secret = toHex(secretBytes);
  let peer;
  try {
    peer = await sha256HexOfText(secret);
  } catch (err) {
    console.error("Ghost Web: could not generate browser ID", err);
    showPairError("Could not generate a browser identity.");
    return;
  }

  const attempt = ++pairAttempt;
  refs.pairPeer.textContent = peer;
  refs.pairHint.textContent = `ghostctl approve ${peer}`;
  refs.pairStatusLine.textContent = "Waiting for approval on the host…";
  refs.pairProgress.hidden = false;
  setPairingBusy(true);

  const controller = new AbortController();
  pairController = controller;
  let succeeded = false;
  try {
    const res = await fetch("/api/pair", {
      method: "POST",
      credentials: "same-origin",
      cache: "no-store",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify({ invite, peer, secret }),
      signal: controller.signal,
    });
    if (attempt !== pairAttempt || controller.signal.aborted) return;
    if (res.ok) {
      const data = await res.json().catch(() => null);
      if (attempt !== pairAttempt || controller.signal.aborted) return;
      succeeded = true;
      state.peer = typeof data?.peer === "string" && data.peer ? data.peer : peer;
      state.paired = true;
      hidePairProgress();
      hidePairMessages();
      refs.inviteInput.value = "";
      showApp();
      return;
    }
    const detail = await readHttpError(res);
    if (attempt !== pairAttempt || controller.signal.aborted) return;
    console.error(`Ghost Web: pairing failed with HTTP ${res.status}`, detail || "(no body)");
    showPairError(pairErrorMessage(res.status, detail));
  } catch (err) {
    if (err?.name === "AbortError") {
      if (attempt === pairAttempt) {
        showPairStatus("Pairing cancelled. Request a fresh invitation with ghostctl invite if needed.");
      }
      return;
    }
    console.error("Ghost Web: pairing request failed", err);
    if (attempt === pairAttempt) {
      showPairError("Could not reach ghostd. Check that it is running and try again.");
    }
  } finally {
    if (pairController === controller) {
      pairController = null;
      setPairingBusy(false);
      if (!succeeded && attempt === pairAttempt) hidePairProgress();
    }
  }
}

// ---------------------------------------------------------------------------
// Views and status
// ---------------------------------------------------------------------------

function showOverlay(
  title,
  text,
  { showActions = false, takeover = false } = {},
) {
  refs.overlayTitle.textContent = title;
  refs.overlayText.textContent = text;
  refs.overlayActions.hidden = !showActions;
  refs.terminalOverlay.classList.toggle("takeover", takeover);
  refs.terminalOverlay.hidden = false;
}

function showTakeoverOverlay() {
  showOverlay(
    "Shell taken over",
    "Another tab took over this shell. Choose Reattach here to take it back.",
    { showActions: true, takeover: true },
  );
}

function hideOverlay() {
  refs.terminalOverlay.hidden = true;
  refs.overlayActions.hidden = true;
  refs.terminalOverlay.classList.remove("takeover");
}

function hideSidebarError() {
  refs.sidebarError.hidden = true;
  refs.sidebarError.textContent = "";
}

function showSidebarError(message) {
  refs.sidebarError.textContent = message;
  refs.sidebarError.hidden = false;
}

function showBanner(message, kind) {
  refs.banner.textContent = message;
  refs.banner.dataset.kind = kind;
  refs.banner.hidden = false;
}

function hideBanner() {
  refs.banner.hidden = true;
  refs.banner.removeAttribute("data-kind");
}

const STATUS_LABELS = {
  idle: "Idle",
  connecting: "Connecting…",
  attached: "Connected",
  reconnecting: "Reconnecting…",
  taken_over: "Taken over",
  error: "Disconnected",
};

function updateStatus() {
  const mode = state.mode;
  refs.app.dataset.connection = mode;
  refs.app.dataset.session = state.activeSessionId || "";
  refs.connectionStatus.dataset.state = mode;
  refs.connectionStatus.textContent = STATUS_LABELS[mode] || mode;
  refs.activeSession.textContent = state.activeSessionId || "No shell";
  refs.activeSession.title = state.activeSessionId || "No active shell";
  refs.detachButton.disabled =
    !state.activeSessionId || mode === "idle" || mode === "error";

  if (mode === "taken_over") {
    showBanner(
      state.takeoverMessage || "Another tab took over this shell.",
      "warn",
    );
  } else if (mode === "reconnecting") {
    showBanner(
      state.reconnectMessage || "Connection lost. Input paused; reconnecting…",
      "warn",
    );
  } else if (state.bannerError) {
    showBanner(state.bannerError, "error");
  } else {
    hideBanner();
  }
  renderSessionList();
}

function renderSessionList() {
  const focusedId =
    document.activeElement instanceof HTMLElement
      ? document.activeElement.dataset?.sessionId
      : undefined;
  const list = refs.sessionList;
  list.replaceChildren();
  for (const id of state.sessions) {
    const active = id === state.activeSessionId;
    const button = document.createElement("button");
    button.type = "button";
    button.className = active ? "session-item active" : "session-item";
    button.dataset.sessionId = id;
    button.setAttribute("aria-current", active ? "true" : "false");
    const label = document.createElement("span");
    label.className = "session-label";
    label.textContent = id;
    const trailing = document.createElement("span");
    trailing.className = "session-state";
    trailing.textContent = active
      ? state.mode === "attached"
        ? "attached"
        : state.mode
      : "";
    button.append(label, trailing);
    button.addEventListener("click", () => {
      if (
        id === state.activeSessionId &&
        (state.mode === "connecting" ||
          state.mode === "attached" ||
          state.mode === "reconnecting")
      ) {
        return;
      }
      void attachSession(id, { create: false });
    });
    list.append(button);
  }
  refs.sessionEmpty.hidden = state.sessions.length > 0;
  if (focusedId) {
    const escaped =
      typeof CSS !== "undefined" && typeof CSS.escape === "function"
        ? CSS.escape(focusedId)
        : focusedId.replace(/["\\]/g, "\\$&");
    const next = list.querySelector(`[data-session-id="${escaped}"]`);
    if (next instanceof HTMLElement) next.focus();
  }
}

function setRefreshBusy(busy) {
  refs.refreshSessions.disabled = busy;
  refs.refreshSessions.textContent = busy ? "Refreshing…" : "Refresh";
  refs.sessionList.setAttribute("aria-busy", busy ? "true" : "false");
}

function resetTerminalView() {
  showOverlay(
    "No shell attached",
    "Choose a shell from the sidebar or create a new one.",
  );
}

function showPairing(message) {
  if (pairController) {
    pairController.abort();
    pairController = null;
  }
  pairAttempt += 1;
  stopConnection({ sendDetach: false });
  state.activeSessionId = null;
  state.cursor = null;
  state.generation = null;
  state.hostHead = null;
  state.receivedSyncFrame = false;
  state.paired = false;
  state.peer = null;
  state.sessions = [];
  state.mode = "idle";
  state.bannerError = null;
  state.reconnectMessage = null;
  state.takeover = false;
  state.takeoverMessage = null;
  state.backoffIndex = resetReconnectBackoff();
  setPairingBusy(false);
  hidePairProgress();
  refs.app.hidden = true;
  refs.app.dataset.paired = "false";
  refs.pairing.hidden = false;
  refs.pairing.dataset.state = "unpaired";
  resetTerminalView();
  updateStatus();
  if (message) showPairError(message);
  else hidePairMessages();
  refs.inviteInput.focus();
}

function showApp() {
  refs.pairing.hidden = true;
  refs.app.hidden = false;
  refs.app.dataset.paired = "true";
  refs.peerId.textContent = state.peer || "";
  if (!refs.newShellName.value) refs.newShellName.value = randomShellId();
  hideSidebarError();
  state.mode = "idle";
  state.bannerError = null;
  state.reconnectMessage = null;
  updateStatus();
  void ensureTerminal();
  void refreshSessions();
}

async function fetchMe() {
  const res = await fetch("/api/me", {
    credentials: "same-origin",
    cache: "no-store",
    headers: { Accept: "application/json" },
  });
  if (!res.ok) throw new Error(`/api/me returned HTTP ${res.status}`);
  return res.json();
}

// ---------------------------------------------------------------------------
// Terminal engine (ghostty-web 0.4.0)
// ---------------------------------------------------------------------------

async function loadGhosttyModule() {
  const candidates = [
    new URL("./ghostty-web.js", import.meta.url).href,
    new URL("./vendor/ghostty-web.js", import.meta.url).href,
  ];
  let lastError = null;
  for (const url of candidates) {
    try {
      return await import(url);
    } catch (err) {
      lastError = err;
    }
  }
  throw lastError || new Error("ghostty-web module not found");
}

async function loadGhosttyWasm(ghostty) {
  const candidates = [
    new URL("./ghostty-vt.wasm", import.meta.url).href,
    new URL("./vendor/ghostty-vt.wasm", import.meta.url).href,
  ];
  let lastError = null;
  for (const url of candidates) {
    try {
      return await ghostty.Ghostty.load(url);
    } catch (err) {
      lastError = err;
    }
  }
  throw lastError || new Error("ghostty-vt.wasm not found");
}

function termFailureMessage(err) {
  if (err instanceof ProtocolError) return err.message;
  if (err?.message) return err.message;
  return String(err);
}

function showTerminalEngineFailure(err) {
  state.termFailed = true;
  const message = termFailureMessage(err);
  console.error("Ghost Web: terminal engine failed to load", err);
  showOverlay("Terminal engine unavailable", message);
  showSidebarError(`Terminal engine failed: ${message}`);
  updateStatus();
}

async function ensureTerminal() {
  if (termBundle || state.termFailed) return termBundle;
  if (termInitPromise) return termInitPromise;
  termInitPromise = (async () => {
    try {
      const mod = await loadGhosttyModule();
      const ghostty = await loadGhosttyWasm(mod);
      const term = new mod.Terminal({
        ghostty,
        cols: 80,
        rows: 24,
        fontSize: 14,
        fontFamily:
          'ui-monospace, "SFMono-Regular", "Cascadia Mono", "Roboto Mono", Menlo, Monaco, Consolas, "Liberation Mono", "Courier New", monospace',
        cursorBlink: false,
        cursorStyle: "block",
        scrollback: 5000,
        allowTransparency: false,
        theme: TERM_THEME,
      });
      const fit = new mod.FitAddon();
      term.loadAddon(fit);
      term.open(refs.terminal);
      if (term.textarea) {
        term.textarea.id = "terminal-input";
        term.textarea.name = "terminal-input";
      }
      term.onData(handleTerminalData);
      if (typeof term.onBinary === "function") {
        term.onBinary(handleTerminalBinary);
      }
      term.onResize(({ cols, rows }) => handleTerminalResize(cols, rows));
      fit.fit();
      fit.observeResize();
      termBundle = { term, fit };
      hideSidebarError();
      return termBundle;
    } catch (err) {
      termInitPromise = null;
      showTerminalEngineFailure(err);
      return null;
    }
  })();
  return termInitPromise;
}

// ---------------------------------------------------------------------------
// Input, resize, heartbeat
// ---------------------------------------------------------------------------

function canSendControl() {
  return Boolean(
    state.paired &&
      state.activeSessionId &&
      state.handshakeDone &&
      state.ws &&
      state.ws.readyState === WebSocket.OPEN &&
      state.mode === "attached",
  );
}

function handleTerminalData(data) {
  sendInput(utf8Encode(data));
}

function handleTerminalBinary(data) {
  if (typeof data !== "string") return;
  const bytes = new Uint8Array(data.length);
  for (let i = 0; i < data.length; i += 1) bytes[i] = data.charCodeAt(i) & 0xff;
  sendInput(bytes);
}

function sendInput(bytes) {
  if (!canSendControl()) return; // Paused while disconnected; never queued or replayed.
  try {
    for (const frame of encodeDataFrames(bytes)) state.ws.send(frame);
  } catch (err) {
    console.warn("Ghost Web: could not send input frame", err);
  }
}

function handleTerminalResize(cols, rows) {
  if (!canSendControl() || !state.receivedSyncFrame) return;
  const clamped = clampDimensions(cols, rows);
  sendResize(clamped.cols, clamped.rows);
}

function sendResize(cols, rows) {
  if (!canSendControl()) return;
  try {
    state.ws.send(encodeResizeFrame(cols, rows));
    state.cursor = resizeCursor(state.cursor, cols, rows);
  } catch (err) {
    console.warn("Ghost Web: could not send RESIZE frame", err);
  }
}

function sendControl(kind) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return;
  try {
    state.ws.send(encodeEmptyFrame(kind));
  } catch (err) {
    console.warn(`Ghost Web: could not send frame kind ${kind}`, err);
  }
}

function startPingTimer(epoch) {
  stopPingTimer();
  state.pingTimer = setInterval(() => {
    const socketState = state.ws ? state.ws.readyState : WebSocket.CLOSED;
    if (
      !shouldSendKeepalive({
        epoch,
        currentEpoch: state.epoch,
        socketState,
      })
    ) {
      return;
    }
    sendControl(FrameKind.PING);
  }, PING_INTERVAL_MS);
}

function stopPingTimer() {
  if (state.pingTimer !== null) {
    clearInterval(state.pingTimer);
    state.pingTimer = null;
  }
}

// ---------------------------------------------------------------------------
// Session discovery and attachments
// ---------------------------------------------------------------------------

function discoverSessions() {
  return new Promise((resolve, reject) => {
    let ws;
    try {
      ws = openWebSocket();
    } catch (err) {
      reject(err);
      return;
    }
    ws.binaryType = "arraybuffer";
    const stream = new FrameStream();
    let settled = false;
    let timer = null;
    const finish = (fn, value) => {
      if (settled) return;
      settled = true;
      if (timer !== null) clearTimeout(timer);
      try {
        ws.close(1000, "discover-done");
      } catch {
        // Socket already closed.
      }
      fn(value);
    };
    timer = setTimeout(
      () => finish(reject, new Error("Timed out listing shells.")),
      DISCOVER_TIMEOUT_MS,
    );
    ws.onopen = () => {
      try {
        ws.send(encodeJsonFrame(FrameKind.HELLO, discoverRequest()));
      } catch (err) {
        finish(reject, err);
      }
    };
    ws.onmessage = (event) => {
      if (settled) return;
      const bytes = wsMessageBytes(event.data);
      if (!bytes) {
        finish(reject, new ProtocolError("Discover received a non-binary frame."));
        return;
      }
      let frames;
      try {
        frames = stream.push(bytes);
      } catch (err) {
        finish(reject, err);
        return;
      }
      for (const frame of frames) {
        if (frame.kind === FrameKind.OK) {
          finish(resolve, parseSessionList(utf8Decode(frame.payload)));
          return;
        }
        if (frame.kind === FrameKind.ERROR) {
          const message = utf8Decode(frame.payload) || "Could not list shells.";
          const err = new Error(message);
          err.serverMessage = message;
          finish(reject, err);
          return;
        }
      }
    };
    ws.onerror = () => {
      // onclose follows.
    };
    ws.onclose = (event) => {
      finish(
        reject,
        new Error(`Could not list shells (connection closed, code ${event.code}).`),
      );
    };
  });
}

let refreshToken = 0;

async function refreshSessions({ quiet = false } = {}) {
  if (!state.paired) return;
  const token = ++refreshToken;
  if (!quiet) {
    setRefreshBusy(true);
    hideSidebarError();
  }
  try {
    const ids = await discoverSessions();
    if (token !== refreshToken) return;
    state.sessions = ids;
    hideSidebarError();
    renderSessionList();
  } catch (err) {
    if (token !== refreshToken) return;
    console.error("Ghost Web: could not list shells", err);
    let paired = true;
    try {
      const me = await fetchMe();
      paired = Boolean(me && me.paired);
    } catch (meErr) {
      console.warn("Ghost Web: /api/me check after discover failure failed", meErr);
    }
    if (token !== refreshToken) return;
    if (!paired) {
      showPairing("This browser is no longer paired. Paste a fresh invitation to pair again.");
      return;
    }
    showSidebarError(err?.serverMessage || err?.message || "Could not list shells.");
  } finally {
    if (token === refreshToken) setRefreshBusy(false);
  }
}

function refreshSessionsAfterStop() {
  if (!state.paired) return;
  setTimeout(() => {
    if (state.paired && !state.activeSessionId) void refreshSessions({ quiet: true });
  }, 150);
}

async function attachSession(
  id,
  { create = false, preserveCursor = false } = {},
) {
  if (!isValidSessionId(id)) {
    showSidebarError("Shell IDs use 1–64 letters, digits, underscore, or dash.");
    return;
  }
  if (!state.paired) return;
  if (
    state.activeSessionId === id &&
    (state.mode === "connecting" ||
      state.mode === "attached" ||
      state.mode === "reconnecting")
  ) {
    return;
  }
  const sameSession = state.activeSessionId === id;
  const keepCursor = Boolean(preserveCursor && sameSession && state.cursor);
  stopConnection({ sendDetach: true });
  state.activeSessionId = id;
  if (!keepCursor) state.cursor = null;
  if (!keepCursor) state.generation = null;
  state.hostHead = null;
  state.handshakeDone = false;
  state.receivedSyncFrame = false;
  state.takeover = false;
  state.takeoverMessage = null;
  state.connectCreate = Boolean(create);
  state.backoffIndex = resetReconnectBackoff();
  state.mode = "connecting";
  state.bannerError = null;
  state.reconnectMessage = null;
  hideSidebarError();
  updateStatus();
  if (keepCursor) {
    showOverlay(`Reattaching to ${id}`, "Resuming from the saved cursor…");
  } else {
    showOverlay(`Connecting to ${id}`, "Waiting for the host to attach this shell…");
  }

  const bundle = await ensureTerminal();
  if (!bundle) {
    state.activeSessionId = null;
    state.mode = "error";
    updateStatus();
    return;
  }
  if (state.activeSessionId !== id || state.mode !== "connecting") return;
  try {
    bundle.fit.fit();
  } catch (err) {
    console.warn("Ghost Web: initial fit failed", err);
  }
  try {
    bundle.term.focus();
  } catch {
    // Focus is best-effort.
  }
  connectSocket();
}

function clearTakeoverState() {
  state.takeover = false;
  state.takeoverMessage = null;
}

function handleDetachClick() {
  if (!state.activeSessionId) return;
  const id = state.activeSessionId;
  stopConnection({ sendDetach: true });
  state.activeSessionId = null;
  state.cursor = null;
  state.generation = null;
  state.hostHead = null;
  state.receivedSyncFrame = false;
  state.backoffIndex = resetReconnectBackoff();
  clearTakeoverState();
  state.mode = "idle";
  state.bannerError = null;
  state.reconnectMessage = null;
  updateStatus();
  showOverlay("Detached", `Detached from ${id}. The shell keeps running on the host.`);
  refs.sessionList.focus?.();
}

function handleReattachClick() {
  const id = state.activeSessionId;
  if (!id || !state.paired) return;
  void attachSession(id, { create: false, preserveCursor: true });
}

function handleBackToShellsClick() {
  stopConnection({ sendDetach: false });
  state.activeSessionId = null;
  state.cursor = null;
  state.generation = null;
  state.hostHead = null;
  state.receivedSyncFrame = false;
  state.backoffIndex = resetReconnectBackoff();
  clearTakeoverState();
  state.mode = "idle";
  state.bannerError = null;
  state.reconnectMessage = null;
  updateStatus();
  resetTerminalView();
  refreshSessionsAfterStop();
}

function clearReconnectTimer() {
  if (state.reconnectTimer !== null) {
    clearTimeout(state.reconnectTimer);
    state.reconnectTimer = null;
  }
}

function stopConnection({ sendDetach = false } = {}) {
  state.epoch += 1;
  state.verifyToken += 1;
  state.reconnectToken += 1;
  clearReconnectTimer();
  stopPingTimer();
  const ws = state.ws;
  state.ws = null;
  state.stream = null;
  state.handshakeDone = false;
  if (ws) {
    try {
      if (sendDetach && ws.readyState === WebSocket.OPEN) {
        ws.send(encodeEmptyFrame(FrameKind.DETACH));
      }
    } catch (err) {
      console.warn("Ghost Web: could not send DETACH", err);
    }
    try {
      ws.close(1000, sendDetach ? "detach" : "close");
    } catch {
      // Socket already closing.
    }
  }
}

// ---------------------------------------------------------------------------
// Main WebSocket lifecycle
// ---------------------------------------------------------------------------

function connectSocket() {
  const id = state.activeSessionId;
  if (!id) return;
  const epoch = ++state.epoch;
  let hello;
  try {
    hello = encodeJsonFrame(
      FrameKind.HELLO,
      syncRequest({
        id,
        create: state.connectCreate,
        cursor: state.cursor,
        images: false,
      }),
    );
  } catch (err) {
    console.error("Ghost Web: could not build HELLO request", err);
    failSession(`Could not attach to ${id}: ${err.message}`);
    return;
  }

  let ws;
  try {
    ws = openWebSocket();
  } catch (err) {
    console.error("Ghost Web: could not open WebSocket", err);
    handleSocketClosed({ code: 1006, reason: String(err?.message || err) });
    return;
  }
  ws.binaryType = "arraybuffer";
  state.ws = ws;
  state.stream = new FrameStream();
  if (state.mode !== "reconnecting") state.mode = "connecting";
  updateStatus();

  ws.onopen = () => {
    if (epoch !== state.epoch) {
      try {
        ws.close();
      } catch {
        // Ignore.
      }
      return;
    }
    // After the first HELLO, retries always attach; never recreate a shell.
    state.connectCreate = false;
    try {
      ws.send(hello);
    } catch (err) {
      console.error("Ghost Web: could not send HELLO", err);
      try {
        ws.close();
      } catch {
        // Ignore.
      }
      return;
    }
    startPingTimer(epoch);
  };

  ws.onmessage = (event) => {
    if (epoch !== state.epoch) return;
    const bytes = wsMessageBytes(event.data);
    if (!bytes) {
      protocolFailure(new ProtocolError("Expected a binary WebSocket message."));
      return;
    }
    let frames;
    try {
      frames = state.stream.push(bytes);
    } catch (err) {
      protocolFailure(err);
      return;
    }
    for (const frame of frames) {
      if (epoch !== state.epoch) return;
      handleServerFrame(frame);
    }
  };

  ws.onerror = (event) => {
    if (epoch === state.epoch) {
      console.warn("Ghost Web: WebSocket error", event?.type || "error");
    }
    // The close event drives reconnect handling.
  };

  ws.onclose = (event) => {
    if (epoch !== state.epoch) return;
    handleSocketClosed(event);
  };
}

function handleSocketClosed(event) {
  state.epoch += 1;
  state.ws = null;
  state.stream = null;
  state.handshakeDone = false;
  stopPingTimer();
  // Takeover, explicit detach, fatal errors, and idle states never auto-reconnect.
  if (
    !state.activeSessionId ||
    state.takeover ||
    state.mode === "idle" ||
    state.mode === "error" ||
    state.mode === "taken_over"
  ) {
    updateStatus();
    return;
  }
  const decision = reconnectDecision({
    takeover: state.takeover,
    activeSessionId: state.activeSessionId,
    mode: state.mode,
    backoffIndex: state.backoffIndex,
  });
  if (!decision) {
    updateStatus();
    return;
  }
  const code = event?.code ?? 1006;
  const reason = event?.reason ? `, ${event.reason}` : "";
  console.warn(`Ghost Web: WebSocket closed (code ${code}${reason}); reconnecting`);
  // Reconnect immediately while checking the cookie in parallel so revocation
  // returns to the pairing card without delaying an ordinary dropped socket.
  const id = state.activeSessionId;
  const token = ++state.verifyToken;
  fetchMe()
    .then((me) => {
      if (token !== state.verifyToken || state.activeSessionId !== id) return;
      if (
        state.takeover ||
        state.mode === "taken_over" ||
        state.mode === "idle" ||
        state.mode === "error"
      ) {
        return;
      }
      if (!me || me.paired !== true) {
        showPairing("This browser is no longer paired. Paste a fresh invitation to pair again.");
      }
    })
    .catch((err) => {
      console.warn("Ghost Web: /api/me check during reconnect failed", err);
    });
  scheduleReconnect();
}

function scheduleReconnect() {
  const id = state.activeSessionId;
  if (!id || state.takeover) return;
  const decision = reconnectDecision({
    takeover: state.takeover,
    activeSessionId: id,
    mode: state.mode,
    backoffIndex: state.backoffIndex,
  });
  if (!decision) return;
  const delay = decision.delay;
  state.backoffIndex = decision.nextIndex;
  clearReconnectTimer();
  state.mode = "reconnecting";
  state.reconnectMessage =
    delay === 0
      ? "Connection lost. Input paused; reconnecting…"
      : `Connection lost. Input paused; reconnecting in ${Math.round(delay / 1000)}s…`;
  if (!state.receivedSyncFrame) {
    showOverlay(
      `Connecting to ${id}`,
      state.reconnectMessage,
    );
  }
  updateStatus();
  const token = ++state.reconnectToken;
  state.reconnectTimer = setTimeout(() => {
    if (token !== state.reconnectToken) return;
    state.reconnectTimer = null;
    if (
      state.activeSessionId !== id ||
      state.mode !== "reconnecting" ||
      state.takeover
    ) {
      return;
    }
    connectSocket();
  }, delay);
}

function handleServerFrame(frame) {
  const { kind, payload } = frame;
  switch (kind) {
    case FrameKind.OK:
      handleOk(payload);
      return;
    case FrameKind.ERROR: {
      const message = utf8Decode(payload) || "Host reported an error.";
      if (isTakeoverError(message)) handleTakeover(message);
      else failSession(message);
      return;
    }
    case FrameKind.DETACH:
      handleServerDetach();
      return;
    case FrameKind.HEAD:
      handleHead(payload);
      return;
    case FrameKind.PONG:
      return;
    case FrameKind.FULL:
    case FrameKind.DELTA:
    case FrameKind.DATA:
    case FrameKind.SNAPSHOT:
      handleTerminalFrame(kind, payload);
      return;
    default:
      // METRICS and future frames are ignored without touching the cursor.
      return;
  }
}

function handleOk(payload) {
  state.handshakeDone = true;
  state.generation = utf8Decode(payload);
  state.backoffIndex = resetReconnectBackoff();
  state.reconnectMessage = null;
  state.bannerError = null;
  clearTakeoverState();
  state.mode = "attached";
  updateStatus();
}

function handleHead(payload) {
  if (payload.length < 8) return;
  const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const high = view.getUint32(0, false);
  const low = view.getUint32(4, false);
  // Metrics sample only: never advances the client's cursor offset.
  state.hostHead = high * 0x100000000 + low;
}

function handleTerminalFrame(kind, payload) {
  const term = termBundle?.term;
  let header = null;
  if (kind === FrameKind.FULL || kind === FrameKind.DELTA) {
    try {
      header = parseSyncHeader(payload);
    } catch (err) {
      protocolFailure(err);
      return;
    }
  }
  let nextCursor = state.cursor;
  let body = payload;
  if (header) {
    nextCursor = cursorFromSyncHeader(header);
    body = header.body;
  } else if (kind === FrameKind.DATA) {
    nextCursor = advanceCursor(state.cursor, payload.length);
  } else if (kind === FrameKind.SNAPSHOT) {
    nextCursor = null;
    body = payload.length >= 4 ? payload.subarray(4) : new Uint8Array(0);
  }
  state.cursor = nextCursor;

  if (term) {
    try {
      if (kind === FrameKind.FULL || kind === FrameKind.SNAPSHOT) {
        term.reset();
      }
      if (body.length > 0) term.write(body);
    } catch (err) {
      console.error("Ghost Web: terminal write failed", err);
      failSession(`Terminal rendering failed: ${err?.message || err}`);
      return;
    }
  } else {
    console.warn("Ghost Web: received terminal frame before terminal engine was ready");
  }

  if (!state.receivedSyncFrame) {
    state.receivedSyncFrame = true;
    hideOverlay();
  }

  if (header && term && canSendControl()) {
    const local = clampDimensions(term.cols, term.rows);
    if (local.cols !== header.cols || local.rows !== header.rows) {
      sendResize(local.cols, local.rows);
    }
  }
}

function handleTakeover(message = TAKEOVER_ERROR_MESSAGE) {
  const id = state.activeSessionId;
  stopConnection({ sendDetach: false });
  state.handshakeDone = false;
  state.receivedSyncFrame = false;
  state.takeover = true;
  state.takeoverMessage = "Another tab took over this shell.";
  state.backoffIndex = resetReconnectBackoff();
  state.mode = "taken_over";
  state.bannerError = null;
  state.reconnectMessage = null;
  console.warn(`Ghost Web: ${message} for ${id || "shell"}; auto-reconnect disabled`);
  updateStatus();
  showTakeoverOverlay();
}

function handleServerDetach() {
  const id = state.activeSessionId;
  stopConnection({ sendDetach: false });
  state.activeSessionId = null;
  state.cursor = null;
  state.generation = null;
  state.hostHead = null;
  state.receivedSyncFrame = false;
  state.backoffIndex = resetReconnectBackoff();
  clearTakeoverState();
  state.mode = "idle";
  state.bannerError = null;
  state.reconnectMessage = null;
  updateStatus();
  showOverlay(
    "Shell ended",
    id ? `${id} ended on the host.` : "The shell ended on the host.",
  );
  refreshSessionsAfterStop();
}

function failSession(message) {
  const id = state.activeSessionId;
  stopConnection({ sendDetach: false });
  state.activeSessionId = null;
  state.cursor = null;
  state.generation = null;
  state.hostHead = null;
  state.receivedSyncFrame = false;
  state.backoffIndex = resetReconnectBackoff();
  clearTakeoverState();
  state.mode = "error";
  state.bannerError = message;
  state.reconnectMessage = null;
  console.error(`Ghost Web: session stopped: ${message}`);
  updateStatus();
  showOverlay(id ? `Shell ${id} closed` : "Shell unavailable", message);
  refreshSessionsAfterStop();
}

function protocolFailure(err) {
  console.error("Ghost Web: protocol error", err);
  failSession(`Protocol error: ${err?.message || err}`);
}

// ---------------------------------------------------------------------------
// Events and boot
// ---------------------------------------------------------------------------

function wireEvents() {
  refs.pairForm.addEventListener("submit", (event) => {
    void submitPairing(event);
  });
  refs.pairCancel.addEventListener("click", cancelPairing);
  refs.detachButton.addEventListener("click", handleDetachClick);
  refs.reattachButton.addEventListener("click", handleReattachClick);
  refs.backToShellsButton.addEventListener("click", handleBackToShellsClick);
  refs.refreshSessions.addEventListener("click", () => {
    void refreshSessions();
  });
  refs.newShellForm.addEventListener("submit", (event) => {
    event.preventDefault();
    if (!state.paired) return;
    const raw = refs.newShellName.value.trim();
    const id = raw || randomShellId();
    if (!isValidSessionId(id)) {
      showSidebarError("Shell IDs use 1–64 letters, digits, underscore, or dash.");
      return;
    }
    hideSidebarError();
    refs.newShellName.value = randomShellId();
    if (!state.sessions.includes(id)) {
      state.sessions = [...state.sessions, id].sort();
      renderSessionList();
    }
    void attachSession(id, { create: true });
  });
  refs.terminalWrap.addEventListener("pointerdown", () => {
    if (!termBundle) return;
    if (!refs.terminalOverlay.hidden) return;
    try {
      termBundle.term.focus();
    } catch {
      // Ignore focus failures.
    }
  });
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState !== "visible") return;
    if (!state.paired) return;
    if (state.mode === "attached" && state.ws?.readyState === WebSocket.OPEN) {
      sendControl(FrameKind.PING);
      return;
    }
    if (
      state.mode === "reconnecting" &&
      state.activeSessionId &&
      (!state.ws || state.ws.readyState !== WebSocket.OPEN) &&
      state.reconnectTimer !== null
    ) {
      clearReconnectTimer();
      state.reconnectToken += 1;
      connectSocket();
    }
  });
}

async function boot() {
  wireEvents();
  refs.pairing.hidden = true;
  refs.app.hidden = true;
  hidePairProgress();
  hidePairMessages();
  try {
    const me = await fetchMe();
    if (me && me.paired === true && typeof me.peer === "string" && me.peer) {
      state.peer = me.peer;
      state.paired = true;
      refs.inviteInput.value = "";
      showApp();
      return;
    }
    showPairing();
  } catch (err) {
    console.error("Ghost Web: /api/me failed", err);
    showPairing("Could not reach ghostd. Check that the server is running, then reload.");
  }
}

void boot();
