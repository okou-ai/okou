import { describe, expect, it, vi } from "vitest";
import { openResourceStream } from "@okouai/core/node-tunnel/resources";
import { NodeTunnelError } from "@okouai/core/node-tunnel/session";
import { createNodeSubscription } from "@okouai/core/node-tunnel/subscription";
import {
  createIrohWasmDialer,
  tryConnectBrowserSession,
  validateBrowserIrohRelayUrl,
  type WasmBiStreamLike,
  type WasmConnectionLike,
} from "../index";

const ENDPOINT_ID = "a".repeat(64);
const CLIENT = { kind: "web", version: "1.0.0" } as const;

function mockNetworkStats() {
  return {
    direct: false,
    rttMs: 24.6,
    homeRelay: "a.example.org",
    pathRelay: "b.example.org",
    free() {},
  };
}

function makeMockBiStream(
  inboundChunks: (Uint8Array | Promise<Uint8Array>)[],
): {
  readonly stream: WasmBiStreamLike;
  readonly written: Uint8Array[];
  readonly finished: { value: boolean };
  readonly resetCodes: number[];
} {
  let readIdx = 0;
  const written: Uint8Array[] = [];
  const finished = { value: false };
  const resetCodes: number[] = [];
  return {
    written,
    finished,
    resetCodes,
    stream: {
      readChunk() {
        const next = inboundChunks[readIdx++];
        return Promise.resolve(next);
      },
      writeBytes(chunk) {
        written.push(new Uint8Array(chunk));
        return Promise.resolve();
      },
      finishWrite() {
        finished.value = true;
        return Promise.resolve();
      },
      reset(code) {
        resetCodes.push(code);
        return Promise.resolve();
      },
    },
  };
}

function frameJson(value: unknown): Uint8Array {
  const payload = new TextEncoder().encode(JSON.stringify(value));
  const out = new Uint8Array(4 + payload.byteLength);
  new DataView(out.buffer).setUint32(0, payload.byteLength, false);
  out.set(payload, 4);
  return out;
}

describe("validateBrowserIrohRelayUrl", () => {
  it("accepts HTTPS relay origins and rejects n0, plaintext HTTP, and userinfo URLs", () => {
    expect(validateBrowserIrohRelayUrl("https://relay.okou.ai/")).toBe(
      "https://relay.okou.ai",
    );
    expect(validateBrowserIrohRelayUrl("https://us-west.relay.okou.ai")).toBe(
      "https://us-west.relay.okou.ai",
    );
    expect(validateBrowserIrohRelayUrl("https://relay.okou.site/")).toBe(
      "https://relay.okou.site",
    );
    expect(
      validateBrowserIrohRelayUrl("https://relay.enterprise.example/"),
    ).toBe("https://relay.enterprise.example");

    for (const bad of [
      "https://use1-1.relay.n0.iroh-canary.iroh.link",
      "https://relay.iroh.link",
      "https://relay.iroh.network",
      "https://relay.n0.computer",
      "https://relay.n0.network",
      "http://relay.okou.ai",
      "http://127.0.0.1:3340",
      "http://[::1]:3340",
      "https://user:pass@relay.okou.ai",
      "https://user@relay.okou.ai",
      "https://relay.okou.ai/custom-path",
      "https://relay.okou.ai/?a=1",
    ]) {
      expect(() => {
        validateBrowserIrohRelayUrl(bad);
      }).toThrow(NodeTunnelError);
    }
  });
});

describe("createIrohWasmDialer", () => {
  const controllerParams = (signal: AbortSignal) => {
    return {
      target: {
        nodeId: "node-1",
        endpointId: ENDPOINT_ID,
        relayUrls: ["https://relay.okou.ai"],
        directAddrs: [],
      },
      ticket: "ticket-1",
      client: CLIENT,
      signal,
    };
  };

  function connection(stream: WasmBiStreamLike): WasmConnectionLike {
    return {
      networkStats: mockNetworkStats,
      remoteEndpointId: () => {
        return ENDPOINT_ID;
      },
      openBiStream: async () => {
        return stream;
      },
      waitClosed: () => {
        return new Promise<string>(() => {});
      },
      close: vi.fn(() => {
        return Promise.resolve();
      }),
    };
  }

  it.each(["during dial", "after dial starts"])(
    "closes a late success once when aborted %s",
    async (timing) => {
      const controller = new AbortController();
      let start!: () => void;
      const started = new Promise<void>((resolve) => {
        start = resolve;
      });
      let succeed!: (value: WasmConnectionLike) => void;
      const pending = new Promise<WasmConnectionLike>((resolve) => {
        succeed = resolve;
      });
      const conn = connection(makeMockBiStream([]).stream);
      const dialer = createIrohWasmDialer({
        loadWasm: () => {
          return Promise.resolve();
        },
        connectFn() {
          start();
          if (timing === "during dial") controller.abort();
          return pending;
        },
      });
      const result = dialer(controllerParams(controller.signal));
      await started;
      controller.abort();
      await expect(result).rejects.toMatchObject({ name: "AbortError" });
      succeed(conn);
      await pending;
      expect(conn.close).toHaveBeenCalledExactlyOnceWith("aborted");
    },
  );

  function connectBrowser(conn: WasmConnectionLike) {
    const { target, ticket, signal } = controllerParams(
      new AbortController().signal,
    );
    return tryConnectBrowserSession({
      connect: {
        target,
        ticket,
        ticketExp: Math.floor(Date.now() / 1000) + 60,
      },
      signal,
      client: CLIENT,
      pureBrowserDialer: createIrohWasmDialer({
        loadWasm: () => {
          return Promise.resolve();
        },
        connectFn: () => {
          return Promise.resolve(conn);
        },
      }),
    });
  }

  it.each([
    ["node_shutdown", "openBiStream"],
    ["publication_withdrawn", "openBiStream"],
    ["peer_closed", "openBiStream"],
    ["node_shutdown", "waitClosed"],
    ["publication_withdrawn", "waitClosed"],
    ["peer_closed", "waitClosed"],
  ])(
    "classifies %s when %s settles first during control open",
    async (cause, first) => {
      const conn = connection(makeMockBiStream([]).stream);
      conn.openBiStream = () => {
        if (first === "openBiStream")
          return Promise.reject(`iroh-wasm open_bi failed: ${cause}`);
        return new Promise<WasmBiStreamLike>(() => {});
      };
      if (first === "waitClosed") {
        conn.waitClosed = async () => {
          return `iroh-wasm connection closed: ${cause}`;
        };
      }
      const result = connectBrowser(conn);
      if (cause === "peer_closed") {
        await expect(result).rejects.toBeInstanceOf(NodeTunnelError);
      } else {
        await expect(result).resolves.toBe(cause);
      }
      expect(conn.close).toHaveBeenCalledTimes(1);
    },
  );

  it.each(
    ["node_shutdown", "publication_withdrawn"].flatMap((cause) => {
      return [
        "connection",
        "read",
        "write",
        "read before write",
        "read during write",
      ].map((via) => {
        return { cause, via };
      });
    }),
  )(
    "releases the control stream on $cause during hello ($via)",
    async ({ cause, via }) => {
      let disconnect!: (reason: string) => void;
      const closed = new Promise<string>((resolve) => {
        disconnect = resolve;
      });
      let failRead!: (reason: string) => void;
      let resetWrite: ((reason: string) => void) | undefined;
      const read = new Promise<Uint8Array>((_, reject) => {
        failRead = reject;
      });
      const failure = `iroh-wasm stream read error: ${cause}`;
      if (via === "read before write") failRead(failure);
      const bi = makeMockBiStream([read]);
      const conn = connection({
        ...bi.stream,
        async writeBytes(chunk) {
          if (bi.resetCodes.length) {
            return Promise.reject(
              "iroh-wasm stream write error: closed_stream",
            );
          }
          await bi.stream.writeBytes(chunk);
          if (via === "connection")
            return disconnect(`iroh-wasm connection closed: ${cause}`);
          if (via === "write")
            return Promise.reject(`iroh-wasm stream write error: ${cause}`);
          failRead(failure);
          if (via === "read during write") {
            return new Promise<void>((_, reject) => {
              resetWrite = reject;
            });
          }
        },
        async reset(code) {
          failRead("iroh-wasm stream read error: local_reset");
          resetWrite?.("iroh-wasm stream write error: local_reset");
          await bi.stream.reset(code);
        },
      });
      conn.waitClosed = () => {
        return closed;
      };
      await expect(connectBrowser(conn)).resolves.toBe(cause);
      expect(bi.resetCodes).toEqual([0]);
      expect(conn.close).toHaveBeenCalledTimes(1);
    },
  );

  it.each(["reader", "writer", "stopped"])(
    "keeps the hello failure when the %s settles first",
    async (first) => {
      let disconnect!: () => void;
      const disconnected = new Promise<void>((resolve) => {
        disconnect = resolve;
      });
      let failRead!: (reason: string) => void;
      const read = new Promise<Uint8Array>((_, reject) => {
        failRead = reject;
      });
      const bi = makeMockBiStream([read]);
      const conn = connection({
        ...bi.stream,
        writeBytes() {
          if (first === "stopped")
            return Promise.reject(
              "iroh-wasm stream write error: stream_stopped",
            );
          if (first === "reader")
            failRead("iroh-wasm stream read error: node_shutdown");
          disconnect();
          return Promise.reject("iroh-wasm stream write error: node_shutdown");
        },
        async reset(code) {
          failRead("iroh-wasm stream read error: local_reset");
          await bi.stream.reset(code);
        },
      });
      conn.waitClosed = async () => {
        await disconnected;
        return "iroh-wasm connection closed: node_shutdown";
      };
      if (first === "stopped") {
        await expect(connectBrowser(conn)).rejects.toMatchObject({
          code: "internal",
          message: "Control write failed",
        });
      } else {
        await expect(connectBrowser(conn)).resolves.toBe("node_shutdown");
      }
      expect(bi.resetCodes).toEqual([0]);
      expect(conn.close).toHaveBeenCalledTimes(1);
    },
  );

  it("does not hand out a session when FIN follows welcome", async () => {
    const bi = makeMockBiStream([welcome("sandbox")]);
    const conn = connection(bi.stream);
    await expect(connectBrowser(conn)).rejects.toMatchObject({
      code: "internal",
      message: "Control stream closed",
    });
    expect(bi.resetCodes).toEqual([0]);
    expect(conn.close).toHaveBeenCalledTimes(1);
  });

  it("keeps withdrawal when FIN interrupts the welcome prefix", async () => {
    let send!: (bytes: Uint8Array) => void;
    const prefix = new Promise<Uint8Array>((resolve) => {
      send = resolve;
    });
    let finish!: () => void;
    const fin = new Promise<void>((resolve) => {
      finish = resolve;
    });
    const bi = makeMockBiStream([prefix]);
    const conn = connection({
      ...bi.stream,
      async writeBytes(chunk) {
        await bi.stream.writeBytes(chunk);
        send(welcome("sandbox").slice(0, 2));
      },
      async readChunk(maxBytes) {
        const bytes = await bi.stream.readChunk(maxBytes);
        if (!bytes) finish();
        return bytes;
      },
    });
    conn.waitClosed = async () => {
      await fin;
      return "iroh-wasm connection closed: publication_withdrawn";
    };
    await expect(connectBrowser(conn)).resolves.toBe("publication_withdrawn");
    expect(bi.resetCodes).toEqual([0]);
    expect(conn.close).toHaveBeenCalledTimes(1);
  });

  it("keeps a stale refusal when the last read settles just before link closure", async () => {
    const frame = frameJson({
      type: "error",
      code: "publication_stale",
      message: "Stale Thread publication",
    });
    let send!: (chunk: Uint8Array) => void;
    const prefix = new Promise<Uint8Array>((resolve) => {
      send = resolve;
    });
    let disconnect!: (reason: string) => void;
    const closed = new Promise<string>((resolve) => {
      disconnect = resolve;
    });
    const bi = makeMockBiStream([prefix, frame.slice(4)]);
    const conn = connection({
      ...bi.stream,
      async writeBytes(chunk) {
        await bi.stream.writeBytes(chunk);
        // The payload is already available when the reader asks for it.
        send(frame.slice(0, 4));
        disconnect("iroh-wasm connection closed: peer_closed");
      },
    });
    conn.waitClosed = () => {
      return closed;
    };
    await expect(connectBrowser(conn)).resolves.toBe("publication_stale");
    expect(bi.resetCodes).toEqual([0]);
    expect(conn.close).toHaveBeenCalledTimes(1);
  });

  it.each([
    {
      reply: "welcome",
      frame: welcome("sandbox"),
      outcome: "publication_withdrawn",
    },
    { reply: "welcome", frame: welcome("sandbox"), outcome: "node_shutdown" },
    {
      reply: "partial welcome",
      frame: welcome("sandbox").slice(0, 8),
      outcome: "node_shutdown",
    },
    {
      reply: "refusal",
      frame: frameJson({
        type: "error",
        code: "policy_denied",
        message: "No matching publication",
      }),
      outcome: "policy_denied",
    },
    {
      reply: "stale publication",
      frame: frameJson({
        type: "error",
        code: "publication_stale",
        message: "Stale Thread publication",
      }),
      outcome: "publication_stale",
    },
    {
      reply: "invalid JSON",
      frame: Uint8Array.of(0, 0, 0, 1, 123),
      outcome: "internal",
    },
  ])(
    "reports $outcome when disconnected after a split $reply before handoff",
    async ({ frame, reply, outcome }) => {
      let send!: (chunk: Uint8Array) => void;
      const prefix = new Promise<Uint8Array>((resolve) => {
        send = resolve;
      });
      let disconnect!: (reason: string) => void;
      const closed = new Promise<string>((resolve) => {
        disconnect = resolve;
      });
      const bi = makeMockBiStream([prefix, frame.slice(4)]);
      const conn = connection({
        ...bi.stream,
        async writeBytes(chunk) {
          await bi.stream.writeBytes(chunk);
          send(frame.slice(0, 4));
        },
        async readChunk(maxBytes) {
          const bytes = await bi.stream.readChunk(maxBytes);
          if (bytes) return bytes;
          if (reply === "welcome") {
            return Promise.reject(`iroh-wasm stream read error: ${outcome}`);
          }
          if (reply === "stale publication") {
            // reject_session finishes the reply before closing the link.
            disconnect("iroh-wasm connection closed: peer_closed");
            return undefined;
          }
          // Let the link close while the decoder consumes the buffered reply.
          disconnect("iroh-wasm connection closed: node_shutdown");
          return new Promise<Uint8Array>(() => {});
        },
      });
      conn.waitClosed = () => {
        return closed;
      };
      const connected = connectBrowser(conn);
      if (reply === "refusal" || reply === "invalid JSON") {
        await expect(connected).rejects.toMatchObject({ code: outcome });
      } else {
        await expect(connected).resolves.toBe(outcome);
      }
      expect(bi.resetCodes).toEqual([0]);
      expect(conn.close).toHaveBeenCalledTimes(1);
    },
  );

  it.each([
    { code: "timeout", message: "timed out" },
    {
      code: "refused",
      message:
        "iroh-wasm QUIC connect failed: aborted by peer: the server refused to accept a new connection",
    },
    { code: "unauthorized", message: "Ticket is invalid or expired" },
    { code: "policy_denied", message: "No matching publication" },
    { code: "node_shutdown", message: "Node shut down during hello" },
    {
      code: "publication_withdrawn",
      message: "iroh-wasm connection closed: publication_withdrawn",
    },
  ])(
    "propagates a $code handshake failure after a successful dial",
    async (error) => {
      const { stream } = makeMockBiStream([
        frameJson({ type: "error", ...error }),
      ]);
      await expect(connectBrowser(connection(stream))).rejects.toMatchObject(
        error,
      );
    },
  );

  it("keeps reading after local FIN and releases a reset stream once", async () => {
    let send!: (chunk: Uint8Array) => void;
    const reply = new Promise<Uint8Array>((resolve) => {
      send = resolve;
    });
    const bi = makeMockBiStream([reply]);
    const conn = connection(bi.stream);
    const dialer = createIrohWasmDialer({
      loadWasm: () => {
        return Promise.resolve();
      },
      connectFn: () => {
        return Promise.resolve(conn);
      },
    });
    const { link } = await dialer(
      controllerParams(new AbortController().signal),
    );
    const channel = await link.open();
    const body = channel.body();
    await body.writable.close();
    expect(link.streamCount).toBe(1);
    send(new Uint8Array([42]));
    const reader = body.readable.getReader();
    expect((await reader.read()).value).toEqual(new Uint8Array([42]));
    expect((await reader.read()).done).toBe(true);
    expect(link.streamCount).toBe(0);

    const second = await link.open();
    expect(link.streamCount).toBe(1);
    second.abort(new Error("cancelled"));
    second.abort(new Error("cancelled"));
    expect(bi.resetCodes).toEqual([0]);
    expect(link.streamCount).toBe(0);
  });

  function welcome(kind: "desktop" | "sandbox") {
    return frameJson({
      type: "welcome",
      version: 3,
      nodeId: "node-1",
      endpointId: ENDPOINT_ID,
      kind,
      nodeVersion: "test",
      sessionId: "session",
      ticketExp: 1_900_000_000,
      services: [kind === "desktop" ? "svc:control" : "svc:agent:context"],
      limits: { maxStreams: 8 },
    });
  }

  it("keeps a timeout when the control reader fails before the first OPEN", async () => {
    let failRead!: (reason: string) => void;
    const read = new Promise<Uint8Array>((_, reject) => {
      failRead = reject;
    });
    const service = "svc:agent:context";
    const control = makeMockBiStream([welcome("sandbox"), read]);
    const conn = connection(control.stream);
    let close!: (reason: string) => void;
    const closed = new Promise<string>((resolve) => {
      close = resolve;
    });
    conn.waitClosed = () => {
      return closed;
    };
    conn.close = (reason) => {
      close(reason);
      return Promise.resolve();
    };
    const session = await connectBrowser(conn);
    if (typeof session === "string") throw new Error(session);
    failRead("iroh-wasm stream read error: timeout");
    await session.closed;
    const { signal } = new AbortController();
    const subscription = createNodeSubscription(service, signal);
    await expect(
      subscription.open(session.openStream(service, { signal })),
    ).rejects.toMatchObject({
      name: "NodeSubscriptionError",
      diagnostics: { phase: "opening", opening_cause: "timeout" },
    });
    expect(control.resetCodes).toEqual([0]);
  });

  it.each(["pending", "partial", "refused"])(
    "reports a resource GET failure with a %s OPEN reply",
    async (state) => {
      const control = makeMockBiStream([
        welcome("desktop"),
        new Promise<Uint8Array>(() => {}),
      ]);
      const conn = connection(control.stream);
      const session = await connectBrowser(conn);
      if (typeof session === "string") throw new Error(session);
      let receive!: (bytes: Uint8Array) => void;
      let cancelRead!: (reason: string) => void;
      const reply = new Promise<Uint8Array>((resolve, reject) => {
        receive = resolve;
        cancelRead = reject;
      });
      const request = makeMockBiStream([reply]);
      conn.openBiStream = async () => {
        return {
          ...request.stream,
          writeBytes(chunk) {
            if (!request.written.length)
              return request.stream.writeBytes(chunk);
            if (state === "partial") {
              receive(frameJson({ type: "opened" }).subarray(0, 4));
            } else if (state === "refused") {
              receive(frameJson({ type: "error", code: "policy_denied" }));
            }
            return Promise.reject(
              "iroh-wasm stream write error: stream_stopped",
            );
          },
          reset(code) {
            cancelRead("iroh-wasm stream read error: local_reset");
            return request.stream.reset(code);
          },
        };
      };
      const result = openResourceStream(session, new AbortController().signal);
      if (state === "refused") {
        await expect(result).rejects.toMatchObject({ code: "policy_denied" });
      } else {
        await expect(result).rejects.toMatchObject({
          name: "NodeSubscriptionError",
          diagnostics: { phase: "opening", opening_cause: "stream_stopped" },
        });
      }
      expect(request.resetCodes).toEqual([0]);
      session.close();
    },
  );

  it("releases a failed OPEN write without waiting for connection close", async () => {
    const { signal } = new AbortController();
    const bi = makeMockBiStream([new Promise<Uint8Array>(() => {})]);
    const dial = createIrohWasmDialer({
      loadWasm: async () => {},
      connectFn: async () => {
        return connection({
          ...bi.stream,
          writeBytes() {
            return Promise.reject(
              "iroh-wasm stream write error: node_shutdown",
            );
          },
        });
      },
    });
    const { link } = await dial(controllerParams(signal));
    const channel = await link.open();
    const target = "svc:agent:context";
    const subscription = createNodeSubscription(target, signal);
    await expect(
      subscription.open(channel.sendHeader({ type: "open", target })),
    ).rejects.toMatchObject({
      name: "AbortError",
      diagnostics: { phase: "opening", opening_cause: "node_shutdown" },
    });
    expect(link.streamCount).toBe(0);
    expect(bi.resetCodes).toEqual([0]);
  });

  it.each([
    ["publication_withdrawn", "AbortError"],
    ["timeout", "NodeSubscriptionError"],
  ])(
    "keeps %s when reading ahead after OPEN resets the request writer",
    async (reason, name) => {
      const { signal } = new AbortController();
      const bi = makeMockBiStream([frameJson({ type: "opened" })]);
      const dial = createIrohWasmDialer({
        loadWasm: async () => {},
        connectFn: async () => {
          return connection({
            ...bi.stream,
            async readChunk(size) {
              const frame = await bi.stream.readChunk(size);
              if (frame) return frame;
              return Promise.reject(`iroh-wasm stream read error: ${reason}`);
            },
            writeBytes(chunk) {
              if (bi.resetCodes.length) {
                return Promise.reject(
                  "iroh-wasm stream write error: closed_stream",
                );
              }
              return bi.stream.writeBytes(chunk);
            },
          });
        },
      });
      const { link } = await dial(controllerParams(signal));
      const channel = await link.open();
      const target = "svc:agent:context";
      await channel.sendHeader({ type: "open", target });
      await channel.readHeader();
      const writer = channel.body().writable.getWriter();
      const subscription = createNodeSubscription(target, signal);
      const result = subscription.open(writer.write(Uint8Array.of(1)));
      await expect(result).rejects.toMatchObject({
        name,
        diagnostics: { phase: "opening", opening_cause: reason },
      });
      writer.releaseLock();
      expect(link.streamCount).toBe(0);
      expect(bi.resetCodes).toEqual([0]);
    },
  );

  it.each([
    ["publication_withdrawn", "publication_withdrawn", "AbortError"],
    ["node_shutdown", "node_shutdown", "AbortError"],
    ["timeout", "timeout", "AbortError"],
    ["stream_reset", "stream_reset", "NodeSubscriptionError"],
    [
      "publication_withdrawn: private detail",
      "unknown",
      "NodeSubscriptionError",
    ],
  ])(
    "classifies a live diagnostics read rejected with %s",
    async (reason, expected, name) => {
      const { signal } = new AbortController();
      let interrupt!: (cause: string) => void;
      const pending = new Promise<Uint8Array>((_, reject) => {
        interrupt = reject;
      });
      const frame = Uint8Array.of(42);
      const bi = makeMockBiStream([frame, pending]);
      const dial = createIrohWasmDialer({
        loadWasm: async () => {},
        connectFn: async () => {
          return connection(bi.stream);
        },
      });
      const { link } = await dial(controllerParams(signal));
      const channel = await link.open();
      const subscription = createNodeSubscription("svc:agent:context", signal);
      const chunks = subscription.read(channel.body().readable);
      await expect(chunks.next()).resolves.toEqual({
        done: false,
        value: frame,
      });
      interrupt(`iroh-wasm stream read error: ${reason}`);
      await expect(chunks.next()).rejects.toMatchObject({
        name,
        diagnostics: {
          service: "svc:agent:context",
          phase: "streaming",
          owner_closed: false,
          read_cause: expected,
        },
      });
      expect(link.streamCount).toBe(0);
      expect(bi.resetCodes).toEqual([0]);
    },
  );

  it("fails closed when target has no relay URLs without loading WASM", async () => {
    const loadWasm = vi.fn(() => {
      return Promise.resolve();
    });
    const connectFn = vi.fn();
    const dialer = createIrohWasmDialer({ loadWasm, connectFn });

    await expect(
      dialer({
        target: {
          nodeId: "node-1",
          endpointId: ENDPOINT_ID,
          relayUrls: [],
          directAddrs: [],
        },
        ticket: "ticket-1",
        client: CLIENT,
        signal: new AbortController().signal,
      }),
    ).rejects.toMatchObject({ code: "no_relay_url" });
    expect(loadWasm).not.toHaveBeenCalled();
    expect(connectFn).not.toHaveBeenCalled();
  });

  it("wraps WASM QUIC bidirectional streams as framed StreamChannels and verifies remoteEndpointId", async () => {
    const mockBi = makeMockBiStream([
      frameJson({ type: "welcome", version: 3 }),
      new TextEncoder().encode("hello-quic"),
    ]);
    let resolveClosed!: (reason: string) => void;
    const closedPromise = new Promise<string>((resolve) => {
      resolveClosed = resolve;
    });
    const closeConn = vi.fn(() => {
      resolveClosed("done");
      return Promise.resolve();
    });
    const mockConn: WasmConnectionLike = {
      networkStats: mockNetworkStats,
      remoteEndpointId: () => {
        return ENDPOINT_ID;
      },
      openBiStream: () => {
        return Promise.resolve(mockBi.stream);
      },
      waitClosed: () => {
        return closedPromise;
      },
      close: closeConn,
    };

    const connectFn = vi.fn(() => {
      return Promise.resolve(mockConn);
    });
    const dialer = createIrohWasmDialer({
      loadWasm: () => {
        return Promise.resolve();
      },
      connectFn,
    });

    const result = await dialer({
      target: {
        nodeId: "node-1",
        endpointId: ENDPOINT_ID,
        relayUrls: ["https://relay.okou.ai/"],
        directAddrs: [],
      },
      ticket: "ticket-1",
      client: CLIENT,
      signal: new AbortController().signal,
    });

    expect(connectFn).toHaveBeenCalledWith(
      ENDPOINT_ID,
      ["https://relay.okou.ai"],
      undefined,
    );

    expect(result.link.networkStats?.()).toStrictEqual({
      direct: false,
      rttMs: 24.6,
      homeRelay: "a.example.org",
      pathRelay: "b.example.org",
    });
    const channel = await result.link.open();
    expect(result.link.streamCount).toBe(1);
    await channel.sendHeader({ type: "hello" });
    expect(mockBi.written.length).toBe(1);

    const header = await channel.readHeader();
    expect(header).toStrictEqual({ type: "welcome", version: 3 });

    const body = channel.body();
    const reader = body.readable.getReader();
    const first = await reader.read();
    expect(new TextDecoder().decode(first.value)).toBe("hello-quic");
    const eof = await reader.read();
    expect(eof.done).toBe(true);
    expect(result.link.streamCount).toBe(1);
    const writer = body.writable.getWriter();
    await writer.write(new Uint8Array([42]));
    await writer.close();
    expect(mockBi.finished.value).toBe(true);
    expect(result.link.streamCount).toBe(0);

    result.link.close("bye");
    expect(closeConn).toHaveBeenCalledWith("bye");
    expect(await result.link.closed).toBe("done");
  });

  it("rejects and closes connection when remoteEndpointId does not match target", async () => {
    const closeConn = vi.fn(() => {
      return Promise.resolve();
    });
    const dialer = createIrohWasmDialer({
      loadWasm: () => {
        return Promise.resolve();
      },
      connectFn: () => {
        return Promise.resolve({
          networkStats: mockNetworkStats,
          remoteEndpointId: () => {
            return "b".repeat(64);
          },
          openBiStream: () => {
            return Promise.reject(new Error("unused"));
          },
          waitClosed: () => {
            return Promise.resolve("closed");
          },
          close: closeConn,
        });
      },
    });

    await expect(
      dialer({
        target: {
          nodeId: "node-1",
          endpointId: ENDPOINT_ID,
          relayUrls: ["https://relay.okou.ai"],
          directAddrs: [],
        },
        ticket: "ticket-1",
        client: CLIENT,
        signal: new AbortController().signal,
      }),
    ).rejects.toMatchObject({ code: "endpoint_mismatch" });
    expect(closeConn).toHaveBeenCalledWith("endpoint_mismatch");
  });

  it("dials API-delivered enterprise HTTPS relay URLs without a duplicate client allowlist", async () => {
    const closeConn = vi.fn(() => {
      return Promise.resolve();
    });
    const connectFn = vi.fn(() => {
      return Promise.resolve({
        networkStats: mockNetworkStats,
        remoteEndpointId: () => {
          return ENDPOINT_ID;
        },
        openBiStream: () => {
          return Promise.reject(new Error("unused"));
        },
        waitClosed: () => {
          return Promise.resolve("closed");
        },
        close: closeConn,
      });
    });
    const dialer = createIrohWasmDialer({
      loadWasm: () => {
        return Promise.resolve();
      },
      connectFn,
    });

    const relayToken = "okr1.eyJlbnYiOiJwcmV2aWV3In0.sig";
    const result = await dialer({
      target: {
        nodeId: "node-1",
        endpointId: ENDPOINT_ID,
        relayUrls: ["https://wnam.relay.okou.site/"],
        relayToken,
        directAddrs: [],
      },
      ticket: "ticket-1",
      client: CLIENT,
      signal: new AbortController().signal,
    });

    expect(connectFn).toHaveBeenCalledWith(
      ENDPOINT_ID,
      ["https://wnam.relay.okou.site"],
      relayToken,
    );
    result.link.close("done");
  });
});
