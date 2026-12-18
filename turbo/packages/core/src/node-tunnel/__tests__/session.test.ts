import { createControlPool } from "../control-pool";
import { describe, expect, it } from "vitest";
import { openRelayTunnel } from "../index";
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  encodeExecMessage,
} from "../exec-codec";
import { openNodeExec } from "../exec";
import { yamux } from "@libp2p/yamux";
import {
  TestNode,
  TestTransport,
  encodeJson,
  type NodeHandlers,
} from "./test-node";
import { nodeTunnelFetch } from "../http";
import { yamuxSessionLink, type TunnelLink } from "../links";
import { NodeTunnelError, startTunnelSession } from "../session";

const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const encoder = new TextEncoder();
const decoder = new TextDecoder();

const WELCOME = {
  type: "welcome",
  version: 2,
  nodeId: NODE_ID,
  kind: "desktop",
  nodeVersion: "1.8.0",
  services: ["svc:meta", "svc:fs", "svc:exec"],
  limits: {
    maxStreams: 128,
  },
  sessionId: "session-1",
  ticketExp: 1_767_225_300,
};

function fakeNode(open?: NodeHandlers["open"], welcome: unknown = WELCOME) {
  const transport = new TestTransport("outbound", (bytes) => {
    queueMicrotask(() => {
      return node.onData(bytes);
    });
  });
  const node = new TestNode(
    (bytes) => {
      queueMicrotask(() => {
        return transport.onData(bytes);
      });
    },
    {
      control: (message) => {
        return message.type === "hello"
          ? welcome
          : { type: "reauthOk", ticketExp: 42 };
      },
      open,
    },
  );
  const mux = yamux({ enableKeepAlive: false })().createStreamMuxer(transport);
  let settle!: (reason: string) => void;
  const closed = new Promise<string>((resolve) => {
    settle = resolve;
  });
  return {
    node,
    mux,
    closed,
    close(reason: string) {
      settle(reason);
      mux.abort(new Error(reason));
      transport.onTransportClosed();
    },
  };
}

function start(link: TunnelLink) {
  return startTunnelSession(yamuxSessionLink(link), {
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

describe("Control session ownership", () => {
  it("coalesces simultaneous opens and keeps sibling streams alive when one view closes", async () => {
    const pool = createControlPool(() => {
      return 0;
    });
    let dials = 0;
    const open = async () => {
      dials++;
      const session = await start(
        fakeNode((stream) => {
          return stream.accept();
        }),
      );
      return { session, direct: false, ticket: "ticket", ticketExp: 1000 };
    };
    const terminal = new AbortController();
    const desktop = new AbortController();
    const resources = new AbortController();
    const requests = [terminal, desktop, resources].map((owner) => {
      return pool.acquire(NODE_ID, owner.signal, open);
    });
    terminal.abort();
    await expect(requests[0]).rejects.toMatchObject({ name: "AbortError" });
    const screen = await requests[1];
    const stats = await requests[2];
    if (!screen || !stats) throw new Error("Missing shared session");
    expect(dials).toBe(1);
    expect(screen.session).toBe(stats.session);
    const stream = await screen.session.openStream("svc:fs", {
      signal: desktop.signal,
    });
    desktop.abort();
    screen.release();
    await expect(stream.readable.getReader().read()).rejects.toThrow();
    const sibling = await stats.session.openStream("svc:meta");
    sibling.reset("cancelled", "Done");
    stats.release();
    await stats.session.closed;
    const next = await pool.acquire(NODE_ID, resources.signal, open);
    expect(dials).toBe(2);
    next.release();
  });
  it("evicts failed negotiations and coalesces reauthorization without redialing", async () => {
    let time = 0;
    const pool = createControlPool(() => {
      return time;
    });
    const { signal } = new AbortController();
    await expect(
      pool.acquire(NODE_ID, signal, () => {
        return Promise.reject(new Error("denied"));
      }),
    ).rejects.toThrow("denied");
    const session = await start(fakeNode());
    let refreshes = 0;
    const first = await pool.acquire(NODE_ID, signal, async (_, active) => {
      if (active) {
        refreshes++;
        await active.session.reauth("second");
        return { ...active, ticket: "second", ticketExp: 500 };
      }
      return { session, direct: true, ticket: "first", ticketExp: 100 };
    });
    time = 75000;
    const [, sibling] = await Promise.all([
      first.ensureFresh(),
      pool.acquire(NODE_ID, signal, async () => {
        throw new Error("Duplicate refresh");
      }),
    ]);
    expect(refreshes).toBe(1);
    first.release();
    expect(sibling.ticket).toBe("second");
    sibling.release();
    await session.closed;
  });
});

describe("remote tunnel routing", () => {
  const grant = {
    pipeId: "new-pipe",
    sub: "org:user",
    port: 1,
    clientSig: "signature",
    exp: WELCOME.ticketExp,
    relayUrl: "wss://relay.example.com",
    rtcSocket: "wss://relay.example.com/signal",
  };

  function connection(pipe: TunnelLink, signal = new AbortController().signal) {
    return {
      grant,
      signal,
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: { kind: "web", version: "test" } as const,
      dial: () => {
        return start(pipe);
      },
    };
  }

  it("uses direct for the first stream and never replays work after a disconnect", async () => {
    const stages: string[] = [];
    const pipe = fakeNode();
    const channel = Object.assign(new MessageChannel().port1, {
      binaryType: "arraybuffer",
      readyState: "open",
      bufferedAmount: 0,
    });
    const direct = new TestNode(
      (bytes) => {
        queueMicrotask(() => {
          channel.dispatchEvent(
            new MessageEvent("message", { data: bytes.buffer }),
          );
        });
      },
      {
        control: () => {
          return WELCOME;
        },
        open: (stream) => {
          return stream.accept();
        },
      },
    );
    const session = await openRelayTunnel({
      ...connection(pipe),
      onStage(stage) {
        stages.push(stage);
      },
      answerNode() {
        const peer = new EventTarget();
        return {
          channel,
          peer: Object.assign(peer, {
            connectionState: "connected",
            iceConnectionState: "connected",
            close: () => {
              return channel.close();
            },
          }),
          async start() {
            peer.dispatchEvent(new Event("iceconnectionstatechange"));
            channel.dispatchEvent(new Event("open"));
          },
          send(bytes) {
            queueMicrotask(() => {
              direct.onData(bytes);
            });
          },
        };
      },
    });
    expect(stages).toStrictEqual(["grant", "trickle", "ice", "channel"]);
    await session.openStream("svc:exec");
    channel.dispatchEvent(new Event("close"));
    await session.closed;
    await expect(session.openStream("svc:exec")).rejects.toThrow();
    expect(direct.opens).toHaveLength(1);
    expect(pipe.node.controls).toHaveLength(0);
  });

  it("opens Pipe when the grant offers only relay", async () => {
    const pipe = fakeNode((stream) => {
      return stream.accept();
    });
    const stages: string[] = [];
    const session = await openRelayTunnel({
      ...connection(pipe),
      grant: { ...grant, rtcSocket: undefined },
      onStage(stage) {
        stages.push(stage);
      },
    });
    await session.openStream("svc:meta");
    expect(stages).toStrictEqual(["grant", "relay"]);
    expect(pipe.node.opens).toHaveLength(1);
    session.close();
  });

  it("uses Pipe and renews its ticket after direct setup fails", async () => {
    const pipe = fakeNode((stream) => {
      return stream.accept();
    });
    const session = await openRelayTunnel({
      ...connection(pipe),
      answerNode() {
        throw new Error("WebRTC unavailable");
      },
    });
    await session.reauth("renewed");
    expect(session.welcome.ticketExp).toBe(42);
    await session.openStream("svc:meta");
    expect(pipe.node.opens).toHaveLength(1);
    session.close();
  });

  it("does not start a Pipe after the caller cancels negotiation", async () => {
    const controller = new AbortController();
    const pipe = fakeNode();
    const opening = openRelayTunnel({
      ...connection(pipe, controller.signal),
      answerNode() {
        controller.abort(new Error("cancelled"));
        throw new Error("WebRTC unavailable");
      },
    });
    await expect(opening).rejects.toThrow("cancelled");
    expect(pipe.node.controls).toHaveLength(0);
  });
});

describe("node tunnel session", () => {
  it("completes the handshake and exposes the welcome", async () => {
    const link = fakeNode();
    const session = await start(link);
    expect(session.welcome.nodeId).toBe(NODE_ID);
    const hello = link.node.controls[0];
    expect(hello).toMatchObject({
      type: "hello",
      versions: [2, 2],
      ticket: "ticket",
      client: { kind: "cli", version: "test" },
    });
  });

  it("measures a round trip to the paired node without opening a service", async () => {
    const link = fakeNode();
    const session = await start(link);
    await expect(session.ping()).resolves.toBeGreaterThanOrEqual(0);
    expect(link.node.opens).toHaveLength(0);
    session.close();
  });

  it("settles a pending latency probe when the session closes", async () => {
    const session = await start(fakeNode());
    const probe = session.ping();
    session.close();
    await expect(probe).rejects.toThrow();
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

  it("preserves a structured open refusal", async () => {
    const session = await start(
      fakeNode((stream) => {
        return stream.sendHeader({
          type: "error",
          code: "refused",
          message: "Unknown target",
        });
      }),
    );
    await expect(session.openStream("bad")).rejects.toMatchObject({
      code: "refused",
    });
  });

  it("refuses new streams after GOAWAY", async () => {
    const link = fakeNode();
    const session = await start(link);
    await link.node.control?.sendHeader({ type: "goaway", reason: "upgrade" });
    await session.reauth("next");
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
    session.close("relay closed the pipe");
    await expect(session.reauth("next")).rejects.toMatchObject({
      code: "internal",
      message: "relay closed the pipe",
    });
  });

  it.each([false, true])(
    "fetches over svc:fs (chunked: %s)",
    async (chunked) => {
      const requests: string[] = [];
      const link = fakeNode(async (stream) => {
        await stream.accept();
        for await (const bytes of stream.body().readable)
          requests.push(decoder.decode(bytes));
        stream.send(
          httpResponse(
            200,
            JSON.stringify({ items: [], truncated: false }),
            chunked,
          ),
        );
        stream.end();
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
    const link = fakeNode((stream) => {
      return stream.accept();
    });
    const session = await start(link);
    await session.openStream("tcp://127.0.0.1:3000", {
      reason: "dev server",
      threadId: "thread-1",
      threadTitle: "检查日志",
    });
    await session.openStream("tcp://127.0.0.1:3000");
    const opens = link.node.opens;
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
    const link = fakeNode(async (stream) => {
      await stream.accept();
      let started = false;
      for await (const chunk of stream.body().readable) {
        if (!started) {
          started = true;
          stream.send(
            encoder.encode(
              "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
            ),
          );
          continue;
        }
        if (decoder.decode(chunk).startsWith("{")) continue;
        for (const message of execInput.push(chunk)) {
          if (message.type === EXEC_MESSAGE.STDIN) {
            stdinSeen.push(decoder.decode(message.payload));
            stream.send(
              encodeExecMessage(EXEC_MESSAGE.STDOUT, message.payload),
            );
          }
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
    await expect
      .poll(() => {
        return link.node.resets;
      })
      .toHaveLength(1);
  });

  it("reports the exit status from EXIT", async () => {
    const link = fakeNode(async (stream) => {
      await stream.accept();
      await stream.body().readable.getReader().read();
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
      stream.send(all);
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
    const link = fakeNode(async (stream) => {
      await stream.accept();
      let text = "";
      const reader = stream.body().readable.getReader();
      for (;;) {
        const { value: chunk, done } = await reader.read();
        if (done) throw new Error("Missing request");

        text += decoder.decode(chunk);
        const body = text.split("\r\n\r\n")[1];
        if (!body) continue;
        bodies.push(JSON.parse(body));
        break;
      }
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
      stream.send(concatBytes(messages));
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
    const link = fakeNode(async (stream) => {
      await stream.accept();
      await stream.body().readable.getReader().read();
      stream.send(
        httpResponse(
          403,
          JSON.stringify({
            error: { code: "policy_denied", message: "No exec scope" },
          }),
        ),
      );
      stream.end();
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
    await expect
      .poll(() => {
        return link.node.opens;
      })
      .toHaveLength(3);
    controller.abort(new Error("user aborted"));
    const results = await Promise.allSettled(pending);
    expect(
      results.map((result) => {
        return result.status;
      }),
    ).toStrictEqual(["rejected", "rejected", "rejected"]);
    await expect
      .poll(() => {
        return link.node.resets;
      })
      .toHaveLength(3);
  });

  it("settles exit when cancelled while stdout is full and unread", async () => {
    const link = fakeNode(async (stream) => {
      await stream.accept();
      await stream.body().readable.getReader().read();
      stream.send(encoder.encode("HTTP/1.1 101 Switching Protocols\r\n\r\n"));
      const frame = encodeExecMessage(
        EXEC_MESSAGE.STDOUT,
        new Uint8Array(65536),
      );
      for (let i = 0; i < 18; i++) stream.send(frame);
    });
    const session = await start(link);
    const channel = await openNodeExec(session, {
      ticket: "ticket",
      argv: ["cat"],
    });
    // Consume one frame, then leave the remaining output backpressured.
    const output = channel.stdout.getReader();
    expect((await output.read()).value?.length).toBe(65536);
    await session.reauth("next");
    channel.cancel();
    await expect(channel.exit).rejects.toMatchObject({ code: "cancelled" });
    await expect(output.read()).rejects.toMatchObject({ code: "cancelled" });
    session.close();
  });

  it("fails pending reads, commands, writes and opens on disconnect", async () => {
    const link = fakeNode(async (stream, header) => {
      if (header.target === "svc:fs") return;
      await stream.accept();
      if (header.target === "svc:exec") {
        await stream.body().readable.getReader().read();
        stream.send(
          encoder.encode(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
          ),
        );
      } else stream.stream.pause();
    });
    const session = await start(link);
    const idle = await session.openStream("tcp://127.0.0.1:5432");
    const read = idle.readable.getReader().read();
    const command = await openNodeExec(session, {
      ticket: "ticket",
      argv: ["sleep", "60"],
    });
    const busy = await session.openStream("tcp://127.0.0.1:5432");
    const write = busy.writable.getWriter().write(new Uint8Array(1024 * 1024));
    const opening = session.openStream("svc:fs");
    await expect
      .poll(() => {
        return link.node.opens;
      })
      .toHaveLength(4);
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
