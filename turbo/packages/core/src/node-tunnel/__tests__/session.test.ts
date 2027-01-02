import { createControlPool } from "../control-pool";
import { describe, expect, it, vi } from "vitest";
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  encodeExecMessage,
} from "../exec-codec";
import { openNodeExec } from "../exec";
import { TestNode, encodeJson, type NodeHandlers } from "./test-node";
import { nodeTunnelFetch, type NodeTunnelRequest } from "../http";
import { openResourceStream } from "../resources";
import {
  type NativeTunnelLink,
  NodeTunnelError,
  startTunnelSession,
} from "../session";
import { createNodeSubscription } from "../subscription";
import { ByteStreamChannel } from "../v3/mux";

const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const encoder = new TextEncoder();
const decoder = new TextDecoder();

const WELCOME = {
  type: "welcome",
  version: 3,
  endpointId: "test-node",
  nodeId: NODE_ID,
  kind: "desktop",
  nodeVersion: "1.8.0",
  services: ["svc:control"],
  limits: {
    maxStreams: 128,
  },
  sessionId: "session-1",
  ticketExp: 1_767_225_300,
};

function fakeNode(open?: NodeHandlers["open"], welcome: unknown = WELCOME) {
  return new TestNode({
    control: (message) => {
      return message.type === "hello"
        ? welcome
        : { type: "reauthOk", ticketExp: 42 };
    },
    open,
  });
}

function start(link: NativeTunnelLink, signal = new AbortController().signal) {
  return startTunnelSession(link, {
    expectedEndpointId: "test-node",
    ticket: "ticket",
    client: { kind: "cli", version: "test" },
    expectedNodeId: NODE_ID,
    signal,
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
      return session;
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
  it("cancels a resource read without failing the shared control session", async () => {
    const link = fakeNode(async (stream) => {
      await stream.accept();
      await new Response(stream.body().readable).text();
      stream.send(
        encoder.encode(
          "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: {}\n\n",
        ),
      );
    });
    const session = await start(link);
    const owner = new AbortController();
    const body = await openResourceStream(session, owner.signal);
    if (!body || body instanceof Error) {
      throw new Error("Missing resource stream");
    }
    const chunks = body[Symbol.asyncIterator]();
    await expect(chunks.next()).resolves.toMatchObject({ done: false });
    const pending = chunks.next();
    owner.abort();
    await expect(pending).rejects.toMatchObject({ name: "AbortError" });
    await session.reauth("next");
    expect(session.welcome.ticketExp).toBe(42);
    session.close();
  });
  it("keeps an admitted desktop alive when a sibling cannot renew", async () => {
    let time = 0;
    const pool = createControlPool(() => {
      return time;
    });
    const { signal } = new AbortController();
    const session = await start(
      fakeNode(
        async (peer) => {
          await peer.accept();
          for await (const bytes of peer.body().readable) peer.send(bytes);
        },
        { ...WELCOME, ticketExp: 40 },
      ),
    );
    const desktop = await pool.acquire(NODE_ID, signal, async () => {
      return session;
    });
    const stream = await desktop.session.openStream("svc:screen");
    time = 15_000;
    const unavailable = async () => {
      throw new Error("503");
    };
    await expect(pool.acquire(NODE_ID, signal, unavailable)).rejects.toThrow(
      "503",
    );
    const reader = stream.readable.getReader();
    const frame = encoder.encode("frame");
    await stream.writable.getWriter().write(frame);
    expect((await reader.read()).value).toEqual(frame);
    const resumed = await pool.acquire(NODE_ID, signal, async (_, current) => {
      if (!current) throw new Error("Lost session");
      await current.reauth("next");
      return current;
    });
    expect(resumed.session).toBe(desktop.session);
    resumed.release();
    desktop.release();
    await expect(reader.read()).rejects.toThrow();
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
    const session = await start(
      fakeNode(undefined, { ...WELCOME, ticketExp: 100 }),
    );
    let refreshes = 0;
    const first = await pool.acquire(NODE_ID, signal, async (_, active) => {
      if (active) {
        refreshes++;
        await active.reauth("second");
        return active;
      }
      return session;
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
    expect(sibling.session.welcome.ticketExp).toBe(42);
    sibling.release();
    await session.closed;
  });
  it("tryAcquire returns tunnel errors as results and propagates unexpected failures", async () => {
    const pool = createControlPool(() => {
      return 0;
    });
    const { signal } = new AbortController();
    const tunnelError = new NodeTunnelError("host_offline", "offline");
    await expect(
      pool.tryAcquire(NODE_ID, signal, () => {
        return Promise.reject(tunnelError);
      }),
    ).resolves.toStrictEqual({ kind: "error", error: tunnelError });
    await expect(
      pool.tryAcquire(NODE_ID, signal, () => {
        return Promise.reject(new TypeError("unexpected bug"));
      }),
    ).rejects.toThrow("unexpected bug");
  });
});

describe("node tunnel session", () => {
  it("preserves the restricted Android identity without assuming any services", async () => {
    const session = await start(
      fakeNode(undefined, { ...WELCOME, kind: "android", services: [] }),
    );
    expect(session.welcome).toMatchObject({ kind: "android", services: [] });
    await expect(session.openStream("svc:fs")).rejects.toMatchObject({
      code: "policy_denied",
    });
  });

  it.each(["abort", "failure"])(
    "preserves the first outcome while opening the control stream (%s first)",
    async (first) => {
      const controller = new AbortController();
      const failure = new Error("Control stream unavailable");
      let failOpen!: (error: Error) => void;
      const opening = new Promise<never>((_, reject) => {
        failOpen = reject;
      });
      const node = fakeNode();
      const pending = start(
        {
          closed: node.closed,
          streamCount: 0,
          open() {
            return opening;
          },
          close(reason) {
            node.close(reason);
          },
        },
        controller.signal,
      );
      if (first === "failure") failOpen(failure);
      controller.abort();
      if (first === "abort") failOpen(failure);
      await expect(pending).rejects.toBe(
        first === "failure" ? failure : controller.signal.reason,
      );
      await expect(node.closed).resolves.toBe("aborted");
    },
  );

  it("preserves the caller's cancellation while waiting for welcome", async () => {
    const controller = new AbortController();
    const reason = new DOMException("Deadline exceeded", "TimeoutError");
    const link = new TestNode({
      control() {
        controller.abort(reason);
      },
    });
    await expect(start(link, controller.signal)).rejects.toBe(reason);
    await expect(link.closed).resolves.toBe("aborted");
    expect(link.streamCount).toBe(0);
  });

  it("hands off the session after welcome", async () => {
    const link = fakeNode();
    const controller = new AbortController();
    const session = await start(link, controller.signal);
    controller.abort();
    expect(session.welcome.nodeId).toBe(NODE_ID);
    const hello = link.controls[0];
    expect(hello).toMatchObject({
      type: "hello",
      versions: [3, 3],
      ticket: "ticket",
      client: { kind: "cli", version: "test" },
    });
    await session.reauth("next");
    expect(session.welcome.ticketExp).toBe(42);
    session.close();
  });

  it("requires explicit transfer feature before opening a file transfer stream", async () => {
    const link = fakeNode(undefined, {
      ...WELCOME,
      fsFeatures: ["stat", "future"],
    });
    const session = await start(link);
    expect(session.welcome.fsFeatures).toEqual(["stat"]);
    await expect(
      nodeTunnelFetch(session, "svc:fs", {
        method: "POST",
        path: "/v1/fs/transfer",
      }),
    ).rejects.toMatchObject({ code: "unsupported" });
    expect(link.opens).toHaveLength(0);
    session.close();

    const transferLink = fakeNode(undefined, {
      ...WELCOME,
      fsFeatures: ["transfer", "future"],
    });
    const transferSession = await start(transferLink);
    expect(transferSession.welcome.fsFeatures).toEqual(["transfer"]);
    transferSession.close();
  });

  it("requires explicit file features before opening a stream", async () => {
    for (const flags of [undefined, ["stat", "future", 1]]) {
      const link = fakeNode(undefined, { ...WELCOME, fsFeatures: flags });
      const session = await start(link);
      expect(session.welcome.fsFeatures).toEqual(flags ? ["stat"] : []);
      for (const path of [
        "/v1/fs/write?path=/a&overwrite=false",
        "/v1/fs/write?%6Fverwrite=f%61lse&path=/a",
        "http://okou-node/v1/fs/write?path=/a&overwrite=false",
      ]) {
        await expect(
          nodeTunnelFetch(session, "svc:fs", {
            method: "PUT",
            path,
            body: encoder.encode("private"),
          }),
        ).rejects.toMatchObject({ code: "unsupported" });
      }
      await expect(
        nodeTunnelFetch(session, "svc:fs", {
          method: "GET",
          path: "/v1/fs/entries?path=/",
        }),
      ).rejects.toMatchObject({ code: "unsupported" });
      expect(link.opens).toHaveLength(0);
    }
  });

  it("negotiates extended file changes separately from the basic operations", async () => {
    for (const [route, option, feature] of [
      ["mkdir", "parents", "mkdirParents"],
      ["remove", "recursive", "removeRecursive"],
      ["rename", "overwrite", "renameOverwrite"],
    ] as const) {
      const path = `/v1/fs/${route}?${option}=true`;
      const link = fakeNode(undefined, { ...WELCOME, fsFeatures: [route] });
      const session = await start(link);
      await expect(
        nodeTunnelFetch(session, "svc:fs", { method: "POST", path }),
      ).rejects.toMatchObject({ code: "unsupported" });
      await expect(
        nodeTunnelFetch(session, "svc:fs", {
          method: "POST",
          path: `${path}&${option}=false`,
        }),
      ).rejects.toMatchObject({ code: "bad_request" });
      expect(link.opens).toHaveLength(0);
      const peer = await start(
        fakeNode(
          async (stream) => {
            await stream.accept();
            stream.send(httpResponse(200, "ok"));
            stream.end();
          },
          { ...WELCOME, fsFeatures: [feature] },
        ),
      );
      const response = await nodeTunnelFetch(peer, "svc:fs", {
        method: "POST",
        path,
      });
      await expect(response.text()).resolves.toBe("ok");
    }
  });

  it("never opens a stream for ambiguous or unsupported file operations", async () => {
    const link = fakeNode(undefined, {
      ...WELCOME,
      fsFeatures: ["writeNoOverwrite", "writeConditional", "remove", "rename"],
    });
    const session = await start(link);
    const path = "/v1/fs/write?path=/note";
    const read = "/v1/fs/read?path=/note";
    const create = { "if-NoNe-Match": "*" };
    for (const request of [
      {
        method: "GET",
        path: read + "&expectedVersion=v1",
        headers: { Range: "bytes=4-" },
      },
      { method: "PUT", path: path + "&expected%56ersion=v1" },
    ] as const) {
      await expect(
        nodeTunnelFetch(session, "svc:fs", request),
      ).rejects.toMatchObject({ code: "unsupported" });
    }
    const invalid: NodeTunnelRequest[] = [
      { method: "PUT", path: path + "&%70ath=/other" },
      { method: "POST", path: "/v1/fs/remove?path=/a&path=/b" },
      {
        method: "POST",
        path: "/v1/fs/rename?source=/a&destination=/b&destination=/c",
      },
      { method: "POST", path: "/v1/fs/remove?path=/a&expectedVersion=v1" },
      { method: "PUT", path, headers: { "If-Match": '"v1"' } },
      { method: "GET", path: read, headers: { "If-Range": '"v1"' } },
      { method: "PUT", path, headers: { "If-Unmodified-Since": "*" } },
      { method: "GET", path: read + "&expectedVersion=" },
      { method: "PUT", path: path + "&expectedVersion=v1&expectedVersion=v1" },
      { method: "PUT", path: path + "&overwrite=true", headers: create },
      { method: "PUT", path: path + "&expectedVersion=v1", headers: create },
      { method: "PUT", path: path + "&expectedVersion=v1&overwrite=false" },
    ];
    for (const request of invalid) {
      await expect(
        nodeTunnelFetch(session, "svc:fs", request),
      ).rejects.toMatchObject({ code: "bad_request" });
    }
    expect(link.opens).toHaveLength(0);
    const old = fakeNode(
      async (stream) => {
        await stream.accept();
        stream.send(httpResponse(206, "tail"));
        stream.end();
      },
      { ...WELCOME, fsFeatures: ["fileVersion"] },
    );
    const peer = await start(old);
    await expect(
      nodeTunnelFetch(peer, "svc:fs", { method: "PUT", path, headers: create }),
    ).rejects.toMatchObject({ code: "unsupported" });
    expect(old.opens).toHaveLength(0);
    const response = await nodeTunnelFetch(peer, "svc:fs", {
      method: "GET",
      path: read + "&expectedVersion=v1",
      headers: { Range: "bytes=4-" },
    });
    await expect(response.text()).resolves.toBe("tail");
    expect(old.opens).toHaveLength(1);
  });

  it("keeps ordinary PUT compatible and negotiates each write mode", async () => {
    for (const feature of [
      "writeNoOverwrite",
      "writeConditional",
      "fileVersion",
      "",
    ]) {
      const createOnly = feature === "writeNoOverwrite";
      const path =
        "/v1/fs/write?path=/note" +
        (createOnly
          ? "&overwrite=false"
          : feature === "fileVersion"
            ? "&expectedVersion=v1"
            : "");
      let request = "";
      const link = fakeNode(
        async (stream) => {
          await stream.accept();
          for await (const bytes of stream.body().readable) {
            request += decoder.decode(bytes);
          }
          stream.send(httpResponse(200, "ok"));
          stream.end();
        },
        { ...WELCOME, fsFeatures: feature ? [feature] : [] },
      );
      const session = await start(link);
      const response = await nodeTunnelFetch(session, "svc:fs", {
        method: "PUT",
        path,
        headers: feature === "writeConditional" ? { "If-None-Match": "*" } : {},
        body: encoder.encode("test"),
      });
      await expect(response.text()).resolves.toBe("ok");
      expect(request).toContain(`PUT ${path} HTTP/1.1`);
      if (feature === "writeConditional") {
        expect(request).toContain("If-None-Match: *\r\n");
      }
      expect(request.endsWith("test")).toBe(true);
    }
  });

  it("rejects a node whose ID does not match the expected device", async () => {
    const link = fakeNode(undefined, { ...WELCOME, nodeId: "other" });
    await expect(start(link)).rejects.toMatchObject({ code: "node_mismatch" });
    await expect(link.closed).resolves.toBe("handshake failed");
  });

  it("keeps the peer close when opening the control stream also fails", async () => {
    const peer = fakeNode();
    const close = vi.fn<NativeTunnelLink["close"]>(peer.close.bind(peer));
    const started = start({
      closed: peer.closed,
      close,
      streamCount: 0,
      async open() {
        throw new Error(await peer.closed);
      },
    });
    peer.close("iroh-wasm connection closed: peer_aborted");
    await expect(started).rejects.toStrictEqual(
      new NodeTunnelError(
        "handshake_closed",
        "Peer aborted the tunnel while opening the control stream",
      ),
    );
    expect(close).toHaveBeenCalledExactlyOnceWith("handshake failed", "abort");
  });

  it.each(["owner", "peer"])(
    "releases a late control stream after %s shutdown without sending hello",
    async (source) => {
      const owner = new AbortController();
      const peer = fakeNode();
      const close = vi.fn<NativeTunnelLink["close"]>();
      const started = start(
        {
          closed: peer.closed,
          close,
          streamCount: 0,
          open: peer.open.bind(peer),
        },
        owner.signal,
      );
      if (source === "owner") {
        owner.abort();
        await expect(started).rejects.toBe(owner.signal.reason);
        expect(close).toHaveBeenCalledExactlyOnceWith("aborted", "abort");
      } else {
        peer.close("iroh-wasm connection closed: peer_aborted");
        await expect(started).rejects.toStrictEqual(
          new NodeTunnelError(
            "handshake_closed",
            "Peer aborted the tunnel while opening the control stream",
          ),
        );
        expect(close).toHaveBeenCalledExactlyOnceWith(
          "handshake failed",
          "abort",
        );
      }
      expect(peer.streamCount).toBe(0);
      expect(peer.controls).toHaveLength(0);
    },
  );

  it.each([
    {
      source: "WASM peer abort",
      failure: "iroh-wasm open_bi failed: peer_aborted",
      expected: new NodeTunnelError(
        "handshake_closed",
        "Peer aborted the tunnel while opening the control stream",
      ),
    },
    {
      source: "unexpected adapter error",
      failure: new TypeError("Adapter failed"),
      expected: new TypeError("Adapter failed"),
    },
  ])(
    "reports $source before the control stream opens",
    async ({ failure, expected }) => {
      const link = fakeNode();
      const started = start({
        closed: link.closed,
        close: link.close.bind(link),
        streamCount: 0,
        async open() {
          throw failure;
        },
      });
      await expect(started).rejects.toStrictEqual(expected);
      await expect(link.closed).resolves.toBe("handshake failed");
    },
  );

  it.each([
    [
      "iroh-wasm connection closed: peer_aborted",
      "Peer aborted the tunnel while awaiting welcome",
    ],
    [
      "iroh-wasm connection closed: peer_closed",
      "Tunnel link closed while awaiting welcome",
    ],
    [
      "iroh-wasm connection closed: publication_withdrawn extra",
      "Tunnel link closed while awaiting welcome",
    ],
    [
      `disconnected from ${NODE_ID}`,
      "Tunnel link closed while awaiting welcome",
    ],
  ])("omits transport details from %s", async (reason, message) => {
    const owner = new AbortController();
    let disconnect!: (reason: string) => void;
    const closed = new Promise<string>((resolve) => {
      disconnect = resolve;
    });
    const peer = new TestNode({
      control() {
        disconnect(reason);
      },
      onClose() {
        owner.abort();
      },
    });
    const close = vi.fn<NativeTunnelLink["close"]>(peer.close.bind(peer));
    const link = { closed, close, streamCount: 0, open: peer.open.bind(peer) };
    await expect(start(link, owner.signal)).rejects.toStrictEqual(
      new NodeTunnelError("handshake_closed", message),
    );
    expect(close).toHaveBeenCalledExactlyOnceWith("handshake failed", "abort");
    expect(peer.streamCount).toBe(0);
  });

  it.each([
    { source: "owner" },
    { source: "peer", disconnect: "iroh-wasm connection closed: peer_aborted" },
    {
      source: "refusal",
      disconnect: "iroh-wasm connection closed: node_shutdown",
    },
    {
      source: "node_shutdown",
      disconnect: "iroh-wasm connection closed: node_shutdown",
    },
    {
      source: "publication_withdrawn",
      disconnect: "iroh-wasm connection closed: publication_withdrawn",
    },
  ])(
    "keeps the first result for $source just after the control reply",
    async ({ source, disconnect }) => {
      const owner = new AbortController();
      const reason = new DOMException("Panel closed", "AbortError");
      const peer = fakeNode();
      const close = vi.fn<NativeTunnelLink["close"]>((message) => {
        peer.close(message);
        owner.abort(reason);
      });
      async function* responses() {
        const payload = encodeJson(
          source === "refusal"
            ? {
                type: "error",
                code: "policy_denied",
                message: "No matching publication",
              }
            : { ...WELCOME, kind: "sandbox", services: ["svc:agent:context"] },
        );
        const size = new Uint8Array(4);
        new DataView(size.buffer).setUint32(0, payload.length);
        yield size;
        yield payload;
        // The next read starts once the session has consumed the reply.
        if (disconnect) peer.close(disconnect);
        else owner.abort(reason);
      }
      const started = start(
        {
          closed: peer.closed,
          close,
          streamCount: 0,
          async open() {
            return new ByteStreamChannel({
              readable: responses(),
              writable: new WritableStream(),
              abort() {},
              onClose() {},
            });
          },
        },
        owner.signal,
      );
      if (source === "owner") {
        await expect(started).rejects.toBe(reason);
        expect(close).toHaveBeenCalledExactlyOnceWith("aborted", "abort");
        return;
      }
      if (source === "node_shutdown" || source === "publication_withdrawn") {
        await expect(started).rejects.toMatchObject({ code: source });
      } else {
        await expect(started).rejects.toStrictEqual(
          source === "refusal"
            ? new NodeTunnelError("policy_denied", "No matching publication")
            : new NodeTunnelError(
                "handshake_closed",
                "Peer aborted the tunnel after welcome, before session handoff",
              ),
        );
      }
      expect(close).toHaveBeenCalledExactlyOnceWith(
        "handshake failed",
        "abort",
      );
    },
  );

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
    await expect(session.openStream("svc:fs")).rejects.toMatchObject({
      code: "refused",
    });
  });

  it("distinguishes a lost diagnostics OPEN reply from a node refusal", async () => {
    const service = "svc:agent:context";
    let attempts = 0;
    const link = fakeNode(
      (stream) => {
        attempts++;
        if (attempts === 1) {
          stream.reset();
          return;
        }
        return stream.sendHeader({ type: "error", code: "node_shutdown" });
      },
      { ...WELCOME, kind: "sandbox", services: [service] },
    );
    const session = await start(link);
    const { signal } = new AbortController();
    const subscription = createNodeSubscription(service, signal);
    const open = () => {
      return subscription.open(session.openStream(service, { signal }));
    };
    await expect(open()).rejects.toMatchObject({
      diagnostics: { service, phase: "opening", owner_closed: false },
    });
    await expect(open()).rejects.toMatchObject({ code: "node_shutdown" });
    session.close();
  });

  it.each([
    ["publication_withdrawn", "AbortError"],
    ["node_shutdown", "AbortError"],
    ["peer_closed", "NodeSubscriptionError"],
    ["peer_aborted", "NodeSubscriptionError"],
    ["timeout", "NodeSubscriptionError"],
    ["connection_reset", "NodeSubscriptionError"],
    ["connection_lost", "NodeSubscriptionError"],
  ])("handles %s before the first diagnostics OPEN", async (cause, name) => {
    const service = "svc:agent:context";
    const link = fakeNode(undefined, {
      ...WELCOME,
      kind: "sandbox",
      services: [service],
    });
    const session = await start(link);
    link.close(`iroh-wasm connection closed: ${cause}`);
    await session.closed;
    const { signal } = new AbortController();
    const subscription = createNodeSubscription(service, signal);
    const result = subscription.open(session.openStream(service, { signal }));
    await expect(result).rejects.toMatchObject({
      name,
      diagnostics: {
        phase: "opening",
        opening_cause: cause,
        owner_closed: false,
      },
    });
    expect(link.streamCount).toBe(0);
  });

  it("refuses new streams after GOAWAY", async () => {
    const link = fakeNode();
    const session = await start(link);
    await link.control?.sendHeader({ type: "goaway", reason: "upgrade" });
    await session.reauth("next");
    await expect(session.openStream("svc:meta")).rejects.toMatchObject({
      code: "going_away",
    });
  });
  it.each([undefined, true])(
    "negotiates Chrome group titles with Desktop (%s)",
    async (chromeTabGroupTitle) => {
      const session = await start(
        fakeNode(undefined, { ...WELCOME, chromeTabGroupTitle }),
      );
      expect(session.welcome.chromeTabGroupTitle).toBe(
        chromeTabGroupTitle === true,
      );
      session.close("done");
    },
  );

  it("re-authenticates and updates the ticket expiry", async () => {
    const link = fakeNode();
    const session = await start(link);
    await session.reauth("next");
    expect(session.welcome.ticketExp).toBe(42);
  });

  it("keeps a disconnect before the first target stream distinct from a failed handshake", async () => {
    const link = fakeNode();
    const session = await start(link);
    link.close("iroh-wasm connection closed: peer_aborted");
    await session.closed;
    const opening = session.openStream("svc:meta");
    await expect(opening).rejects.toBeInstanceOf(NodeTunnelError);
    await expect(opening).rejects.toMatchObject({
      name: "NodeTunnelError",
      code: "internal",
      message: "Tunnel link closed after startup",
      closeCause: "peer_aborted",
    });
  });

  it("reports shutdown while waiting for welcome", async () => {
    const link = new TestNode({
      control() {
        link.close("iroh-wasm connection closed: node_shutdown");
      },
    });
    await expect(start(link)).rejects.toMatchObject({
      code: "node_shutdown",
      message: "Node shut down during hello",
    });
    expect(link.streamCount).toBe(0);
  });

  it.each([
    { reason: "connection lost", code: "internal" },
    { reason: "iroh-wasm connection closed: peer_closed", code: "internal" },
    {
      reason: "iroh-wasm connection closed: node_shutdown",
      code: "node_shutdown",
      message: "Node shut down during reauth",
    },
  ])(
    "ends the session and preserves the cause of an interrupted renewal ($reason)",
    async ({ reason, code, message = reason }) => {
      const link = new TestNode({
        control(request) {
          if (request.type === "hello") return WELCOME;
          link.close(reason);
        },
      });
      const session = await start(link);
      await expect(session.reauth("next")).rejects.toMatchObject({
        code,
        message,
      });
      await expect(session.closed).resolves.toBe(reason);
      expect(link.streamCount).toBe(0);
      expect(session.welcome.ticketExp).toBe(WELCOME.ticketExp);
      await expect(session.openStream("svc:meta")).rejects.toMatchObject({
        code,
      });
    },
  );

  it("rejects re-authentication at once when the session has closed", async () => {
    const link = fakeNode();
    const session = await start(link);
    session.close("peer closed the session");
    await expect(session.reauth("next")).rejects.toMatchObject({
      code: "internal",
      message: "peer closed the session",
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
      expect(head).toContain("X-Okou-Reason: Browse folders\r\n");
      expect(head).toContain("X-Okou-Thread-Id: thread-1\r\n");
      expect(head).toContain("X-Okou-Thread-Title: 检查日志\r\n");
    },
  );

  it("opens multiple loopback ports with one Sandbox network grant", async () => {
    const link = fakeNode(
      (stream) => {
        return stream.accept();
      },
      {
        ...WELCOME,
        kind: "sandbox",
        services: ["svc:network"],
      },
    );
    const session = await start(link);
    await session.openStream("tcp://127.0.0.1:3000");
    await session.reauth("renewed");
    await session.openStream("tcp://127.0.0.1:8080");
    await expect(session.openStream("svc:agent")).rejects.toMatchObject({
      code: "policy_denied",
    });
    expect(link.opens).toEqual([
      { target: "svc:network", operation: "tcp", address: "127.0.0.1:3000" },
      { target: "svc:network", operation: "tcp", address: "127.0.0.1:8080" },
    ]);
  });

  it.each(["svc:agent", "svc:agent:context"])(
    "keeps Sandbox %s streams pinned",
    async (target) => {
      const link = fakeNode(
        (stream) => {
          return stream.accept();
        },
        {
          ...WELCOME,
          kind: "sandbox",
          services: [target],
        },
      );
      const session = await start(link);
      await session.openStream(target);
      await expect(
        session.openStream("tcp://127.0.0.1:8080"),
      ).rejects.toMatchObject({ code: "policy_denied" });
      expect(link.opens).toEqual([{ target }]);
    },
  );

  it("labels OPEN with the stream's reason and thread for the activity log", async () => {
    const link = fakeNode(
      (stream) => {
        return stream.accept();
      },
      { ...WELCOME, services: ["svc:network"] },
    );
    const session = await start(link);
    await session.openStream("tcp://127.0.0.1:3000", {
      reason: "dev server",
      threadId: "thread-1",
      threadTitle: "检查日志",
    });
    await session.openStream("tcp://127.0.0.1:3000");
    const opens = link.opens;
    expect(opens).toStrictEqual([
      {
        target: "svc:network",
        operation: "tcp",
        address: "127.0.0.1:3000",
        reason: "dev server",
        threadId: "thread-1",
        threadTitle: "检查日志",
      },
      { target: "svc:network", operation: "tcp", address: "127.0.0.1:3000" },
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
        return link.resets;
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
      openNodeExec(session, { argv: ["true"] }),
    ).rejects.toMatchObject({ code: "policy_denied" });
  });

  it("settles a pending open, request and command when the caller aborts", async () => {
    // The node answers no OPEN, so each call is still opening its stream.
    const link = fakeNode();
    const session = await start(link);
    const controller = new AbortController();
    const pending = [
      session.openStream("svc:meta", { signal: controller.signal }),
      nodeTunnelFetch(session, "svc:fs", {
        method: "GET",
        path: "/v1/fs/list?path=%2Ftmp",
        signal: controller.signal,
      }),
      openNodeExec(session, {
        argv: ["true"],
        signal: controller.signal,
      }),
    ];
    await expect
      .poll(() => {
        return link.opens;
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
        return link.resets;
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
      if (header.operation === "fs") return;
      await stream.accept();
      if (header.operation === "exec") {
        await stream.body().readable.getReader().read();
        stream.send(
          encoder.encode(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
          ),
        );
      }
    });
    const session = await start(link);
    const idle = await session.openStream("svc:meta");
    const read = idle.readable.getReader().read();
    const command = await openNodeExec(session, {
      argv: ["sleep", "60"],
    });
    const busy = await session.openStream("svc:meta");
    const write = busy.writable.getWriter().write(new Uint8Array(1024 * 1024));
    const opening = session.openStream("svc:fs");
    await expect
      .poll(() => {
        return link.opens;
      })
      .toHaveLength(4);
    link.close("connection lost");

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
    await expect(opening).rejects.toThrow("connection lost");
  });

  it("reserves direct local streams with shared stream limits, goaway, and cancel forwarding", async () => {
    const cancelled: number[] = [];
    const peer = fakeNode(undefined, {
      ...WELCOME,
      limits: { maxStreams: 2 },
    });
    const session = await start({
      closed: peer.closed,
      close: peer.close.bind(peer),
      get streamCount() {
        return peer.streamCount;
      },
      open: peer.open.bind(peer),
      localStream: {
        path: "/tmp/direct-streams.sock",
        cancel(id) {
          cancelled.push(id);
        },
      },
    });

    const first = session.reserveDirectStream?.("svc:fs", {
      reason: "Copy",
    });
    expect(first).toBeDefined();
    expect(first?.socketPath).toBe("/tmp/direct-streams.sock");
    expect(first?.openHeader).toEqual({
      target: "svc:control",
      operation: "fs",
      reason: "Copy",
    });

    const second = session.reserveDirectStream?.("svc:fs");
    expect(second).toBeDefined();
    expect(() => {
      return session.reserveDirectStream?.("svc:fs");
    }).toThrow("At most 2 streams can be open");
    await expect(session.openStream("svc:meta")).rejects.toMatchObject({
      code: "too_many_streams",
    });

    first?.cancel(17);
    expect(cancelled).toEqual([17]);

    first?.release();
    first?.release(); // Idempotent release must not underflow stream count.
    const third = session.reserveDirectStream?.("svc:fs");
    expect(third).toBeDefined();
    second?.release();
    third?.release();

    await peer.control?.sendHeader({ type: "goaway", reason: "upgrade" });
    await session.reauth("next");
    expect(() => {
      return session.reserveDirectStream?.("svc:fs");
    }).toThrow("Tunnel session is draining");
  });
});
