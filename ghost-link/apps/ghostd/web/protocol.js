// Pure Ghost Link wire protocol helpers for the Ghost Web client.
// No DOM, WebSocket, or storage access belongs here so this module runs under bun test.

export const FrameKind = Object.freeze({
  HELLO: 1,
  DATA: 2,
  RESIZE: 3,
  SNAPSHOT: 4,
  OK: 5,
  ERROR: 6,
  DETACH: 7,
  REFRESH: 8,
  PING: 9,
  PONG: 10,
  FULL: 11,
  DELTA: 12,
  METRICS: 13,
  HEAD: 14,
});

export const KINDS = FrameKind;
export const FRAME_HEADER_SIZE = 5;
export const SYNC_HEADER_SIZE = 56;
export const GENERATION_LENGTH = 43;
export const MAX_FRAME = 2 * 1024 * 1024;
export const DATA_CHUNK = 65536;
export const SYNC_FLAG_CURSOR_LOST = 0x01;
export const SYNC_FLAG_HISTORY_TRUNCATED = 0x02;
export const SYNC_FLAG_IMAGES_SUPPORTED = 0x04;
export const SYNC_FLAG_IMAGES_RESUMABLE = 0x08;

const EMPTY = new Uint8Array(0);
const TEXT_ENCODER = new TextEncoder();
const TEXT_DECODER = new TextDecoder();
const SESSION_ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const GENERATION_RE = /^[A-Za-z0-9_-]{43}$/;

export class ProtocolError extends Error {
  constructor(message) {
    super(message);
    this.name = "ProtocolError";
  }
}

/** Match the server's per-kind read() length limits in ghost-link/src/lib.rs. */
export function frameLimit(kind) {
  switch (kind) {
    case FrameKind.SNAPSHOT:
    case FrameKind.FULL:
    case FrameKind.DELTA:
      return MAX_FRAME;
    case FrameKind.DATA:
      return DATA_CHUNK;
    case FrameKind.RESIZE:
      return 4;
    case FrameKind.PING:
    case FrameKind.PONG:
    case FrameKind.DETACH:
    case FrameKind.REFRESH:
      return 0;
    default:
      return 8192;
  }
}

export function asBytes(value) {
  if (value instanceof Uint8Array) return value;
  if (value instanceof ArrayBuffer) return new Uint8Array(value);
  if (ArrayBuffer.isView(value)) {
    return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
  }
  throw new TypeError("expected Uint8Array, ArrayBuffer, or ArrayBuffer view");
}

export function utf8Encode(text) {
  return TEXT_ENCODER.encode(String(text));
}

export function utf8Decode(bytes) {
  return TEXT_DECODER.decode(asBytes(bytes));
}

export function encodeFrame(kind, payload = EMPTY) {
  if (!Number.isInteger(kind) || kind < 0 || kind > 255) {
    throw new ProtocolError(`invalid frame kind: ${kind}`);
  }
  const bytes = asBytes(payload);
  const limit = frameLimit(kind);
  if (bytes.length > limit) {
    throw new ProtocolError(
      `frame kind ${kind} payload ${bytes.length} exceeds limit ${limit}`,
    );
  }
  if (kind === FrameKind.RESIZE && bytes.length !== 4) {
    throw new ProtocolError(`RESIZE payload must be 4 bytes, got ${bytes.length}`);
  }
  if (limit === 0 && bytes.length !== 0) {
    throw new ProtocolError(`frame kind ${kind} must have an empty payload`);
  }
  const out = new Uint8Array(FRAME_HEADER_SIZE + bytes.length);
  out[0] = kind;
  new DataView(out.buffer).setUint32(1, bytes.length, false);
  if (bytes.length > 0) out.set(bytes, FRAME_HEADER_SIZE);
  return out;
}

export function encodeJsonFrame(kind, value) {
  const json = JSON.stringify(value);
  if (json === undefined) throw new ProtocolError("request is not JSON serializable");
  return encodeFrame(kind, utf8Encode(json));
}

export function encodeResizeFrame(cols, rows) {
  if (!Number.isInteger(cols) || cols < 0 || cols > 0xffff) {
    throw new ProtocolError(`invalid cols: ${cols}`);
  }
  if (!Number.isInteger(rows) || rows < 0 || rows > 0xffff) {
    throw new ProtocolError(`invalid rows: ${rows}`);
  }
  const payload = new Uint8Array(4);
  const view = new DataView(payload.buffer);
  view.setUint16(0, cols, false);
  view.setUint16(2, rows, false);
  return encodeFrame(FrameKind.RESIZE, payload);
}

export function encodeEmptyFrame(kind) {
  return encodeFrame(kind, EMPTY);
}

/** Encode terminal input as one or more DATA frames (server caps DATA at 64 KiB). */
export function encodeDataFrames(data) {
  const bytes = typeof data === "string" ? utf8Encode(data) : asBytes(data);
  if (bytes.length === 0) return [];
  const frames = [];
  for (let offset = 0; offset < bytes.length; offset += DATA_CHUNK) {
    const slice = bytes.subarray(offset, Math.min(offset + DATA_CHUNK, bytes.length));
    frames.push(encodeFrame(FrameKind.DATA, slice));
  }
  return frames;
}

/**
 * Reassembles Ghost Link frames from an ordered byte stream (WebSocket binary
 * messages). Frame boundaries do not have to line up with message boundaries.
 */
export class FrameStream {
  #buffer = EMPTY;

  get pendingBytes() {
    return this.#buffer.length;
  }

  reset() {
    this.#buffer = EMPTY;
  }

  push(chunk) {
    const incoming = asBytes(chunk);
    if (incoming.length === 0) return [];

    let buffer;
    if (this.#buffer.length === 0) {
      buffer = incoming;
    } else {
      buffer = new Uint8Array(this.#buffer.length + incoming.length);
      buffer.set(this.#buffer, 0);
      buffer.set(incoming, this.#buffer.length);
    }

    const frames = [];
    const view = new DataView(buffer.buffer, buffer.byteOffset, buffer.byteLength);
    let position = 0;
    while (buffer.length - position >= FRAME_HEADER_SIZE) {
      const kind = buffer[position];
      const length = view.getUint32(position + 1, false);
      const limit = frameLimit(kind);
      if (length > limit) {
        this.#buffer = EMPTY;
        throw new ProtocolError(
          `frame kind ${kind} length ${length} exceeds limit ${limit}`,
        );
      }
      const end = position + FRAME_HEADER_SIZE + length;
      if (end > buffer.length) break;
      const payload = buffer.slice(position + FRAME_HEADER_SIZE, end);
      frames.push({ kind, payload });
      position = end;
    }

    this.#buffer = position === buffer.length ? EMPTY : buffer.slice(position);
    return frames;
  }
}

/**
 * Parse the 56-byte sync header shared by FULL (11) and DELTA (12):
 * flags(1) | offset(8 BE) | generation(43 ASCII) | cols(2 BE) | rows(2 BE).
 * The returned offset is the cursor position after the payload is applied.
 */
export function parseSyncHeader(payload) {
  const bytes = asBytes(payload);
  if (bytes.length < SYNC_HEADER_SIZE) {
    throw new ProtocolError(`sync frame too short: ${bytes.length} bytes`);
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const flags = view.getUint8(0);
  const high = view.getUint32(1, false);
  const low = view.getUint32(5, false);
  const offset = high * 0x100000000 + low;
  if (!Number.isSafeInteger(offset)) {
    throw new ProtocolError("sync offset exceeds safe integer range");
  }
  let generation = "";
  for (let i = 0; i < GENERATION_LENGTH; i += 1) {
    const code = bytes[9 + i];
    if (code > 0x7f) throw new ProtocolError("sync generation is not ASCII");
    generation += String.fromCharCode(code);
  }
  if (!GENERATION_RE.test(generation)) {
    throw new ProtocolError("sync generation has invalid characters");
  }
  const cols = view.getUint16(52, false);
  const rows = view.getUint16(54, false);
  return {
    flags,
    offset,
    generation,
    cols,
    rows,
    body: bytes.subarray(SYNC_HEADER_SIZE),
  };
}

export function hasSyncGap(flags) {
  return (flags & (SYNC_FLAG_CURSOR_LOST | SYNC_FLAG_HISTORY_TRUNCATED)) !== 0;
}

export function cursorFromSyncHeader(header) {
  return {
    generation: header.generation,
    offset: header.offset,
    cols: header.cols,
    rows: header.rows,
  };
}

export function advanceCursor(cursor, byteLength) {
  if (!cursor) return null;
  return {
    generation: cursor.generation,
    offset: cursor.offset + byteLength,
    cols: cursor.cols,
    rows: cursor.rows,
  };
}

export function resizeCursor(cursor, cols, rows) {
  if (!cursor) return null;
  return {
    generation: cursor.generation,
    offset: cursor.offset,
    cols,
    rows,
  };
}

/** Exact JSON shape for ghost_link::sync::Cursor. */
export function serializeCursor(cursor) {
  if (!cursor) return null;
  return {
    generation: cursor.generation,
    offset: cursor.offset,
    cols: cursor.cols,
    rows: cursor.rows,
  };
}

/**
 * Apply cursor transitions for one server frame.
 * - FULL/DELTA: cursor becomes the header's new head (generation, offset, cols, rows).
 * - DATA: offset advances by the payload byte length.
 * - HEAD: metrics sample only; never advances the cursor.
 * Other frames leave the cursor unchanged.
 */
export function applyFrameToCursor(cursor, kind, payload) {
  switch (kind) {
    case FrameKind.FULL:
    case FrameKind.DELTA: {
      const header = parseSyncHeader(payload);
      return { cursor: cursorFromSyncHeader(header), header };
    }
    case FrameKind.DATA: {
      const bytes = asBytes(payload);
      return { cursor: advanceCursor(cursor, bytes.length), header: null };
    }
    case FrameKind.HEAD:
      return { cursor: cursor ?? null, header: null };
    default:
      return { cursor: cursor ?? null, header: null };
  }
}

export const TAKEOVER_ERROR_MESSAGE = "Session taken over";
export const SOCKET_READY_STATE = Object.freeze({
  CONNECTING: 0,
  OPEN: 1,
  CLOSING: 2,
  CLOSED: 3,
});
export const RECONNECT_BACKOFF_MS = Object.freeze([
  0,
  1000,
  2000,
  4000,
  8000,
  16000,
  30000,
]);

/** Server-side single-writer takeover sends this exact ERROR text. */
export function isTakeoverError(message) {
  return typeof message === "string" && message.trim() === TAKEOVER_ERROR_MESSAGE;
}

export function resetReconnectBackoff() {
  return 0;
}

/** Advance one step through the reconnect backoff schedule. */
export function nextReconnectStep(backoffIndex) {
  const raw = Number.isInteger(backoffIndex) ? backoffIndex : 0;
  const index = Math.min(Math.max(0, raw), RECONNECT_BACKOFF_MS.length - 1);
  return {
    delay: RECONNECT_BACKOFF_MS[index],
    nextIndex: Math.min(index + 1, RECONNECT_BACKOFF_MS.length - 1),
  };
}

/**
 * Decide whether an unexpected close should schedule a reconnect.
 * Returns { delay, nextIndex } or null. A takeover never reconnects: the user
 * must explicitly choose "Reattach here".
 */
export function reconnectDecision({
  takeover = false,
  activeSessionId = null,
  mode = "idle",
  backoffIndex = 0,
} = {}) {
  if (
    takeover ||
    !activeSessionId ||
    mode === "idle" ||
    mode === "error" ||
    mode === "taken_over"
  ) {
    return null;
  }
  return nextReconnectStep(backoffIndex);
}

/**
 * Keepalive gating depends only on socket epoch and readyState (OPEN).
 * It intentionally ignores document.visibilityState so hidden tabs keep the
 * 40-second server input timeout alive.
 */
export function shouldSendKeepalive({ epoch, currentEpoch, socketState }) {
  return epoch === currentEpoch && socketState === SOCKET_READY_STATE.OPEN;
}

export function isValidSessionId(id) {
  return typeof id === "string" && SESSION_ID_RE.test(id);
}

/** Build the externally tagged serde Request::Sync JSON object. */
export function syncRequest({ id, create, cursor = null, images = false }) {
  if (!isValidSessionId(id)) {
    throw new ProtocolError(`invalid session id: ${String(id)}`);
  }
  if (create && cursor) {
    throw new ProtocolError("create cannot carry a cursor");
  }
  return {
    Sync: {
      id,
      create: Boolean(create),
      cursor: serializeCursor(cursor),
      images: Boolean(images),
    },
  };
}

/**
 * Build the externally tagged serde Request::Discover value.
 * Serde serializes a unit enum variant as the JSON string "Discover".
 */
export function discoverRequest() {
  return "Discover";
}

/** Parse the OK text body of a Discover reply (one session id per line). */
export function parseSessionList(text) {
  const seen = new Set();
  const ids = [];
  for (const raw of String(text ?? "").split(/\r?\n/)) {
    const id = raw.trim();
    if (SESSION_ID_RE.test(id) && !seen.has(id)) {
      seen.add(id);
      ids.push(id);
    }
  }
  ids.sort();
  return ids;
}

export function randomShellId(prefix = "web-") {
  const alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
  const bytes = new Uint8Array(8);
  if (globalThis.crypto?.getRandomValues) {
    globalThis.crypto.getRandomValues(bytes);
  } else {
    for (let i = 0; i < bytes.length; i += 1) bytes[i] = Math.floor(Math.random() * 256);
  }
  let suffix = "";
  for (const byte of bytes) suffix += alphabet[byte % alphabet.length];
  // A fixed alphabet with modulo bias is fine for a collision-resistant shell label.
  return `${prefix}${suffix}`;
}
