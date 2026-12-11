import { describe, expect, it } from "vitest";
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  encodeExecMessage,
} from "../exec-codec";
import { openNodeExec } from "../exec";
import {
  FRAME,
  STREAM_WINDOW_BYTES,
  decodeJson,
  decodeFrame,
  decodeUint32,
  encodeJson,
  encodeUint32,
  type TunnelFrame,
} from "../frames";
import { nodeTunnelFetch } from "../http";
import type { TunnelLink } from "../links";
import { NodeTunnelError, startTunnelSession } from "../session";

const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const encoder = new TextEncoder();
const decoder = new TextDecoder();

const WELCOME = {
  type: "welcome",
  version: 1,
  nodeId: NODE_ID,
  kind: "desktop",
  nodeVersion: "1.8.0",
  services: ["svc:meta", "svc:fs", "svc:exec"],
  limits: {
    maxStreams: 128,
    maxFramePayload: 65_536,
    streamWindow: STREAM_WINDOW_BYTES,
    connectionWindow: STREAM_WINDOW_BYTES,
  },
  sessionId: "session-1",
  ticketExp: 1_767_225_300,
};

/** In-memory link whose far end is driven by the test as a fake node. */
class FakeNodeLink implements TunnelLink {
  onFrame: ((frame: TunnelFrame) => void) | null = null;
  readonly sent: TunnelFrame[] = [];
  private resolveClosed!: (reason: string) => void;
  readonly closed = new Promise<string>((resolve) => {
    this.resolveClosed = resolve;
  });
  private listeners: Array<(frame: TunnelFrame) => void> = [];

  constructor(
    private readonly onClientFrame: (
      link: FakeNodeLink,
      frame: TunnelFrame,
    ) => void,
  ) {}

  send(bytes: Uint8Array): void {
    const frame = decodeFrame(bytes.slice());
    if (!frame) throw new Error("client sent an invalid frame");
    this.sent.push(frame);
    for (const listener of this.listeners) listener(frame);
    queueMicrotask(() => {
      this.onClientFrame(this, frame);
    });
  }

  reply(type: number, streamId: number, payload?: Uint8Array): void {
    queueMicrotask(() => {
      this.onFrame?.({
        type,
        streamId,
        seq: 0,
        payload: payload ?? new Uint8Array(),
      });
    });
  }

  waitFor(predicate: (frame: TunnelFrame) => boolean): Promise<TunnelFrame> {
    const existing = this.sent.find(predicate);
    if (existing) return Promise.resolve(existing);
    return new Promise((resolve) => {
      this.listeners.push((frame) => {
        if (predicate(frame)) resolve(frame);
      });
    });
  }

  hasRoom(): boolean {
    return true;
  }

  waitForRoom(): Promise<void> {
    return Promise.resolve();
  }

  private closeListeners: Array<(reason: string) => void> = [];

  onClose(listener: (reason: string) => void): void {
    this.closeListeners.push(listener);
  }

  close(reason: string): void {
    this.resolveClosed(reason);
    for (const listener of this.closeListeners.splice(0)) listener(reason);
  }
}

type StreamHandler = (link: FakeNodeLink, frame: TunnelFrame) => void;

function fakeNode(
  onStream: StreamHandler = () => {
    return undefined;
  },
  welcome: Record<string, unknown> = WELCOME,
): FakeNodeLink {
  return new FakeNodeLink((link, frame) => {
    if (frame.type === FRAME.CONTROL) {
      const message = decodeJson(frame.payload) as { type: string };
      if (message.type === "hello") {
        link.reply(FRAME.CONTROL, 0, encodeJson(welcome));
      }
      if (message.type === "reauth") {
        link.reply(
          FRAME.CONTROL,
          0,
          encodeJson({ type: "reauthOk", ticketExp: 42 }),
        );
      }
      return;
    }
    onStream(link, frame);
  });
}

function start(link: FakeNodeLink) {
  return startTunnelSession(link, {
    ticket: "ticket",
    client: { kind: "cli", version: "test" },
    expectedNodeId: NODE_ID,
    signal: new AbortController().signal,
  });
}

function httpResponse(
  status: number,
  body: string,
  chunked = false,
): Uint8Array {
  if (chunked) {
    const half = Math.floor(body.length / 2);
    return encoder.encode(
      `HTTP/1.1 ${status} OK\r\nTransfer-Encoding: chunked\r\n\r\n` +
        `${half.toString(16)}\r\n${body.slice(0, half)}\r\n` +
        `${(body.length - half).toString(16)}\r\n${body.slice(half)}\r\n0\r\n\r\n`,
    );
  }
  return encoder.encode(
    `HTTP/1.1 ${status} OK\r\nContent-Length: ${encoder.encode(body).byteLength}\r\n\r\n${body}`,
  );
}

function concatBytes(parts: readonly Uint8Array[]): Uint8Array {
  const out = new Uint8Array(
    parts.reduce((total, part) => {
      return total + part.byteLength;
    }, 0),
  );
  let offset = 0;
  for (const part of parts) {
    out.set(part, offset);
    offset += part.byteLength;
  }
  return out;
}

describe("node tunnel session", () => {
  it("completes the handshake and exposes the welcome", async () => {
    const link = fakeNode();
    const session = await start(link);
    expect(session.welcome.nodeId).toBe(NODE_ID);
    const hello = decodeJson(link.sent[0]?.payload ?? new Uint8Array());
    expect(hello).toMatchObject({
      type: "hello",
      versions: [1, 1],
      ticket: "ticket",
      client: { kind: "cli", version: "test" },
    });
  });

  it("rejects a node whose ID does not match the expected device", async () => {
    const link = fakeNode(undefined, { ...WELCOME, nodeId: "other" });
    await expect(start(link)).rejects.toMatchObject({ code: "node_mismatch" });
    await expect(link.closed).resolves.toBe("handshake failed");
  });

  it("surfaces handshake errors with their protocol code", async () => {
    const link = fakeNode(undefined, {
      type: "error",
      code: "ticket_expired",
      message: "Ticket expired",
    });
    await expect(start(link)).rejects.toStrictEqual(
      new NodeTunnelError("ticket_expired", "Ticket expired"),
    );
  });

  it("rejects an open with the node's RST code", async () => {
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) {
        node.reply(
          FRAME.RST,
          frame.streamId,
          encodeJson({ code: "policy_denied", message: "No exec scope" }),
        );
      }
    });
    const session = await start(link);
    await expect(session.openStream("svc:exec")).rejects.toMatchObject({
      code: "policy_denied",
    });
  });

  it("opens odd stream IDs and stops at the peer window until WINDOW arrives", async () => {
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) node.reply(FRAME.OPEN_OK, frame.streamId);
    });
    const session = await start(link);
    const first = await session.openStream("tcp://127.0.0.1:5432");
    const second = await session.openStream("tcp://127.0.0.1:5432");
    const openIds = link.sent
      .filter((f) => {
        return f.type === FRAME.OPEN;
      })
      .map((f) => {
        return f.streamId;
      });
    expect(openIds).toStrictEqual([1, 3]);

    const writer = first.writable.getWriter();
    const total = STREAM_WINDOW_BYTES + 1024 * 1024;
    const write = writer.write(new Uint8Array(total));
    const sentBytes = () => {
      return link.sent
        .filter((f) => {
          return f.type === FRAME.DATA && f.streamId === 1;
        })
        .reduce((sum, f) => {
          return sum + f.payload.byteLength;
        }, 0);
    };
    await link.waitFor(() => {
      return sentBytes() === STREAM_WINDOW_BYTES;
    });
    await new Promise((resolve) => {
      return setTimeout(resolve, 20);
    });
    expect(sentBytes()).toBe(STREAM_WINDOW_BYTES);

    link.reply(FRAME.WINDOW, 1, encodeUint32(1024 * 1024));
    link.reply(FRAME.WINDOW, 0, encodeUint32(1024 * 1024));
    await write;
    expect(sentBytes()).toBe(total);
    await second.writable.close();
  });

  it("returns stream and connection credit as the reader consumes data", async () => {
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) {
        node.reply(FRAME.OPEN_OK, frame.streamId);
        for (let i = 0; i < 5; i += 1) {
          node.reply(FRAME.DATA, frame.streamId, new Uint8Array(64 * 1024));
        }
      }
    });
    const session = await start(link);
    const stream = await session.openStream("svc:fs");
    const reader = stream.readable.getReader();
    for (let i = 0; i < 4; i += 1) await reader.read();
    const windows = await link.waitFor((f) => {
      return f.type === FRAME.WINDOW && f.streamId === 1;
    });
    expect(decodeUint32(windows.payload)).toBe(256 * 1024);
    const connection = await link.waitFor((f) => {
      return f.type === FRAME.WINDOW && f.streamId === 0;
    });
    expect(decodeUint32(connection.payload)).toBe(256 * 1024);
  });

  it("returns connection credit for bytes read after END and bytes a reset drops", async () => {
    const chunk = new Uint8Array(64 * 1024);
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) {
        node.reply(FRAME.OPEN_OK, frame.streamId);
        if (frame.streamId === 3) {
          node.reply(FRAME.DATA, 3, chunk);
          node.reply(FRAME.DATA, 3, chunk);
        }
      }
      // Stream 1 answers once the client has finished sending.
      if (frame.type === FRAME.END && frame.streamId === 1) {
        node.reply(FRAME.DATA, 1, chunk);
        node.reply(FRAME.DATA, 1, chunk);
        node.reply(FRAME.END, 1);
      }
    });
    const session = await start(link);

    // Both directions end before the reader drains the stream.
    const answered = await session.openStream("svc:fs");
    await answered.writable.close();
    await new Promise((resolve) => {
      setTimeout(resolve, 0);
    });
    let read = 0;
    for await (const bytes of answered.readable) read += bytes.byteLength;
    expect(read).toBe(128 * 1024);

    // A cancelled reader drops what is still queued.
    const dropped = await session.openStream("svc:fs");
    await new Promise((resolve) => {
      setTimeout(resolve, 0);
    });
    await dropped.readable.cancel();

    const connection = await link.waitFor((f) => {
      return f.type === FRAME.WINDOW && f.streamId === 0;
    });
    expect(decodeUint32(connection.payload)).toBe(256 * 1024);
  });

  it("returns connection credit for bytes a reader cancels after the node ended the stream", async () => {
    const chunk = new Uint8Array(64 * 1024);
    let markAnswered!: () => void;
    const answered = new Promise<void>((resolve) => {
      markAnswered = resolve;
    });
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) {
        node.reply(FRAME.OPEN_OK, frame.streamId);
        for (let i = 0; i < 4; i += 1) {
          node.reply(FRAME.DATA, frame.streamId, chunk);
        }
        node.reply(FRAME.END, frame.streamId);
        queueMicrotask(markAnswered);
      }
    });
    const session = await start(link);
    const stream = await session.openStream("svc:fs");
    await answered;

    await stream.readable.cancel();

    const connection = await link.waitFor((f) => {
      return f.type === FRAME.WINDOW && f.streamId === 0;
    });
    expect(decodeUint32(connection.payload)).toBe(256 * 1024);
  });

  it("returns connection credit for unread bytes when a finished stream is reset", async () => {
    const chunk = new Uint8Array(64 * 1024);
    let markAnswered!: () => void;
    const answered = new Promise<void>((resolve) => {
      markAnswered = resolve;
    });
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) {
        node.reply(FRAME.OPEN_OK, frame.streamId);
      }
      // The node answers and ends once the client has finished sending.
      if (frame.type === FRAME.END) {
        for (let i = 0; i < 4; i += 1) {
          node.reply(FRAME.DATA, frame.streamId, chunk);
        }
        node.reply(FRAME.END, frame.streamId);
        queueMicrotask(markAnswered);
      }
    });
    const session = await start(link);
    const stream = await session.openStream("tcp://127.0.0.1:8080");
    await stream.writable.close();
    await answered;

    stream.reset("cancelled", "Local client went away");

    const connection = await link.waitFor((f) => {
      return f.type === FRAME.WINDOW && f.streamId === 0;
    });
    expect(decodeUint32(connection.payload)).toBe(256 * 1024);
    // The dropped bytes must not read as a complete stream.
    await expect(stream.readable.getReader().read()).rejects.toMatchObject({
      code: "cancelled",
    });
    expect(
      link.sent.some((f) => {
        return f.type === FRAME.RST;
      }),
    ).toBe(false);
  });

  it("refuses new streams after GOAWAY", async () => {
    const link = fakeNode();
    const session = await start(link);
    link.reply(
      FRAME.GOAWAY,
      0,
      encodeJson({ lastStreamId: 0, reason: "upgrade" }),
    );
    await new Promise((resolve) => {
      return setTimeout(resolve, 0);
    });
    await expect(session.openStream("svc:meta")).rejects.toMatchObject({
      code: "going_away",
    });
  });

  it("re-authenticates and updates the ticket expiry", async () => {
    const link = fakeNode();
    const session = await start(link);
    await session.reauth("next");
    expect(session.welcome.ticketExp).toBe(42);
  });

  it("rejects re-authentication at once when the session has closed", async () => {
    const link = fakeNode();
    const session = await start(link);
    link.close("relay closed the pipe");
    await expect(session.reauth("next")).rejects.toMatchObject({
      code: "internal",
      message: "relay closed the pipe",
    });
  });

  it.each([false, true])(
    "fetches over svc:fs (chunked: %s)",
    async (chunked) => {
      const requests: string[] = [];
      const link = fakeNode((node, frame) => {
        if (frame.type === FRAME.OPEN)
          node.reply(FRAME.OPEN_OK, frame.streamId);
        if (frame.type === FRAME.DATA)
          requests.push(decoder.decode(frame.payload));
        if (frame.type === FRAME.END) {
          node.reply(
            FRAME.DATA,
            frame.streamId,
            httpResponse(
              200,
              JSON.stringify({ items: [], truncated: false }),
              chunked,
            ),
          );
          node.reply(FRAME.END, frame.streamId);
        }
      });
      const session = await start(link);
      const response = await nodeTunnelFetch(session, "svc:fs", {
        method: "GET",
        path: "/v1/fs/list?path=%2Ftmp",
        ticket: "ticket",
        reason: "Browse\r\nfolders",
        threadId: "thread-1",
        threadTitle: "检查日志",
      });
      expect(response.status).toBe(200);
      await expect(response.json()).resolves.toStrictEqual({
        items: [],
        truncated: false,
      });
      const head = requests.join("");
      expect(head.startsWith("GET /v1/fs/list?path=%2Ftmp HTTP/1.1\r\n")).toBe(
        true,
      );
      expect(head).toContain("Authorization: Bearer ticket\r\n");
      expect(head).toContain("X-Okou-Reason: Browse folders\r\n");
      expect(head).toContain("X-Okou-Thread-Id: thread-1\r\n");
      expect(head).toContain("X-Okou-Thread-Title: 检查日志\r\n");
    },
  );

  it("labels OPEN with the stream's reason and thread for the activity log", async () => {
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) node.reply(FRAME.OPEN_OK, frame.streamId);
    });
    const session = await start(link);
    await session.openStream("tcp://127.0.0.1:3000", {
      reason: "dev server",
      threadId: "thread-1",
      threadTitle: "检查日志",
    });
    await session.openStream("tcp://127.0.0.1:3000");
    const opens = link.sent
      .filter((f) => {
        return f.type === FRAME.OPEN;
      })
      .map((f) => {
        return decodeJson(f.payload);
      });
    expect(opens).toStrictEqual([
      {
        target: "tcp://127.0.0.1:3000",
        reason: "dev server",
        threadId: "thread-1",
        threadTitle: "检查日志",
      },
      { target: "tcp://127.0.0.1:3000" },
    ]);
  });

  it("runs a command over svc:exec and cancels with RST", async () => {
    const execInput = new ExecMessageDecoder();
    const stdinSeen: string[] = [];
    let headSeen = false;
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) node.reply(FRAME.OPEN_OK, frame.streamId);
      if (frame.type !== FRAME.DATA) return;
      if (!headSeen) {
        headSeen = true;
        node.reply(
          FRAME.DATA,
          frame.streamId,
          encoder.encode(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
          ),
        );
        return;
      }
      const text = decoder.decode(frame.payload);
      if (text.startsWith("{")) return;
      for (const message of execInput.push(frame.payload)) {
        if (message.type === EXEC_MESSAGE.STDIN) {
          stdinSeen.push(decoder.decode(message.payload));
          node.reply(
            FRAME.DATA,
            frame.streamId,
            encodeExecMessage(EXEC_MESSAGE.STDOUT, message.payload),
          );
        }
      }
    });
    const session = await start(link);
    const channel = await openNodeExec(session, {
      ticket: "ticket",
      argv: ["cat"],
    });
    await channel.writeStdin(encoder.encode("hello"));
    const reader = channel.stdout.getReader();
    const { value } = await reader.read();
    expect(decoder.decode(value)).toBe("hello");
    expect(stdinSeen).toStrictEqual(["hello"]);

    channel.cancel();
    const rst = await link.waitFor((f) => {
      return f.type === FRAME.RST;
    });
    expect(decodeJson(rst.payload)).toMatchObject({ code: "cancelled" });
  });

  it("reports the exit status from EXIT", async () => {
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) node.reply(FRAME.OPEN_OK, frame.streamId);
      if (
        frame.type === FRAME.DATA &&
        decoder.decode(frame.payload).startsWith("POST")
      ) {
        const head = encoder.encode("HTTP/1.1 101 Switching Protocols\r\n\r\n");
        const out = encodeExecMessage(
          EXEC_MESSAGE.STDERR,
          encoder.encode("warn"),
        );
        const exit = encodeExecMessage(
          EXEC_MESSAGE.EXIT,
          encodeJson({ code: 3, signal: null, timedOut: false }),
        );
        const all = new Uint8Array(
          head.byteLength + out.byteLength + exit.byteLength,
        );
        all.set(head, 0);
        all.set(out, head.byteLength);
        all.set(exit, head.byteLength + out.byteLength);
        node.reply(FRAME.DATA, frame.streamId, all);
      }
    });
    const session = await start(link);
    const channel = await openNodeExec(session, {
      ticket: "ticket",
      script: "exit 3",
    });
    await expect(channel.exit).resolves.toStrictEqual({
      code: 3,
      signal: null,
      timedOut: false,
    });
    const stderr = await new Response(channel.stderr).text();
    expect(stderr).toBe("warn");
  });

  it("reports a script's start, truncation, and output totals", async () => {
    const bodies: unknown[] = [];
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) node.reply(FRAME.OPEN_OK, frame.streamId);
      if (frame.type !== FRAME.DATA) return;
      const text = decoder.decode(frame.payload);
      if (text.startsWith("{")) bodies.push(JSON.parse(text));
      if (!text.startsWith("POST")) return;
      const messages = [
        encoder.encode("HTTP/1.1 101 Switching Protocols\r\n\r\n"),
        encodeExecMessage(
          EXEC_MESSAGE.STARTED,
          encodeJson({ pid: 4242, stdoutPath: "/t/out", stderrPath: "/t/err" }),
        ),
        encodeExecMessage(EXEC_MESSAGE.STDOUT, encoder.encode("abc")),
        encodeExecMessage(
          EXEC_MESSAGE.TRUNCATED,
          encodeJson({ stream: "stdout", bytesSent: 3, path: "/t/out" }),
        ),
        encodeExecMessage(
          EXEC_MESSAGE.EXIT,
          encodeJson({
            code: 0,
            signal: null,
            timedOut: false,
            stdoutBytes: 10,
            stderrBytes: 0,
          }),
        ),
      ];
      node.reply(FRAME.DATA, frame.streamId, concatBytes(messages));
    });
    const session = await start(link);
    const events: unknown[] = [];
    const channel = await openNodeExec(session, {
      ticket: "ticket",
      script: "yes | head -c 10",
      maxTransferBytes: 3,
      onStarted: (started) => {
        events.push(started);
      },
      onTruncated: (truncated) => {
        events.push(truncated);
      },
    });
    await expect(channel.exit).resolves.toStrictEqual({
      code: 0,
      signal: null,
      timedOut: false,
      stdoutBytes: 10,
      stderrBytes: 0,
    });
    expect(await new Response(channel.stdout).text()).toBe("abc");
    expect(events).toStrictEqual([
      { pid: 4242, stdoutPath: "/t/out", stderrPath: "/t/err" },
      { stream: "stdout", bytesSent: 3, path: "/t/out" },
    ]);
    expect(bodies).toStrictEqual([
      { script: "yes | head -c 10", maxTransferBytes: 3 },
    ]);
  });

  it("surfaces a non-101 exec response as a coded error", async () => {
    const link = fakeNode((node, frame) => {
      if (frame.type === FRAME.OPEN) node.reply(FRAME.OPEN_OK, frame.streamId);
      if (
        frame.type === FRAME.DATA &&
        decoder.decode(frame.payload).startsWith("POST")
      ) {
        node.reply(
          FRAME.DATA,
          frame.streamId,
          httpResponse(
            403,
            JSON.stringify({
              error: { code: "policy_denied", message: "No exec scope" },
            }),
          ),
        );
        node.reply(FRAME.END, frame.streamId);
      }
    });
    const session = await start(link);
    await expect(
      openNodeExec(session, { ticket: "ticket", argv: ["true"] }),
    ).rejects.toMatchObject({ code: "policy_denied" });
  });

  it("settles a pending open, request and command when the caller aborts", async () => {
    // The node answers no OPEN, so each call is still opening its stream.
    const link = fakeNode();
    const session = await start(link);
    const controller = new AbortController();
    const pending = [
      session.openStream("tcp://127.0.0.1:5432", { signal: controller.signal }),
      nodeTunnelFetch(session, "svc:fs", {
        method: "GET",
        path: "/v1/fs/list?path=%2Ftmp",
        ticket: "ticket",
        signal: controller.signal,
      }),
      openNodeExec(session, {
        ticket: "ticket",
        argv: ["true"],
        signal: controller.signal,
      }),
    ];
    await link.waitFor((f) => {
      return f.type === FRAME.OPEN && f.streamId === 5;
    });

    controller.abort(new Error("user aborted"));

    const outcomes = await Promise.allSettled(pending);
    expect(
      outcomes.map((outcome) => {
        return outcome.status;
      }),
    ).toStrictEqual(["rejected", "rejected", "rejected"]);
    // The node is told that each abandoned stream is gone.
    const resets = link.sent.filter((f) => {
      return f.type === FRAME.RST;
    });
    expect(
      resets.map((f) => {
        return f.streamId;
      }),
    ).toStrictEqual([1, 3, 5]);
    for (const reset of resets) {
      expect(decodeJson(reset.payload)).toMatchObject({ code: "cancelled" });
    }
  });

  it("fails a pending read, command, write and open when the link closes", async () => {
    let commandStarted = false;
    const link = fakeNode((node, frame) => {
      // Streams 1, 3 and 5 open; the OPEN of stream 7 is never answered.
      if (frame.type === FRAME.OPEN && frame.streamId < 7) {
        node.reply(FRAME.OPEN_OK, frame.streamId);
      }
      // The command on stream 3 starts and then says nothing more.
      if (
        frame.type === FRAME.DATA &&
        frame.streamId === 3 &&
        !commandStarted
      ) {
        commandStarted = true;
        node.reply(
          FRAME.DATA,
          frame.streamId,
          encoder.encode(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
          ),
        );
      }
    });
    const session = await start(link);
    const idle = await session.openStream("tcp://127.0.0.1:5432");
    const read = idle.readable.getReader().read();
    const command = await openNodeExec(session, {
      ticket: "ticket",
      argv: ["sleep", "60"],
    });
    const busy = await session.openStream("tcp://127.0.0.1:5432");
    // More than the node's window allows, so the write parks on credit.
    const write = busy.writable
      .getWriter()
      .write(new Uint8Array(STREAM_WINDOW_BYTES + 1));
    const opening = session.openStream("svc:fs");
    await link.waitFor(() => {
      const sentBytes = link.sent
        .filter((f) => {
          return f.type === FRAME.DATA;
        })
        .reduce((sum, f) => {
          return sum + f.payload.byteLength;
        }, 0);
      return sentBytes === STREAM_WINDOW_BYTES;
    });

    link.close("relay connection lost");

    const outcomes = await Promise.allSettled([
      read,
      command.exit,
      write,
      opening,
    ]);
    expect(
      outcomes.map((outcome) => {
        return outcome.status;
      }),
    ).toStrictEqual(["rejected", "rejected", "rejected", "rejected"]);
    await expect(opening).rejects.toThrow("relay connection lost");
  });
});
