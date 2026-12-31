import { describe, expect, test } from "bun:test";
import {
  DATA_CHUNK,
  FrameKind,
  FrameStream,
  GENERATION_LENGTH,
  MAX_FRAME,
  ProtocolError,
  SYNC_FLAG_CURSOR_LOST,
  SYNC_HEADER_SIZE,
  advanceCursor,
  applyFrameToCursor,
  asBytes,
  cursorFromSyncHeader,
  discoverRequest,
  encodeDataFrames,
  encodeEmptyFrame,
  encodeFrame,
  encodeJsonFrame,
  encodeResizeFrame,
  frameLimit,
  isTakeoverError,
  isValidSessionId,
  nextReconnectStep,
  parseSessionList,
  parseSyncHeader,
  randomShellId,
  RECONNECT_BACKOFF_MS,
  reconnectDecision,
  resetReconnectBackoff,
  resizeCursor,
  serializeCursor,
  shouldSendKeepalive,
  SOCKET_READY_STATE,
  syncRequest,
  TAKEOVER_ERROR_MESSAGE,
  utf8Decode,
  utf8Encode,
} from "./protocol.js";

const GEN = "A".repeat(GENERATION_LENGTH);

function syncFrame({ kind = FrameKind.FULL, flags = 0, offset = 0, generation = GEN, cols = 80, rows = 24, body = new Uint8Array(0) }) {
  const frame = new Uint8Array(SYNC_HEADER_SIZE + body.length);
  const view = new DataView(frame.buffer);
  frame[0] = flags;
  view.setBigUint64(1, BigInt(offset), false);
  for (let i = 0; i < GENERATION_LENGTH; i += 1) {
    frame[9 + i] = generation.charCodeAt(i);
  }
  view.setUint16(52, cols, false);
  view.setUint16(54, rows, false);
  frame.set(body, SYNC_HEADER_SIZE);
  return { kind, frame };
}

function headFrame(offset) {
  const payload = new Uint8Array(8);
  new DataView(payload.buffer).setBigUint64(0, BigInt(offset), false);
  return encodeFrame(FrameKind.HEAD, payload);
}

describe("frame encoding", () => {
  test("matches the Rust wire compatibility vector", () => {
    expect(Array.from(encodeResizeFrame(96, 32))).toEqual([3, 0, 0, 0, 4, 0, 96, 0, 32]);
    expect(Array.from(encodeEmptyFrame(FrameKind.PING))).toEqual([9, 0, 0, 0, 0]);
    expect(Array.from(encodeEmptyFrame(FrameKind.REFRESH))).toEqual([8, 0, 0, 0, 0]);
    expect(Array.from(encodeEmptyFrame(FrameKind.DETACH))).toEqual([7, 0, 0, 0, 0]);
  });

  test("writes kind and big-endian u32 length then payload", () => {
    const encoded = encodeFrame(FrameKind.ERROR, utf8Encode("Session ended"));
    expect(encoded[0]).toBe(FrameKind.ERROR);
    expect(Array.from(encoded.slice(1, 5))).toEqual([0, 0, 0, 13]);
    expect(utf8Decode(encoded.slice(5))).toBe("Session ended");
  });

  test("encodes JSON HELLO payloads", () => {
    const encoded = encodeJsonFrame(FrameKind.HELLO, "Discover");
    expect(encoded[0]).toBe(FrameKind.HELLO);
    expect(utf8Decode(encoded.slice(5))).toBe('"Discover"');
  });

  test("rejects invalid kinds and per-kind oversized payloads", () => {
    expect(() => encodeFrame(256)).toThrow(ProtocolError);
    expect(() => encodeFrame(-1)).toThrow(ProtocolError);
    expect(() => encodeFrame(FrameKind.PING, new Uint8Array(1))).toThrow(ProtocolError);
    expect(() => encodeFrame(FrameKind.RESIZE, new Uint8Array(3))).toThrow(ProtocolError);
    expect(() => encodeFrame(FrameKind.RESIZE, new Uint8Array(5))).toThrow(ProtocolError);
    expect(() => encodeFrame(FrameKind.DATA, new Uint8Array(DATA_CHUNK + 1))).toThrow(ProtocolError);
    expect(() => encodeFrame(FrameKind.ERROR, new Uint8Array(8193))).toThrow(ProtocolError);
    expect(() => encodeFrame(FrameKind.FULL, new Uint8Array(MAX_FRAME + 1))).toThrow(ProtocolError);
    expect(() => encodeResizeFrame(70000, 24)).toThrow(ProtocolError);
    expect(() => encodeResizeFrame(80, -1)).toThrow(ProtocolError);
  });

  test("matches server frame length limits", () => {
    expect(frameLimit(FrameKind.FULL)).toBe(MAX_FRAME);
    expect(frameLimit(FrameKind.DELTA)).toBe(MAX_FRAME);
    expect(frameLimit(FrameKind.SNAPSHOT)).toBe(MAX_FRAME);
    expect(frameLimit(FrameKind.DATA)).toBe(65536);
    expect(frameLimit(FrameKind.RESIZE)).toBe(4);
    expect(frameLimit(FrameKind.PING)).toBe(0);
    expect(frameLimit(FrameKind.PONG)).toBe(0);
    expect(frameLimit(FrameKind.DETACH)).toBe(0);
    expect(frameLimit(FrameKind.REFRESH)).toBe(0);
    expect(frameLimit(FrameKind.HEAD)).toBe(8192);
    expect(frameLimit(FrameKind.ERROR)).toBe(8192);
  });

  test("splits large DATA input into <=64 KiB frames", () => {
    const bytes = new Uint8Array(DATA_CHUNK * 2 + 5).fill(7);
    const frames = encodeDataFrames(bytes);
    expect(frames.length).toBe(3);
    expect(frames.map((frame) => frame.length - 5)).toEqual([DATA_CHUNK, DATA_CHUNK, 5]);
    expect(encodeDataFrames(new Uint8Array(0))).toEqual([]);
    expect(encodeDataFrames("hé")).toEqual([encodeFrame(FrameKind.DATA, utf8Encode("hé"))]);
  });
});

describe("FrameStream reassembly", () => {
  test("reassembles a split byte stream one byte at a time", () => {
    const wire = new Uint8Array([
      ...encodeEmptyFrame(FrameKind.PING),
      ...encodeFrame(FrameKind.DATA, utf8Encode("hello")),
      ...encodeFrame(FrameKind.ERROR, utf8Encode("boom")),
    ]);
    const stream = new FrameStream();
    const got = [];
    for (let i = 0; i < wire.length; i += 1) {
      got.push(...stream.push(wire.slice(i, i + 1)));
    }
    expect(got.map((f) => f.kind)).toEqual([FrameKind.PING, FrameKind.DATA, FrameKind.ERROR]);
    expect(got.map((f) => utf8Decode(f.payload))).toEqual(["", "hello", "boom"]);
    expect(stream.pendingBytes).toBe(0);
  });

  test("decodes multiple frames from one WebSocket message and keeps partial tails", () => {
    const first = encodeFrame(FrameKind.DATA, utf8Encode("one"));
    const second = encodeFrame(FrameKind.HEAD, new Uint8Array(8).fill(1));
    const third = encodeFrame(FrameKind.PONG);
    const combined = new Uint8Array([...first, ...second, ...third]);
    const stream = new FrameStream();
    const a = stream.push(combined.slice(0, combined.length - 2));
    expect(a.map((f) => f.kind)).toEqual([FrameKind.DATA, FrameKind.HEAD]);
    expect(stream.pendingBytes).toBe(3);
    const b = stream.push(combined.slice(combined.length - 2));
    expect(b.map((f) => f.kind)).toEqual([FrameKind.PONG]);
    expect(stream.pendingBytes).toBe(0);
    expect(stream.push(new Uint8Array(0))).toEqual([]);
  });

  test("handles a fragmented 5-byte header", () => {
    const wire = encodeFrame(FrameKind.DATA, new Uint8Array([1, 2, 3]));
    const stream = new FrameStream();
    expect(stream.push(wire.slice(0, 3))).toEqual([]);
    expect(stream.pendingBytes).toBe(3);
    const frames = stream.push(wire.slice(3));
    expect(frames.length).toBe(1);
    expect(Array.from(frames[0].payload)).toEqual([1, 2, 3]);
  });

  test("rejects oversized frames as soon as the header arrives", () => {
    const header = new Uint8Array(5);
    header[0] = FrameKind.DATA;
    new DataView(header.buffer).setUint32(1, DATA_CHUNK + 1, false);
    const stream = new FrameStream();
    expect(() => stream.push(header)).toThrow(ProtocolError);
    expect(stream.pendingBytes).toBe(0);

    const ping = new Uint8Array(5);
    ping[0] = FrameKind.PING;
    new DataView(ping.buffer).setUint32(1, 1, false);
    expect(() => new FrameStream().push(ping)).toThrow(ProtocolError);

    const fullHeader = new Uint8Array(5);
    fullHeader[0] = FrameKind.FULL;
    new DataView(fullHeader.buffer).setUint32(1, MAX_FRAME + 1, false);
    expect(() => new FrameStream().push(fullHeader)).toThrow(ProtocolError);
  });

  test("accepts a FULL frame up to MAX_FRAME", () => {
    const payload = new Uint8Array(MAX_FRAME).fill(3);
    const wire = new Uint8Array(5 + MAX_FRAME);
    wire[0] = FrameKind.FULL;
    new DataView(wire.buffer).setUint32(1, MAX_FRAME, false);
    wire.set(payload, 5);
    const frames = new FrameStream().push(wire);
    expect(frames.length).toBe(1);
    expect(frames[0].payload.length).toBe(MAX_FRAME);
  });

  test("reset drops a partial frame", () => {
    const wire = encodeFrame(FrameKind.DATA, new Uint8Array([1, 2, 3, 4]));
    const stream = new FrameStream();
    stream.push(wire.slice(0, 4));
    expect(stream.pendingBytes).toBe(4);
    stream.reset();
    expect(stream.pendingBytes).toBe(0);
    const frames = stream.push(wire);
    expect(frames.length).toBe(1);
    expect(Array.from(frames[0].payload)).toEqual([1, 2, 3, 4]);
  });
});

describe("sync header and cursor", () => {
  test("parses the 56-byte header with big-endian fields and body tail", () => {
    const { frame } = syncFrame({
      flags: SYNC_FLAG_CURSOR_LOST,
      offset: 0x1_0000_0005,
      generation: "gen_" + "b".repeat(39),
      cols: 132,
      rows: 43,
      body: utf8Encode("screen"),
    });
    expect(frame.length).toBe(56 + 6);
    const header = parseSyncHeader(frame);
    expect(header.flags).toBe(SYNC_FLAG_CURSOR_LOST);
    expect(header.offset).toBe(4294967301);
    expect(header.generation).toBe("gen_" + "b".repeat(39));
    expect(header.generation.length).toBe(43);
    expect(header.cols).toBe(132);
    expect(header.rows).toBe(43);
    expect(utf8Decode(header.body)).toBe("screen");
  });

  test("rejects short or malformed sync headers", () => {
    expect(() => parseSyncHeader(new Uint8Array(55))).toThrow(ProtocolError);
    const badGen = syncFrame({ generation: "!".repeat(43) }).frame;
    expect(() => parseSyncHeader(badGen)).toThrow(ProtocolError);
    const shortGen = syncFrame({ generation: "a".repeat(42) + " " }).frame;
    expect(() => parseSyncHeader(shortGen)).toThrow(ProtocolError);
    expect(() => parseSyncHeader(new Uint8Array(56))).toThrow(ProtocolError);
    expect(() => parseSyncHeader(syncFrame({}).frame)).not.toThrow();
  });

  test("FULL and DELTA set the cursor from the header, not from old offset + body", () => {
    const prior = { generation: "C".repeat(43), offset: 100, cols: 80, rows: 24 };
    const { kind, frame } = syncFrame({ kind: FrameKind.DELTA, offset: 5200, cols: 100, rows: 30, body: new Uint8Array(900) });
    const result = applyFrameToCursor(prior, kind, frame);
    expect(result.header.offset).toBe(5200);
    expect(result.header.body.length).toBe(900);
    expect(result.cursor).toEqual({ generation: GEN, offset: 5200, cols: 100, rows: 30 });

    const full = syncFrame({ kind: FrameKind.FULL, offset: 77, cols: 80, rows: 24, body: utf8Encode("abc") });
    const fullResult = applyFrameToCursor(null, full.kind, full.frame);
    expect(fullResult.cursor).toEqual({ generation: GEN, offset: 77, cols: 80, rows: 24 });
  });

  test("DATA appends payload bytes and advances offset only", () => {
    const cursor = { generation: GEN, offset: 10, cols: 80, rows: 24 };
    const next = applyFrameToCursor(cursor, FrameKind.DATA, utf8Encode("héllo")).cursor;
    expect(next).toEqual({ generation: GEN, offset: 16, cols: 80, rows: 24 });
    expect(cursor.offset).toBe(10);
    expect(advanceCursor(null, 5)).toBeNull();
  });

  test("HEAD never advances the client cursor", () => {
    const cursor = { generation: GEN, offset: 42, cols: 80, rows: 24 };
    const payload = new Uint8Array(8);
    new DataView(payload.buffer).setBigUint64(0, 9000n, false);
    const result = applyFrameToCursor(cursor, FrameKind.HEAD, payload);
    expect(result.cursor).toEqual(cursor);
    expect(result.cursor.offset).toBe(42);
  });

  test("other frames leave the cursor alone", () => {
    const cursor = { generation: GEN, offset: 42, cols: 80, rows: 24 };
    for (const kind of [FrameKind.OK, FrameKind.PONG, FrameKind.METRICS, FrameKind.ERROR]) {
      expect(applyFrameToCursor(cursor, kind, new Uint8Array(0)).cursor).toEqual(cursor);
    }
  });

  test("cursor transitions across a typical stream", () => {
    let cursor = null;
    const full = syncFrame({ kind: FrameKind.FULL, offset: 1000, body: utf8Encode("snap") });
    cursor = applyFrameToCursor(cursor, full.kind, full.frame).cursor;
    expect(cursor.offset).toBe(1000);
    const data = utf8Encode("xyz");
    cursor = applyFrameToCursor(cursor, FrameKind.DATA, data).cursor;
    expect(cursor.offset).toBe(1003);
    const headPayload = new Uint8Array(8);
    new DataView(headPayload.buffer).setBigUint64(0, 5000n, false);
    cursor = applyFrameToCursor(cursor, FrameKind.HEAD, headPayload).cursor;
    expect(cursor.offset).toBe(1003);
    const delta = syncFrame({ kind: FrameKind.DELTA, offset: 5000, body: new Uint8Array(200) });
    cursor = applyFrameToCursor(cursor, delta.kind, delta.frame).cursor;
    expect(cursor.offset).toBe(5000);
    const resized = resizeCursor(cursor, 120, 40);
    expect(resized).toEqual({ generation: GEN, offset: 5000, cols: 120, rows: 40 });
  });

  test("cursor JSON uses the Rust field names", () => {
    const cursor = { generation: GEN, offset: 9007199254740991, cols: 80, rows: 24 };
    expect(serializeCursor(cursor)).toEqual({
      generation: GEN,
      offset: 9007199254740991,
      cols: 80,
      rows: 24,
    });
    expect(JSON.stringify(serializeCursor(cursor))).toBe(
      `{"generation":"${GEN}","offset":9007199254740991,"cols":80,"rows":24}`,
    );
    expect(serializeCursor(null)).toBeNull();
    expect(cursorFromSyncHeader({ generation: GEN, offset: 1, cols: 2, rows: 3 })).toEqual({
      generation: GEN,
      offset: 1,
      cols: 2,
      rows: 3,
    });
  });
});

describe("requests and session list", () => {
  test("Sync request matches the externally tagged serde Request shape", () => {
    expect(JSON.stringify(syncRequest({ id: "web-abc", create: true }))).toBe(
      '{"Sync":{"id":"web-abc","create":true,"cursor":null,"images":false}}',
    );
    const cursor = { generation: GEN, offset: 12, cols: 90, rows: 30 };
    expect(JSON.stringify(syncRequest({ id: "web-abc", create: false, cursor, images: false }))).toBe(
      `{"Sync":{"id":"web-abc","create":false,"cursor":{"generation":"${GEN}","offset":12,"cols":90,"rows":30},"images":false}}`,
    );
  });

  test("Sync request rejects invalid ids and create with cursor", () => {
    expect(() => syncRequest({ id: "../bad", create: true })).toThrow(ProtocolError);
    expect(() => syncRequest({ id: "", create: true })).toThrow(ProtocolError);
    expect(() => syncRequest({ id: "a".repeat(65), create: true })).toThrow(ProtocolError);
    expect(() => syncRequest({ id: "ok", create: true, cursor: { generation: GEN, offset: 0, cols: 80, rows: 24 } })).toThrow(ProtocolError);
    expect(isValidSessionId("web-ABC_123")).toBe(true);
    expect(isValidSessionId("bad/id")).toBe(false);
  });

  test("Discover request serializes as the unit serde variant", () => {
    expect(discoverRequest()).toBe("Discover");
    expect(JSON.stringify(discoverRequest())).toBe('"Discover"');
  });

  test("parseSessionList trims, filters invalid ids, sorts, and dedupes", () => {
    expect(parseSessionList("b\n a \n\nbad id\n" + "x".repeat(65) + "\na\nweb-1\r\n")).toEqual([
      "a",
      "b",
      "web-1",
    ]);
    expect(parseSessionList("")).toEqual([]);
    expect(parseSessionList(null)).toEqual([]);
    expect(parseSessionList("only-invalid!\n")).toEqual([]);
  });

  test("generated shell ids are valid and distinct", () => {
    const ids = new Set();
    for (let i = 0; i < 50; i += 1) {
      const id = randomShellId();
      expect(id.startsWith("web-")).toBe(true);
      expect(isValidSessionId(id)).toBe(true);
      ids.add(id);
    }
    expect(ids.size).toBeGreaterThan(45);
  });

  test("asBytes accepts views with byte offsets", () => {
    const backing = new Uint8Array([0, 1, 2, 3, 4]);
    const bytes = asBytes(new Uint8Array(backing.buffer, 2, 2));
    expect(Array.from(bytes)).toEqual([2, 3]);
    expect(Array.from(asBytes(backing.buffer).slice(0, 2))).toEqual([0, 1]);
    expect(() => asBytes("nope")).toThrow(TypeError);
  });

  test("HEAD frame encoding helper round-trips", () => {
    const stream = new FrameStream();
    const frames = stream.push(headFrame(1234567890123));
    expect(frames.length).toBe(1);
    expect(frames[0].kind).toBe(FrameKind.HEAD);
    expect(new DataView(frames[0].payload.buffer).getBigUint64(0, false)).toBe(1234567890123n);
  });
});

describe("takeover, reconnect, and keepalive helpers", () => {
  test("recognizes only the exact takeover error text (trimmed)", () => {
    expect(TAKEOVER_ERROR_MESSAGE).toBe("Session taken over");
    expect(isTakeoverError("Session taken over")).toBe(true);
    expect(isTakeoverError("  Session taken over\n")).toBe(true);
    expect(isTakeoverError("Session taken over ")).toBe(true);
    expect(isTakeoverError("Session taken over again")).toBe(false);
    expect(isTakeoverError("session taken over")).toBe(false);
    expect(isTakeoverError("Session ended")).toBe(false);
    expect(isTakeoverError("Device not authorized")).toBe(false);
    expect(isTakeoverError("")).toBe(false);
    expect(isTakeoverError(null)).toBe(false);
    expect(isTakeoverError(undefined)).toBe(false);
    expect(isTakeoverError(42)).toBe(false);
  });

  test("advances the reconnect backoff and saturates at 30s", () => {
    expect(RECONNECT_BACKOFF_MS).toEqual([0, 1000, 2000, 4000, 8000, 16000, 30000]);
    let index = resetReconnectBackoff();
    expect(index).toBe(0);
    const delays = [];
    for (let i = 0; i < 9; i += 1) {
      const step = nextReconnectStep(index);
      delays.push(step.delay);
      index = step.nextIndex;
    }
    expect(delays).toEqual([0, 1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000]);
    expect(index).toBe(6);
    expect(nextReconnectStep(-3)).toEqual({ delay: 0, nextIndex: 1 });
    expect(nextReconnectStep(99)).toEqual({ delay: 30000, nextIndex: 6 });
    expect(nextReconnectStep(Number.NaN)).toEqual({ delay: 0, nextIndex: 1 });
  });

  test("reconnectDecision stops retries on takeover, detach, error, and idle", () => {
    expect(
      reconnectDecision({ takeover: true, activeSessionId: "web-a", mode: "attached", backoffIndex: 0 }),
    ).toBeNull();
    expect(
      reconnectDecision({ takeover: true, activeSessionId: "web-a", mode: "reconnecting", backoffIndex: 3 }),
    ).toBeNull();
    expect(
      reconnectDecision({ takeover: true, activeSessionId: "web-a", mode: "taken_over", backoffIndex: 0 }),
    ).toBeNull();
    expect(reconnectDecision({ activeSessionId: null, mode: "attached" })).toBeNull();
    expect(reconnectDecision({ activeSessionId: "web-a", mode: "idle" })).toBeNull();
    expect(reconnectDecision({ activeSessionId: "web-a", mode: "error" })).toBeNull();
    expect(reconnectDecision({ activeSessionId: "web-a", mode: "taken_over" })).toBeNull();
    expect(reconnectDecision()).toBeNull();
  });

  test("reconnectDecision schedules ordinary drops with advancing backoff", () => {
    expect(
      reconnectDecision({ activeSessionId: "web-a", mode: "attached", backoffIndex: 0 }),
    ).toEqual({ delay: 0, nextIndex: 1 });
    expect(
      reconnectDecision({ activeSessionId: "web-a", mode: "connecting", backoffIndex: 1 }),
    ).toEqual({ delay: 1000, nextIndex: 2 });
    expect(
      reconnectDecision({ activeSessionId: "web-a", mode: "reconnecting", backoffIndex: 2 }),
    ).toEqual({ delay: 2000, nextIndex: 3 });
    expect(
      reconnectDecision({ activeSessionId: "web-a", mode: "attached", backoffIndex: 6 }),
    ).toEqual({ delay: 30000, nextIndex: 6 });
  });

  test("keepalive ignores tab visibility and depends only on epoch + OPEN", () => {
    const open = SOCKET_READY_STATE.OPEN;
    expect(open).toBe(1);
    expect(
      shouldSendKeepalive({ epoch: 4, currentEpoch: 4, socketState: open }),
    ).toBe(true);
    // A hidden tab passes no visibility input and must still send PING.
    expect(
      shouldSendKeepalive({
        epoch: 4,
        currentEpoch: 4,
        socketState: open,
        visibilityState: "hidden",
      }),
    ).toBe(true);
    expect(shouldSendKeepalive({ epoch: 3, currentEpoch: 4, socketState: open })).toBe(false);
    expect(
      shouldSendKeepalive({ epoch: 4, currentEpoch: 4, socketState: SOCKET_READY_STATE.CONNECTING }),
    ).toBe(false);
    expect(
      shouldSendKeepalive({ epoch: 4, currentEpoch: 4, socketState: SOCKET_READY_STATE.CLOSING }),
    ).toBe(false);
    expect(
      shouldSendKeepalive({ epoch: 4, currentEpoch: 4, socketState: SOCKET_READY_STATE.CLOSED }),
    ).toBe(false);
    expect(
      shouldSendKeepalive({ epoch: 4, currentEpoch: 4, socketState: 99 }),
    ).toBe(false);
  });
});

